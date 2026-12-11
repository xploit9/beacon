package dev.hermes.android.slash

import dev.hermes.android.core.json
import dev.hermes.android.ui.SlashDispatch
import dev.hermes.android.ui.slashDispatch
import org.junit.Assert.assertEquals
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
        assertEquals("Done", (slashDispatch(json("type" to "skill", "message" to ""), "/nope") as SlashDispatch.Report).output)
    }

    @Test fun anAnswerWithNoTypeIsAReportOfItsOutput() {
        assertEquals(SlashDispatch.Report("Model: opus"), slashDispatch(json("output" to "Model: opus"), "/model"))
    }
}
