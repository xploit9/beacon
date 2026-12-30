package dev.hermes.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

enum class InlineDiffKind { ADD, REMOVE, CONTEXT }
data class InlineDiffLine(val text: String, val kind: InlineDiffKind)

private val ansiEscape = Regex("\\u001B\\[[0-?]*[ -/]*[@-~]|\\u001B\\][^\\u0007]*(?:\\u0007|\\u001B\\\\)")
private val fileArrow = Regex("^\\S.*\\s+→\\s+.+$")
private val hunkCounts = Regex("^@@ -\\d+(?:,(\\d{1,9}))? \\+\\d+(?:,(\\d{1,9}))? @@")

private fun cleanDiffLine(raw: String): String =
    ansiEscape.replace(raw, "").filter { it == '\t' || it.code >= 32 && it.code != 127 }

private fun isDiffHeader(trimmed: String): Boolean =
    trimmed.startsWith("┊") || trimmed.startsWith("@@") || trimmed.startsWith("--- ") || trimmed.startsWith("+++ ") ||
        trimmed.startsWith("diff --git") || trimmed.startsWith("index ") || trimmed.startsWith("old mode") ||
        trimmed.startsWith("new mode") || trimmed.startsWith("new file") || trimmed.startsWith("deleted file") ||
        trimmed.startsWith("similarity index") || trimmed.startsWith("dissimilarity index") || trimmed.startsWith("rename ") ||
        trimmed.startsWith("copy ") || trimmed.startsWith("Binary files") || trimmed == "GIT binary patch"

private fun isFileArrowHeader(line: String, rawLine: String, nextRawLine: String?): Boolean {
    if (!fileArrow.matches(line)) return false
    if (rawLine.contains('\u001B')) return true
    val next = nextRawLine?.let(::cleanDiffLine)
    return next?.startsWith("@@") == true || (next != null && nextRawLine?.contains('\u001B') == true && fileArrow.matches(next))
}

/** ANSI and review headers never reach a Text node; display is bounded even for a damaged saved payload. */
fun parseInlineDiff(raw: String): List<InlineDiffLine> {
    val out = ArrayList<InlineDiffLine>()
    val rawLines = raw.take(1_000_000).lineSequence().toList()
    var inHunk = false
    var removed = 0
    var added = 0
    for ((index, rawLine) in rawLines.withIndex()) {
        val line = cleanDiffLine(rawLine)
        if (inHunk && line.startsWith("\\")) continue
        if (removed == 0 && added == 0 && (line.isEmpty() || line.startsWith("--- ") &&
                rawLines.getOrNull(index + 1)?.let(::cleanDiffLine)?.startsWith("+++ ") == true)) inHunk = false
        if (line.isEmpty()) {
            if (inHunk && removed > 0) removed--
            if (inHunk && added > 0) added--
            continue
        }
        val kind = when (line.first()) {
            '+' -> InlineDiffKind.ADD
            '-' -> InlineDiffKind.REMOVE
            else -> InlineDiffKind.CONTEXT
        }
        // A header-shaped pair is file content until the lines the hunk announced are used up; then it opens the next file.
        if (!inHunk || line.first() !in " +-") {
            val trimmed = line.trim()
            inHunk = trimmed.startsWith("@@")
            val counts = if (inHunk) hunkCounts.find(trimmed)?.groupValues else null
            removed = counts?.get(1)?.ifEmpty { "1" }?.toInt() ?: -1
            added = counts?.get(2)?.ifEmpty { "1" }?.toInt() ?: -1
            if (isDiffHeader(trimmed) || isFileArrowHeader(line, rawLine, rawLines.getOrNull(index + 1))) continue
        }
        if (removed > 0 && kind != InlineDiffKind.ADD) removed--
        if (added > 0 && kind != InlineDiffKind.REMOVE) added--
        out += InlineDiffLine(line, kind)
        if (out.size == 2000) break
    }
    return out
}

