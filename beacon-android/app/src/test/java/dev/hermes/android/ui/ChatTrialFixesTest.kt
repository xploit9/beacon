package dev.hermes.android.ui

import org.junit.Assert.*
import org.junit.Test

// The placeholder home of the synthetic fixture paths, in two pieces so no source literal reads like a real Windows home path.
private val exampleHome = "C:\\" + "Users\\Example\\"

/** What the hands-on trial of 1.1.33 found in the chat: menus, attachment text and list captions. Synthetic text only. */
class ChatTrialFixesTest {
    @Test fun aPhotoShowsAsItselfAndNeverAsThePathOnTheComputer() {
        val path = "${exampleHome}AppData\\cache\\native-inputs\\abc123\\upload_x1y2.png"
        val sent = splitAttachedMedia("Describe this image in five words\n\n[Image attached at: $path] [screenshot]")
        assertEquals("Describe this image in five words", sent.text)
        assertEquals(listOf(AttachedMedia(true, path)), sent.media)
        assertFalse(sent.text.contains("attached at"))
        val only = splitAttachedMedia("[Image attached at: /home/example/cache/upload_a.png]")
        assertEquals("", only.text)
        assertEquals(listOf(AttachedMedia(true, "/home/example/cache/upload_a.png")), only.media)
        val two = splitAttachedMedia("Compare\n[Image attached at: /tmp/a.png] [photo]\n[File attached at: /tmp/notes.txt]")
        assertEquals("Compare", two.text)
        assertEquals(listOf(AttachedMedia(true, "/tmp/a.png"), AttachedMedia(false, "/tmp/notes.txt")), two.media)
        val plain = splitAttachedMedia("Words with [brackets] and no file")
        assertEquals("Words with [brackets] and no file", plain.text)
        assertTrue(plain.media.isEmpty())
    }

    /** Hermes' stored text of a photo turn (live on the demo, 9 Nov): the words, a blank line, one hint line per image, then one "[screenshot]" line per image (tui_gateway/session_history.py). */
    @Test fun aStoredPhotoRowWithItsScreenshotLinesShowsOnlyTheWordsAndNoPath() {
        val one = splitAttachedMedia("What color is the square in this image\n\n[Image attached at: /home/example/cache/native-inputs/ab/upload_a.png]\n[screenshot]")
        assertEquals("What color is the square in this image", one.text)
        assertEquals(listOf(AttachedMedia(true, "/home/example/cache/native-inputs/ab/upload_a.png")), one.media)
        val two = splitAttachedMedia("Compare\n\n[Image attached at: /home/example/a.png]\n[Image attached at: /home/example/b.png]\n[screenshot]\n[screenshot]")
        assertEquals("Compare", two.text)
        assertEquals(listOf(AttachedMedia(true, "/home/example/a.png"), AttachedMedia(true, "/home/example/b.png")), two.media)
        // A "[screenshot]" line the owner typed, with no attachment before it, stays.
        assertEquals("Look at this\n[screenshot]", splitAttachedMedia("Look at this\n[screenshot]").text)
    }

    @Test fun aListLineCutInsideTheMarkerStillShowsNoPath() {
        assertEquals("You: Describe this", splitAttachedMedia("You: Describe this [Image attached at: ${exampleHome}Ap").text)
    }

    @Test fun aChatMadeOnThisPhoneIsNotCaptionedAsLocal() {
        assertFalse(showsSourceCaption("local", thread = false))
        assertFalse(showsSourceCaption("Local", thread = false))
        assertFalse(showsSourceCaption("android", thread = false))
        assertFalse(showsSourceCaption("", thread = false))
        assertFalse(showsSourceCaption("telegram", thread = true))
        assertTrue(showsSourceCaption("telegram", thread = false))
        assertTrue(showsSourceCaption("tui", thread = false))
    }
}
