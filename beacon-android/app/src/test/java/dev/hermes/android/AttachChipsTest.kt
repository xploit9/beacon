package dev.hermes.android

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.resolveAttachmentReference
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.ui.HistoryAttachmentReference
import dev.hermes.android.ui.safeHistoryMessagePresentation
import dev.hermes.android.ui.sentFileHasPreview
import dev.hermes.android.ui.splitAttachedMedia
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * attach-chips (owner, 11 Dec, 1.2.9): one Word file sent with "do the same with this" showed SIX file chips under the bubble while its long turn ran.
 * Hermes holds one attachment; the phone's own record of the send names the file by its receipt id, with no path. Every time the chat draws a row that
 * already holds that record again (a reattach draws the open chat's own projection, BeaconViewModel attachStream; a cold start paints the saved one), the
 * record must not add the same file again. Synthetic names and paths only.
 */
class AttachChipsTest {
    private val scopeKey = "synthetic-scope"
    private val docx = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    private val path = "C:\\Users\\someone\\AppData\\Local\\hermes\\profiles\\work\\attachments\\Quarterly report (1).docx"
    /** Hermes' stored user row, the exact shape agent/context_references.py writes (the path three times). */
    private val stored = "do the same with this\n@file:`$path`\n\n--- Attached Context ---\n\n" +
        "\uD83D\uDCCE @file:`$path` ($docx, 68.8 KB) — binary file, not inlined as text. It is available on disk at `$path`. Use your tools to work with it " +
        "(read or convert it, extract its text, or view/render it as needed); do not tell the user the file type is unsupported."
    private fun hermesRow() = json("row_id" to 41L, "role" to "user", "content" to stored, "timestamp" to 1765400000.0,
        "display_metadata" to json("submission_id" to "phone-send-1"))
    /** The phone's record of that send as it keeps it from the queued copy (BeaconViewModel keepLinkedAttachments): the picked file, no path. */
    private fun picked(id: String, name: String = "Quarterly report (1).docx") =
        json("id" to id, "state" to "ready", "scope_key" to scopeKey, "name" to name, "mime" to docx, "size" to 70451, "staged_file" to true)
    private fun record(vararg files: JSONObject) = json("attachments" to JSONArray(files.toList()), "display_text" to "do the same with this", "submission_id" to "phone-send-1")

    /** What prepareSessionRender (BeaconViewModel) does to a user row with its kept record each time the chat is drawn. */
    private fun drawn(row: JSONObject, record: JSONObject): JSONObject = JSONObject(row.toString()).apply {
        put("attachments", mergedRowAttachments(this, record, scopeKey))
        put("display_text", record.string("display_text"))
    }

    /** The file chips a user row shows (MessageRow): its @file: references the phone's record does not already show, then each attachment the record holds. */
    private fun chips(row: JSONObject): List<String> = chips(Message.from(row, 0, "chat-a"))
    private fun chips(message: Message): List<String> {
        val history = safeHistoryMessagePresentation("user", splitAttachedMedia(message.text).text)
        val references = history.attachments.filterNot { reference: HistoryAttachmentReference ->
            reference.path.isNotBlank() && message.attachments.any { reference.path == it.string("ref_path").ifBlank { it.string("path") } }
        }
        return references.map { it.name } + message.attachments.map { it.string("name") }
    }

    @Test fun oneSentDocxIsOneChipHoweverOftenItsRowIsDrawnAgain() {
        val kept = record(picked("6f1c2d3e-0000-4000-8000-000000000001"))
        var row = drawn(hermesRow(), kept)
        assertEquals(listOf("Quarterly report (1).docx"), chips(row))
        // Reattaching to the running turn and cold starts draw the chat's own (already merged) projection again, five times here.
        repeat(5) { pass ->
            row = drawn(row, kept)
            assertEquals("drawn again ${pass + 1} times", listOf("Quarterly report (1).docx"), chips(row))
        }
        assertEquals("do the same with this", Message.from(row, 0, "chat-a").text)
    }

    @Test fun aChatSavedWithRepeatedCopiesShowsTheFileOnce() {
        // What 1.2.9 left in a saved chat: the same receipt six times on the row. The next draw shows it once.
        val file = picked("6f1c2d3e-0000-4000-8000-000000000001")
        val saved = hermesRow().put("attachments", JSONArray(List(6) { JSONObject(file.toString()) }))
        assertEquals(listOf("Quarterly report (1).docx"), chips(drawn(saved, record(file))))
    }

    @Test fun twoDifferentFilesWithTheSameNameStayTwoChips() {
        val kept = record(picked("6f1c2d3e-0000-4000-8000-000000000001"), picked("6f1c2d3e-0000-4000-8000-000000000002"))
        var row = drawn(hermesRow(), kept)
        repeat(4) { row = drawn(row, kept) }
        assertEquals(listOf("Quarterly report (1).docx", "Quarterly report (1).docx"), chips(row))
    }

    @Test fun aRecordWithHermesPathsIsOneChipToo() {
        // The record kept from the send's answer: Hermes' file.attach receipt (gateway/session_ancillary.attach_file) with the picked file's id.
        val receipt = json("attached" to true, "name" to "Quarterly report (1).docx", "path" to path, "ref_path" to path, "ref_text" to "@file:`$path`",
            "uploaded" to true, "id" to "6f1c2d3e-0000-4000-8000-000000000001", "mime" to docx)
        var row = drawn(hermesRow(), record(receipt))
        repeat(3) { row = drawn(row, record(receipt)) }
        assertEquals(listOf("Quarterly report (1).docx"), chips(row))
    }

    @Test fun hermesRowAloneIsTheWordsAndOneChipWithoutItsContextBlock() {
        // Another phone, or a record that is gone: Hermes' row is the words and one chip; its "Attached Context" block is Hermes' own, as Hermes' desktop shows it.
        val row = hermesRow()
        assertEquals(listOf("Quarterly report (1).docx"), chips(row))
        val shown = safeHistoryMessagePresentation("user", splitAttachedMedia(Message.from(row, 0, "chat-a").text).text).text
        assertEquals("do the same with this", shown)
        for (hidden in listOf("Attached Context", "available on disk", "C:\\Users", "binary file", "@file:")) assertFalse(hidden, shown.contains(hidden))
        assertEquals(0, row.rows("attachments").size)
    }

    @Test fun onlyAPictureAPdfAudioOrVideoOpensAPreview() {
        // Root msg_d2169f544600: a sent PDF, image, audio or video keeps tap-to-preview; a .docx, a .zip, any other type or a file with no path is a plain chip.
        val chat = Scope("https://hermes.example.com", "owner", "default", "chat-a")
        fun previews(attachment: JSONObject) = sentFileHasPreview(attachment, resolveAttachmentReference(attachment, chat))
        val folder = "C:\\Users\\someone\\AppData\\Local\\hermes\\profiles\\work\\attachments\\"
        for (name in listOf("Holiday photo.jpg", "Quarterly report.pdf", "Voice note.m4a", "Site walk.mp4")) assertTrue(name, previews(json("name" to name, "path" to folder + name)))
        for (name in listOf("Quarterly report (1).docx", "Archive.zip", "Notes.txt", "Budget.xlsx", "README")) assertFalse(name, previews(json("name" to name, "path" to folder + name)))
        // Hermes' own word for the type counts when the name has none; a picked file with no path on Hermes is only its chip.
        assertTrue(previews(json("name" to "scan", "mime" to "application/pdf", "path" to folder + "scan")))
        assertFalse(previews(json("id" to "6f1c2d3e-0000-4000-8000-000000000001", "name" to "Quarterly report.pdf", "mime" to "application/pdf", "size" to 70451)))
        // A photo row Hermes keeps itself (its own image part) still opens.
        assertTrue(previews(json("name" to "Holiday photo.jpg", "history_row_id" to 9501, "history_image_index" to 0)))
    }

    @Test fun theRowTiedWhileItsTurnRunsShowsTheWordsAndOneChip() {
        // The phone ties its copy to Hermes' row while the reply still runs (keepLinkedAttachments): the record's files join the row at once, and the row
        // shows the typed words as every later draw does, not Hermes' @file: line as a second chip beside the record's.
        val row = hermesRow()
        val state = ChatState(sessionId = "chat-a", messages = listOf(Message.from(row, 0, "chat-a")), raw = json("messages" to JSONArray().put(row)))
        val files = listOf(picked("6f1c2d3e-0000-4000-8000-000000000001"))
        val bound = boundAttachmentChat(state, { true }, "41", JSONArray(files), files, "do the same with this").messages.single()
        assertEquals(listOf("Quarterly report (1).docx"), chips(bound))
        assertEquals("do the same with this", bound.text)
    }
}
