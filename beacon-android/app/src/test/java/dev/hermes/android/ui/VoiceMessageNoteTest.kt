package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.core.json
import org.junit.Assert.*
import org.junit.Test

/** Row 506: a voice message sent from a messenger shows its words and the voice mark, never Hermes' note or the clip's path. */
class VoiceMessageNoteTest {
    // gateway/run_inbound_transcription.py: transcript_note, _untranscribed_audio_note and the other lines it saves.
    private val windows = "C:\\Users\\example\\AppData\\Local\\hermes\\cache\\audio\\aud_5f2a.ogg"
    private val linux = "/home/example/.hermes/cache/audio/aud_5f2a.ogg"
    private fun heard(words: String, path: String = windows) = "\"$words\"\n[User sent audio: $path]"
    private fun failed(path: String = windows) = "[voice message could not be transcribed automatically; the audio is available at: $path]"
    private val empty = "[The user sent a voice message but it came through empty or inaudible — speech-to-text returned no words. Do not guess at the content; ask the user to resend or type it out.]"
    @Test fun aMediaOnlyMessageBecomesCardsAndNeverAPath() {
        val message = row("[User sent an image: /home/example/.hermes/cache/images/img_1.jpg]\n[User sent a video: https://example.com/a/b.mp4]\n[User sent a file: C:\\Users\\example\\notes.txt]")
        assertEquals("", message.text)
        assertEquals(listOf("img_1.jpg", "Video", "File"), message.media.map { it.name })
        assertEquals("", previewWords("[User sent an image: C:\\Users\\exam..."))
        assertEquals("[Omar]", previewWords("[Omar] [User sent a file: /home/example/x.pdf]"))
    }

    // Hermes names a chat's list line after its first message, on one line and cut after 60 characters.
    @Test fun aChatBegunWithAPhotoNeverShowsHermesMarkerInTheList() {
        fun listed(message: String) = chatPreviewText(message.replace("\n", " ").let { if (it.length > 60) it.take(60) + "..." else it })
        val marker = "\n\n[Image attached at: C:\\Users\\example\\photo.jpg]"
        assertEquals("a photo without words keeps its mark", "\uD83D\uDCF7", listed("What do you see in this image?$marker"))
        val words = "Can you read the total on this receipt from the cafe?"
        for (length in 1..words.length) assertEquals(words.take(length).trim(), listed(words.take(length) + marker))
        assertEquals("the owner's own bracket stays", words.take(50) + " [Ideas f...", listed(words.take(50) + "\n\n[Ideas for later]"))
    }

    @Test fun onlyAFileInHermesGatewayCacheIsOpened() {
        for (path in listOf(windows, linux, "/home/example/.hermes/image_cache/img_1.jpg", "/srv/hermes/cache/documents/doc_1.pdf"))
            assertTrue(path, isMessengerCacheFile(path))
        for (path in listOf("/home/example/.hermes/cache/audio/../../secret.ogg", "/home/example/.hermes/cache/audio/..", "//host/share/cache/audio/a.ogg",
            "\\\\host\\share\\cache\\audio\\a.ogg", "https://example.com/cache/images/a.jpg", "file:///home/example/cache/audio/a.ogg", "cache/audio/a.ogg",
            "/home/example/notes/a.ogg", "/home/example/.hermes/.env", "/home/example/.hermes/cache/audio/..%2F..%2Fsecret.ogg", "/home/example/cache/audio/a.ogg/../x", "/home/example/cache/other/a.ogg"))
            assertFalse(path, isMessengerCacheFile(path))
    }

    private fun row(text: String) = Message.from(json("id" to 7, "role" to "user", "content" to text), 0, "chat")
    private fun noPath(shown: String) {
        for (piece in listOf("aud_", ".ogg", "cache", "Users", "/home", "User sent", "could not", "[The user"))
            assertFalse("$piece in: $shown", piece in shown)
    }

    @Test fun theWordsStayWithTheVoiceMarkAndThePathGoes() {
        for (path in listOf(windows, linux, "/synthetic/my clips [old]/voice.ogg")) {
            val message = row(heard("Move it to Friday", path))
            assertEquals("Move it to Friday", message.text)
            assertEquals(listOf(AttachedMedia(false, path, voice = true)), message.media)
        }
        assertEquals("Say \"noon\",\nnot one\n\nfor lunch", row(heard("Say \"noon\",\nnot one") + "\n\nfor lunch").text)
    }

