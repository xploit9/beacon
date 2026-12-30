package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.OpenInFull
import androidx.compose.material.icons.rounded.Remove
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class FullScreenContentKind { CODE, TABLE }

/** Every line, numbered. The viewer draws only the rows on screen, so nothing is left out; one huge line says it is cut. */
fun viewerNumberedLines(source: String): List<Pair<String, String>> = source.lineSequence().mapIndexed { index, line ->
    (index + 1).toString() to viewerText(line)
}.toList()

private fun viewerText(text: String): String = if (text.length > 20_000) text.take(20_000) + "\u2026" else text

@Composable
fun FullScreenContentButton(
    kind: FullScreenContentKind,
    source: String = "",
    rows: List<List<String>> = emptyList(),
    modifier: Modifier = Modifier,
    language: String = "",
) {
    var open by rememberSaveable(kind.name, source.take(128)) { mutableStateOf(false) }
    val beside = LocalOpenBeside.current
    OpenViewerButton(kind, modifier) {
        if (kind == FullScreenContentKind.CODE && beside != null) beside(RichItem(RichItemKind.Code, source.trimEnd('\n'), language.trim().substringBefore(' ').lowercase())) else open = true
    }
    if (open) FullScreenViewer(kind, source, rows, language) { open = false }
}

@Composable internal fun OpenViewerButton(kind: FullScreenContentKind, modifier: Modifier = Modifier, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = modifier.testTag("full-screen-open:${kind.name.lowercase()}")) {
        Icon(Icons.Rounded.OpenInFull, uiText("View full screen"))
    }
}

internal class ViewerPlace(
    val list: LazyListState = LazyListState(),
    val side: ScrollState = ScrollState(0),
    wrap: Boolean = false, scale: Float = 1f,
) {
    var wrap by mutableStateOf(wrap)
    var scale by mutableFloatStateOf(scale)
    // Reuse the rendered lines while moving between the dialog and pane. Only coordinates go into saved state.
    var style: Pair<String, CodeColours>? = null
    var source: String? = null
    var lines = emptyList<Pair<String, AnnotatedString>>()

    companion object {
        val Saver = listSaver<ViewerPlace, Any>(
            save = { listOf(it.list.firstVisibleItemIndex, it.list.firstVisibleItemScrollOffset, it.side.value, it.wrap, it.scale) },
            restore = { ViewerPlace(LazyListState(it[0] as Int, it[1] as Int), ScrollState(it[2] as Int), it[3] as Boolean, it[4] as Float) },
        )
    }
}

@Composable internal fun rememberViewerPlace() = rememberSaveable(saver = ViewerPlace.Saver) { ViewerPlace() }

@Composable
internal fun FullScreenViewer(kind: FullScreenContentKind, source: String, rows: List<List<String>>, language: String, place: ViewerPlace = rememberViewerPlace(), onClose: () -> Unit) {
    val transform = rememberTransformableState { zoom, _, _ -> place.scale = (place.scale * zoom).coerceIn(1f, 6f) }
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val density = LocalDensity.current // this window's own
        Surface(Modifier.fillMaxSize().testTag("full-screen-viewer"), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(uiText("View full screen"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text("${place.scale.toInt()}x", Modifier.testTag("viewer-scale"), style = MaterialTheme.typography.labelMedium)
                    IconButton(onClick = { place.scale = (place.scale / 2f).coerceIn(1f, 6f) }, Modifier.testTag("viewer-zoom-out")) {
                        Icon(Icons.Rounded.Remove, uiText("Zoom out preview"))
                    }
                    IconButton(onClick = { place.scale = (place.scale * 2f).coerceIn(1f, 6f) }, Modifier.testTag("viewer-zoom-in")) {
                        Icon(Icons.Rounded.Add, uiText("Zoom in preview"))
                    }
                    IconButton(onClick = { place.scale = 1f }, Modifier.testTag("viewer-zoom-reset")) { Icon(Icons.Rounded.Refresh, uiText("Reset zoom")) }
                    IconButton(onClick = onClose, Modifier.testTag("viewer-close")) { Icon(Icons.Rounded.Close, uiText("Close")) }
                }
                // Larger words, not a stretched page: the list still scrolls with one finger to every line and side.
                Box(Modifier.fillMaxSize().transformable(transform)) {
                    CompositionLocalProvider(LocalDensity provides Density(density.density * place.scale, density.fontScale)) { ViewerLines(kind, source, rows, language, place) }
                }
            }
        }
    }
}

internal fun viewerTableHeaderSticks(headerPx: Int, viewportPx: Int): Boolean = headerPx <= viewportPx / 3

