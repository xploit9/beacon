package dev.hermes.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import dev.hermes.android.data.cutAround
import dev.hermes.android.data.foldSearchText
import dev.hermes.android.data.SearchText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable internal fun HistorySearchSkeleton(modifier: Modifier = Modifier) {
    BeaconSkeletonRows(count = 3, modifier = modifier, testTag = "history-search-skeleton", rowTagPrefix = "history-search-skeleton-row")
}

@Composable internal fun HistoryFailedProfileRow(
    profile: String,
    name: String,
    onRetry: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val shownName = name.ifBlank { profile }
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("history-unreadable:$profile"),
        verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.layout.Box(Modifier.testTag("history-failed-avatar:$profile")) {
            ChatAvatar(shownName, profile, size = 32.dp, description = shownName)
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(shownName, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(uiText("Couldn't load chats"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = { onRetry(profile) }, modifier = Modifier.testTag("history-retry:$profile")) { Text(uiText("Retry")) }
    }
}

@Composable internal fun HighlightedMatchText(
    text: String,
    query: String,
    style: TextStyle,
    modifier: Modifier = Modifier,
    color: Color = MaterialTheme.colorScheme.primary,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    /** What is marked, from character [from] on; the query as typed unless said otherwise. */
    words: List<String> = listOf(query), from: Int = 0, whole: Boolean = false, frameMatch: Boolean = false,
) {
    fun marked(line: String, prefix: Int, needles: List<String>) = buildAnnotatedString {
        append(line)
        val text = SearchText(line)
        needles.flatMap { historyMatchRanges(text, it, whole) }.filter { it.first >= prefix }.forEach { range ->
            addStyle(SpanStyle(color = color, fontWeight = FontWeight.SemiBold), range.first, range.last + 1)
        }
    }
    fun prepare(): Pair<AnnotatedString, List<String>> {
        val needles = words.map { foldSearchText(it.trim()) }.filter(String::isNotEmpty).distinct()
        return marked(text, from, needles) to needles
    }
    val (highlighted, needles) = if (text.length <= 256) remember(text, words, from, whole, color) { prepare() } else key(text, words, from, whole, color) {
        produceState(AnnotatedString(text) to emptyList<String>()) {
            value = withContext(Dispatchers.Default) { prepare() }
        }.value
    }
    val match = if (frameMatch) highlighted.spanStyles.minByOrNull { it.start } else null
    if (match == null) {
        Text(highlighted, modifier = modifier, style = style, maxLines = maxLines, overflow = overflow)
        return
    }
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val width = constraints.maxWidth
        val preview = remember(highlighted, width, measurer, style, maxLines, overflow) {
            fun fits(line: AnnotatedString): Boolean {
                val end = measurer.measure(line, style, overflow = overflow, maxLines = maxLines,
                    constraints = Constraints(maxWidth = width)).getLineEnd(0, visibleEnd = true)
                return line.spanStyles.minByOrNull { it.start }?.end?.let { it <= end } == true
            }
            if (fits(highlighted)) highlighted else {
                val wordsOnly = text.drop(from)
                fun excerpt(before: Int, prefix: Int = from) =
                    marked(text.take(prefix) + cutAround(wordsOnly, match.start - from, before), prefix, needles)
                excerpt(18).takeIf(::fits) ?: excerpt(0).takeIf(::fits)
                    ?: (if (from > 0) excerpt(0, prefix = 0).takeIf(::fits) else null)
                    ?: highlighted.subSequence(match.start, highlighted.length)
            }
        }
        Text(preview, Modifier.fillMaxWidth(), style = style, maxLines = maxLines, overflow = overflow)
    }
}
