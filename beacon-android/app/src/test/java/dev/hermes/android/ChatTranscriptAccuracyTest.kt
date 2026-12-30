package dev.hermes.android

import dev.hermes.android.core.*
import dev.hermes.android.ui.savedPromptText
import dev.hermes.android.ui.safeHistoryMessagePresentation
import dev.hermes.android.ui.splitAttachedMedia
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test

class ChatTranscriptAccuracyTest {
    private val words = "  مرحباً 🌱  **A**  \n\n\n\tB  "
    private val scope = Scope("https://example.invalid", "synthetic", "default", "chat-a")

    @Test fun ordinaryUserWordsMatchDraftWireAndHistoryIncludingWhitespace() {
        for (text in listOf(words, words.repeat(1000), "  literal  \r\n\r\n\r\nend  ")) {
            val send = PendingSend.create(scope, Draft(text))
            val retry = PendingSend.decode(scope, send.encode())
            val stored = Message.from(json("role" to "user", "content" to retry.draft.text, "row_id" to 11), 0, scope.session)
            assertEquals(text, retry.draft.text)
            assertEquals(text, stored.text)
            assertEquals("Edit", text, savedPromptText(stored.text))
            assertEquals("History bubble", text, safeHistoryMessagePresentation("user", splitAttachedMedia(stored.text).text).text)
        }
    }

    @Test fun attachmentReferenceAndServerFooterDoNotChangeTheTypedCaption() {
        val wire = words + "\n@file:/synthetic/files/note.txt"
        val stored = wire + "\n\n--- Attached Context ---\nSynthetic metadata"
        val shown = safeHistoryMessagePresentation("user", splitAttachedMedia(stored).text)
        assertEquals(words, shown.text)
        assertEquals(listOf("note.txt"), shown.attachments.map { it.name })
    }

    @Test fun olderCacheWindowCannotEraseTheLatestReplyOnForegroundReturn() {
        fun row(id: Int, role: String) = json("row_id" to id, "role" to role, "content" to "row $id")
        fun page(vararg rows: org.json.JSONObject) = json("session_id" to "chat-a", "messages" to JSONArray(rows.toList()))
        val current = page(row(11, "user"), row(12, "assistant"))
        val visible = ChatState(sessionId = "chat-a", raw = current, messages = current.rows("messages").mapIndexed { i, r -> Message.from(r, i, "chat-a") })
        assertFalse(cachedChatAddsRows(page(row(10, "assistant"), row(11, "user")), visible))
        assertFalse(cachedChatAddsRows(page(row(10, "assistant"), row(13, "user")), visible))
        assertTrue(cachedChatAddsRows(page(row(12, "assistant"), row(13, "user")), visible))
    }

    @Test fun replayFromTheSameEpochCannotMoveTheSavedCursorBackwards() {
        val cursor = ReplayCursor("stream-a", "stream-a:epoch-one:25")
        fun event(id: String) = SseEvent("token", "{}", id)
        assertFalse(cursor.accept(event("stream-a:epoch-one:23")))
        assertEquals("stream-a:epoch-one:25", cursor.lastId)
        assertTrue(cursor.accept(event("stream-a:epoch-one:26")))
        assertTrue(cursor.accept(event("stream-a:epoch-two:1")))
        assertFalse(cursor.accept(event("stream-a:epoch-two:1")))
    }

    @Test fun historyThatTemporarilyOmitsAnUntimedReplyNeverGivesItTheReloadTime() {
        val ask = json("row_id" to 10, "role" to "user", "content" to "Which?", "timestamp" to 1_700_000_000L)
        val reply = json("row_id" to 11, "role" to "assistant", "content" to "Aster")
        fun page(vararg rows: org.json.JSONObject) = json("session_id" to "chat-a", "messages" to JSONArray(rows.toList()))
        val kept = mergeChatProjection(page(ask, reply), page(ask)).rows(UNCONFIRMED_REPLIES).single()
        assertEquals("An unknown message time must remain unknown", 0L, Message.from(kept, 1, "chat-a").recordedAt)
    }

    @Test fun aThinkingTimeIsReadBackWithTheSavedChat() {
        fun row(id: Int, role: String = "assistant") = json("row_id" to id, "role" to role, "content" to "row $id")
        fun page(vararg ids: Int) = json("session_id" to "chat-a", "messages" to JSONArray(listOf(row(20, "user")) + ids.map { row(it) }))
        fun shown(raw: org.json.JSONObject) = ChatState(sessionId = "chat-a", raw = raw, messages = raw.rows("messages").mapIndexed { i, r -> Message.from(r, i, "chat-a") })
        val timed = shown(page(22)).copy(reasoningStartedAt = 10_000, reasoningEndedAt = 22_000).withMeasuredReasoning()
        val afterNewStart = org.json.JSONObject(timed.raw.toString())
        assertEquals(12, shown(afterNewStart).reasoningSeconds("22"))
        assertNull("an unknown time stays unknown", shown(afterNewStart).reasoningSeconds("20"))
        val read = mergeChatProjection(afterNewStart, page(22, 24))
        assertEquals("Hermes' own copy names no time", 12, shown(read).reasoningSeconds("22"))
        assertEquals("measured while a read was on its way", 12, shown(carryDisplayIdentity(page(22), timed.raw)).reasoningSeconds("22"))
        assertEquals("above the rows read", 12, shown(mergeChatProjection(read, json("session_id" to "chat-a", "messages" to JSONArray(listOf(row(24), row(26)))))).reasoningSeconds("22"))
    }

    @Test fun repeatedWordsFromSeparateSubmissionsKeepTheirOwnRowsAcrossTheFreshRead() {
        val first = QueuedMessage(words, id = "send-one", state = "accepted", afterRowId = "", submissionId = "turn-one")
        val second = QueuedMessage(words, id = "send-two", state = "accepted", afterRowId = "12", submissionId = "turn-two")
        val ask = Message("11", "user", words, sessionId = "chat-a", submissions = listOf(first.submissionId))
        val reply = Message("12", "assistant", "OK", sessionId = "chat-a")
        assertEquals(listOf("11", "12", "queued:send-two"), chatTimelineMessages(listOf(ask, reply), listOf(first, second)).map { it.id })
        val later = ask.copy(id = "13", submissions = listOf(second.submissionId))
        assertEquals(listOf("11", "12", "13"), chatTimelineMessages(listOf(ask, reply, later), listOf(first, second)).map { it.id })
        val b = json("session_id" to "chat-b", "profile" to "default", "messages" to JSONArray())
        val a = json("session_id" to "chat-a", "profile" to "default", "_display_submission_id" to first.submissionId)
        assertFalse(mergeChatProjection(a, b).has("_display_submission_id"))
        assertFalse(mergeChatProjection(a, a.copy().put("profile", "coder").apply { remove("_display_submission_id") }).has("_display_submission_id"))
    }
}
