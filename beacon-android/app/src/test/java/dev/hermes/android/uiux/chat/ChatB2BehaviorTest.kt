package dev.hermes.android.uiux.chat

import dev.hermes.android.ui.LineEnds
import dev.hermes.android.ui.MetaPlace
import dev.hermes.android.ui.SendTick
import dev.hermes.android.ui.inlineAnnotations
import dev.hermes.android.ui.isPlainInlineMessage
import dev.hermes.android.ui.metaPlace
import dev.hermes.android.ui.parseNativeMarkdown
import dev.hermes.android.ui.sendTickBlue
import dev.hermes.android.ui.sendTickCount
import dev.hermes.android.ui.sendTickLabel
import dev.hermes.android.ui.tableRowsFromText
import androidx.compose.ui.graphics.Color
import org.commonmark.node.Paragraph
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** CHAT B2 rows 159 and 440: phone-held sends and box-drawing tables. Synthetic text only. */
class ChatB2BehaviorTest {
    @Test fun boxDrawingTableWithOuterBordersBecomesRows() {
        val table = """
            ┌──────────┬──────┬────────┐
            │ Document │ Pages│ State  │
            ├──────────┼──────┼────────┤
            │ Alpha    │ 3    │ Ready  │
            │ Beta     │ 5    │ Review │
            └──────────┴──────┴────────┘
        """.trimIndent()
        assertEquals(
            listOf(
                listOf("Document", "Pages", "State"),
                listOf("Alpha", "3", "Ready"),
                listOf("Beta", "5", "Review"),
            ),
            tableRowsFromText(table),
        )
        assertFalse("a box table must use the table renderer", isPlainInlineMessage(table))
    }

    @Test fun boxDrawingTableAcceptsHeavyBarsAndRulesWithoutOuterBorders() {
        val table = """
            Name ┃ Value
            ━━━━━┿━━━━━━━
            One  ┃ 11
            Two  ┃ 22
        """.trimIndent()
        assertEquals(
            listOf(
                listOf("Name", "Value"),
                listOf("One", "11"),
                listOf("Two", "22"),
            ),
            tableRowsFromText(table),
        )
    }

    @Test fun paddedBoundedBarsOnlyBoxTableBecomesColumns() {
        val table = """
            │ Document   │ Pages   │ State   │
            │ Alpha      │ 3       │ Ready   │
        """.trimIndent()
        assertEquals(
            listOf(
                listOf("Document", "Pages", "State"),
                listOf("Alpha", "3", "Ready"),
            ),
            tableRowsFromText(table),
        )
    }

    @Test fun multiLineReplyStaysOutOfInlineMetaAndKeepsMarkdownSoftBreaks() {
        assertTrue(isPlainInlineMessage("Short synthetic reply"))
        assertFalse("one newline two must keep Markdown's soft line break", isPlainInlineMessage("one\ntwo"))
        val paragraph = parseNativeMarkdown("one\ntwo").firstChild as Paragraph
        assertEquals("one two", inlineAnnotations(paragraph, Color.Black).text)
    }

    @Test fun aLoneBoxCharacterOrPartialBorderStaysProse() {
        assertNull(tableRowsFromText("Use │ as a separator in this sentence."))
        assertNull(tableRowsFromText("│"))
        assertNull(tableRowsFromText("First line\nSecond │ line"))
        assertNull(tableRowsFromText("┌──┬──┐\n│ One │ Two │"))
    }

    @Test fun existingPipeAndAlignedTablesKeepTheirRows() {
        assertEquals(
            listOf(listOf("A", "B"), listOf("1", "2")),
            tableRowsFromText("| A | B |\n|---|---|\n| 1 | 2 |"),
        )
        assertEquals(
            listOf(
                listOf("Document", "Pages", "State"),
                listOf("Alpha", "3", "Ready"),
                listOf("Beta", "5", "Review"),
            ),
            tableRowsFromText("Document  Pages  State\nAlpha     3      Ready\nBeta      5      Review"),
        )
    }

    @Test fun phoneHeldMessageUsesAClockNotATickWhileServerHeldMessagesKeepTicks() {
        assertEquals("Pending sends must not draw a tick", 0, sendTickCount(SendTick.Pending))
        assertEquals("Not confirmed yet", sendTickLabel(SendTick.Pending))
        assertFalse(sendTickBlue(SendTick.Pending))
        assertEquals(2, sendTickCount(SendTick.Delivered))
        assertEquals(2, sendTickCount(SendTick.Answered))
        assertEquals("Delivered", sendTickLabel(SendTick.Delivered))
        assertEquals("Answered", sendTickLabel(SendTick.Answered))
        assertFalse(sendTickBlue(SendTick.Delivered))
        assertTrue(sendTickBlue(SendTick.Answered))
    }

    /** Row 97: a 300 wide bubble, a 20 high last line, a time of 40 by 14 that keeps 6 from the words. */
    @Test fun theTimeTakesTheFreeEndOfTheLastLineAndNeverItsWords() {
        fun place(line: LineEnds?, rtl: Boolean = false, width: Int = 300, height: Int = 100) = metaPlace(width, height, line, 40, 14, 300, 6, 2, rtl)
        fun line(left: Int, right: Int, start: Int = 0, end: Int = 300, bottom: Int = 100) = LineEnds(left, right, start, end, bottom - 20, bottom)
        assertEquals("beside the words, in the corner", MetaPlace(300, 100, 0, 260, 86), place(line(0, 254)))
        assertEquals("one more point of words: a row of its own", MetaPlace(300, 116, 0, 260, 102), place(line(0, 255)))
        assertEquals("a short bubble grows", MetaPlace(126, 20, 0, 86, 6), place(line(0, 80, end = 80, bottom = 20), width = 80, height = 20))
        assertEquals("the same in a right-to-left app", MetaPlace(126, 20, 46, 0, 6), place(line(0, 80, end = 80, bottom = 20), rtl = true, width = 80, height = 20))
        assertEquals("right to left, beside the words", MetaPlace(300, 100, 0, 0, 86), place(line(46, 300), rtl = true))
        assertEquals("Arabic words in an English app", MetaPlace(300, 100, 0, 0, 86), place(line(100, 300)))
        assertEquals("never over a list's dot", MetaPlace(300, 100, 0, 12, 86), place(line(58, 300, start = 12)))
        assertEquals("the dot leaves too little room", MetaPlace(300, 116, 0, 260, 102), place(line(57, 300, start = 12)))
        assertEquals("a picture under the words", MetaPlace(300, 116, 0, 260, 102), place(line(0, 50, bottom = 60)))
        assertEquals("no words at the end", MetaPlace(300, 116, 0, 260, 102), place(null))
    }
}