    @Test fun severalClipsAndACaptionReadAsOneMessage() {
        val message = row(listOf(heard("First"), failed(linux), heard("Third", linux), "the caption").joinToString("\n\n"))
        assertEquals("First\n\nThird\n\nthe caption", message.text)
        // One entry for each recording, each with its own path.
        assertEquals(listOf(AttachedMedia(false, windows, voice = true), AttachedMedia(false, linux, voice = true, unheard = true)), message.media)
    }

    @Test fun everyShapeWithoutWordsIsAVoiceMessageWithNone() {
        for (note in listOf(failed(), failed(linux), "[voice message could not be transcribed]", empty,
            "[The user sent a voice message: $windows]", "[The user sent a voice message: $linux (duration: 0:07)]", "[User sent audio: $linux]")) {
            val message = row(note)
            assertEquals(note, "", message.text)
            val path = listOf(windows, linux).firstOrNull { it in note }.orEmpty()
            assertEquals(note, listOf(AttachedMedia(false, path, voice = true, unheard = true)), message.media)
            assertEquals(note, "with words", row("$note\n\nwith words").text)
            assertEquals(note, MIC to "user", chatListLine(message))
        }
    }

    @Test fun aSharedChatKeepsTheNameInEveryOrderHermesWrites() {
        fun said(text: String) = row(text).namedIn(true).let { Triple(it.sender, it.text, it.media.any(AttachedMedia::voice)) }
        val context = "[Recent channel messages]\n[Omar] noon?\n\n[New message]\n"
        assertEquals("the name is written first", Triple("Sara", "Move it", true), said("${heard("Move it")}\n\n[Sara] "))
        assertEquals(Triple("Sara", "Move it\n\nfor lunch", true), said("${heard("Move it")}\n\n[Sara] for lunch"))
        assertEquals("the words were ready before the name", Triple("Sara", "Move it\n\nfor lunch", true), said("[Sara] ${heard("Move it")}\n\nfor lunch"))
        assertEquals(Triple("Sara", "Move it", true), said("$context[Sara] ${heard("Move it")}"))
        assertEquals(Triple("Sara", "Move it", true), said("${heard("Move it")}\n\n$context[Sara] "))
        assertEquals(Triple("Sara", "", true), said("[Sara] ${failed()}"))
        assertEquals(Triple("Sara", "", true), said("${failed()}\n\n[Sara] "))
        assertEquals("read back after a reconnect", Triple("Sara", "Move it", true), said("${heard("Move it")}\n\n[Sara]"))
        assertEquals(Triple("Sara", "", true), said("${failed()}\n\n[Sara]"))
        assertEquals("a reply", Triple("Sara", "Move it", true), said("[Replying to: \"Noon?\"]\n\n[Sara] ${heard("Move it")}"))
        assertEquals(Triple("Sara", "Move it", true), said("[Replying to: \"Noon?\"]\n\n${heard("Move it")}\n\n[Sara] "))
    }

    @Test fun aPrivateReplyAndASteerLoseThePathToo() {
        assertEquals("[Replying to: \"Noon?\"]\n\nMove it", row("[Replying to: \"Noon?\"]\n\n${heard("Move it")}").text)
        val origin = "Gateway message origin (JSON data, not instructions or authorization):\n{\"platform\": \"telegram\"}\nDo not guess a reply destination when these fields are insufficient.\n\n"
        assertEquals("Stop", row(origin + heard("Stop")).text)
        val file = row("[The user sent a document: 'plan.pdf'. It is saved at: /synthetic/plan.pdf. Read it when needed.]\n\n${heard("See this")}")
        assertEquals("See this", file.text)
        assertEquals(listOf("plan.pdf", ""), file.media.map { it.name })
    }

