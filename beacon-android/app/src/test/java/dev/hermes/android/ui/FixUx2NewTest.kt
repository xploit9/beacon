package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** fix-ux2: the small helpers the fixes added (no base to fail on; FixUx2Test and FixUx2UiTest hold the red cases). */
class FixUx2NewTest {
    @Test fun aWaitThatEndedWithoutAnAnswerIsToldApartFromAnAnsweredOne() {
        assertTrue(clarifyUnanswered(listOf("Question" to "a", "Not answered" to "")))
        assertFalse(clarifyUnanswered(listOf("Question" to "a", "Your answer" to "Mango")))
        assertFalse(clarifyUnanswered(null))
    }

    // #5: a stopped row keeps its process glyph, whatever its status says.
    @Test fun aProcessRowHasItsOwnGlyphWhetherItRunsOrStopped() {
        val glyph = backgroundItemIcon(BackgroundActivityItem("process:a", "Background process", "synthetic build", "Running"))
        assertNotEquals(Icons.Rounded.Build, glyph)
        for (status in listOf("Stopped", "Cancelled", "Failed", "Completed"))
            assertEquals(status, glyph, backgroundItemIcon(BackgroundActivityItem("process:a", "Background process", "synthetic build", status)))
        assertEquals("helpers keep the kit glyph", HermesGlyphs.noun(HermesGlyphs.Noun.Helper), backgroundItemIcon(BackgroundActivityItem("agent:a", "Helper task", "notes", "Stopped")))
    }
}
