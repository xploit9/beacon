package dev.hermes.android

import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.data.ATTACHMENT_PIECES_FORM
import dev.hermes.android.data.APP_CIPHER_OVERHEAD
import dev.hermes.android.data.AttachmentLimits
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.CANONICAL_TICKET_PATH
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.INLINE_RECEIPT_BYTES
import dev.hermes.android.data.MAX_PROJECTION_BYTES
import dev.hermes.android.data.QueueReceiptTooLarge
import dev.hermes.android.data.advertisedAttachmentLimits
import dev.hermes.android.data.attachmentFitsLocalCheckpoint
import dev.hermes.android.data.inlineReceiptAdjustment
import dev.hermes.android.data.requireQueueReceiptFits
import dev.hermes.android.data.textFrameFileBytes
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.json.JSONString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.net.ConnectException
import java.util.concurrent.TimeUnit.SECONDS

class PickedChatAttachmentTest {
    private val chat = Scope("https://picked-limits.example.test", "owner", "default", "chat")

    private fun client(server: MockWebServer): BeaconClient =
        BeaconClient(AuthContext("https://picked-limits.example.test", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val local = server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
                chain.proceed(request.newBuilder().url(local).build())
            }
        }

    @Test fun anUnreachableHermesDoesNotHoldEitherFileSizeBehindGatewayAdmission() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val active = client(server)
            val origin = active.scope.origin
            HermesReach.failed(origin, ConnectException("Failed to connect"))
            try {
                assertTrue(origin in HermesReach.origins.value)
                val limits = async(start = CoroutineStart.UNDISPATCHED) { pickedChatAttachmentLimits(active) }
                try {
                    val requested = if (limits.isCompleted) null else server.takeRequest(5, SECONDS)?.requestUrl?.encodedPath
                    assertTrue("Small and large files both wait for this decision. Held request: $requested", limits.isCompleted)
                    assertNull(limits.await())
                    assertEquals(0, server.requestCount)
                } finally { limits.cancelAndJoin() }
            } finally {
                active.closeNative()
                HermesReach.answered(origin)
            }
        }
    }

    @Test fun aSilentLimitsRequestFallsBackBeforeItCanHoldThePicker() = runBlocking {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
            val active = client(server)
            try {
                val limits = async(start = CoroutineStart.UNDISPATCHED) { pickedChatAttachmentLimits(active) }
                try {
                    assertEquals(CANONICAL_TICKET_PATH, server.takeRequest(5, SECONDS)?.requestUrl?.encodedPath)
                    val finished = withTimeoutOrNull(5_000) { limits.join(); true }
                    assertEquals("The picker must give up waiting for the limits", true, finished)
                    assertNull(limits.await())
                } finally { limits.cancelAndJoin() }
            } finally {
                active.closeNative()
                HermesReach.answered(active.scope.origin)
            }
        }
    }

    @Test fun theKeptPickIsChargedTheExactBytesOfTheOldInlineReceipt() {
        val source = File.createTempFile("picked-receipt", ".bin")
        val bytes = ByteArray(32_770) { (it or 0xf0).toByte() }
        try {
            source.writeBytes(bytes)
            val kept = ChatAttachmentStore.picked(source, "picked.bin", "application/octet-stream", chat, null)
            assertFalse(kept.has("staged_base64"))
            val inline = kept.copy().apply {
                remove(INLINE_RECEIPT_BYTES); remove("staged_file"); remove("size")
                put("staged_base64", java.util.Base64.getEncoder().encodeToString(bytes))
            }
            fun receipt(item: org.json.JSONObject) = PendingSend("same-send", chat, Draft("Words", attachments = listOf(item)), createdAt = 1)
            val inlineBytes = receipt(inline).encode().toByteArray().size - receipt(inline.copy().put("staged_base64", "")).encode().toByteArray().size
            assertEquals(inlineBytes.toLong(), kept.getLong(INLINE_RECEIPT_BYTES))
            assertTrue(attachmentFitsLocalCheckpoint(receipt(kept)))
            assertFalse(attachmentFitsLocalCheckpoint(receipt(kept.copy().put(INLINE_RECEIPT_BYTES, MAX_PROJECTION_BYTES))))
        } finally { source.delete() }
    }

    @Test fun anOldKeptRecordStillHasNoInlineCharge() {
        val saved = """{"text":"Words","attachments":[{"id":"old","staged_file":true,"size":7340032,"name":"old.bin"}]}"""
        val draft = Draft.decodeStored(saved)
        assertFalse(draft.attachments.single().has(INLINE_RECEIPT_BYTES))
        val receipt = PendingSend("old-send", chat, draft)
        assertTrue(attachmentFitsLocalCheckpoint(receipt))
        receipt.requireQueueReceiptFits()
    }

    @Test fun chargingAKeptPickDoesNotReserializeTheLegacyFile() {
        var legacyWrites = 0
        val payload = "\"" + "A".repeat(6_990_508) + "\""
        val legacy = json("staged_base64" to JSONString {
            legacyWrites++
            payload
        })
        val kept = json("name" to "kept.bin", "staged_file" to true, "size" to 768, INLINE_RECEIPT_BYTES to 1024)
        val receipt = PendingSend("mixed", chat, Draft(attachments = listOf(legacy, kept)))
        val encoded = receipt.encode()
        assertEquals(1, legacyWrites)
        assertTrue(attachmentFitsLocalCheckpoint(receipt, encoded))
        assertEquals("The already encoded legacy file must not be serialized again", 1, legacyWrites)
    }

    @Test fun theChargeMatchesThePreviousShadowReceiptByteForByte() {
        val legacy = json("name" to "old.bin", "staged_base64" to "A//+".repeat(32_768))
        val kept = json("name" to "ملف \"例\" </📎>\n", "staged_file" to true, "size" to 768, INLINE_RECEIPT_BYTES to 1024)
        val row = QueuedMessage("Earlier / \"queued\" words", id = "earlier", createdAt = 2,
            deletedRetryChat = "deleted-例", deletedRetryAdmission = "admission/📎")
        val cases = mapOf(
            "unmarked" to Draft(attachments = listOf(legacy)),
            "top level" to Draft(attachments = listOf(kept)),
            "nested" to Draft(queued = listOf(row.copy(attachments = listOf(kept)))),
            "mixed" to Draft(attachments = listOf(legacy, kept), queued = listOf(row.copy(attachments =
                listOf(legacy, kept.copy().put(INLINE_RECEIPT_BYTES, 0).put("staged_base64", "/old"))))),
            "negative charge" to Draft(attachments = listOf(kept.copy().put(INLINE_RECEIPT_BYTES, -1))),
            "charge beyond the cap" to Draft(queued = listOf(row.copy(attachments =
                listOf(kept.copy().put(INLINE_RECEIPT_BYTES, MAX_PROJECTION_BYTES + 1L))))),
            "null charge" to Draft(attachments = listOf(kept.copy().put(INLINE_RECEIPT_BYTES, JSONObject.NULL))),
        )
        for ((name, draft) in cases) {
            val receipt = PendingSend("same-send", chat, draft, createdAt = 1,
                deletedRetryChat = if (name == "mixed") "original-例" else "", deletedRetryAdmission = "session/<📎>")
            val encoded = receipt.encode()
            val actual = encoded.toByteArray().size.toLong() + APP_CIPHER_OVERHEAD
            val expected = shadowReceiptBytes(receipt)
            assertEquals(name, expected, receipt.inlineReceiptAdjustment()?.let { actual + it })
            assertEquals(name, actual <= MAX_PROJECTION_BYTES && expected != null && expected <= MAX_PROJECTION_BYTES,
                attachmentFitsLocalCheckpoint(receipt, encoded))
        }
    }

    @Test fun retryBookkeepingFitsAtTheShadowBoundaryAndCountsInTheRealCap() {
        val kept = json("name" to "retry.bin", "staged_file" to true, "size" to 0, INLINE_RECEIPT_BYTES to 0)
        val row = QueuedMessage("Retry this draft", listOf(kept), id = "retry", createdAt = 1,
            deletedRetryChat = "original-例", deletedRetryAdmission = "session/<📎>")
        val retry = PendingSend.create(chat, Draft(row.text, attachments = row.attachments), row)
        val withoutRetry = retry.copy(deletedRetryChat = "", deletedRetryAdmission = "")
        val remaining = MAX_PROJECTION_BYTES - checkNotNull(shadowReceiptBytes(retry))
        kept.put(INLINE_RECEIPT_BYTES, remaining)
        assertEquals(MAX_PROJECTION_BYTES.toLong(), shadowReceiptBytes(retry))
        assertTrue(attachmentFitsLocalCheckpoint(retry))
        kept.put(INLINE_RECEIPT_BYTES, remaining + 1)
        assertFalse(attachmentFitsLocalCheckpoint(retry))

        kept.put(INLINE_RECEIPT_BYTES, 0)
        val room = MAX_PROJECTION_BYTES - APP_CIPHER_OVERHEAD - withoutRetry.encode().toByteArray().size
        val fullDraft = retry.draft.copy(text = retry.draft.text + "a".repeat(room))
        assertTrue(attachmentFitsLocalCheckpoint(withoutRetry.copy(draft = fullDraft)))
        assertFalse(attachmentFitsLocalCheckpoint(retry.copy(draft = fullDraft)))
    }

    // The pre-change shadow encoding, with the ruled omission of deleted-chat Retry fields.
    private fun shadowReceiptBytes(send: PendingSend): Long? {
        var inlineBytes = 0L
        fun inlineAttachments(items: List<JSONObject>): List<JSONObject>? =
            items.map { item ->
                if (!item.has(INLINE_RECEIPT_BYTES)) item else {
                    val charge = item.optLong(INLINE_RECEIPT_BYTES, -1)
                    if (charge !in 0L..MAX_PROJECTION_BYTES.toLong()) return null
                    inlineBytes += charge
                    item.copy().apply {
                        remove(INLINE_RECEIPT_BYTES)
                        remove("staged_file")
                        remove("size")
                        put("staged_base64", "")
                    }
                }
            }
        val draft = send.draft
        val attachments = inlineAttachments(draft.attachments) ?: return null
        val queued = draft.queued.map { row ->
            row.copy(attachments = inlineAttachments(row.attachments) ?: return null,
                deletedRetryChat = "", deletedRetryAdmission = "")
        }
        val shadow = send.copy(draft = draft.copy(attachments = attachments, queued = queued),
            deletedRetryChat = "", deletedRetryAdmission = "")
        return shadow.encode().toByteArray().size.toLong() + APP_CIPHER_OVERHEAD + inlineBytes
    }

    @Test fun queueKeepsTheOldInlineBoundaryAfterTypingMore() {
        val (kept, oldInline) = pickWithWordsOneByteBelowTheLimit()
        oldInline.requireQueueReceiptFits()
        kept.requireQueueReceiptFits()

        fun moreWords(receipt: PendingSend) = receipt.copy(draft = receipt.draft.copy(text = receipt.draft.text + "ab"))
        assertThrows(QueueReceiptTooLarge::class.java) { moreWords(oldInline).requireQueueReceiptFits() }
        val refused = assertThrows(QueueReceiptTooLarge::class.java) { moreWords(kept).requireQueueReceiptFits() }
        assertEquals("Too large to send.", refused.message)
    }

    @Test fun theStagedReceiptStillChargesTheInlinePickBeforeSubmit() {
        val (kept, oldInline) = pickWithWordsOneByteBelowTheLimit()
        kept.requireQueueReceiptFits()
        fun staged(receipt: PendingSend) = receipt.copy(
            state = "canonical",
            staged = """[{"path":"/synthetic/staged/picked.png","mime":"image/png"}]""",
        )
        assertThrows(QueueReceiptTooLarge::class.java) { staged(oldInline).requireQueueReceiptFits() }
        val refused = assertThrows(QueueReceiptTooLarge::class.java) { staged(kept).requireQueueReceiptFits() }
        assertEquals("Too large to send.", refused.message)
    }

    @Test fun deletedHistoryRetryFieldsCountOnlyTowardRealStorage() {
        val (kept, oldInline) = pickWithWordsOneByteBelowTheLimit()
        fun retry(receipt: PendingSend) = receipt.copy(
            deletedRetryChat = "deleted-chat", deletedRetryAdmission = "current-sign-in",
        )
        kept.requireQueueReceiptFits()
        oldInline.requireQueueReceiptFits()
        retry(kept).requireQueueReceiptFits()
        assertThrows(QueueReceiptTooLarge::class.java) { retry(oldInline).requireQueueReceiptFits() }

        val (withQueuedPick, _) = pickWithWordsOneByteBelowTheLimit(earlierPick = true)
        val queued = withQueuedPick.draft.queued.single().copy(
            deletedRetryChat = "deleted-chat", deletedRetryAdmission = "current-sign-in",
        )
        withQueuedPick.copy(draft = withQueuedPick.draft.copy(queued = listOf(queued))).requireQueueReceiptFits()
    }

    @Test fun pickingAnotherFileCountsThePickAlreadyInTheQueue() {
        val (kept, oldInline) = pickWithWordsOneByteBelowTheLimit(earlierPick = true)
        assertTrue(attachmentFitsLocalCheckpoint(kept))
        fun moreWords(receipt: PendingSend) = receipt.copy(draft = receipt.draft.copy(text = receipt.draft.text + "ab"))
        assertFalse(attachmentFitsLocalCheckpoint(moreWords(oldInline)))
        val over = moreWords(kept)
        assertTrue(attachmentFitsLocalCheckpoint(over.copy(draft = over.draft.copy(attachments = emptyList()))))
        assertFalse("Pick skipped the inline charge of a queued file", attachmentFitsLocalCheckpoint(over))
    }

    private fun pickWithWordsOneByteBelowTheLimit(earlierPick: Boolean = false): Pair<PendingSend, PendingSend> {
        val source = File.createTempFile("picked-receipt", ".bin")
        try {
            fun pick(size: Int): Pair<org.json.JSONObject, org.json.JSONObject> {
                RandomAccessFile(source, "rw").use { it.setLength(size.toLong()) }
                val kept = ChatAttachmentStore.picked(source, "picked.bin", "application/octet-stream", chat, false to AttachmentLimits())
                // The sparse fixture consists of groups of three zero bytes, each of which encodes as AAAA.
                val inline = kept.copy().apply {
                    remove(INLINE_RECEIPT_BYTES)
                    remove("staged_file")
                    remove("size")
                    put("staged_base64", "A".repeat(size / 3 * 4))
                }
                return kept to inline
            }
            val (bigKept, bigInline) = pick(12 * 1024 * 1024 - 6144)
            val row = QueuedMessage("Earlier take", createdAt = 2)
            val (kept, inline) = if (earlierPick) pick(768) else bigKept to bigInline
            val inlineQueue = if (earlierPick) listOf(row.copy(attachments = listOf(bigInline))) else emptyList()
            val keptQueue = if (earlierPick) listOf(row.copy(attachments = listOf(bigKept))) else emptyList()
            val preparing = PendingSend("queue-send", chat, Draft(attachments = listOf(inline), queued = inlineQueue),
                state = SEND_PREPARING, queued = !earlierPick, createdAt = 1, afterRowId = "42")
            val available = MAX_PROJECTION_BYTES - APP_CIPHER_OVERHEAD - preparing.encode().toByteArray().size - 1
            val words = "\"".repeat(available / 4) + "x".repeat(available % 4)
            assertTrue(words.length in 1..50_000)
            val oldInline = preparing.copy(draft = preparing.draft.copy(text = words))
            assertEquals(MAX_PROJECTION_BYTES - 1, oldInline.encode().toByteArray().size + APP_CIPHER_OVERHEAD)
            return oldInline.copy(draft = oldInline.draft.copy(attachments = listOf(kept), queued = keptQueue)) to oldInline
        } finally { source.delete() }
    }

    @Test fun anAboveFramePickStaysExemptOfflineOrWithPieces() {
        val source = File.createTempFile("picked-large", ".bin")
        val name = "picked.bin"
        val mime = "application/octet-stream"
        val pieces = advertisedAttachmentLimits(json("attach_pieces" to ATTACHMENT_PIECES_FORM, "attach_frame_limit" to 32 * 1024 * 1024))
        assertTrue(pieces.pieces)
        try {
            RandomAccessFile(source, "rw").use { it.setLength(textFrameFileBytes(name, mime) + 1) }
            for (connection in listOf(null, true to pieces)) {
                val kept = ChatAttachmentStore.picked(source, name, mime, chat, connection)
                assertFalse(kept.has(INLINE_RECEIPT_BYTES))
                PendingSend("large-pick", chat, Draft(attachments = listOf(kept))).requireQueueReceiptFits()
            }
            assertTrue(ChatAttachmentStore.picked(source, name, mime, chat, false to AttachmentLimits()).has(INLINE_RECEIPT_BYTES))
        } finally { source.delete() }
    }
}
