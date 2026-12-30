package dev.hermes.android

import dev.hermes.android.core.LiveAssistantBoundary
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.ui.BeaconEventKind
import dev.hermes.android.ui.completionKindLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class AliveChatP4ReviewTest {
    @Test fun aDecidedLearningNoteSurvivesAnUndecidedRefresh() {
        val waiting = LearningNote("m1", "Memory tidy-up", 100, "memory", json("pending_id" to "mem-1"))
        val decided = decidedLearningNote(waiting, json("ok" to true), approve = true)
        val incoming = LearningNote("m1", "Memory tidy-up", 200, "memory", json("pending_id" to "mem-1"))

        val merged = mergeLearningNotes(listOf(decided), listOf(incoming))

        assertEquals(decided, merged.single())
        assertEquals("applied", noteDecision(merged.single()))
    }

    @Test fun aStoppedWatchDropsOnlyItsOwnSnapshot() {
        val current = mapOf("one" to mapOf("chat-a" to "working"), "two" to mapOf("chat-b" to "waiting"))
        assertEquals(mapOf("two" to mapOf("chat-b" to "waiting")), workingChatsAfterVisit(current, "one", 7, 7))
        assertEquals(current, workingChatsAfterVisit(current, "one", 6, 7))
    }

    @Test fun aQueuedSendGetsTheReactionMoteBeforeASavedUser() {
        val state = ChatState(
            messages = listOf(Message("saved", "user", "Earlier")),
            queued = listOf(QueuedMessage("steer", id = "steer-id", kind = "steer"), QueuedMessage("Thanks", id = "queued-id", state = "sent")),
        )
        val boundary = LiveAssistantBoundary()

        val reacted = turnEventState(state, "reaction", json("kind" to "vibe"), boundary, boundary, timer = { 120_000L }, now = { 1_000L })

        assertEquals("queued-id", reacted.reactionMessageId)
        assertEquals(120_000L, reacted.reactionAt)
    }

    @Test fun aMessageStillWaitingInTheBoxDoesNotTakeTheReactionMote() {
        val state = ChatState(
            messages = listOf(Message("saved", "user", "Earlier")),
            queued = listOf(
                QueuedMessage("Thanks", id = "sent-id", state = "sent"),
                QueuedMessage("and book the table", id = "waiting-id", state = "queued"),
            ),
        )
        val boundary = LiveAssistantBoundary()

        val reacted = turnEventState(state, "reaction", json("kind" to "vibe"), boundary, boundary, timer = { 120_000L }, now = { 1_000L })

        assertEquals("sent-id", reacted.reactionMessageId)
    }

    @Test fun aWorkingWatchKeepsOneSourcePerProfileAndClosesItWhenTheVisitEnds() = runBlocking {
        val opened = mutableListOf<String>()
        val closed = mutableListOf<String>()
        val reads = mutableMapOf<String, Int>()
        val published = mutableSetOf<String>()
        val job = launch {
            watchWorkingChatsOn(
                profiles = listOf("one", "two"),
                watch = 7,
                open = { profile -> opened += profile; "source:$profile" },
                close = { source -> closed += source },
                read = { source, profile ->
                    assertEquals("source:$profile", source)
                    reads[profile] = reads.getOrElse(profile) { 0 } + 1
                    json("sessions" to org.json.JSONArray().put(json("id" to "chat:$profile", "status" to "working")))
                },
                publish = { profile, _, visit -> if (visit == 7) published += profile },
                unsupported = { _, _ -> },
                drop = { _, _ -> },
                now = { 0L },
                sleep = { delay(1L) },
            )
        }
        withTimeout(5_000L) { while (reads.values.count { it >= 2 } < 2) delay(5L) }
        assertEquals(setOf("one", "two"), opened.toSet())
        assertEquals(2, opened.size)
        assertEquals(setOf("one", "two"), published)

        job.cancelAndJoin()

        assertEquals(setOf("source:one", "source:two"), closed.toSet())
        assertEquals(2, closed.size)
    }

    @Test fun aFreshOtherProfileScheduleCopyIsNotReadAgain() {
        val saved = json("_cached_at" to 1_000L)
        assertTrue(threadSchedulesFresh(saved, 2_000L))
        assertFalse(threadSchedulesFresh(saved, 1_000L + THREAD_SCHEDULES_TTL))
        assertFalse(threadSchedulesFresh(saved.copy().put("_error", "Can't reach Hermes."), 2_000L))
        assertFalse(threadSchedulesFresh(null, 2_000L))
    }

    @Test fun reasoningStartsAFreshSpanAfterATool() {
        val boundary = LiveAssistantBoundary()
        var clock = 10_000L
        fun event(state: ChatState, type: String, payload: org.json.JSONObject) =
            requireNotNull(liveAfterEvent(state, type, payload, false, boundary, clock = { clock }))

        var state = event(ChatState(streamId = "stream"), "reasoning", json("text" to "first thought"))
        clock = 70_000L
        state = event(state, "tool", json("name" to "terminal", "id" to "tool-1"))
        clock = 72_000L
        state = event(state, "reasoning", json("text" to "second thought"))
        assertEquals(72_000L, state.reasoningStartedAt)
        clock = 74_000L
        state = event(state, "token", json("text" to "answer"))
        assertEquals(74_000L, state.reasoningEndedAt)

        val measured = state.copy(messages = listOf(Message("p", "user", "question"), Message("reply", "assistant", "answer")))
            .withMeasuredReasoning()
        assertEquals(2, measured.reasoningSeconds("reply"))
    }

    @Test fun unknownHelperIsStoppedAndFailedHelperKeepsNoDoneLabel() {
        val unknown = Message.from(json(
            "role" to "user", "display_kind" to "async_delegation_complete",
            "display_metadata" to json("display_text" to "Subagent Task Unknown: Fix the login error"),
        ), 0)
        assertEquals(CompletionStatus.Stopped, unknown.completion!!.status)
        assertNull(completionKindLabel(BeaconEventKind.Helper) { "T:$it" })
        assertEquals("T:Process", completionKindLabel(BeaconEventKind.Process) { "T:$it" })
    }
}
