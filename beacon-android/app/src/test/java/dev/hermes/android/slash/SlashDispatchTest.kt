package dev.hermes.android.slash

import dev.hermes.android.core.json
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.askAgainBody
import dev.hermes.android.quietGoalResumeCancellation
import dev.hermes.android.ui.SlashDispatch
import dev.hermes.android.ui.clearsGoal
import dev.hermes.android.ui.confirmedGoalClear
import dev.hermes.android.ui.slashDispatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hermes' answer to a typed command becomes this chat's next message (see [slashDispatch]): a `send` or `skill` carries the turn, a
 * `prefill` fills the composer, an `alias` reruns its target, and only what the command printed is a report. The bubble shows Hermes'
 * `display` (or the command as typed), never the expanded body — a skill's message is model-facing scaffolding
 * (`_skill_scaffold_projection`, tui_gateway/methods_tools.py:604).
 */
class SlashDispatchTest {
    @Test fun aPromptBuiltByHermesIsAMessageToSend() {
        val dispatch = slashDispatch(json("type" to "send", "message" to "Write a markdown implementation plan for: check these documents"), "/plan check these documents")
        assertEquals(SlashDispatch.Send("Write a markdown implementation plan for: check these documents", "/plan check these documents"), dispatch)
    }

    @Test fun aGoalCarriesItsNoticeAndTheResumeBubbleHermesProjects() {
        val dispatch = slashDispatch(json("type" to "send", "notice" to "⊙ Goal set: ship 1.2.10", "message" to "Continue the goal: ship 1.2.10",
            "display" to "/goal resume"), "/goal resume")
        assertEquals(SlashDispatch.Send("Continue the goal: ship 1.2.10", "/goal resume", "⊙ Goal set: ship 1.2.10"), dispatch)
    }

    @Test fun onlyAnExactClearAndAConfirmedResponseRetireThePreviousGoal() {
        for (argument in listOf("clear", "STOP", " done ")) assertTrue(clearsGoal(argument))
        for (argument in listOf("clear my inbox", "-- stop", "pause", "resume")) assertFalse(clearsGoal(argument))
        assertTrue(confirmedGoalClear(json("control" to json("goal" to org.json.JSONObject.NULL),
            "dispatch" to json("type" to "exec", "output" to "Objectif effacé."))))
        assertFalse(confirmedGoalClear(json("control" to json("goal" to json("status" to "paused")))))
        assertFalse(confirmedGoalClear(json("control" to json("revision" to "5"))))
        assertTrue(confirmedGoalClear(json("type" to "exec", "output" to "✓ Goal cleared.")))
        assertTrue(confirmedGoalClear(json("type" to "exec", "output" to "No active goal.")))
        assertFalse(confirmedGoalClear(json("type" to "exec", "output" to "Goals unavailable.")))
    }

    @Test fun goalControlPrefersTheTokenBesideTheDispatch() {
        val action = json("control" to json("goal" to json("status" to "active")),
            "dispatch" to json("type" to "send", "output" to "", "notice" to "",
                "message" to "Continue the goal", "display" to "/goal resume"), "goal_resume" to "current-token")
        val expected = SlashDispatch.Send("Continue the goal", "/goal resume", goalResume = "current-token")
        assertEquals(expected, slashDispatch(action, "/goal resume"))
        action.getJSONObject("dispatch").put("goal_resume", "nested-token")
        assertEquals(expected, slashDispatch(action, "/goal resume"))
        action.remove("goal_resume")
        assertEquals(expected.copy(goalResume = "nested-token"), slashDispatch(action, "/goal resume"))
        action.getJSONObject("dispatch").remove("goal_resume")
        assertEquals(expected.copy(goalResume = ""), slashDispatch(action, "/goal resume"))
    }

