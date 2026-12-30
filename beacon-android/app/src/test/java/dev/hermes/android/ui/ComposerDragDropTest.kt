package dev.hermes.android.ui

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.data.PRIVATE_MEDIA
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ComposerDragDropTest {
    @Test fun droppedTextReplacesTheSelectionAndNormalizesNewlines() {
        val draft = TextFieldValue("hello world", TextRange(6, 11))
        val inserted = insertDroppedText(draft, "big\r\nthere")
        assertEquals("hello big\nthere", inserted.text)
        assertEquals(TextRange(15), inserted.selection)
        assertEquals(draft, insertDroppedText(draft, "   "))
    }

    @Test fun exportedNamesAreSafeAndCarryTheRealType() {
        assertEquals("snippet-kotlin.txt", codeDragName("Kotlin"))
        assertEquals("snippet.txt", codeDragName("../../"))
        assertEquals("snippet-json.txt", codeDragName("json"))
        assertEquals("photo.jpg", imageDragName("photo.png", "image/jpeg"))
        assertEquals("photo.webp", imageDragName("photo", "image/webp"))
        assertEquals("image.gif", imageDragName("", "image/gif"))
        assertEquals("ab.png", imageDragName("../a b.png", ""))
    }

    @Test fun dragExportWritesAPrivateCopyAndSweepsAnOldOne() {
        val cache = Files.createTempDirectory("chat-drag-test").toFile()
        try {
            val bytes = "fun main() = Unit".toByteArray()
            val first = writeChatDragExport(cache, ChatDragExport("snippet-kotlin.txt", "Code", bytes))
            assertEquals("snippet-kotlin.txt", first.name)
            assertArrayEquals(bytes, first.readBytes())
            val owner = File(File(cache, "export-owners"), first.parentFile!!.name).readText()
            assertEquals("chat-drag:", owner)
            assertTrue("the next start takes it, whichever chat it came from", first.parentFile!!.name.startsWith(PRIVATE_MEDIA))
            assertTrue(first.parentFile!!.setLastModified(System.currentTimeMillis() - 48L * 60 * 60 * 1000))
            val next = writeChatDragExport(cache, ChatDragExport("next.txt", "Code", byteArrayOf(1)))
            assertFalse("a day-old drag export is swept before the next write", first.parentFile!!.exists())
            assertTrue(next.isFile)
        } finally {
            cache.deleteRecursively()
        }
    }
}
