package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatLearningLinesTest {
    @Test fun storedReadWithoutAutomationPreservesBothCards() {
        val card = json("prompt" to "check", "status" to "active")
        val live = chatPlan(json("loop" to card, "heartbeat" to card))
        val opened = live.withStoredPlan(chatPlan(json("todos" to JSONObject.NULL)), live)
        val ended = opened.withStoredPlan(chatPlan(JSONObject()), opened)
        assertEquals("check", ended.loop?.string("prompt"))
        assertEquals("check", ended.heartbeat?.string("prompt"))
        val cleared = ended.withStoredPlan(chatPlan(json("loop" to JSONObject.NULL)), ended)
        assertNull(cleared.loop)
        assertEquals("check", cleared.heartbeat?.string("prompt"))
    }

    @Test fun aPluginNoteKeepsItsServerTimeInMilliseconds() {
        val note = learningNote(json("id" to "call-1:0", "text" to "Memory updated", "at" to 1_700_000_000.5, "kind" to "learning"))
        assertEquals(1_700_000_000_500L, note?.at)
        assertEquals("Memory updated", note?.text)
        assertNull(learningNote(json("id" to "bad id", "text" to "Memory updated", "at" to 1_700_000_000)))
        assertNull(learningNote(json("id" to "call-2:0", "text" to " ", "at" to 1_700_000_000)))
    }

    @Test fun aRepeatedNoteStaysOnceAndTheListIsBounded() {
        val first = LearningNote("a", "Memory updated", 10)
        val second = LearningNote("b", "Skill 'x' created", 20)
        val merged = mergeLearningNotes(listOf(first), listOf(LearningNote("a", "Memory updated", 15), second))
        assertEquals(listOf("a", "b"), merged.map { it.id })
        assertEquals(15L, merged.first().at)
        val many = (0 until LEARNING_NOTES_MAX + 5).map { LearningNote("n$it", "line $it", it.toLong() + 1) }
        assertEquals(LEARNING_NOTES_MAX, mergeLearningNotes(emptyList(), many).size)
        assertEquals("n${LEARNING_NOTES_MAX + 4}", mergeLearningNotes(emptyList(), many).last().id)
    }

    @Test fun notesDrawUnderTheReplyTheyFollowed() {
        val messages = listOf(
            0 to Message("u1", "user", "hi", recordedAt = 1_000),
            1 to Message("a1", "assistant", "reply", recordedAt = 2_000),
            2 to Message("u2", "user", "next", recordedAt = 4_000),
        )
        val notes = listOf(LearningNote("n1", "Memory updated", 2_500, "memory"), LearningNote("n2", "Skill 'x' created", 3_500, "skill"), LearningNote("n3", "late", 5_000, "learning"))
        val out = interleaveLearningNotes(messages, notes)
        // Both learned lines of the turn read as one Learned card under its reply.
        assertEquals(listOf("u1", "a1", "learning:n1", "u2", "learning:n3"), out.map { it.second.id })
        assertEquals(listOf("n1", "n2"), out.first { it.second.id == "learning:n1" }.second.learning.map { it.id })
        assertEquals("learning", out.first { it.second.id == "learning:n1" }.second.displayKind)
    }

    @Test fun aSavedNoteListRoundTripsWithItsKind() {
        val notes = listOf(LearningNote("a", "Memory updated", 1_700_000_000_010), LearningNote("b", "Skill 'x' created", 1_700_000_000_020, "learning"))
        assertEquals(notes, decodeLearningNotes(encodeLearningNotes(notes)))
        assertTrue(decodeLearningNotes("not json").isEmpty())
    }

    @Test fun aNoteEarnedDuringTheTurnDrawsUnderItsStoredReply() {
        val stored = listOf(
            0 to Message("u1", "user", "hi", recordedAt = 1_000),
            1 to Message("a1", "assistant", "reply", recordedAt = 3_000),
        )
        val note = LearningNote("n1", "Memory updated", 2_000, "memory")
        // Hermes records the review before the finished row is stored: the line still draws under the answer.
        assertEquals(listOf("u1", "a1", "learning:n1"), interleaveLearningNotes(stored, listOf(note)).map { it.second.id })
        // While the turn is still running there is no reply row yet, so the line follows the message it has.
        assertEquals(listOf("u1", "learning:n1"), interleaveLearningNotes(stored.take(1), listOf(note)).map { it.second.id })
    }

    @Test fun aSideAnswerKeepsItsOwnRowBesideTheLearnedCard() {
        val messages = listOf(0 to Message("u1", "user", "hi", recordedAt = 1_000), 1 to Message("a1", "assistant", "reply", recordedAt = 2_000))
        val notes = listOf(LearningNote("m1", "Memory updated", 2_100, "memory"), LearningNote("b1", "[btw]\nside answer", 2_200, "btw"))
        val out = interleaveLearningNotes(messages, notes)
        assertEquals(listOf("u1", "a1", "learning:m1", "learning:b1"), out.map { it.second.id })
        assertEquals(listOf("m1"), out.first { it.second.id == "learning:m1" }.second.learning.map { it.id })
        assertEquals(listOf("b1"), out.first { it.second.id == "learning:b1" }.second.learning.map { it.id })
    }

    @Test fun hermesEventLinesKeepTheirOwnWording() {
        val fallback = eventNote("fallback_switch", json("message" to "Switched to fallback model: x"), 10)
        assertEquals("fallback", fallback?.kind)
        assertEquals("Switched to fallback model: x", fallback?.text)
        val btw = requireNotNull(eventNote("btw_complete", json("message" to "synthetic answer", "question" to "why", "task_id" to "t1"), 20))
        assertEquals("why" to "synthetic answer", sideAnswer(btw))
        val background = requireNotNull(eventNote("background_complete", json("message" to "synthetic result", "task_id" to "t2"), 30))
        assertEquals("" to "synthetic result", sideAnswer(background))
        assertEquals("why" to "synthetic answer", sideAnswer(LearningNote("old", "[btw \"why\" (t1)]\nsynthetic answer", 1, "btw")))
        assertEquals("" to "synthetic result", sideAnswer(LearningNote("old-bg", "[bg t2]\nsynthetic result", 1, "background")))
        assertEquals("plugin", eventNote("plugin_card", json("message" to "card words", "card_id" to "card-1"), 40)?.kind)
        assertNull(eventNote("fallback_switch", json("message" to " "), 50))
        assertNull(eventNote("warning", json("message" to "ordinary warning"), 60))
    }

    @Test fun fallbackNoticeAttachesOnlyWhenItsModelAndReplyAreKnown() {
        val notice = LearningNote("fb", "Model fallback: alpha via first could not respond (rate limit); using beta/model via second.", 1500, "fallback")
        val messages = listOf(0 to Message("prompt", "user", "hello", recordedAt = 1000), 1 to Message("reply", "assistant", "hi", recordedAt = 2000))
        assertEquals("beta/model", fallbackReply(notice)?.model)
        assertEquals(notice.text, fallbackReplies(messages, listOf(notice))["reply"]?.reason)
        assertTrue(fallbackReplies(messages.take(1), listOf(notice)).isEmpty())
        assertNull(fallbackReply(notice.copy(text = "Fallback happened")))
    }

    @Test fun compactionIsKeptAtItsTimestampWhenReopened() {
        val event = requireNotNull(eventNote("compaction", json("message" to "Context compression complete"), 1_700_000_001_500L))
        val restored = decodeLearningNotes(encodeLearningNotes(listOf(event)))
        val rows = listOf(0 to Message("first", "user", "one", recordedAt = 1_700_000_001_000L), 1 to Message("second", "assistant", "two", recordedAt = 1_700_000_002_000L))
        assertEquals(listOf("first", "learning:" + event.id, "second"), interleaveLearningNotes(rows, restored).map { it.second.id })
        val before = event.copy(id = "early", at = 1_700_000_000_500L)
        assertEquals("learning:early", interleaveLearningNotes(rows, listOf(before)).first().second.id)
    }

    @Test fun thePlanBlockReadsGoalTodosAndTheirRevisions() {
        val route = json(
            "goal" to json("title" to "Ship 1.2.10", "status" to "active", "turns_used" to 2, "max_turns" to 10),
            "todos" to json("revision" to 3, "todos" to JSONArray()
                .put(json("id" to "1", "content" to "write the line", "status" to "completed"))
                .put(json("id" to "2", "content" to "run the gates", "status" to "in_progress"))),
        )
        val plan = chatPlan(route)
        assertEquals("Ship 1.2.10", plan.goal?.string("title"))
        assertEquals(listOf("write the line", "run the gates"), planTodos(plan).map { it.content })
        assertEquals(listOf("completed", "in_progress"), planTodos(plan).map { it.status })

        val older = plan.withTodos(json("revision" to 2, "todos" to JSONArray().put(json("id" to "1", "content" to "stale", "status" to "pending"))))
        assertEquals(plan.todos.toString(), older.todos.toString())
        val newer = plan.withTodos(json("revision" to 4, "todos" to JSONArray().put(json("id" to "3", "content" to "newer", "status" to "pending"))))
        assertEquals(listOf("newer"), planTodos(newer).map { it.content })
        assertEquals(4L, newer.todoRevision)

        val control = plan.withControl(json("goal" to json("title" to "Ship 1.2.10", "status" to "paused"), "revision" to "r1"))
        assertEquals("paused", control.goal?.string("status"))
        assertEquals(control, control.withControl(json("goal" to json("title" to "ignored", "status" to "active"), "revision" to "r1")))
        assertEquals(null, plan.withControl(json("goal" to json("title" to "old", "status" to "cleared"), "revision" to "r2")).goal)

        val restored = decodeChatPlan(encodeChatPlan(control))
        assertEquals("Ship 1.2.10", restored.goal?.string("title"))
        assertEquals(3L, restored.todoRevision)
        assertEquals("r1", restored.controlRevision)
    }

    @Test fun aPausedGoalKeepsHermesReasonAcrossReopenAndARunningOneHasNone() {
        fun control(status: String) = json("goal" to json("title" to "Verify example.com", "status" to status,
            "paused_reason" to "turn budget exhausted (20/20)"), "revision" to status)
        val paused = ChatPlan().withControl(control("paused"))
        assertEquals("turn budget exhausted (20/20)", decodeChatPlan(encodeChatPlan(paused)).goal?.string("paused_reason"))
        assertFalse(checkNotNull(paused.withControl(control("active")).goal).has("paused_reason"))
        // Saved by an app that dropped the reason: Hermes' next answer under the same revision brings it.
        val old = decodeChatPlan(json("goal" to json("title" to "Verify example.com", "status" to "paused"), "control_revision" to "paused").toString())
        assertEquals("turn budget exhausted (20/20)", old.withControl(control("paused")).goal?.string("paused_reason"))
    }

    @Test fun everyPauseReasonHermesWritesSaysWhyAndTheOwnersOwnPauseSaysNothing() {
        val said = { raw: String -> dev.hermes.android.ui.goalPauseReason(raw) { it } }
        assertEquals(null, said("user-paused"))
        assertEquals(null, said("user-interrupted (Ctrl+C)"))
        assertEquals("All turns used", said("turn budget exhausted (20/20)"))
        assertEquals("\u2068Please confirm the release.\u2069", said("waiting on you: Please confirm\nthe release."))
        val long = "Wait for the synthetic run to finish. ".repeat(12).trim()
        assertEquals("what it waits for stands whole", "\u2068$long\u2069", said("still blocked after 3 checks: $long"))
        assertEquals(null, said("waiting on you: "))
        assertEquals("Paused when you stepped in", said("Interrupted by user. Use /goal resume to continue."))
        assertEquals("Judged impossible: \u2068The file is gone.\u2069", said("judged unachievable: The file\nis gone."))
        assertEquals("The goal checker couldn't be reached",
            said("judge API unreachable 5 turns in a row (check auxiliary.goal_judge provider/key in config.yaml)"))
        assertEquals("The goal checker gave no clear answer", said("judge model returned unparseable output 3 turns in a row"))
        assertEquals("Its checks couldn't run", said("quality gates not run: no workspace"))
        assertEquals("A check still fails", said("quality gate exhausted 3 retries: $ pytest"))
        assertEquals("The chat got too long", said("context compression exhausted twice consecutively"))
        assertEquals(null, said("something Hermes does not write today"))
        assertEquals(null, said(""))
        assertEquals("Judged impossible: \u2068" + "x".repeat(200) + "\u2026\u2069", said("judged unachievable: " + "x".repeat(300)))
    }

    @Test fun anAuthoritativeEmptyPlanSurvivesCacheRoundTrip() {
        val empty = chatPlan(json("goal" to JSONObject.NULL, "todos" to JSONObject.NULL))
        val restored = JSONObject(encodeChatPlan(decodeChatPlan(encodeChatPlan(empty))))
        assertTrue(restored.has("goal"))
        assertTrue(restored.has("todos"))
        assertTrue(restored.isNull("goal"))
        assertTrue(restored.isNull("todos"))
    }

    @Test fun aDoneGoalKeepsHermesTimingAcrossReopen() {
        val plan = ChatPlan().withControl(json("goal" to json(
            "title" to "Verify example.com", "status" to "done", "turns_used" to 2, "max_turns" to 5,
            "created_at" to 1_000.25, "updated_at" to 1_053.75,
        )))
        val restored = decodeChatPlan(encodeChatPlan(plan))
        assertEquals(1_000.25, restored.goal?.optDouble("created_at"))
        assertEquals(1_053.75, restored.goal?.optDouble("updated_at"))
    }

    @Test fun aStoredResponseSettlesOnlyFieldsWithoutNewerReceipts() {
        val active = json("title" to "Verify example.com", "status" to "active")
        val older = chatPlan(json("goal" to active,
            "todos" to json("revision" to 3, "todos" to org.json.JSONArray().put(json("content" to "stale")))))
        val started = ChatPlan()
        val cleared = started.withControl(json("goal" to JSONObject.NULL, "revision" to ""))
        val updated = cleared.withTodos(json("revision" to 4, "todos" to org.json.JSONArray()))
        val settled = updated.withStoredPlan(older, started)
        assertTrue(settled.goalKnown)
        assertEquals(null, settled.goal)
        assertEquals(4L, settled.todoRevision)
        assertTrue(planTodos(settled).isEmpty())
        assertEquals(listOf("stale"), planTodos(cleared.withStoredPlan(older, started)).map { it.content })
    }

    @Test fun anOlderCacheCannotResurrectAnExplicitlyClearedGoal() {
        val older = chatPlan(json("goal" to json("title" to "Verify example.com", "status" to "active"),
            "todos" to json("revision" to 3, "todos" to org.json.JSONArray().put(json("content" to "open")))))
        val cleared = ChatPlan().withControl(json("goal" to JSONObject.NULL))
        val restored = cleared.withCachedPlan(older)
        assertEquals(null, restored.goal)
        assertEquals(1, planTodos(restored).size)
    }

    @Test fun onlyTheMatchingNativeTurnCanPlaceGoalCompletionUnderAReply() {
        val control = json("goal" to json("title" to "Verify example.com", "status" to "done",
            "turns_used" to 3, "created_at" to 1000.0, "updated_at" to 1053.0))
        val done = ChatPlan().withControl(control, "turn-a")
        assertEquals("", done.withTerminalReply("turn-b", "110").completionRow)
        val linked = done.withTerminalReply("turn-a", "120")
        assertEquals("120", decodeChatPlan(encodeChatPlan(linked)).completionRow)
        assertEquals(53L, goalElapsedSeconds(checkNotNull(linked.goal)))
        assertEquals("120", ChatPlan().withTerminalReply("turn-a", "120").withControl(control, "turn-a").completionRow)
    }

    @Test fun goalIntentSurvivesTheDraftAndQueueWithoutGuessingFromWords() {
        val goal = dev.hermes.android.core.Draft("Verify example.com", wire = "Hermes goal kickoff", sentAsGoal = true)
        assertEquals(goal, dev.hermes.android.core.Draft.decode(goal.encode()))
        val queued = dev.hermes.android.core.QueuedMessage(goal.text, wire = goal.wire, sentAsGoal = true)
        assertTrue(dev.hermes.android.core.QueuedMessage.decode(queued.encode()).sentAsGoal)
        assertFalse(Message.from(json("role" to "user", "content" to "/goal Verify example.com"), 0).sentAsGoal)
        assertTrue(Message.from(json("role" to "user", "content" to goal.text, "_sent_as_goal" to true), 0).sentAsGoal)
    }

    @Test fun aFallbackEventStampedAtTheWallClockLandsItsChipOnTheStoredReply() {
        val replyAt = System.currentTimeMillis()
        val messages = listOf(
            0 to Message("prompt", "user", "hello", recordedAt = replyAt - 2_000),
            1 to Message("reply", "assistant", "hi", recordedAt = replyAt - 1_000),
        )
        val state = turnEventState(ChatState(messages = messages.map { it.second }), "fallback_switch",
            json("message" to "Model fallback: alpha via first could not respond (rate limit); using beta/model via second."),
            dev.hermes.android.core.LiveAssistantBoundary(), dev.hermes.android.core.LiveAssistantBoundary())
        val note = state.learningNotes.single()
        assertTrue("a note keeps the wall clock Hermes rows use", note.at > 1_700_000_000_000L)
        assertEquals("beta/model", fallbackReplies(messages, state.learningNotes)["reply"]?.model)
    }

    @Test fun controlSnapshotKeepsGoalLoopAndHeartbeatAcrossReopen() {
        val updated = ChatPlan().withControl(json("revision" to "all-1",
            "goal" to json("title" to "Synthetic goal", "status" to "active"),
            "loop" to json("prompt" to "Synthetic loop", "status" to "paused", "interval_seconds" to 60, "next_due_at" to 1234),
            "heartbeat" to json("prompt" to "Synthetic heartbeat", "status" to "active", "fire_count" to 2)))
        val restored = decodeChatPlan(encodeChatPlan(updated))
        assertEquals("Synthetic goal", restored.goal?.string("title"))
        assertEquals("Synthetic loop", restored.loop?.string("prompt"))
        assertEquals(1234L, restored.loop?.optLong("next_due_at"))
        assertEquals("Synthetic heartbeat", restored.heartbeat?.string("prompt"))
        assertEquals(2, restored.heartbeat?.optInt("fire_count"))
        assertEquals("all-1", restored.controlRevision)
        assertFalse(controlActionAccepted("goal.pause", json("goal" to json("status" to "paused"))))
        assertFalse(controlActionAccepted("goal.unwait", json("goal" to json("status" to "active"))))
        assertTrue(controlActionAccepted("loop.stop", json("loop" to JSONObject.NULL)))
        assertFalse(controlActionAccepted("loop.stop", JSONObject()))
        assertTrue(controlActionAccepted("heartbeat.clear", json("heartbeat" to JSONObject.NULL)))
    }
}