    @Test fun aResumeKeepsTheOpaqueTokenHermesProvided() {
        val old = json("type" to "send", "display" to "/goal resume", "message" to "Continue the goal")
        val unguarded = slashDispatch(old, "/goal resume") as SlashDispatch.Send
        val guarded = slashDispatch(old.put("goal_resume", "resume-token"), "/goal resume") as SlashDispatch.Send
        assertEquals("", unguarded.goalResume)
        assertEquals("resume-token", guarded.goalResume)
        val item = QueuedMessage(guarded.display, wire = guarded.message, goalResume = guarded.goalResume)
        val restored = QueuedMessage.decode(item.encode())
        assertEquals(item, restored)
        assertEquals("", QueuedMessage.decode(item.encode().apply { remove("goal_resume") }).goalResume)
        val scope = Scope("https://example.com", "synthetic", "default", "chat-a")
        val send = PendingSend.create(scope, Draft(restored.text, wire = restored.wire), restored)
        assertEquals("resume-token", askAgainBody(scope, PendingSend.decode(scope, send.encode())).getString("goal_resume"))
        val receipt = json("status" to "terminal", "outcome" to "cancelled", "admission_id" to "synthetic")
        assertTrue(quietGoalResumeCancellation(restored.goalResume, receipt))
        org.junit.Assert.assertNull(dev.hermes.android.push.outboxJobSettled(restored, send, receipt))
        org.junit.Assert.assertFalse(quietGoalResumeCancellation("", receipt))
        org.junit.Assert.assertFalse(quietGoalResumeCancellation(restored.goalResume, receipt.put("user_row_id", 4L)))
    }

    @Test fun aSkillNeverSendsItsScaffoldingAsTheBubble() {
        val dispatch = slashDispatch(json("type" to "skill", "message" to "<skill name=\"work\">expanded body</skill>", "name" to "work",
            "display" to "/work ship it"), "/work ship it")
        assertEquals(SlashDispatch.Send("<skill name=\"work\">expanded body</skill>", "/work ship it"), dispatch)
    }

    @Test fun aMessageWithoutADisplayShowsTheCommandAsTyped() {
        val dispatch = slashDispatch(json("type" to "send", "message" to "expanded"), "  /plan check these  ") as SlashDispatch.Send
        assertEquals("/plan check these", dispatch.display)
        assertEquals("expanded", dispatch.message)
    }

    @Test fun undoFillsTheComposerInsteadOfSending() {
        val dispatch = slashDispatch(json("type" to "prefill", "message" to "Book the cheapest flight.", "notice" to "↶ Undid 1 turn (2 message(s))."),
            "/undo")
        assertEquals(SlashDispatch.Fill("Book the cheapest flight.", "↶ Undid 1 turn (2 message(s))."), dispatch)
    }

    @Test fun anAliasRerunsItsTargetOnce() {
        assertEquals(SlashDispatch.Again("ship"), slashDispatch(json("type" to "alias", "target" to "ship"), "/release"))
    }

    @Test fun whatACommandPrintedIsAReport() {
        assertEquals(SlashDispatch.Report("Context: 12% of 200k"), slashDispatch(json("type" to "exec", "output" to "Context: 12% of 200k"), "/context"))
        assertEquals(SlashDispatch.Report("⚡ Loaded 2 skills"), slashDispatch(json("type" to "plugin", "output" to "⚡ Loaded 2 skills"), "/work"))
    }

    /** A `send` with no body has no turn to take: the phone says what Hermes said rather than sending nothing. */
    @Test fun anEmptyMessageIsNeverSent() {
        for (blank in listOf("", "   ")) {
            val dispatch = slashDispatch(json("type" to "send", "message" to blank, "notice" to "Nothing to do"), "/plan")
            assertTrue("$dispatch", dispatch is SlashDispatch.Report)
            assertEquals("Nothing to do", (dispatch as SlashDispatch.Report).output)
        }
        assertEquals("", (slashDispatch(json("type" to "skill", "message" to ""), "/nope") as SlashDispatch.Report).output)
    }

    @Test fun anEmptyAnswerCannotClaimTheCommandRan() {
        assertEquals(SlashDispatch.Report(""), slashDispatch(json(), "/goal new goal"))
    }

    @Test fun anAnswerWithNoTypeIsAReportOfItsOutput() {
        assertEquals(SlashDispatch.Report("Model: opus"), slashDispatch(json("output" to "Model: opus"), "/model"))
    }
}