private fun jsonObject(value: Any?): JSONObject? = when (value) {
    is JSONObject -> value
    is String -> value.trim().takeIf { it.length <= 1_000_000 && it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
    else -> null
}

private fun inlineDiffValue(value: Any?, depth: Int = 0): String? {
    if (depth > 4 || value == null || value == JSONObject.NULL) return null
    if (value is String) return value.takeIf(String::isNotBlank)
    val obj = jsonObject(value) ?: return null
    for (key in listOf("inline_diff", "diff", "text", "content")) {
        if (obj.has(key)) inlineDiffValue(obj.opt(key), depth + 1)?.let { return it }
    }
    return null
}

private fun nestedInlineDiff(value: Any?, depth: Int = 0): String? {
    if (depth > 4 || value == null || value == JSONObject.NULL) return null
    if (value is String) {
        val parsed = value.trim().takeIf { it.length <= 1_000_000 && (it.startsWith("{") || it.startsWith("[")) }?.let {
            runCatching { if (it.startsWith("{")) JSONObject(it) else JSONArray(it) }.getOrNull()
        }
        return nestedInlineDiff(parsed, depth + 1)
    }
    if (value is JSONArray) {
        for (index in 0 until value.length()) nestedInlineDiff(value.opt(index), depth + 1)?.let { return it }
        return null
    }
    val obj = jsonObject(value) ?: return null
    inlineDiffValue(obj.opt("inline_diff"), depth + 1)?.let { return it }
    for (key in listOf("result", "output", "content", "recorded_result", "tool_result_metadata", "display_metadata")) {
        if (obj.has(key)) nestedInlineDiff(obj.opt(key), depth + 1)?.let { return it }
    }
    return null
}

fun inlineDiffFromTool(tool: JSONObject): String? = inlineDiffValue(tool.opt("inline_diff")) ?: nestedInlineDiff(tool)

fun inlineDiffFromHistoryRow(row: JSONObject): String? {
    val display = jsonObject(row.opt("display_metadata")) ?: return null
    val metadata = jsonObject(display.opt("tool_result_metadata")) ?: return null
    return inlineDiffValue(metadata.opt("inline_diff"))
}

private const val FOLDED_DIFF_LINES = 6

/** A short diff whole; a long one as its first changed lines, or its first lines when nothing is marked as changed. */
internal fun foldedDiffLines(lines: List<InlineDiffLine>): List<InlineDiffLine> =
    if (lines.size <= FOLDED_DIFF_LINES) lines
    else lines.asSequence().filter { it.kind != InlineDiffKind.CONTEXT }.take(FOLDED_DIFF_LINES).toList().ifEmpty { lines.take(FOLDED_DIFF_LINES) }

@Composable
fun InlineDiffView(raw: String, modifier: Modifier = Modifier) {
    if (raw.isBlank()) return
    val lines by produceState<List<InlineDiffLine>>(emptyList(), raw) {
        value = emptyList()
        value = withContext(Dispatchers.Default) { parseInlineDiff(raw) }
    }
    InlineDiffLinesView(lines, modifier, raw.hashCode())
}

/** The one coloured, folded diff renderer shared by tool cards and rollback file previews. */
@Composable
internal fun InlineDiffLinesView(
    lines: List<InlineDiffLine>,
    modifier: Modifier = Modifier,
    stateKey: Int = lines.hashCode(),
    tag: String = "inline-diff",
) {
    if (lines.isEmpty()) return
    val added = MaterialTheme.colorScheme.primary
    val removed = MaterialTheme.colorScheme.error
    val context = MaterialTheme.colorScheme.onSurface
    var all by rememberSaveable(stateKey) { mutableStateOf(false) }
    val folded = remember(lines) { foldedDiffLines(lines) }
    Column(modifier.fillMaxWidth().padding(8.dp).testTag(tag)) {
        (if (all) lines else folded).forEachIndexed { index, line ->
            Text(
                line.text,
                Modifier.fillMaxWidth().testTag("$tag-line:$index"),
                color = when (line.kind) { InlineDiffKind.ADD -> added; InlineDiffKind.REMOVE -> removed; InlineDiffKind.CONTEXT -> context },
                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace).codeDirection(),
            )
        }
        if (lines.size > folded.size) TextButton(onClick = { all = !all }, modifier = Modifier.testTag("$tag-toggle")) {
            Text(uiText(if (all) "Show less" else "Show all"))
        }
    }
}
