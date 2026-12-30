package dev.hermes.android.ui

import androidx.compose.ui.text.font.FontWeight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 118: the copy of a reply lifted above its menu reads like the bubble, never like its Markdown source. */
class LiftedWordsTest {
    @Test fun aReplyIsLiftedWithoutItsMarks() {
        val lifted = liftedWords("# Trip\n\nRun **this** first, see [the map](https://example.com/map).\n\n- One\n- [x] Two\n\n1. Three\n\n```kotlin\nval synthetic = 1\n```\n\n" +
            "| Day | Place |\n| --- | --- |\n| Fri | Lisbon |\n\n![synthetic picture](data:image/png;base64,iVBORw0KGgo=)")
        assertEquals("Trip\nRun this first, see the map.\n• One\n☑ Two\n1. Three\nval synthetic = 1\nDay  Place\nFri  Lisbon\nsynthetic picture", lifted.text)
        assertTrue("bold stays bold", lifted.spanStyles.any { it.item.fontWeight == FontWeight.SemiBold && lifted.text.substring(it.start, it.end) == "this" })
        assertTrue("a link in the copy is only words", lifted.getLinkAnnotations(0, lifted.length).isEmpty())
    }

    @Test fun plainWordsAndTheOwnersLinesStay() {
        assertEquals("Start beside the river.", liftedWords("Start beside the river.").text)
        assertEquals("one two", liftedWords("one\ntwo").text)
        assertEquals("one\ntwo", liftedWords("one\ntwo", typed = true).text)
    }
}
