package dev.hermes.android.ui

import dev.hermes.android.Message
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatB4InlineDiffTest {
    private val rendered = "\u001B[36m┊ Review diff\u001B[0m\n" +
        "\u001B[36ma/example.kt → b/example.kt\u001B[0m\n" +
        "\u001B[35m@@ -1 +1 @@\u001B[0m\n" +
        "\u001B[32m+new line\u001B[0m\n" +
        "\u001B[31m-old line\u001B[0m\n" +
        " context"

    @Test fun ansiAndHeadersBecomePlainAddRemoveLines() {
        val lines = parseInlineDiff(rendered)
        assertEquals(listOf("+new line", "-old line", " context"), lines.map { it.text })
        assertTrue(lines.none { it.text.contains('\u001B') || it.text.startsWith("┊") || it.text.startsWith("@@") })
        assertEquals(InlineDiffKind.ADD, lines[0].kind)
        assertEquals(InlineDiffKind.REMOVE, lines[1].kind)
    }

    @Test fun arrowHeadersSeparateMultiFileHermesDiffs() {
        val raw = listOf(
            "a/x.kt → b/x.kt",
            "@@ -1 +1 @@",
            "-old x",
            "+new x",
            " kept x",
            "a/y.kt → b/y.kt",
            "@@ -1 +1 @@",
            "-old y",
            "+new y",
            " kept y",
        ).joinToString("\n")

        val lines = parseInlineDiff(raw)

        assertEquals(listOf("-old x", "+new x", " kept x", "-old y", "+new y", " kept y"), lines.map { it.text })
        assertEquals(listOf(InlineDiffKind.REMOVE, InlineDiffKind.ADD, InlineDiffKind.CONTEXT, InlineDiffKind.REMOVE, InlineDiffKind.ADD, InlineDiffKind.CONTEXT), lines.map { it.kind })
    }

    @Test fun adjacentMinusAndPlusLinesAreFileHeadersOnlyInsideAHunk() {
        val raw = listOf(
            "--- a/x.kt",
            "+++ b/x.kt",
            "@@ -1 +1 @@",
            "-old x",
            "+new x",
            "--- a/y.kt",
            "+++ b/y.kt",
            "@@ -1 +1 @@",
            "-old y",
            "+new y",
        ).joinToString("\n")

        val lines = parseInlineDiff(raw)

        assertEquals(listOf("-old x", "+new x", "-old y", "+new y"), lines.map { it.text })
    }

    @Test fun removedLineStartingWithTwoHyphensStaysVisible() {
        val lines = parseInlineDiff("@@ -1 +0,0 @@\n--- note")

        assertEquals(listOf("--- note"), lines.map { it.text })
        assertEquals(InlineDiffKind.REMOVE, lines.single().kind)
    }

    @Test fun noNewlineMarkerIsDroppedAndStaysInsideTheHunk() {
        val raw = listOf(
            "@@ -1 +1 @@",
            "-old",
            "\\ No newline at end of file",
            "+new",
            "\\ No newline at end of file",
            " @@ still context",
        ).joinToString("\n")

        val lines = parseInlineDiff(raw)

        assertEquals(listOf("-old", "+new", " @@ still context"), lines.map { it.text })
        assertEquals(listOf(InlineDiffKind.REMOVE, InlineDiffKind.ADD, InlineDiffKind.CONTEXT), lines.map { it.kind })
    }

    @Test fun contextLinesHoldingDiffOrHunkWordsStayContext() {
        val lines = parseInlineDiff("@@ -1 +1 @@\n diff --git x\n @@ still a context")

        assertEquals(listOf(" diff --git x", " @@ still a context"), lines.map { it.text })
        assertTrue(lines.all { it.kind == InlineDiffKind.CONTEXT })
    }

    @Test fun anArrowOnlyContextLineStaysInTheDiff() {
        val lines = parseInlineDiff("@@ -1 +1 @@\n a → b\n+next")

        assertEquals(listOf(" a → b", "+next"), lines.map { it.text })
        assertEquals(InlineDiffKind.CONTEXT, lines.first().kind)
    }

    @Test fun savedToolMetadataSurvivesFoldingAndReopen() {
        val call = JSONObject().put("name", "patch").put("tool_call_id", "call-1")
        val assistantRow = JSONObject().put("id", "assistant-row").put("role", "assistant").put("content", "").put("tool_calls", org.json.JSONArray().put(call))
        val toolRow = JSONObject().put("id", "tool-row").put("role", "tool").put("tool_call_id", "call-1").put("content", "{}")
            .put("display_metadata", JSONObject().put("tool_result_metadata", JSONObject().put("inline_diff", rendered)))
        val rows = listOf(assistantRow, toolRow)
        val displayed = rows.mapIndexed { index, row -> Message.from(row, index, "synthetic-chat") }
        val folded = foldToolResults(rows, displayed)
        val saved = requireNotNull(folded.byCallId["call-1"]?.historyRow)
        assertEquals(rendered, inlineDiffFromHistoryRow(saved))
        assertEquals(rendered, inlineDiffFromHistoryRow(toolRow))
        assertEquals(rendered, inlineDiffFromTool(JSONObject().put("inline_diff", rendered)))
    }

    @Test fun metadataMayBeJsonTextAndBadAnsiIsBounded() {
        val row = JSONObject().put("display_metadata", JSONObject().put("tool_result_metadata", JSONObject().put("inline_diff", "+ok").toString()).toString())
        assertEquals("+ok", inlineDiffFromHistoryRow(row))
        val huge = "\u001B[31m" + "+x\n".repeat(5000)
        assertTrue(parseInlineDiff(huge).size <= 2000)
    }
}
