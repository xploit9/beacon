package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.junit.Assert.*
import org.junit.Test

class OlderTranscriptTest {
    private fun row(id: Int, uid: String = "uid-$id") = json("id" to id, "message_uid" to uid,
        "role" to "user", "content" to "Synthetic prompt $id", "timestamp" to 1_798_418_000 + id)

    @Test fun aSplitCallsEarlierWordsJoinTheSameRowAndKeepItsPlace() {
        val scope = dev.hermes.android.core.Scope("https://example.com", "owner", "work", "chat-a")
        val transcript = OlderTranscript(scope, "uid:uid-501", "chat-a", "first", { it }, java.util.Locale.US)
        fun line(turn: Int, words: String) = dev.hermes.android.voice.CallTranscript("call-a:user:$turn", "user", words,
            at = (1_798_418_000L + turn) * 1_000, turnId = "$turn")
        val later = line(450, "Later words")
        val earlier = line(250, "Earlier words")
        fun prepare(ints: IntRange, line: dev.hermes.android.voice.CallTranscript, before: Long) =
            prepareOlderTranscript(ints.map { row(it) }, "chat-a", false, false, transcript::seen, { it }, java.util.Locale.US, listOf(line), beforeTime = before)
        transcript.addCaptions(listOf(later), mapOf("call-a" to 250L))
        transcript.prepend(prepare(301..500, later, later.at + 60_000), "second")
        val at = transcript.firstNumber + checkNotNull(transcript.index("call:call-a"))
        val original = transcript.rowAt(at)!!.message.recordedAt
        transcript.addCaptions(listOf(earlier, later))
        transcript.prepend(prepare(101..300, earlier, later.at), "")
        assertEquals(at, transcript.firstNumber + checkNotNull(transcript.index("call:call-a")))
        val call = transcript.searchSnapshot().filter { it.call != null }.single()
        assertEquals(original, call.message.recordedAt)
        assertEquals(250L, transcript.callDuration("call-a"))
        assertEquals(listOf("Earlier words", "Later words"), call.call!!.lines.map { it.text })
    }

    @Test fun aCutOpeningUsesItsOldestCaptionInsteadOfTheWrittenSeam() {
        val raw = json("voice_transcripts_truncated" to true, "voice_transcripts" to org.json.JSONArray(listOf(
            json("call_id" to "call", "session_id" to "chat-a", "event_id" to "call:user:2", "role" to "user", "text" to "Second", "caption_at_ms" to 1_800_000_500_000L),
            json("call_id" to "call", "session_id" to "chat-a", "event_id" to "call:user:1", "role" to "user", "text" to "First", "created_at" to 1_800_000_400L),
        )))
        assertEquals(1_800_000_400_000L, captionWindowBefore(raw, 1_800_000_100_000L, null))
        assertEquals(0L, captionWindowBefore(raw, 1_800_000_100_000L, 0L))
    }

    @Test fun theSpokenRowOfAnOlderFailedCallReplacesTheWordlessReceipt() {
        val scope = dev.hermes.android.core.Scope("https://example.com", "owner", "work", "chat-a")
        val transcript = OlderTranscript(scope, "uid:uid-501", "chat-a", "first", { it }, java.util.Locale.US)
        val line = dev.hermes.android.voice.CallTranscript("failed:user:1", "user", "Earlier words", at = 1_798_418_400_000L, turnId = "1")
        val failed = requireNotNull(CallHistoryEntry.from(json("id" to "failed", "state" to "failed", "direction" to "outgoing",
            "started_at" to 1_798_418_399, "conversation_id" to "chat-a")))
        fun silent() = wordlessCalls(listOf(failed), { it == "chat-a" }, emptyList(), transcript)
        assertEquals(listOf(failed), silent())
        transcript.prepend(prepareOlderTranscript(listOf(row(301)), "chat-a", false, false, transcript::seen, { it }, java.util.Locale.US, listOf(line),
            beforeTime = 1_798_418_500_000L), "")
        assertTrue(silent().isEmpty())
        assertEquals("Earlier words", transcript.row(checkNotNull(transcript.index("call:failed")))?.call?.lines?.single()?.text)
    }

    @Test fun anOlderQuestionKeepsItsAnsweredTicksAndAFailedOneDoesNotGetThem() {
        fun said(id: Int, role: String, text: String, kind: String? = null) = json("id" to id, "message_uid" to "uid-$id", "role" to role, "content" to text,
            "timestamp" to 1_798_418_000 + id, "display_kind" to kind)
        // The last question's answer, or its failure, begins the page after this one.
        for ((next, answered) in listOf(dev.hermes.android.Message("6", "assistant", "Answer") to true,
            dev.hermes.android.Message("6", "assistant", "Your request was not processed.", displayKind = "failed_turn") to false)) {
            val page = prepareOlderTranscript(listOf(said(1, "user", "First"), said(2, "assistant", "Answer"), said(3, "user", "Second"),
                said(4, "assistant", "Your request was not processed.", "failed_turn"), said(5, "user", "Third")), "chat-a", false, false, { false }, { it }, java.util.Locale.US,
                replyNext = replyComesNext(sequenceOf(dev.hermes.android.Message("5b", "user", "Fourth"), next)))
            assertEquals(listOf("First" to true, "Second" to false, "Third" to answered),
                page.rows.filter { it.message.role == "user" }.map { it.message.text to it.answered })
        }
    }

    @Test fun preparingAnotherPageAndLookingUpRowsDoNotRevisitEarlierPages() {
        val transcript = OlderTranscript(dev.hermes.android.core.Scope("https://example.com", "owner", "work", "chat-a"), "uid:uid-501", "chat-a", "first", { it }, java.util.Locale.US)
        var checked = 0
        fun prepare(rows: List<org.json.JSONObject>) = prepareOlderTranscript(rows, "chat-a", false, false,
            { checked++; transcript.seen(it) }, { it }, java.util.Locale.US)
        transcript.prepend(prepare((301..500).map { row(it) }), "second")
        assertEquals(200, checked)
        checked = 0
        transcript.prepend(prepare((101..300).map { row(it) } + row(900, "uid-301")), "third")
        assertEquals(201, checked)
        assertEquals(400, transcript.size)
        assertEquals("301", transcript.row(200)?.message?.transcriptKey)
        assertEquals(200, transcript.index("301"))
        assertEquals(200, transcript.uidIndex("uid-301"))
        val previous = transcript.row(200)
        checked = 0
        transcript.extend(prepare(listOf(row(501), row(502))), "uid:uid-503")
        repeat(500) { assertSame(previous, transcript.row(200)) }
        assertEquals(2, checked)
        assertTrue(transcript.joins("uid:uid-503", "chat-a"))
        assertFalse(transcript.joins("uid:uid-504", "chat-a"))
        assertFalse(transcript.joins("uid:uid-503", "another-chat"))
        assertEquals("third", transcript.cursor)
    }
}
