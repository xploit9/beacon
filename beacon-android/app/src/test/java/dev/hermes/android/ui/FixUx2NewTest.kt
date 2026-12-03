package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** fix-ux2: the small helpers the fixes added (no base to fail on; FixUx2Test and FixUx2UiTest hold the red cases). */
class FixUx2NewTest {
    // #2: the folded card's tick is not a success tick for a wait that ended without an answer; the notice is Hermes' own words.
    @Test fun aWaitThatEndedWithoutAnAnswerIsToldApartFromAnAnsweredOne() {
        assertEquals("No reply came in time.", clarifyUnanswered(listOf("Question" to "a", "Not answered" to "No reply came in time.")))
        assertEquals("no notice", "", clarifyUnanswered(listOf("Question" to "a", "Not answered" to "")))
        assertNull(clarifyUnanswered(listOf("Question" to "a", "Your answer" to "Mango")))
        assertNull(clarifyUnanswered(null))
    }

    // #5: a stopped row keeps its process glyph, whatever its status says.
    @Test fun aProcessRowHasItsOwnGlyphWhetherItRunsOrStopped() {
        val glyph = backgroundItemIcon(BackgroundActivityItem("process:a", "Background process", "synthetic build", "Running"))
        assertNotEquals(Icons.Rounded.Build, glyph)
        for (status in listOf("Stopped", "Cancelled", "Failed", "Completed"))
            assertEquals(status, glyph, backgroundItemIcon(BackgroundActivityItem("process:a", "Background process", "synthetic build", status)))
        assertEquals("other rows keep the default glyph", Icons.Rounded.Build, backgroundItemIcon(BackgroundActivityItem("agent:a", "Background agent", "notes", "Stopped")))
    }
}