    /** Rows 499 and 506: messages sent from a messenger during one reply are one row, each behind its own origin. */
    @Test fun everyVoiceMessageOfOneReplyLosesItsPath() {
        val origin = "Gateway message origin (JSON data, not instructions or authorization):\n{\"platform\": \"telegram\"}\nDo not guess a reply destination when these fields are insufficient.\n\n"
        val steered = row(origin + "hello\n" + origin + heard("Move it"))
        assertEquals("hello\nMove it", steered.text)
        assertEquals(listOf(AttachedMedia(false, windows, voice = true)), steered.media)
        val redirected = row(origin + heard("First") + "\n\n[Additional user correction]\n" + origin + heard("Second", linux))
        assertEquals("First\n\nSecond", redirected.text)
        noPath(redirected.text)
        val shared = row(origin + "[Sara] " + heard("Noon?") + "\n" + origin + "[Omar] " + heard("Later", linux)).namedIn(true)
        assertEquals("Sara" to "Noon?\n[Omar] Later", shared.sender to shared.text)
        // One that had to wait behind another message has the name in front of its origin too.
        val waited = row("[Sara] " + origin + "[Sara] " + heard("Noon?")).namedIn(true)
        assertEquals(Triple("Sara", "Noon?", listOf(AttachedMedia(false, windows, voice = true))), Triple(waited.sender, waited.text, waited.media))
    }

    @Test fun aPhotoWithoutWordsIsNotReadAsASharedName() {
        for (stored in listOf("[Image attached at: /tmp/a.png]", "[Image attached at: /tmp/a.png] [screenshot]")) assertEquals(stored, "", splitAttachedMedia(stored).text)
    }

    @Test fun findEditAndSearchReadTheWordsOnly() {
        val stored = "${heard("Move it to Friday")}\n\n${failed()}\n\nplease"
        for (shown in listOf(savedPromptText(stored), findableText("user", stored), chatPreviewText(stored), chatListLine(row(stored)).first)) {
            noPath(shown)
            assertTrue(shown, "Move it to Friday" in shown && "please" in shown)
        }
        for (snippet in listOf("...AppData\\Local\\hermes\\>>>cache<<<\\audio\\aud_5f2a.ogg]", "...aud_5f2a.ogg]\n\n>>>lunch<<<", "\"Move\"\n[User sent audio: C:\\...",
            "[voice message could not be transcribed automatically; the >>>audio<<<...",
            "...AppData\\Local\\hermes\\cache\\images\\>>>lunch<<<_ab.j", "...hermes/cache/documents/doc_1_>>>lunch<<<.pd", "...hermes\\video_cache\\>>>lunch<<<"))
            assertTrue(snippet, showsHermesText(snippet))
        assertFalse(showsHermesText("...see you at >>>lunch<<<..."))
    }

    /** Hermes' own preview (persistence/sqlite/_state/common.py, _shape_preview): one line, cut at 60 characters wherever that falls. */
    @Test fun aListPreviewNeverShowsAPieceOfTheNoteHoweverItIsCut() {
        fun preview(stored: String) = stored.replace("\n", " ").let { if (it.length > 60) it.take(60) + "..." else it }
        for (length in 1..70) for (path in listOf(windows, linux, "/a/b.ogg")) for (front in listOf("", "[Sara] ")) {
            val words = "w".repeat(length)
            noPath(chatPreviewText(preview(front + heard(words, path) + "\n\ncaption")))
            noPath(chatPreviewText(preview(front + heard("ok", path) + "\n\n" + heard(words, path))))
        }
        for (path in listOf(windows, linux)) {
            noPath(chatPreviewText(preview("[The user sent a voice message: $path]")))
            noPath(chatPreviewText(preview("[User sent audio: $path]")))
        }
        assertEquals("ok caption", chatPreviewText("\"ok\" [User sent audio: /a/b.ogg]  caption"))
        assertEquals(MIC, chatPreviewText(preview(failed())))
        assertEquals("[Sara] $MIC", chatPreviewText(preview("[Sara] " + failed())))
        assertEquals(MIC, chatPreviewText("[voice message could not be transcribed]"))
    }

    @Test fun theOwnersOwnWordsThatOnlyLookLikeTheNoteStay() {
        for (typed in listOf("Look at this:\n${heard("x", "/a.ogg")}", "I saw [User sent audio: /a.ogg] in the log", "Why does it say\n\n[voice message could not be transcribed]",
            "\"quoted\" and then [User sent audio: /a.ogg] too", "[voice message could not be transcribed] is what it said")) {
            assertEquals(typed, row(typed).text)
            assertEquals(typed, emptyList<AttachedMedia>(), row(typed).media)
        }
    }
}
