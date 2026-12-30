package dev.hermes.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.Remeasurement
import androidx.compose.ui.layout.RemeasurementModifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.isNoteCompletion
import dev.hermes.android.core.FileCategory
import dev.hermes.android.core.Scope
import dev.hermes.android.core.receivedFileMime
import dev.hermes.android.core.receivedFileName
import dev.hermes.android.core.resolveMediaTag
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.commonmark.node.FencedCodeBlock
import org.commonmark.node.IndentedCodeBlock

/** A window at least this wide (the unfolded phone upright) has room for something beside the chat. */
internal const val WorkbenchTwoPaneWidthDp = 640f
private const val WorkbenchChatShare = .56f

internal enum class RichItemKind { Code, Page, Pdf, Jobs }
/** The jobs beside the chat: one for as long as they stand, and of no chat. */
private val JobsOpen = Workbench.Open(null, RichItem(RichItemKind.Jobs, ""), tapped = true)
/** The jobs pane as it was asked for: of this profile or of [all]. */
internal class JobsAsked(val all: Boolean)
/** What the shown chat has running, drawn at the top of the jobs pane, and the job [ids] it holds. */
internal class RunningHere(val scope: Scope?, val ids: Set<String>, val draw: @Composable () -> Unit)

/** One rich thing of a reply: a code block, an HTML or Mermaid page, or a PDF, whose [source] is its path on the Hermes computer. */
internal data class RichItem(val kind: RichItemKind, val source: String, val language: String = "") {
    /** The same while the block is still being written. */
    val key: String get() = "$kind:$language:${source.lineSequence().take(CutCodeLines).joinToString("\n").hashCode()}"
    /** Worth half of the chat without being asked for: its bubble does not show all of it. */
    val opensByItself: Boolean get() = kind != RichItemKind.Code || source.count { it == '\n' } >= CutCodeLines
}

/** What a reply's words hold, in reading order, from the parse its bubble is drawn from. A page counts once it is whole. */
internal fun richItems(text: String): List<RichItem> {
    if (listOf("```", "~~~", "MEDIA:", "\n    ", "\n\t").none(text::contains)) return emptyList()
    // Kept: the pane this opens can make the reply's row anew, and that finds its words in its first frame.
    return (MediaCache.markdown.get(text) ?: parseNativeMarkdown(text).also { MediaCache.markdown.put(text, it) }).descendants().mapNotNull { node -> when (node) {
        is FencedCodeBlock -> when (val language = node.info.trim().substringBefore(' ').lowercase()) {
            "html", "mermaid" -> RichItem(RichItemKind.Page, node.literal, language).takeIf { node.closingFenceLength != null }
            "svg" -> null
            else -> RichItem(RichItemKind.Code, node.literal.trimEnd('\n'), language)
        }
        is IndentedCodeBlock -> RichItem(RichItemKind.Code, node.literal.trimEnd('\n'))
        is NativeMediaNode -> RichItem(RichItemKind.Pdf, node.reference).takeIf { node.mediaTag && receivedFileMime(node.reference) == "application/pdf" }
        else -> null
    } }.filter { it.source.isNotBlank() }.toList()
}

/** What stands open beside a chat. The view model holds it, so it outlives a fold; code can be too long for the saved state. */
internal class Workbench {
    /** [tapped]: the owner opened it. Only that is shown over a folded screen, and only that is not replaced by the next new item. [since]: one for as long as it stands open, however far it is written on. */
    data class Open(val scope: Scope?, val item: RichItem, val tapped: Boolean, val since: Any = Any(), val fullScreen: Boolean = false)

    var open by mutableStateOf<Open?>(null)
        private set
    /** The jobs, opened by the owner (row 21). They belong to no chat: they stay through a change of chat, until X, Back or another item the owner opens. */
    var jobs by mutableStateOf<JobsAsked?>(null)
        private set
    /** A chat stands on screen with room beside it. */
    var room by mutableStateOf(false)
    private var reading: Scope? = null
    private var writing = false
    private var savedBefore = ""
    /** What each chat's newest reply has offered, with the message it answers. The stream's id says neither: it can change within a reply, and the next reply can have the same. */
    private val offered = HashMap<Scope, Pair<String, Set<String>>>()

    /** Another chat, profile or account, or none: what was open belongs to the one before. */
    fun enter(scope: Scope?) {
        if (reading == scope) return
        reading = scope; writing = false; open = null
    }

