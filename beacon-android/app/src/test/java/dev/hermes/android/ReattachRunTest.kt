package dev.hermes.android

import dev.hermes.android.core.json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReattachRunTest {
    @Test fun onlyAPromptBeaconNeverSawEndEarnsTheQuestion() {
        assertTrue("Sent here, no end seen, nothing shown", shouldAskRunning(marked = true, shownStream = ""))
        assertFalse("Ordinary browsing never resumes a chat", shouldAskRunning(marked = false, shownStream = ""))
        assertFalse("A shown stream is followed by the warm path, not asked twice", shouldAskRunning(marked = true, shownStream = "runtime-1"))
        assertFalse(shouldAskRunning(marked = false, shownStream = "runtime-1"))
    }

    @Test fun aReplyStillRunningOrWaitingForTheOwnerIsFollowedAgain() {
        assertEquals(ColdRun.Follow, coldRunAction("working"))
        assertEquals("Stop and the approval card must come back", ColdRun.Follow, coldRunAction("waiting"))
    }

    @Test fun anEndedReplyIsSettledFromHistoryWhichDropsTheMarker() {
        assertEquals(ColdRun.Settle, coldRunAction("idle"))
    }

    @Test fun anUnreadableAnswerLeavesTheChatAndTheMarkerAlone() {
        assertEquals(ColdRun.Keep, coldRunAction(null))
        assertEquals(ColdRun.Keep, coldRunAction(""))
        assertEquals(ColdRun.Keep, coldRunAction("streaming"))
    }

    @Test fun aRestoredLegacyTurnFindsItsAcknowledgedReplyBeforeANewerPrompt() {
        val shown = ChatState(sessionId = "chat", streamId = "old-runtime", raw = json("_display_submission_id" to "ours"),
            acknowledgedPrompt = "ours" to "41")
        val record = JSONObject(requireNotNull(liveTurnRecordChange(null, shown, connected = true)))
        val restored = requireNotNull(paintedTurn(ChatState(sessionId = "chat"), record, null))
        val prompt = json("role" to "user", "row_id" to 41, "text" to "Our unstamped prompt")
        val reply = json("role" to "assistant", "row_id" to 42, "text" to "Our saved answer")
        val next = json("role" to "user", "row_id" to 43, "text" to "Another client's next prompt")
        val nextReply = json("role" to "assistant", "row_id" to 44, "text" to "Another client's saved answer")

        assertTrue(recoveredReplySaved(restored, listOf(prompt, reply, next)))
        assertFalse(recoveredReplySaved(restored, listOf(prompt, next, nextReply)))
        assertFalse(recoveredReplySaved(restored.copy(acknowledgedPrompt = null), listOf(prompt, reply, next)))
        assertFalse(recoveredReplySaved(restored.copy(raw = json("_display_submission_id" to "unrelated")), listOf(prompt, reply, next)))
        assertFalse(recoveredReplySaved(restored, listOf(prompt, reply.put("display_kind", "failed_turn"), next)))
    }

    @Test fun aSavedSubmissionStampIdentifiesThePromptWithoutALegacyReceipt() {
        val shown = ChatState(raw = json("_display_submission_id" to "ours"))
        val prompt = json("role" to "user", "row_id" to 51, "display_metadata" to json("submission_id" to "ours"))
        val reply = json("role" to "assistant", "row_id" to 52, "text" to "Saved answer")
        assertTrue(recoveredReplySaved(shown, listOf(prompt, reply)))
        // Summarizing writes the kept messages again under new row numbers: the send's own id decides.
        assertTrue(recoveredReplySaved(shown.copy(acknowledgedPrompt = "ours" to "41"), listOf(prompt, reply)))
        assertFalse(recoveredReplySaved(shown, listOf(prompt.put("display_metadata", json("submission_id" to "another")), reply)))
    }

    @Test fun theColdKillStoryAsksOnceThenStopsAsking() {
        // Send: marker written. Process killed: the reopened chat shows nothing, so Hermes is asked.
        var marked = true
        assertTrue(shouldAskRunning(marked, shownStream = ""))
        // Still working: the stream is followed, so later looks leave it to the warm path.
        assertEquals(ColdRun.Follow, coldRunAction("working"))
        assertFalse(shouldAskRunning(marked, shownStream = "runtime-1"))
        // The reply ends (heard or settled): the marker is gone and the next open is passive again.
        marked = false
        assertFalse(shouldAskRunning(marked, shownStream = ""))
    }
}
