package dev.hermes.android.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatB4ViewerTest {
    @Test fun onlyAHeadingThatLeavesRoomForRowsStaysPut() {
        org.junit.Assert.assertTrue(viewerTableHeaderSticks(100, 300))
        org.junit.Assert.assertFalse(viewerTableHeaderSticks(101, 300))
        org.junit.Assert.assertFalse(viewerTableHeaderSticks(1, 0))
    }

    @Test fun viewerLinesKeepTheirNumbersAndNothingIsLeftOut() {
        assertEquals(listOf("1" to "one", "2" to "two"), viewerNumberedLines("one\ntwo"))
        assertEquals(5001, viewerNumberedLines("x\n".repeat(5000)).size)
        val huge = viewerNumberedLines("y".repeat(30_000)).single().second
        assertTrue("one huge line says it is cut", huge.length == 20_001 && huge.endsWith("\u2026"))
    }

    @Test fun codeHasTheSameColoursWhereverItStands() {
        val colours = CodeColours(Color.Yellow, Color.Gray, Color.Green, Color.Red)
        fun parts(text: String, language: String) = colouredCode(text, language, colours).spanStyles.map { text.substring(it.start, it.end) to it.item.color }
        assertEquals(listOf("val" to Color.Yellow, "\"one\"" to Color.Yellow, "// two" to Color.Gray), parts("val a = \"one\" // two", "kotlin"))
        assertEquals(listOf("+one" to Color.Green, "-two" to Color.Red), parts("+one\n-two\n three", "diff"))
    }

    @Test fun codeAndTablesOptIntoTheViewerWithoutChangingBubbleClicks() {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main").isDirectory }
        val rich = File(root, "src/main/java/dev/hermes/android/ui/RichContent.kt").readText()
        assertTrue("code has an explicit viewer action", "FullScreenContentKind.CODE" in rich)
        assertTrue("tables have an explicit viewer action", "FullScreenContentKind.TABLE" in rich)
        assertTrue("the viewer has pinch gestures", "rememberTransformableState" in File(root, "src/main/java/dev/hermes/android/ui/FullScreenContentViewer.kt").readText())
    }
}
