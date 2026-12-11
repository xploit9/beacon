package dev.hermes.android

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One meaning of "a reply is running": the stream the screen follows; a live copy no stream owns is a missed end, not a running reply. */
class ReplyRunningTest {
    private fun stale() = ChatState(sessionId = "chat-a", liveText = "A finished reply's words", liveReasoning = "notes",
        liveTools = listOf(JSONObject().put("id", "call-1")), liveSealed = listOf("Earlier"), liveOrdinal = 2)

    @Test fun aReplyRunsOnlyWhileTheChatFollowsItsStream() {
        assertTrue(stale().copy(streamId = "runtime-chat-a").replyRunning())
        assertFalse("leftover words do not make a running reply", stale().replyRunning())
        assertFalse("leftover steps do not make a running reply", stale().copy(liveText = "", liveSealed = emptyList()).replyRunning())
        assertFalse(ChatState().replyRunning())
    }

    @Test fun aFinishedReplysLeftoverLiveCopyDoesNotRefuseTheQueuedRowsSend() {
        val finished = stale()
        assertNull("the Send must reach Hermes and clear the leftovers",
            queueSendBlockedNotice(false, false, false, false, finished.replyRunning(), "queued"))
        assertEquals("a running reply still waits", "Wait for the current reply first.",
            queueSendBlockedNotice(false, false, false, false, finished.copy(streamId = "runtime-chat-a").replyRunning(), "queued"))
    }
}
