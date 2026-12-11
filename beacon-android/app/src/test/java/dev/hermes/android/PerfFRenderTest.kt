package dev.hermes.android

import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import dev.hermes.android.ui.chatTimelineInputs
import dev.hermes.android.voice.CallTranscript
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/** The render lane's shares: no rebuilt Messages, and a token does not re-fold the transcript. */
class PerfFRenderTest {
    private fun row(id: String, text: String) = json("id" to id, "role" to "assistant", "content" to text, "timestamp" to "2026-12-07T09:00:00Z")

    private fun state(rows: List<JSONObject>, live: String = "", status: String = "Responding", session: String = "chat-f") = ChatState(
        sessionId = session,
        messages = rows.mapIndexed { index, row -> Message.from(row, index, session) },
        raw = json("session_id" to session, "messages" to JSONArray(rows)),
        streamId = "runtime-f",
        liveText = live,
        status = status,
    )

    @Test fun aReReadKeepsTheMessageOfEveryUnchangedRow() {
        val rows = listOf(row("1", "first"), row("2", "second"))
        val reuse = MessageReuse()
        val first = reuse.map("scope", rows, "chat-f")
        val second = reuse.map("scope", rows, "chat-f")
        assertSame("an unchanged row must keep its Message", first[0], second[0])
        assertSame("an unchanged row must keep its Message", first[1], second[1])

        val changed = reuse.map("scope", listOf(row("1", "first"), row("2", "second, edited")), "chat-f")
        assertSame("only the changed row is rebuilt", first[0], changed[0])
        assertNotSame("the changed row is a new Message", first[1], changed[1])
        assertEquals("second, edited", changed[1].text)

        val otherChat = reuse.map("other", rows, "chat-f")
        assertNotSame("another chat never shares a row's Message", first[0], otherChat[0])
    }

    @Test fun aStreamTokenDoesNotChangeTheTranscriptKey() {
        val rows = listOf(row("1", "answer"))
        val base = state(rows, live = "half")
        val token = base.copy(liveText = "half a sentence", liveReasoning = "thinking", raw = JSONObject(base.raw.toString()))
        assertEquals("live words and a raw copy must not re-fold the saved turn",
            chatTimelineInputs(base, emptyList(), null), chatTimelineInputs(token, emptyList(), null))

        assertNotEquals("a new saved message does re-fold it",
            chatTimelineInputs(base, emptyList(), null), chatTimelineInputs(base.copy(messages = base.messages + Message.from(row("2", "new"), 1, "chat-f")), emptyList(), null))
        assertNotEquals("a queued row does re-fold it",
            chatTimelineInputs(base, emptyList(), null), chatTimelineInputs(base.copy(queued = listOf(QueuedMessage("waiting", id = "q1"))), emptyList(), null))
        assertNotEquals("another chat does re-fold it",
            chatTimelineInputs(base, emptyList(), null), chatTimelineInputs(base.copy(sessionId = "chat-g"), emptyList(), null))

        val transcript = CallTranscript("call-1", "assistant", "hello")
        assertNotEquals("a call line does re-fold it",
            chatTimelineInputs(base, emptyList(), null), chatTimelineInputs(base.copy(callMessages = listOf(transcript)), emptyList(), null))
    }
}
