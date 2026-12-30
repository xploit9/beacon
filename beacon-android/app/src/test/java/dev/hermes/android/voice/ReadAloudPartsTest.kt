package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Android speaks at most 4,000 characters at a time, so a longer reply is read in parts: whole, and cut where a reader pauses. */
class ReadAloudPartsTest {
    private fun parts(text: String) = readAloudParts(text, 4_000).also { parts ->
        assertTrue("a part Android refuses: ${parts.map { it.length }}", parts.all { it.length in 1..4_000 })
        assertEquals("every word is read once", text, parts.joinToString(""))
    }

    @Test fun aReplyThatFitsIsOnePart() {
        assertEquals(1, parts("word ".repeat(780)).size) // 3,900
        assertEquals(1, parts("a".repeat(4_000)).size)
    }

    @Test fun aLongReplyIsCutAtALineEndElseAtASpace() {
        val line = "word ".repeat(699) + "word\n" // 3,500
        assertEquals(listOf(3_500, 1_000), parts(line + "word ".repeat(200)).map { it.length })
        assertEquals(listOf(3_997, 503), parts("words12 ".repeat(499) + "last " + "a".repeat(503)).map { it.length })
    }

    @Test fun aWordLongerThanTheLimitIsCutButNeverAnEmoji() {
        assertEquals(listOf(4_000, 1), parts("a".repeat(4_001)).map { it.length })
        assertEquals(listOf(3_999, 502), parts("a".repeat(3_999) + "\uD83D\uDE00" + "b".repeat(500)).map { it.length })
    }

    @Test fun nothingButSpaceIsNoPart() = assertEquals(listOf("a".repeat(4_000)), readAloudParts("a".repeat(4_000) + "\n\n", 4_000))
}
