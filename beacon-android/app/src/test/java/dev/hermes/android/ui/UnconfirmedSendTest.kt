package dev.hermes.android.ui

import dev.hermes.android.AppState
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.QuietWindow
import dev.hermes.android.STREAM_QUIET_MAX_MS
import dev.hermes.android.SilentStream
import dev.hermes.android.core.json
import dev.hermes.android.core.trustedOrigin
import dev.hermes.android.historyRowOf
import dev.hermes.android.plainChatRequest
import dev.hermes.android.reconnectOnNetworkReturn
import dev.hermes.android.reusableEmptyChat
import dev.hermes.android.confirmedEmptyHistory
import dev.hermes.android.sendArrived
import dev.hermes.android.silentStreamAction
import dev.hermes.android.stopWishDue
import dev.hermes.android.stopWishOver
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.NativeAuthExpiredException
import org.junit.Assert.*
import org.junit.Test

class UnconfirmedSendTest {
    private fun vmSource(): String = java.io.File("src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()

    @Test fun ordinaryUndoSettlesItsFormBeforeReadingTheRewoundChat() {
        val action = vmSource().substringAfter("committed = true", "").substringBefore("private fun pickerAdmission")
        val settlement = action.substringAfter("if (ordinaryUndo && selected != null)", "").substringBefore("var undoReconciled")
        assertTrue("a plain Undo settles separately before replacement reconciliation", settlement.contains("settleConfirmedUndo("))
    }

    @Test fun fullAndQuietHistoryCheckMissingDraftRowsBeforePublishing() {
        val source = vmSource()
        val full = source.substringAfter("fun refreshSessions(").substringBefore("private suspend fun refreshSessionsQuietly(")
        val quiet = source.substringAfter("private suspend fun refreshSessionsQuietly(", "").substringBefore("private suspend fun reconcileMissingDraftRows(")
        assertTrue(full.contains("reconcileMissingDraftRows("))
        assertTrue(quiet.contains("reconcileMissingDraftRows("))
    }

    @Test fun aPlainShellDoesNotCopyAHistoryRow() {
        val shell = vmSource().substringAfter("private suspend fun markShell(").substringBefore("private fun emptyHistoryCanHaveOwnRow(")
        assertTrue(shell.indexOf("historyRowOf(") > shell.indexOf("if (chat.key in keptApartShells"))
    }

    @Test fun confirmedUndoCutsOnlyFromTheNamedUserRowAndKeepsTheTitleAndProject() {
        val rows = org.json.JSONArray().put(json("role" to "user", "row_id" to 11)).put(json("role" to "assistant", "row_id" to 12))
            .put(json("role" to "user", "row_id" to 13)).put(json("role" to "assistant", "row_id" to 14))
        val before = json("id" to "chat-a", "session_id" to "chat-a", "title" to "Synthetic title", "project_id" to "p_synthetic",
            "message_count" to 4, "messages" to rows)
        assertNull(dev.hermes.android.cutConfirmedUndo(before, "12", 3))
        assertNull(dev.hermes.android.cutConfirmedUndo(before, "99", 1))
        val partial = requireNotNull(dev.hermes.android.cutConfirmedUndo(before, "13", 2))
        assertEquals(2, partial.optInt("message_count"))
        assertEquals(12, partial.getJSONArray("messages").getJSONObject(1).optInt("row_id"))
        val empty = requireNotNull(dev.hermes.android.cutConfirmedUndo(before, "11", 4))
        assertTrue(confirmedEmptyHistory(empty))
        assertEquals("Synthetic title", empty.getString("title"))
        assertEquals("p_synthetic", empty.getString("project_id"))
        assertEquals(4, before.getJSONArray("messages").length())
    }

    @Test fun onlyACompleteIdleSnapshotEstablishesAnEmptiedHistory() {
        fun empty() = json("message_count" to 0, "messages" to org.json.JSONArray())
        assertTrue(confirmedEmptyHistory(empty()))
        assertFalse("A partial read has not checked the transcript", confirmedEmptyHistory(json("message_count" to 0)))
        assertFalse("A working chat can still be waiting for its first row", confirmedEmptyHistory(empty().put("running", true)))
        assertFalse("An admission can be present before Hermes saves a row", confirmedEmptyHistory(empty().put("has_pending_user_message", true)))
    }

    /** Row 494: a Stop tapped before the reply had a name waits for that reply, and ends when none comes. */
    @Test fun anEarlyStopWaitsForItsOwnReply() {
        assertEquals("Hermes holds the message", false, stopWishDue("queued", ready = true))
        assertEquals("not on screen yet", false, stopWishDue("started", ready = false))
        assertEquals(true, stopWishDue("started", ready = true))
        assertEquals("a Hermes without receipts", true, stopWishDue("streaming", ready = true))
        for (over in listOf("terminal", "unknown", "")) assertNull("no reply comes: '$over'", stopWishDue(over, ready = true))
    }

    /** Row 494: that wait ends when it cannot succeed, and five minutes after the last good answer; a bad line until then keeps it. */
    @Test fun theStopWaitEndsOnlyWhenItCannotSucceed() {
        assertFalse(stopWishOver(java.io.IOException("synthetic"), 300_000L))
        assertTrue("five minutes without an answer", stopWishOver(java.io.IOException("synthetic"), 300_001L))
        assertTrue("a Hermes without receipts", stopWishOver(ApiFailure(501, "synthetic"), 0L))
        assertTrue("the sign-in ended", stopWishOver(NativeAuthExpiredException(), 0L))
        assertTrue(stopWishOver(ApiFailure(401, "synthetic"), 0L))
        assertFalse("a plugin's 401 is no sign-out", stopWishOver(ApiFailure(401, "synthetic", plugin = true), 0L))
    }

    private fun history(vararg rows: Pair<String, String>) = rows.mapIndexed { i, (role, text) -> Message("m$i", role, text) }

    @Test fun identicalTextCannotProveAnAnonymousSendArrived() {
        val after = history("user" to "hello", "user" to "hello")
        assertFalse(sendArrived("", after))
        assertFalse(sendArrived("unrelated-row", after))
        assertTrue(sendArrived("m1", after))
        assertFalse(sendArrived("m0", history("assistant" to "hello")))
    }

    @Test fun savedHistoryOfASignedInAccountReconnectsWhenTheNetworkReturns() {
        val offline = AppState(origin = "https://hermes.example", authenticated = true, connected = false, loading = false, setupWizard = false)
        assertTrue(reconnectOnNetworkReturn(offline))
        assertFalse(reconnectOnNetworkReturn(offline.copy(connected = true)))
        assertFalse(reconnectOnNetworkReturn(offline.copy(loading = true)))
        assertFalse(reconnectOnNetworkReturn(offline.copy(setupWizard = true)))
        assertFalse(reconnectOnNetworkReturn(offline.copy(authenticated = false)))
        assertFalse(reconnectOnNetworkReturn(offline.copy(origin = "")))
    }

    @Test fun aStreamThatHeardNothingSettlesAnEndedTurnAndResubscribesARunningOne() {
        assertEquals("The reply is in history", SilentStream.Settle, silentStreamAction("idle"))
        assertEquals("Hermes still runs the turn", SilentStream.Resubscribe, silentStreamAction("working"))
        assertEquals("A turn waiting for the user is quiet on purpose", SilentStream.Wait, silentStreamAction("waiting"))
        assertEquals("An unreadable status changes nothing", SilentStream.Wait, silentStreamAction(null))
    }

    @Test fun newConversationKeepsOnlyAnUnsentPhoneCreatedChat() {
        val empty = ChatState(sessionId = "new-1")
        assertTrue(reusableEmptyChat(true, empty, sendInFlight = false, keptApart = false))
        assertFalse("New chat must leave a named conversation in its own box",
            reusableEmptyChat(true, empty.copy(title = "Synthetic budget notes"), sendInFlight = false, keptApart = false))
        assertFalse("A project's chat must keep its own draft even without a title",
            reusableEmptyChat(true, empty.copy(raw = json("message_count" to 0, "project_id" to "synthetic-project")), sendInFlight = false, keptApart = false))
        assertFalse("Hermes already holds this chat", reusableEmptyChat(false, empty, sendInFlight = false, keptApart = false))
        assertFalse(reusableEmptyChat(true, empty.copy(messages = history("user" to "hello")), sendInFlight = false, keptApart = false))
        assertFalse(reusableEmptyChat(true, empty.copy(raw = json("message_count" to 2)), sendInFlight = false, keptApart = false))
        assertFalse(reusableEmptyChat(true, empty.copy(streamId = "runtime-1"), sendInFlight = false, keptApart = false))
        assertFalse(reusableEmptyChat(true, empty.copy(uncertain = "send-1"), sendInFlight = false, keptApart = false))
        assertFalse(reusableEmptyChat(true, empty, sendInFlight = true, keptApart = false))
        assertFalse("A message that waits or was not sent has its own chat", reusableEmptyChat(true, empty.copy(queued = listOf(dev.hermes.android.core.QueuedMessage("Left there"))), sendInFlight = false, keptApart = false))
        assertFalse("Still loading", reusableEmptyChat(true, empty.copy(projectionReady = false), sendInFlight = false, keptApart = false))
        assertFalse("No chat behind the screen", reusableEmptyChat(true, ChatState(), sendInFlight = false, keptApart = false))
        assertFalse("A thread or a chat with a workspace or model is its own chat", reusableEmptyChat(true, empty, sendInFlight = false, keptApart = true))
    }

    @Test fun onlyTheAutomaticOpenAndABareNewConversationAskForAPlainChat() {
        assertTrue(plainChatRequest(json()))
        assertTrue("The automatic open", plainChatRequest(json("worktree" to false)))
        assertFalse(plainChatRequest(json("title" to "A thread", "thread" to true)))
        assertFalse(plainChatRequest(json("workspace" to "/work")))
        assertFalse(plainChatRequest(json("model" to "m", "model_provider" to "p")))
        assertFalse(plainChatRequest(json("worktree" to true)))
    }

    @Test fun aQuietStreamStretchesItsWindowOnlyOnHermesAnswersAndStartsOverOnAnEvent() {
        val window = QuietWindow(45_000)
        assertEquals(45_000L, window.ms)
        assertEquals("Looking ahead changes nothing", 90_000L, window.stretched())
        assertEquals(45_000L, window.ms)
        window.stretch(); window.stretch()
        assertEquals(180_000L, window.ms)
        repeat(10) { window.stretch() }
        assertEquals("The window never passes its cap", STREAM_QUIET_MAX_MS, window.ms)
        window.heard()
        assertEquals("A heard event starts over", 45_000L, window.ms)
        // A resubscribed stream begins at the stretched window and still starts over at the base one.
        val resubscribed = QuietWindow(45_000, 90_000)
        assertEquals(90_000L, resubscribed.ms)
        resubscribed.heard()
        assertEquals(45_000L, resubscribed.ms)
    }

    @Test fun aHistoryRowDoesNotSerializeTheTranscriptOrShareEditableFields() {
        val large = object : org.json.JSONArray() {
            override fun toString(): String = error("The summary does not need the transcript")
        }
        val session = object : org.json.JSONObject() {
            override fun toString(): String = error("The summary does not need the whole session")
        }.put("messages", large).put("voice_transcripts", large).put("metadata", json("label" to "original"))
        val row = historyRowOf(session)
        row.getJSONObject("metadata").put("label", "edited")
        assertEquals("original", session.getJSONObject("metadata").getString("label"))
        assertFalse(row.has("messages") || row.has("voice_transcripts"))
    }

    @Test fun aHistoryRowIsASummaryWithoutTheChatsMessages() {
        val session = json("session_id" to "chat-1", "title" to "Trip", "message_count" to 2, "messages" to org.json.JSONArray().put(json("role" to "user", "content" to "hi")),
            "voice_transcripts" to org.json.JSONArray().put(json("text" to "spoken")))
        val row = historyRowOf(session)
        assertEquals("Trip", row.getString("title"))
        assertEquals(2, row.getInt("message_count"))
        assertFalse(row.has("messages"))
        assertFalse(row.has("voice_transcripts"))
        assertTrue("The chat itself is untouched", session.has("messages") && session.has("voice_transcripts"))
    }

    @Test fun theChatMenuFollowsTheRealPinnedState() {
        val rows = listOf(
            json("session_id" to "chat-1", "profile" to "default", "pinned" to true),
            json("session_id" to "chat-2", "profile" to "default", "pinned" to false),
        )
        assertTrue("The chat's own snapshot never says pinned", openChatPinned(rows, ChatState(sessionId = "chat-1"), "default"))
        assertFalse("History's row wins over a stale mark", openChatPinned(rows, ChatState(sessionId = "chat-2", raw = json("pinned" to true)), "default"))
        assertTrue("An unlisted chat keeps what an action in it recorded", openChatPinned(rows, ChatState(sessionId = "chat-3", raw = json("pinned" to true)), "default"))
        assertFalse("Another profile's row is not this chat's", openChatPinned(rows, ChatState(sessionId = "chat-1"), "coder"))
    }

    @Test fun theAddressErrorAsksForTheDashboardLink() {
        assertEquals("Enter an HTTPS site address.", runCatching { trustedOrigin("http://example.com") }.exceptionOrNull()?.message)
        // The owner reads that sentence, not the generic failure (journey F03).
        assertEquals("Enter an HTTPS site address.", dev.hermes.android.data.appErrorText(runCatching { trustedOrigin("http://example.com") }.exceptionOrNull()!!))
        assertEquals("https://hermes.example", trustedOrigin("https://hermes.example/"))
    }
}