    fun show(scope: Scope, item: RichItem) { jobs = null; open = open?.takeIf { it.scope == scope && it.item == item }?.copy(tapped = true) ?: Open(scope, item, tapped = true) }
    fun fullScreen(since: Any, show: Boolean) {
        open?.takeIf { it.since === since }?.let { open = it.copy(fullScreen = show) }
    }
    fun showJobs(all: Boolean) { open = null; jobs = JobsAsked(all) }
    fun close() { open = null; jobs = null }
    /** The reply it came from is taken away; the jobs belong to no reply. */
    fun closeItem() { open = null }

    /** Offers every large new item of the reply being written once, without [room] too, and keeps the open one at its newest words. */
    suspend fun read(scope: Scope, chat: ChatState, room: () -> Boolean) {
        val ended = chat.streamId.isBlank()
        if (ended && !writing || chat.sessionId != scope.session) return
        if (!writing) savedBefore = chat.messages.lastOrNull { it.role == "assistant" && !it.isNoteCompletion }?.id.orEmpty()
        // Its last words may first be seen in the saved message. A stream can also end with nothing new saved: what stands last then is an older reply.
        val texts = if (ended) chat.messages.takeLastWhile { it.role != "user" && !it.isNoteCompletion && it.id != savedBefore }.filter { it.role == "assistant" && !it.isNoteCompletion }.map { it.text } else chat.liveSealed + chat.liveText
        val items = withContext(Dispatchers.Default) { texts.map(::richItems) }
        writing = !ended
        val asked = chat.messages.lastOrNull { it.role == "user" || it.isNoteCompletion }?.id.orEmpty()
        val (before, had) = offered[scope] ?: (asked to emptySet())
        // A message he adds while the reply is written, or its saved id, is no new reply: what still stands in it was offered.
        val seen = if (asked == before) had else had intersect items.flatten().map { it.key }.toSet()
        val large = (if (ended) items.takeLast(1) else items).flatten().filter { it.opensByItself }
        offered[scope] = asked to seen + large.map { it.key }
        val new = large.lastOrNull { it.key !in seen }
        val now = open
        if (new != null && jobs == null && now?.tapped != true && now?.fullScreen != true && room()) open = Open(scope, new, tapped = false)
        else if (now != null) items.flatten().lastOrNull { it.kind == now.item.kind && it.language == now.item.language && it.source.startsWith(now.item.source) }
            ?.let { open = now.copy(item = it) }
    }
}

/** Opens code beside the chat it stands in, or over it where there is no room; null outside a chat. */
internal val LocalOpenBeside = staticCompositionLocalOf<((RichItem) -> Unit)?> { null }

/** The transcript's texts on screen, so the line being read stays in its place when the chat changes its width. */
internal class ReadingLines {
    val texts = LinkedHashSet<LastLine>()
    var transcript: LayoutCoordinates? = null
    /** The widest a bubble may be now. The rows themselves hear of a new width only a frame later, too late to keep a line in its place. */
    var bubbleMax = Dp.Unspecified
    var tableMax = Dp.Unspecified

    // A text in a sheet over the chat stands in another window and has no place in this list.
    private fun topOf(text: LastLine): Float? = transcript?.takeIf { it.isAttached }?.let { list ->
        text.at?.takeIf { it.isAttached }?.let { try { list.localPositionOf(it, Offset.Zero).y } catch (_: IllegalArgumentException) { null } }
    }

    private class Reading(val text: LastLine, val from: Int, val top: Float)
    private var held: Reading? = null
    /** How the words of the line looked for last are laid out: at another width or text size that line stands elsewhere. */
    val laidOut get() = held?.text?.let { read ->
        // A tool step or a first bold word draws the reply in new texts: the one looked in hears of no fold any more, so another of its row tells.
        (if (read in texts) null else texts.firstOrNull { it.row == read.row }?.words) ?: read.words
    }?.layoutInput?.run { constraints.maxWidth to density }

    private fun topOf(text: LastLine, letter: Int): Float? = text.words?.let { words -> topOf(text)?.plus(words.getLineTop(words.getLineForOffset(letter))) }