@Composable private fun TableRow(index: Int, row: List<String>, columns: List<Int>, style: TextStyle, modifier: Modifier = Modifier) = Column(modifier.testTag("viewer-table-row:$index")) {
    Row { columns.forEachIndexed { column, width -> Text(viewerText(row.getOrNull(column).orEmpty()), Modifier.width(width.dp).padding(12.dp), style = style.contentDirection()) } }
    HorizontalDivider()
}

/** Every line or row, drawn as it comes on screen. Code starts at the left in every language, a text file where its own words do; a table where its heading's do. */
@Composable
internal fun ViewerLines(
    kind: FullScreenContentKind, source: String, rows: List<List<String>>, language: String, place: ViewerPlace, modifier: Modifier = Modifier,
) = CompositionLocalProvider(
    LocalLayoutDirection provides if (kind == FullScreenContentKind.CODE) fileBlockDirection(language, source) else sideOf(rows.firstOrNull().orEmpty().joinToString(" "), LocalLayoutDirection.current),
) { BoxWithConstraints(modifier) {
    val wrap = place.wrap
    val prose = isProse(language)
    val colours = codeColours()
    // While a reply is written only its last line is new: the lines above keep the colours they have.
    val style = language to colours
    val lines by key(style) {
        val before = if (place.style == style) place.lines else emptyList()
        produceState(before, source) {
            if (place.style == style && place.source === source) return@produceState
            value = withContext(Dispatchers.Default) {
                val plain = viewerNumberedLines(source)
                if (before.isEmpty()) value = plain.map { (number, line) -> number to AnnotatedString(line) }
                plain.mapIndexed { index, (number, line) ->
                    before.getOrNull(index)?.takeIf { it.second.text == line } ?: (number to if (prose) AnnotatedString(line) else colouredCode(line, language, colours))
                }
            }.also { place.lines = it; place.style = style; place.source = source }
        }
    }
    val mono = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
    // The list knows only the rows on screen; the longest row sets the sideways room from the start, so it does not jump.
    val widest = remember(lines) { lines.maxOfOrNull { it.second.length } ?: 0 }
    val character = rememberTextMeasurer().measure("0", mono).size.width
    val density = LocalDensity.current
    fun room(characters: Int) = with(density) { (character.toLong() * characters).coerceAtMost(100_000L).toInt().toDp() }
    // As wide as the last number, so every line begins at the same place.
    val numbers = Modifier.widthIn(min = room(lines.size.toString().length))
    val cell = MaterialTheme.typography.bodyMedium
    val heading = cell.copy(fontWeight = FontWeight.SemiBold).contentDirection()
    val columns = rememberTableColumns(rows, heading)
    val names = rows.firstOrNull()
    val tableMeasurer = if (names != null) rememberTextMeasurer() else null
    val pinHeader = if (names == null || tableMeasurer == null) false else {
        val padding = with(density) { 12.dp.roundToPx() * 2 }
        val height = remember(names, columns, heading, tableMeasurer, density) {
            columns.indices.maxOfOrNull { index ->
                val width = with(density) { columns[index].dp.roundToPx() }
                tableMeasurer.measure(viewerText(names.getOrNull(index).orEmpty()), heading,
                    constraints = Constraints(maxWidth = (width - padding).coerceAtLeast(0))).size.height
            }.let { (it ?: 0) + padding + with(density) { 1.dp.roundToPx() } }
        }
        viewerTableHeaderSticks(height, constraints.maxHeight - with(density) { 8.dp.roundToPx() * 2 })
    }
    val sideways = when {
        kind == FullScreenContentKind.TABLE -> Modifier.horizontalScroll(place.side).width(columns.sum().dp + 16.dp)
        wrap || widest == 0 -> Modifier
        else -> Modifier.horizontalScroll(place.side).widthIn(min = room(widest + 8))
    }
    SelectionContainer { LazyColumn(Modifier.testTag("viewer-list").fillMaxWidth().then(sideways), state = place.list, contentPadding = PaddingValues(8.dp)) {
        if (kind == FullScreenContentKind.CODE) {
            itemsIndexed(lines) { index, (number, line) ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    DisableSelection { Text(number, numbers.testTag("viewer-line-number:$index"), color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.End, style = mono) }
                    // Android measures a line by its first letter, so code that begins with an Arabic word would come out too narrow and break.
                    Text(line, Modifier.widthIn(min = if (prose || wrap) 0.dp else room(line.length)).testTag("viewer-line:$index"), style = mono.fileDirection(language))
                }
            }
        } else {
            if (names != null) {
                val header: @Composable () -> Unit = { TableRow(0, names, columns, heading, Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)) }
                if (pinHeader) stickyHeader(key = 0) { header() } else item(key = 0) { header() }
                items(rows.size - 1, key = { it + 1 }) { index -> TableRow(index + 1, rows[index + 1], columns, cell) }
            }
        }
    } }
} }
