package dev.hermes.android.data

import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.ui.ChatGlance
import dev.hermes.android.ui.chatPreviewLine
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Row 185: bounded history tool previews never hide the id an email-draft card needs or the whole of an opened card. */
class HistoryPreviewContractTest {
    @Test fun anExplicitEmptyHistoryRowDoesNotShowTheReplyFromBeforeUndo() {
        val glance = ChatGlance(seen = 90L, preview = "Undone reply", role = "assistant", at = 80L)
        val row = json("id" to "stored-a", "profile" to "work", "title" to "Question", "preview" to "Undone preview", "message_count" to 0)
        assertEquals("", chatPreviewLine(row, glance))
        row.remove("message_count")
        assertEquals("Undone reply", chatPreviewLine(row, glance))
    }

    @Test fun inPlaceCompactionUsesDisplayOrderAndKeepsTheMetadataStamp() = runBlocking {
        val hermes = hermes(compacted = true)
        try {
            val history = NativeOperations(hermes.client).passiveHistory("stored-a")
            val rows = history.rows("messages")
            assertEquals((listOf(30168L, 30169L, 30170L, 30153L, 30154L, 30155L, 30156L, 30157L, 30158L, 30159L) +
                (30172L..30179L) + 30171L), rows.map(::historyRowId))
            assertEquals("12", displayedNativeHistoryStamp(history)?.first())
            assertEquals(7, rows.count(::isArchivedHistoryRow))
            val messages = rows.mapIndexed { i, row -> dev.hermes.android.Message.from(row, i, "stored-a") }
            val chat = dev.hermes.android.ChatState(sessionId = "stored-a", raw = history, messages = messages)
            assertFalse(dev.hermes.android.ui.savedTurnsForMessageMenu(chat).containsKey("30154"))
            assertEquals(30179L, dev.hermes.android.shownTailRow(chat))
            assertEquals(listOf("compaction-30171"), dev.hermes.android.savedCompactionNotes(rows).map { it.id })
            assertFalse(dev.hermes.android.historyStopsInsideATurn(rows))
            assertTrue(dev.hermes.android.historyStopsInsideATurn(rows.filterNot { historyRowId(it) == 30179L }))
            assertEquals("", dev.hermes.android.ui.conversationShareMessages(messages).last().second)
            val rewrite = dev.hermes.android.Message.from(rows.first().copy().put("id", 30150), 0)
            val compacted = dev.hermes.android.keepTranscriptKeys(listOf(rewrite), listOf(messages.first())).single()
            assertEquals(rewrite.id, compacted.id)
            assertEquals(messages.first().transcriptKey, compacted.transcriptKey)
            assertFalse(history.optBoolean("history_truncated"))
            assertEquals(1, hermes.requests.count { it.url.encodedPath == "/api/sessions/stored-a/messages" })
        } finally { hermes.client.closeNative() }
    }

    @Test fun aMessageIdStopsAtTheFirstPresentFieldEvenIfBlank() {
        var checks = 0
        val row = object : JSONObject() {
            override fun isNull(key: String?): Boolean { checks++; return super.isNull(key) }
        }
        row.put("id", 42).put("message_id", "").put("row_id", 43).put("_row_id", 44).put("tool_call_id", "call").put("role", "tool")
        fun id() = dev.hermes.android.messageRowId(row, 8)
        assertEquals("42", id())
        assertEquals(1, checks)
        row.put("id", JSONObject.NULL)
        assertEquals("", id())
        row.remove("message_id")
        assertEquals("43", id())
        row.remove("row_id")
        assertEquals("44", id())
        row.remove("_row_id")
        assertEquals("call", id())
        row.remove("tool_call_id")
        assertEquals("tool:8", id())
    }