    /** The line at the top edge, by its first letter, or by the one held before while that is in it: at another width a line begins earlier, and each change would move the chat by a line. A row kept ready off the screen still says where it last stood, so only the rows in view count. [whole]: a text of which the edge leaves only a cut last line gives way to the next one in view. */
    private fun atTop(list: LazyListState, whole: Boolean = false): Reading? {
        val rows = list.layoutInfo.visibleItemsInfo.map { it.key }
        val (text, top) = texts.mapNotNull { text -> topOf(text)?.takeIf { text.row in rows }?.let { text to it } }
            .minByOrNull { (text, top) ->
                val cut = whole && text.words?.let { top + it.getLineTop(it.lineCount - 1) < -1f } == true
                maxOf(top, -(top + (text.words?.size?.height ?: 0)), 0f) + if (cut) list.layoutInfo.viewportSize.height else 0
            } ?: return null
        val words = text.words ?: return null
        val cut = words.getLineForVerticalPosition(-top)
        val line = if (top + words.getLineTop(cut) < -1f && cut + 1 < words.lineCount) cut + 1 else cut
        val from = held?.from?.takeIf { held?.text === text && words.getLineForOffset(it) == line } ?: words.getLineStart(line)
        return Reading(text, from, top + words.getLineTop(line)).also { held = it }
    }

    private fun textsOf(row: Any) = texts.filter { it.row == row }.mapNotNull { text -> topOf(text)?.let { text to it } }.sortedBy { it.second }.map { it.first }

    /** The letter at the top edge, counted through the first row's words; -1 where no words stand there. */
    fun letterAtTop(list: LazyListState): Int {
        val read = atTop(list)?.takeIf { it.top <= (it.text.words?.getLineBottom(0) ?: 0f) } ?: return -1
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }?.key?.takeIf { it == read.text.row } ?: return -1
        return textsOf(row).takeWhile { it !== read.text }.sumOf { it.words?.layoutInput?.text?.length ?: 0 } + read.from
    }

    /** How far row [index] is scrolled for [letter] to be in the line at the top edge: no further when it is there already, and [pixels] where the row has no such letter. A row that is not in view comes to the top first: at another width the pixels can lie past its end. */
    fun offsetOf(list: LazyListState, index: Int, letter: Int, pixels: Int): Int {
        if (letter < 0) return pixels
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return 0
        var left = letter
        val text = textsOf(row.key).firstOrNull { text -> val length = text.words?.layoutInput?.text?.length ?: 0; (left < length).also { if (!it) left -= length } } ?: return pixels
        val top = topOf(text, left) ?: return pixels
        val read = atTop(list)
        held = Reading(text, left, top)
        return if (list.firstVisibleItemIndex == index && read?.text === text && read.top == top) list.firstVisibleItemScrollOffset else (top - row.offset).roundToInt().coerceAtLeast(0)
    }

    /** How far row [index] is scrolled for the first letter [found] names to stand in view; 0 where the row's start shows it, or none of its texts holds it. */
    fun offsetOfFound(list: LazyListState, index: Int, found: (String) -> Int?): Int {
        val row = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index } ?: return 0
        val (text, letter) = textsOf(row.key).firstNotNullOfOrNull { text -> text.words?.let { found(it.layoutInput.text.text) }?.let { text to it } } ?: return 0
        val top = (topOf(text, letter) ?: return 0) - row.offset
        val view = list.layoutInfo.run { viewportEndOffset - afterContentPadding }
        return if (top < view * 2 / 3) 0 else (top - view / 3).roundToInt()
    }

    /** [relayout] draws the chat at its new width at once, so no frame shows the words elsewhere. True when the list has another place for the same line. */
    suspend fun keep(list: LazyListState, follows: Boolean, readFromItsStart: Boolean, stopFollowing: () -> Unit, relayout: () -> Unit): Boolean {
        // At the end he stays at the end, also while the list still follows the last word there.
        if (follows || !list.canScrollForward && !list.isScrollInProgress) {
            relayout()
            list.dispatchRawDelta(1e6f)
            // Row 100: a reply too long for the new width is read from its first line.
            val above = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "live" }?.offset ?: 0
            if (follows && readFromItsStart && above < 0) { list.dispatchRawDelta(above.toFloat()); stopFollowing(); list.stopScroll() }
            return false
        }
        // While he scrolls, only his finger moves the list; its new place is saved when it stops.
        if (list.layoutInfo.totalItemsCount == 0 || list.isScrollInProgress) { relayout(); return false }
        val read = atTop(list, whole = true) ?: run { relayout(); return false }
        // The message holding it goes to the top first: it is there, whole, whatever the new width makes of the ones above.
        list.layoutInfo.visibleItemsInfo.lastOrNull { it.offset - list.layoutInfo.viewportStartOffset <= read.top + 1f }?.let { list.requestScrollToItem(it.index) }
        relayout()
        topOf(read.text, read.from)?.let { list.dispatchRawDelta(it - read.top) }
        return true
    }
}
internal val LocalReadingLines = staticCompositionLocalOf<ReadingLines?> { null }
/** The key of the chat's row these words stand in. */
internal val LocalReadingRow = staticCompositionLocalOf<Any?> { null }

