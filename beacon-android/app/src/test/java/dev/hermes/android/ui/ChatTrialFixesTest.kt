package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.core.json
import dev.hermes.android.core.messageContentText
import dev.hermes.android.core.savedRowContent
import org.json.JSONArray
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
        // Sent without words: Hermes asks its own question about it, which is not his.
        val wordless = splitAttachedMedia("What do you see in this image?\n\n[Image attached at: $path]\n[screenshot]")
        assertEquals("" to listOf(path), wordless.text to wordless.media.map { it.path })
        assertEquals("What do you see in this image?", splitAttachedMedia("What do you see in this image?").text)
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

    /** Live on the demo (29 Dec): with a photo Hermes 1.1.0 saves a plugin's note behind the "[screenshot]" lines, and what was typed as the row's "typed_ask". */
    @Test fun theContextHermesSavesBehindAPhotoIsNeverTheOwnersWords() {
        val typed = "Draft with a picture.\n\n[Image attached at: /home/example/upload_a.png]"
        val note = "Live capabilities: No sources are selected.\nYour abilities are the tools and skills available in this turn."
        fun row(content: Any, ask: String? = typed, key: String = "content") = json("id" to 7L, "role" to "user", key to content,
            "display_metadata" to json("presentation" to "user", "typed_ask" to ask))
        for (row in listOf(row("$typed\n[screenshot]\n$note"), row("$typed\n[screenshot]\n$note", key = "text"),
            row(JSONArray(listOf(json("type" to "text", "text" to typed), json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,AA==")), json("type" to "text", "text" to note)))))) {
            val shown = Message.from(row, 0)
            assertEquals("Draft with a picture.", shown.text)
            assertEquals(listOf(AttachedMedia(true, "/home/example/upload_a.png")), shown.media)
            assertEquals("Edit and Try again send only his words", "Draft with a picture.", savedPromptText(messageContentText("user", savedRowContent(row))))
        }
        // The phone's own words stand in the row once the reply has ended: the picture is still found, so it stays one and is no file card.
        val own = Message.from(row("$typed\n[screenshot]\n$note").put("display_text", "Draft with a picture."), 0)
        assertEquals("Draft with a picture.", own.text)
        assertEquals(listOf(AttachedMedia(true, "/home/example/upload_a.png")), own.media)
        // Hermes joined a later message to the row, or an older one wrote no stamp: nothing of it is dropped.
        assertEquals("Other words", Message.from(row("Other words"), 0).text)
        assertEquals("Plain words", Message.from(row("Plain words", ask = null), 0).text)
    }

    @Test fun aListLineCutInsideTheMarkerStillShowsNoPath() {
        assertEquals("You: Describe this", splitAttachedMedia("You: Describe this [Image attached at: ${exampleHome}Ap").text)
    }
}
