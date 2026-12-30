package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.voice.CallTranscript
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 69: which calls get a row of their own in the chat, where it sits, and what its title says. */
class CallRowsInChatTest {
    private fun call(id: String, state: String, at: Long, conversation: String = "chat-a", direction: String = "incoming") =
        CallHistoryEntry(id, direction, state, at, null, null, conversation, null, null)

    @Test fun aMissedOrFailedCallWithoutAWordGetsARowAndNoOtherCallDoes() {
        // Newest first, as Hermes lists them.
        val history = listOf(
            call("missed", "missed", 90_000), call("declined", "declined", 80_000), call("done", "completed", 70_000),
            call("elsewhere", "missed", 60_000, conversation = "chat-b"), call("spoken", "failed", 50_000), call("failed", "failed", 40_000, direction = "outgoing"),
        )
        assertEquals(listOf("failed", "missed"), wordlessCalls(history, { it == "chat-a" }, listOf("spoken")).map { it.id })
    }

    @Test fun triesThatCallHistoryFoldsAreOneRow() {
        val tries = listOf(call("third", "failed", 1_200), call("second", "failed", 1_100), call("first", "failed", 1_000))
        assertEquals(listOf("third"), wordlessCalls(tries, { it == "chat-a" }, emptyList()).map { it.id })
    }

    @Test fun theRowSitsWhereTheCallWas() {
        val rows = listOf(IndexedValue(0, Message("before", "user", "a", recordedAt = 10_000)), IndexedValue(1, Message("after", "assistant", "b", recordedAt = 30_000)))
        val drawn = withWordlessCalls(rows, listOf(call("between", "missed", 20), call("latest", "missed", 40)))
        assertEquals(listOf("before", "call:between", "after", "call:latest"), drawn.map { it.value.id })
        assertEquals(listOf(0, -1, 1, -1), drawn.map { it.index })
    }

    @Test fun aHistoryReadAMomentAgoStandsUntilACallEnds() {
        CallHistoryMemory.clear()
        try {
            assertFalse(CallHistoryMemory.readJustNow("phone"))
            CallHistoryMemory.remember("phone", emptyList(), null, emptyList())
            assertTrue(CallHistoryMemory.readJustNow("phone"))
            assertFalse(CallHistoryMemory.readJustNow("another"))
            assertFalse("A call ended after the read", CallHistoryMemory.readJustNow("phone", after = System.currentTimeMillis() + 1_000))
            assertFalse("The read is old", CallHistoryMemory.readJustNow("phone", now = System.currentTimeMillis() + 60_000))
        } finally { CallHistoryMemory.clear() }
    }

    @Test fun aPrivateChatsMissedCallIsReadAgainSinceTheSavedPageNeverHoldsIt() {
        val saved = JSONObject().put("calls", JSONArray().put(JSONObject().put("id", "spoken")))
        assertTrue(savedPageServes(saved, privateChat = false, listOf("spoken")))
        assertFalse(savedPageServes(saved, privateChat = false, listOf("another")))
        assertFalse("A missed call has no words, so nothing else shows that it is not on the page", savedPageServes(saved, privateChat = true, emptyList()))
    }

    @Test fun aToolIsMarkedBetweenTheLinesItRanBetween() {
        fun line(turn: Int, at: Long) = CallTranscript("c:user:$turn", "user", "Synthetic words", at = at)
        val segments = callRibbonSegments(listOf(line(1, 1_000), line(2, 3_000), line(3, 5_000)))
        assertEquals(setOf(2), callToolMarks(segments, listOf(4_000, 4_500)))
        assertEquals("before the first and after the last", setOf(0, 3), callToolMarks(segments, listOf(500, 9_000)))
        assertEquals("a line of no known time", emptySet<Int>(), callToolMarks(callRibbonSegments(listOf(line(1, 1_000), line(2, 0))), listOf(4_000)))
    }

    @Test fun theHistorySaysWhenEachToolBegan() {
        val entry = CallHistoryEntry.from(JSONObject("""{"id":"c","conversation_id":"chat-a","started_at":100,"tool_receipts":[
            {"request_id":"r1","tool_name":"t","status":"completed","created_at":101.5},{"request_id":"r2","tool_name":"t","status":"completed"}]}"""))
        assertEquals(listOf(101_500L), entry?.toolTimes)
    }