/** Goes on the chat's list, which the lines are measured against. */
@Composable
internal fun Modifier.holdsReadingLines(): Modifier = LocalReadingLines.current?.let { lines -> onPlaced { lines.transcript = it } } ?: this

/** A row's greatest width: [max], or what became of it since the row was composed. */
@Composable
internal fun Modifier.bubbleWidth(max: Dp): Modifier {
    val lines = LocalReadingLines.current?.takeIf { max == it.bubbleMax || max == it.tableMax } ?: return widthIn(max = max)
    val table = max != lines.bubbleMax
    return layout { measurable, constraints ->
        val widest = (if (table) lines.tableMax else lines.bubbleMax).roundToPx()
        val placeable = measurable.measure(constraints.copy(minWidth = minOf(constraints.minWidth, widest), maxWidth = minOf(constraints.maxWidth, widest)))
        layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
}

/** Goes on a transcript text, outside its own modifier. */
@Composable
internal fun Modifier.keepsReadingLine(text: LastLine): Modifier {
    val lines = LocalReadingLines.current ?: return this
    text.row = LocalReadingRow.current
    DisposableEffect(lines, text) { lines.texts += text; onDispose { lines.texts -= text } }
    return onPlaced { text.at = it }
}

/** A chat with its message box, and beside both, in a [wide] window, what is open. [here]: the chat is what shows, not a call. [moved] hears that it was scrolled to keep its line. */
@Composable
internal fun ChatWorkbenchHost(
    vm: BeaconViewModel, scope: Scope?, chat: State<ChatState>, list: LazyListState, reading: ReadingLines, wide: Boolean, here: Boolean = true, modifier: Modifier = Modifier,
    backCloses: Boolean = true, runningHere: RunningHere? = null, moved: () -> Unit, follows: () -> Boolean, readFromItsStart: () -> Boolean, stopFollowing: () -> Unit, content: @Composable ColumnScope.() -> Unit,
) {
    val workbench = vm.workbench
    val room by rememberUpdatedState(wide && here)
    LaunchedEffect(workbench, scope) {
        workbench.enter(scope)
        if (scope != null) snapshotFlow { chat.value }.collect { workbench.read(scope, it) { room } }
    }
    val open = workbench.open?.takeIf { here && it.scope == scope }
    val shown = (if (workbench.jobs != null && here) JobsOpen else open)?.takeIf { wide }
    DisposableEffect(workbench, wide && here) { workbench.room = wide && here; onDispose { workbench.room = false } }
    val measured = remember { object : RemeasurementModifier {
        var now: Remeasurement? = null
        override fun onRemeasurementAvailable(remeasurement: Remeasurement) { now = remeasurement }
    } }
    var beside by remember(scope) { mutableStateOf(shown != null) }
    val place = open?.takeIf { it.item.kind == RichItemKind.Code }?.let { key(it.since) { rememberViewerPlace() } }
    LaunchedEffect(shown != null, list) {
        if (beside == (shown != null)) return@LaunchedEffect
        if (reading.keep(list, follows(), readFromItsStart(), stopFollowing) { beside = shown != null; measured.now?.forceRemeasure() }) moved()
    }
    BackHandler(shown != null && backCloses, workbench::close)
    val openBeside = remember(workbench, scope, here) { scope?.takeIf { here }?.let { { item: RichItem -> workbench.show(it, item) } } }
    Box(modifier) {
        CompositionLocalProvider(LocalOpenBeside provides openBeside, LocalReadingLines provides reading) {
            Column(Modifier.fillMaxHeight().then(measured).layout { measurable, constraints ->
                val width = if (beside) (constraints.maxWidth * WorkbenchChatShare).roundToInt() else constraints.maxWidth
                val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                layout(constraints.maxWidth, placeable.height) { placeable.placeRelative(0, 0) }
            }, content = content)
        }
        val moves = rememberNativeMotionEnabled()
        val away = if (LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
        AnimatedVisibility(
            beside, Modifier.align(Alignment.CenterEnd).fillMaxHeight().fillMaxWidth(1f - WorkbenchChatShare),
            enter = if (moves) slideInHorizontally(BeaconMotion.enter(BeaconMotion.Emphasis)) { it * away } else EnterTransition.None,
            exit = if (moves) slideOutHorizontally(BeaconMotion.exit(BeaconMotion.Emphasis)) { it * away } else ExitTransition.None,
            label = "workbench",
        ) {
            // Only the exiting pane holds its last item, and never for another chat.
            val last = remember(scope) { arrayOf(shown to place) }
            if (shown != null) last[0] = shown to place
            val (held, heldPlace) = last[0]
            if (wide && held != null) key(held.since) {
                WorkbenchPane(held, heldPlace, vm, scope, workbench::close, runningHere, Modifier.fillMaxSize())
            }
        }
    }
    if (open != null && place != null && (open.fullScreen || !wide && open.tapped)) {
        FullScreenViewer(FullScreenContentKind.CODE, open.item.source, emptyList(), open.item.language, place) {
            if (wide) workbench.fullScreen(open.since, false) else workbench.close()
        }
    }
}

@Composable
private fun WorkbenchPane(open: Workbench.Open, place: ViewerPlace?, vm: BeaconViewModel, scope: Scope?, onClose: () -> Unit, runningHere: RunningHere?, modifier: Modifier = Modifier) {
    val item = open.item
    Surface(modifier.testTag("workbench-pane"), color = MaterialTheme.colorScheme.surfaceContainerLow, shape = RoundedCornerShape(topStart = BeaconCorners.Card, bottomStart = BeaconCorners.Card)) {
        Column(Modifier.fillMaxSize().padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    when (item.kind) { RichItemKind.Code -> Icons.Rounded.Code; RichItemKind.Page -> fileCategoryGlyph(FileCategory.Text); RichItemKind.Pdf -> fileCategoryGlyph(FileCategory.Pdf); RichItemKind.Jobs -> Icons.Rounded.PendingActions },
                    null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary,
                )
                Text(
                    when (item.kind) { RichItemKind.Code -> item.language.ifBlank { uiText("Code") }; RichItemKind.Page -> uiText("Preview"); RichItemKind.Pdf -> receivedFileName(item.source); RichItemKind.Jobs -> uiText("Jobs") },
                    Modifier.weight(1f).padding(start = 6.dp).testTag("workbench-title"), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
                )
                if (place != null) {
                    WrapButton(place.side, place.wrap) { place.wrap = it }
                    CopyCodeButton(item.source, vm) { vm.notice(it) }
                    OpenViewerButton(FullScreenContentKind.CODE) { vm.workbench.fullScreen(open.since, true) }
                }
                IconButton(onClose, Modifier.testTag("workbench-close")) { Icon(Icons.Rounded.Close, uiText("Close")) }
            }
            when (item.kind) {
                RichItemKind.Code -> if (!open.fullScreen) ViewerLines(FullScreenContentKind.CODE, item.source, emptyList(), item.language, checkNotNull(place), Modifier.weight(1f).testTag("workbench-code"))
                // As high as the pane under the page's own buttons.
                RichItemKind.Page -> BoxWithConstraints(Modifier.weight(1f).padding(end = 8.dp)) {
                    val high = (maxHeight - 48.dp).coerceAtLeast(320.dp)
                    Box(Modifier.verticalScroll(rememberScrollState()).testTag("workbench-page")) { RichSandbox(item.source, item.language == "mermaid", high) }
                }
                RichItemKind.Jobs -> JobsPane(vm, runningHere, Modifier.weight(1f))
                RichItemKind.Pdf -> Box(Modifier.weight(1f).padding(end = 8.dp).verticalScroll(rememberScrollState()).testTag("workbench-pdf")) {
                    if (scope != null) NativeReferencePreview(vm, resolveMediaTag(item.source, scope), receivedFileName(item.source), scope, received = true)
                }
            }
        }
    }
}
