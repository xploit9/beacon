package dev.hermes.android.ui

import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.RECEIVED_FILE_LIMIT
import dev.hermes.android.data.forgetPrivateFiles
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Item 306: the viewer streams an attachment, reads a text preview in bounds, and lets exports outlive it. */
class AttachmentViewerStreamingTest {
    private val folder: File = Files.createTempDirectory("attachment-viewer").toFile()
    private val reference = NativeReference.LocalMedia("/synthetic/big.log", "chat-a", null, "/api/fs/download")

    private fun client(byteSize: Long, chunk: ByteArray = "0123456789abcdef".toByteArray()): BeaconClient =
        BeaconClient(AuthContext("https://viewer.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body(object : ResponseBody() {
                        override fun contentType() = "text/plain".toMediaType()
                        override fun contentLength() = byteSize
                        override fun source(): BufferedSource = Buffer().apply {
                            val block = ByteArray(64 * 1024) { index -> chunk[index % chunk.size] }
                            var remaining = byteSize
                            while (remaining > 0) {
                                val count = minOf(remaining, block.size.toLong()).toInt()
                                write(block, 0, count)
                                remaining -= count
                            }
                        }
                    }).build()
            }
        }

    @Test fun aFileOverThirtyTwoMegabytesStreamsToDiskAtTheViewersLimit() = runBlocking {
        val destination = File(folder, "big.log")
        val client = client(33L * 1024 * 1024)
        try {
            client.copyAttachmentTo(reference, destination, limit = RECEIVED_FILE_LIMIT)
            assertEquals(33L * 1024 * 1024, destination.length())
        } finally {
            client.closeNative()
        }
    }

    @Test fun aTextPreviewReadsOnlyItsPrefix() = runBlocking {
        val client = client(33L * 1024 * 1024, chunk = "a".toByteArray())
        try {
            val preview = client.attachmentTextPreview(reference, limit = 1_000)
            assertEquals(1_000, preview.length)
            assertEquals("a".repeat(1_000), preview)
        } finally {
            client.closeNative()
        }
    }

    @Test fun aLocalTextPreviewIsBounded() {
        val file = File(folder, "notes.txt").apply { writeText("x".repeat(1_000_000)) }
        assertEquals(ATTACHMENT_TEXT_PREVIEW_CHARS, readAttachmentTextPrefix(file).length)
        // The viewer draws it in parts: every line whole and in order, a line without an end cut between two characters.
        val log = (1..3_000).joinToString("\n") { "line $it" + if (it % 7 == 0) "\n" else "" }
        val parts = attachmentTextParts(log)
        assertEquals(log, parts.joinToString("\n"))
        assertEquals(true, parts.size > 5 && parts.all { it.length <= 4_000 })
        val emoji = "a" + "\uD83D\uDE00".repeat(5_000)
        assertEquals("a Windows file keeps no stray line end", false, attachmentTextParts(log.replace("\n", "\r\n")).any { it.endsWith('\r') })
        assertEquals(emoji, attachmentTextParts(emoji).joinToString(""))
        assertEquals(false, attachmentTextParts(emoji).any { it.last().isHighSurrogate() })
        assertEquals(10, readAttachmentTextPrefix(file, 10).length)
    }

    @Test fun exportsOlderThanADayGoAndNewerOnesStay() {
        val old = attachmentExportFile(folder, "old.txt").apply { writeText("old") }
        val fresh = attachmentExportFile(folder, "new.txt").apply { writeText("new") }
        val now = System.currentTimeMillis()
        old.parentFile?.setLastModified(now - ATTACHMENT_EXPORT_KEEP_MILLIS - 1)
        fresh.parentFile?.setLastModified(now)
        sweepAttachmentExports(folder, now)
        assertFalse("an old export goes", old.parentFile!!.exists())
        assertTrue("a fresh export stays for a share target", fresh.isFile)
    }

    @Test fun aCopyMadeInAPrivateChatGoesAtTheNextStart() {
        val chat = Scope("https://example.com", "owner", "profile", "chat")
        ChatAttachmentStore.isPrivate = { it == chat }
        try {
            val private = attachmentExportFile(folder, "a.txt", mediaOwner(chat)).apply { writeText("private") }
            val ordinary = attachmentExportFile(folder, "b.txt", mediaOwner(chat.session("other"))).apply { writeText("ordinary") }
            forgetPrivateFiles(folder, folder, System.currentTimeMillis() + 1_000)
            assertFalse(private.exists())
            assertTrue(ordinary.isFile)
        } finally { ChatAttachmentStore.isPrivate = { false } }
    }

    @Test fun anExportNameKeepsOnlyItsLastSegment() {
        val file = attachmentExportFile(folder, "../../evil.txt")
        assertEquals("evil.txt", file.name)
        assertTrue(file.canonicalPath.startsWith(File(folder, "exports").canonicalPath))
    }
}