    @Test fun theTitleSaysWhenTheCallWas() {
        assertEquals("Call · 3 min · 9:14 · Gemini", callTranscriptCardTitle(180, "gemini", "9:14"))
        assertEquals("A talk that lost its link", "Call failed · 10 min · 9:14 · Gemini", callTranscriptCardTitle(600, "gemini", "9:14", "Call failed"))
        assertEquals("A try of three seconds", "Call failed · 9:14", callTranscriptCardTitle(3, "gemini", "9:14", "Call failed"))
    }

    @Test fun aMissedCallUnderTheFirstIdIsShownWhenTheCompactedChatIsOpenUnderItsNewestId() {
        val listed = JSONObject().put("id", "chat-new").put("_lineage_root_id", "chat-old").put("profile", "default")
        val missed = call("missed", "missed", 90_000, conversation = "chat-old")
        assertTrue("the list proves the call's chat is this one", rowIsChat(listed, missed.conversationId))
        assertTrue(callIsInChat(missed.conversationId, listed.getString("id"), listed))
        assertEquals(listOf("missed"), wordlessCalls(listOf(missed), { callIsInChat(it, listed.getString("id"), listed) }, emptyList()).map { it.id })
    }

    @Test fun aCallUnderAMiddleCompressionIdGetsItsRowInTheNewestChat() {
        val listed = JSONObject().put("id", "chat-new").put("_lineage_root_id", "chat-old")
            .put("_lineage_ids", JSONArray(listOf("chat-old", "chat-middle", "chat-new"))).put("profile", "default")
        val middle = call("middle", "missed", 90_000, conversation = "chat-middle")
        assertTrue(callIsInChat(middle.conversationId, listed.getString("id"), listed))
        assertEquals(listOf("middle"), wordlessCalls(listOf(middle), { callIsInChat(it, listed.getString("id"), listed) }, emptyList()).map { it.id })
    }

    @Test fun theCallCardAndItsCallbackFollowTheCompactedChat() {
        val listed = JSONObject().put("id", "chat-new").put("_lineage_root_id", "chat-old").put("profile", "default")
        val finished = CallHistoryEntry("call-one", "outgoing", "completed", 100, 180, "gemini", "chat-old", null, null)
        val callback = PendingCallback("job-one", "call-two", "chat-old", "Synthetic callback")
        val current = listOf(finished).single { callIsInChat(it.conversationId, "chat-new", listed) }
        assertEquals(180L, current.durationSeconds)
        assertEquals("gemini", current.provider)
        assertEquals(listOf("job-one"), listOf(callback).filter { callIsInChat(it.conversationId, "chat-new", listed) }.map { it.jobId })
    }

    @Test fun aBranchAResetOrAnotherProfileNeverBorrowsTheCompactedCall() {
        val compacted = JSONObject().put("id", "chat-new").put("_lineage_root_id", "chat-old").put("profile", "default")
        val otherProfile = JSONObject().put("id", "work-new").put("_lineage_root_id", "chat-old").put("profile", "work")
        val branch = JSONObject().put("id", "branch").put("profile", "default").put("source", "local")
        val reset = JSONObject().put("id", "reset").put("profile", "default").put("source", "local")
        val listed = listOf(otherProfile, compacted, branch, reset)
        val defaultRow = openRowForChat(listed, "chat-old", "default")
        val workRow = openRowForChat(listed, "chat-old", "work")
        assertEquals("chat-new", defaultRow?.getString("id"))
        assertEquals("work-new", workRow?.getString("id"))
        assertTrue(callIsInChat("chat-old", "work-new", workRow))
        assertEquals(null, openRowForChat(listOf(compacted), "chat-old", "work"))
        assertFalse(callIsInChat("chat-old", "branch", branch))
        assertFalse(callIsInChat("chat-old", "reset", reset))
        assertTrue(callIsInChat("branch", "branch", branch))
    }
}