    @Test fun anAcceptedRowKeepsItsKeyWhenSavedAndThenRenumbered() {
        fun row(id: Int, uid: String = "") = dev.hermes.android.Message.from(
            json("row_id" to id, "role" to "user", "content" to "A synthetic prompt", "message_uid" to uid), 0)
        val accepted = row(30150)
        val saved = dev.hermes.android.keepTranscriptKeys(listOf(row(30150, "prompt-uid")), listOf(accepted)).single()
        val rewritten = dev.hermes.android.keepTranscriptKeys(listOf(row(30168, "prompt-uid")), listOf(saved)).single()
        assertEquals("30150", accepted.transcriptKey)
        assertEquals(accepted.transcriptKey, saved.transcriptKey)
        assertEquals(accepted.transcriptKey, rewritten.transcriptKey)
        assertEquals("30168", rewritten.id)
        val both = dev.hermes.android.keepTranscriptKeys(listOf(row(30150, "prompt-uid"), row(30168, "prompt-uid")), listOf(saved))
        assertEquals(listOf("30150", "30168"), both.map { it.transcriptKey })
    }

    private val draftId = "a".repeat(32)
    private val preview = "{\"draft_id\": \"cut"
    private val whole = "{\"draft_id\": \"$draftId\", \"version\": 1, \"body\": \"the whole synthetic draft \uD835\uDC9C\"}"

    private class Hermes(
        private val listEnvelope: String = "messages",
        private val envelope: String = "message",
        private val singleStatus: Int = 200,
        private val rejectPreview: Boolean = false,
        private val mismatchRow: Boolean = false,
        private val singleSession: String = "stored-a",
        private val answerTruncated: Boolean = false,
        private val toolName: String = "beacon_email_draft",
        private val draftId: String,
        private val preview: String,
        private val whole: String,
        private val compacted: Boolean,
    ) {
        private val displayRows = (listOf(30168, 30169, 30170, 30153, 30154, 30155, 30156, 30157, 30158, 30159) + (30172..30179) + 30171)
            .mapIndexed { index, id ->
                val archived = id in 30153..30159
                json("id" to id, "role" to if (index % 2 == 0 && id != 30171) "user" else "assistant",
                    "active" to if (archived) 0 else 1, "compacted" to if (archived) 1 else 0,
                    "message_uid" to "message-$id", "timestamp" to (1000 + index),
                    "display_kind" to if (id == 30171) "hidden" else "",
                    "content" to if (id == 30171) "[CONTEXT COMPACTION — REFERENCE ONLY] summary" else "Message $id")
            }
        val requests = CopyOnWriteArrayList<Request>()
        private val previewRow = json(
            "row_id" to 41L, "role" to "tool", "tool_call_id" to "call-1",
            "tool_name" to toolName, "content" to preview,
            "content_truncated" to true, "content_bytes" to whole.toByteArray().size,
            "content_chars" to whole.codePointCount(0, whole.length),
        )
        private val wholeRow = json(
            "row_id" to if (mismatchRow) 42L else 41L, "role" to "tool", "tool_call_id" to "call-1",
            "tool_name" to toolName, "content" to whole, "content_truncated" to answerTruncated,
        )
        val client = BeaconClient(
            AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"),
            null,
        ) { builder ->
            builder.addInterceptor(Interceptor { chain ->
                val request = chain.request()
                requests += request
                val path = request.url.encodedPath
                val status: Int
                val body: JSONObject
                when {
                    path == CANONICAL_TICKET_PATH -> { status = 404; body = json("detail" to "Not Found") }
                    path == "/api/sessions/stored-a" -> {
                        status = 200
                        body = json("id" to "stored-a", "profile" to "default", "title" to "Synthetic",
                            "message_count" to if (compacted) 12 else 1, "last_active" to 1012)
                    }
                    path == "/api/sessions/stored-a/messages" -> {
                        if (rejectPreview && request.url.queryParameter("tool_preview_chars") != null) {
                            status = 400; body = json("detail" to "unknown query parameter")
                        } else {
                            status = 200
                            val rows = if (!compacted) listOf(previewRow) else if (request.url.queryParameter("include_compacted") == "true") displayRows
                                else displayRows.filter { it.optInt("active") == 1 }
                            body = json("session_id" to "stored-a", "profile" to "default",
                                listEnvelope to JSONArray(rows), "pagination" to json("returned" to rows.size, "has_more" to false))
                        }
                    }
                    path == "/api/sessions/stored-a/messages/41" -> {
                        status = singleStatus
                        body = if (singleStatus == 200) json("session_id" to singleSession, "profile" to "default", envelope to wholeRow)
                        else json("detail" to "Not Found")
                    }
                    path.endsWith("/voice-history") -> { status = 404; body = json("detail" to "Not Found") }
                    else -> { status = 404; body = json("detail" to "Not Found") }
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Synthetic")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            })
        }
    }

    private fun hermes(listEnvelope: String = "messages", envelope: String = "message", singleStatus: Int = 200,
        rejectPreview: Boolean = false, mismatchRow: Boolean = false, singleSession: String = "stored-a",
        answerTruncated: Boolean = false, toolName: String = "beacon_email_draft", compacted: Boolean = false) =
        Hermes(listEnvelope, envelope, singleStatus, rejectPreview, mismatchRow, singleSession, answerTruncated, toolName, draftId, preview, whole, compacted)

    private suspend fun Hermes.wholeRow() = readFullToolResult(client, "stored-a", "stored-a", mapOf("profile" to "default"),
        NativeOperations(client).passiveHistory("stored-a").rows("messages").single())

    /** Every released plugin answers a draft in under 400 letters with its id first, so a page never re-reads one. */
    @Test fun aHistoryReadIsBoundedAndReadsNoRowAgain() = runBlocking {
        for (listEnvelope in listOf("messages", "data")) {
            val hermes = hermes(listEnvelope = listEnvelope)
            try {
                val history = NativeOperations(hermes.client).passiveHistory("stored-a")
                val page = hermes.requests.single { it.url.encodedPath == "/api/sessions/stored-a/messages" }
                assertEquals("history asks Hermes for a bounded tool preview", "2048", page.url.queryParameter("tool_preview_chars"))
                assertEquals(preview, history.rows("messages").single().string("content"))
                assertTrue(hermes.requests.none { it.url.encodedPath == "/api/sessions/stored-a/messages/41" })
            } finally { hermes.client.closeNative() }
        }
    }

    @Test fun mismatchedWholeRowIsRefused() = runBlocking {
        val hermes = hermes(mismatchRow = true)
        try { assertNull("a different row never replaces the preview", hermes.wholeRow()) } finally { hermes.client.closeNative() }
    }

    @Test fun wholeRowAuthFailurePropagates() {
        val hermes = hermes(singleStatus = 401)
        try {
            runBlocking { hermes.wholeRow() }
            throw AssertionError("the whole-row auth failure must not be hidden by the preview")
        } catch (error: ApiFailure) {
            assertEquals(401, error.status)
        } finally { hermes.client.closeNative() }
    }

    @Test fun olderHermesWithoutTheWholeRowRouteGivesNoWholeResult() = runBlocking {
        val hermes = hermes(singleStatus = 404)
        try { assertNull(hermes.wholeRow()) } finally { hermes.client.closeNative() }
    }

    @Test fun olderHermesRejectsThePreviewParameterWithoutLosingHistory() = runBlocking {
        val hermes = hermes(rejectPreview = true, singleStatus = 404)
        try {
            val history = NativeOperations(hermes.client).passiveHistory("stored-a")
            assertEquals(preview, history.rows("messages").single().string("content"))
            assertEquals("the read retries once without the newer parameter",
                2, hermes.requests.count { it.url.encodedPath == "/api/sessions/stored-a/messages" })
            assertNull(hermes.requests.last { it.url.encodedPath == "/api/sessions/stored-a/messages" }.url.queryParameter("tool_preview_chars"))
        } finally { hermes.client.closeNative() }
    }

    @Test fun aTruncatedToolResultIsReadWholeForTheOpenedCard() = runBlocking {
        for (listEnvelope in listOf("messages", "data")) for (envelope in listOf("message", "data")) {
            val hermes = hermes(listEnvelope = listEnvelope, envelope = envelope, toolName = "terminal")
            try {
                val row = NativeOperations(hermes.client).passiveHistory("stored-a").rows("messages").single()
                assertEquals("the history read keeps the bounded preview", preview, row.string("content"))
                assertTrue("only the shown row is re-read, never the page", hermes.requests.none { it.url.encodedPath == "/api/sessions/stored-a/messages/41" })
                val full = readFullToolResult(hermes.client, "stored-a", "stored-a", mapOf("profile" to "default"), row)
                assertEquals("the card reads the whole result", whole, full)
                assertTrue("the whole row comes from the single-row route", hermes.requests.any { it.url.encodedPath == "/api/sessions/stored-a/messages/41" })
            } finally { hermes.client.closeNative() }
        }
    }

    @Test fun aWholeRowFromAnotherConversationIsRefused() = runBlocking {
        val hermes = hermes(toolName = "terminal", singleSession = "stored-b")
        try {
            val row = NativeOperations(hermes.client).passiveHistory("stored-a").rows("messages").single()
            assertNull("another conversation's text never replaces this row",
                readFullToolResult(hermes.client, "stored-a", "stored-a", mapOf("profile" to "default"), row))
        } finally { hermes.client.closeNative() }
    }

    @Test fun anAnswerThatIsStillATruncatedPreviewIsRefused() = runBlocking {
        val hermes = hermes(toolName = "terminal", answerTruncated = true)
        try {
            val row = NativeOperations(hermes.client).passiveHistory("stored-a").rows("messages").single()
            assertNull("a truncated answer is not the whole result",
                readFullToolResult(hermes.client, "stored-a", "stored-a", mapOf("profile" to "default"), row))
        } finally { hermes.client.closeNative() }
    }

    @Test fun aResultThatWasNeverTruncatedIsNotReadAgain() = runBlocking {
        val hermes = hermes(toolName = "terminal")
        try {
            val row = NativeOperations(hermes.client).passiveHistory("stored-a").rows("messages").single().apply { remove("content_truncated") }
            val before = hermes.requests.size
            assertNull("a complete row is already whole",
                readFullToolResult(hermes.client, "stored-a", "stored-a", mapOf("profile" to "default"), row))
            assertEquals("nothing is read for a complete row", before, hermes.requests.size)
        } finally { hermes.client.closeNative() }
    }

    @Test fun cachedChatCopyUsesTheSharedBoundedRead() = runBlocking {
        val hermes = hermes()
        try {
            val page = requireNotNull(chatCopySource(hermes.client, "default", "stored-a").newestRows())
            val pageRequests = hermes.requests.filter { it.url.encodedPath == "/api/sessions/stored-a/messages" }
            assertEquals("one bounded newest-rows read", 1, pageRequests.size)
            assertEquals("the cache writer asks for bounded tool previews", "2048", pageRequests.single().url.queryParameter("tool_preview_chars"))
            assertEquals(preview, page.rows("messages").single().string("content"))
            assertTrue(hermes.requests.none { it.url.encodedPath == "/api/sessions/stored-a/messages/41" })
        } finally { hermes.client.closeNative() }
    }

    @Test fun cachedChatCopyRetriesWithoutTheNewParameterOnOlderHermes() = runBlocking {
        val hermes = hermes(rejectPreview = true, singleStatus = 404)
        try {
            val page = requireNotNull(chatCopySource(hermes.client, "default", "stored-a").newestRows())
            assertEquals(preview, page.rows("messages").single().string("content"))
            val pageRequests = hermes.requests.filter { it.url.encodedPath == "/api/sessions/stored-a/messages" }
            assertEquals("the cache read retries once without the newer parameter", 2, pageRequests.size)
            assertNull(pageRequests.last().url.queryParameter("tool_preview_chars"))
        } finally { hermes.client.closeNative() }
    }

    @Test fun everyProductionMessagesReaderUsesTheSharedBoundedRead() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File)
            .firstOrNull { File(it, "src/main/java/dev/hermes/android/BeaconViewModel.kt").isFile })
        val vm = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val preview = vm.substringAfter("private fun prefetchPreviews(").substringBefore("private var chatCopyFeedJob")
        assertTrue("the view-model prefetch uses the shared bounded reader", preview.contains("readHistoryMessages(reader, id,"))
        val direct = Regex("""nativeGet\(\"/api/sessions/[^\"]*/messages""")
        for (path in listOf(
            "src/main/java/dev/hermes/android/BeaconViewModel.kt",
            "src/main/java/dev/hermes/android/data/ChatCopySync.kt",
            "src/main/java/dev/hermes/android/data/NativeOperations.kt",
        )) assertFalse("$path bypasses the shared history reader", direct.containsMatchIn(File(app, path).readText()))
    }
}
