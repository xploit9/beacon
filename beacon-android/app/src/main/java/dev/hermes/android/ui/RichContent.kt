package dev.hermes.android.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.widget.ImageView
import com.caverock.androidsvg.SVG
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.WrapText
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.ExternalVideoPreviewRequired
import dev.hermes.android.data.NativeMediaBytes
import dev.hermes.android.data.externalMediaBytes
import dev.hermes.android.data.openInBeaconTab
import dev.hermes.android.phone.isolateBidi

import androidx.compose.ui.platform.LocalUriHandler
import kotlinx.coroutines.*
import org.commonmark.ext.gfm.tables.*
import org.commonmark.node.*
import org.json.JSONObject
import ru.noties.jlatexmath.JLatexMathDrawable
import org.scilab.forge.jlatexmath.BeaconMathDefinitions

import java.io.File
import java.nio.ByteBuffer
import okhttp3.HttpUrl.Companion.toHttpUrl

/** The link ink a bubble's Markdown takes where its own text ink is not the accent, so a link never sits gold on gold. */
internal val LocalMarkdownLinkInk = staticCompositionLocalOf<Color?> { null }
/** Only a finished assistant reply turns entity destinations into dial/mail/map/calendar intents. */
internal val LocalFinishedReply = staticCompositionLocalOf { false }

/**
 * What a person, the assistant or Hermes wrote reads in its own direction: the first strong character decides, so English inside the Arabic interface
 * keeps its punctuation on the right side ("Call me now." not ".Call me now"). The interface's own labels keep the layout direction.
 */
internal fun androidx.compose.ui.text.TextStyle.contentDirection(): androidx.compose.ui.text.TextStyle = copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content)
/** The side [words] begin on by the same rule, or [otherwise] when no character of theirs is strong. */
internal fun sideOf(words: CharSequence, otherwise: androidx.compose.ui.unit.LayoutDirection): androidx.compose.ui.unit.LayoutDirection {
    val first = if (otherwise == androidx.compose.ui.unit.LayoutDirection.Rtl) android.text.TextDirectionHeuristics.FIRSTSTRONG_RTL else android.text.TextDirectionHeuristics.FIRSTSTRONG_LTR
    return if (first.isRtl(words, 0, words.length)) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
}

/** What a preview says when it cannot be shown: one plain line, never the exception's own words. */
private const val PREVIEW_FAILED = "Can't show this preview."
private const val PREVIEW_OTHER_PROFILE = "Switch to the profile this came from to see it."
private const val PREVIEW_TOO_LARGE = "This file is too large to open here."
/** Lines a rendered paragraph may take before it ends in an ellipsis; unbounded unless a card (a folded Memory note) asks for fewer. */
internal val LocalMarkdownMaxLines = compositionLocalOf { Int.MAX_VALUE }
/** Told when a paragraph was cut by [LocalMarkdownMaxLines], so the card can offer to open it. */
internal val LocalMarkdownCut = compositionLocalOf<() -> Unit> { {} }
/**
 * How a MEDIA: tag in this text shows. [Cards]: a stored reply, the file Hermes delivered. [Names]: a reply still arriving, whose last tag may
 * be half a path, so a tag is only its file's name (no card, nothing fetched) until the reply is stored. [Typed]: the owner's own message,
 * kept as typed. Names unless a surface says otherwise: only a stored chat reply opts in to cards, so text that streams elsewhere, reasoning
 * and side answers never fetch a half-written path.
 */
internal enum class FileTags { Cards, Names, Typed }
internal val LocalFileTags = compositionLocalOf { FileTags.Names }
/** The message whose text is shown (a stored reply's id), so a file card asks Hermes once per message rather than once per file. */
internal val LocalMessageKey = compositionLocalOf<String?> { null }
/** The widest a reply's prose runs: a reply holding a table may be wider, its words stay this wide. */
internal val ReadableWidth = 560.dp
/** The widest a reply holding a table may be in a transcript [width] wide: the row inside the list's 12 dp edges, at most 840 dp (an unfolded
 * phone or a tablet keeps a bubble, not a page), never narrower than an ordinary bubble ([bubbleMax]). */
internal fun tableBubbleMax(width: androidx.compose.ui.unit.Dp, bubbleMax: androidx.compose.ui.unit.Dp): androidx.compose.ui.unit.Dp =
    (width - 24.dp).coerceAtMost(840.dp).coerceAtLeast(bubbleMax)

/** The pictures and files under a paragraph: images always; MEDIA: tags only as cards of a stored reply. */
internal fun mediaUnder(node: Node, tags: FileTags): List<Node> =
    node.descendants().filter { it is org.commonmark.node.Image || it is NativeMediaNode && (tags == FileTags.Cards || !it.mediaTag) }.toList()
/** Whether a paragraph shows its own text: one that only delivers files shows just its cards. */
internal fun showsParagraphText(node: Node, tags: FileTags): Boolean = tags != FileTags.Cards || !deliversOnlyFiles(node)

/** The newest input's result. Work that started is finished and shown: cancelled by each new piece, a reply that grows faster than one parse stands still. */
@Composable internal fun <K, V> newestResult(input: K, first: V, vararg restart: Any?, work: suspend (K) -> V): State<V> {
    // Not snapshotFlow: every reply on screen would then wake for every scroll frame.
    val inputs = remember(*restart) { kotlinx.coroutines.channels.Channel<K>(kotlinx.coroutines.channels.Channel.CONFLATED) }
    LaunchedEffect(inputs, input) { inputs.send(input) }
    return produceState(first, inputs) { for (next in inputs) value = work(next) }
}

@Composable fun Markdown(source: String, vm: BeaconViewModel, origin: Scope? = vm.authenticatedScope(), snapshots: Map<String, String> = emptyMap(), documentKey: String = "", interactive: Boolean = true, finishedReply: Boolean = false, replyDate: java.time.LocalDate? = null, until: String = "", announce: Boolean = false) {
    val checklist = checklistReading(vm, origin, documentKey, source, interactive)
    // The chats a text names are drawn as links with their titles, written with the parse and off this thread. Only a row that is new here finds
    // them at once: with its parse in the cache it stands at full height on its first frame.
    val linked = sessionsLinked(source, vm, origin, documentKey)
    val scopeKey = origin?.key ?: vm.client?.scope?.key.orEmpty()
    // A reply's own day is part of the parse: the same words written last week and today resolve their weekdays differently.
    fun cacheKey(text: String, finishedReply: Boolean) = if (finishedReply) "\u0000finished" + (replyDate?.let { "@$it" } ?: "") + ":$text" else text
    val replyContext = androidx.compose.ui.platform.LocalContext.current.applicationContext
    // A row that scrolls back in finds its parse in the cache and draws at full height on its first frame. A finished reply whose links are
    // not ready yet starts from its prepared plain parse: its words never wait for the phone's text classifier.
    val first = remember {
        val text = linked?.invoke() ?: source
        (MediaCache.markdown.get(cacheKey(text, finishedReply)) ?: MediaCache.markdown.get(text) ?: linked?.let { parseNativeMarkdown(text) }
            // A reply being written has grown while its row was away: it stands with the words it had, not empty.
            ?: if (finishedReply || documentKey.isNotEmpty()) null else MediaCache.markdown.beginningOf(text))?.let { PreparedContent(scopeKey, source, it) }
    }
    val parsed by newestResult(Triple(source, linked, finishedReply), first, scopeKey, replyDate) { (source, linked, finishedReply) ->
        val text = linked?.let { withContext(Dispatchers.Default) { it() } } ?: source
        val node = MediaCache.markdown.get(cacheKey(text, finishedReply)) ?: withContext(Dispatchers.Default) {
            if (finishedReply) {
                val zone = java.time.ZoneId.systemDefault()
                val today = replyDate ?: java.time.LocalDate.now(zone)
                parseFinishedReplyMarkdown(text) { literal -> cachedClassifiedMessageLinks(replyContext, ReplyMessageLinksCacheKey(literal, zone, today)) }
            } else parseNativeMarkdown(text)
        }.also { MediaCache.markdown.put(cacheKey(text, finishedReply), it) }
        PreparedContent(scopeKey, source, node)
    }
    // Retain the same message's rendered prefix while streaming text is parsed; avoid a zero-height frame.
    val document = parsed?.forGrowingText(scopeKey, source)
    val region = if (announce) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier
    if (document == null && until.isNotEmpty()) return BubbleWords(AnnotatedString(until), region)
    CompositionLocalProvider(LocalChecklist provides checklist, LocalFinishedReply provides finishedReply) { SelectionContainer { Column(Modifier.fillMaxWidth().then(region), verticalArrangement = Arrangement.spacedBy(12.dp)) { document?.children()?.let { blocks ->
        // Only a document holding a table runs wider than a bubble: its table may use the whole (capped) width, its prose keeps a line length
        // people can read on a wide screen. Everything else renders as before.
        val wide = blocks.any { it is TableBlock || tableText(it)?.let(::holdsTableText) == true }
        blocks.forEach { block -> PartOfBubble(last = block === blocks.last(), block) { if (!wide || block is TableBlock) MarkdownBlock(block, vm, origin, snapshots) else Box(Modifier.widthIn(max = ReadableWidth)) { MarkdownBlock(block, vm, origin, snapshots) } } }
    } } } }
}
/** Only the last words, straight in the bubble or in its closing list, may share their line with the time. */
@Composable private fun PartOfBubble(last: Boolean, block: Node, content: @Composable () -> Unit) = CompositionLocalProvider(
    LocalEndsBubble provides (last && LocalEndsBubble.current && (block is org.commonmark.node.Paragraph || block is Heading || block is ListBlock)), content = content)
/** What a fence is drawn as. One still being written is plain code: as a page it would be built anew at each step. */
internal fun fenceKind(block: FencedCodeBlock): String = if (block.closingFenceLength == null) "" else block.info.trim().substringBefore(' ').lowercase()
@Composable private fun MarkdownBlock(block: Node, vm: BeaconViewModel, origin: Scope?, snapshots: Map<String, String>) {
    when (block) {
        is Heading -> RichInline(block, vm, origin, snapshots, when (block.level) { 1 -> MaterialTheme.typography.headlineMedium; 2 -> MaterialTheme.typography.headlineSmall; else -> MaterialTheme.typography.titleLarge })
        is org.commonmark.node.Paragraph -> tableText(block)?.let(::tableRowsFromText)?.let { rows ->
            // A table a reply wrote with aligned spaces, or with pipes but no delimiter row, still shows as a table (D21).
            NativeTable(rows, vm = vm)
        } ?: RichInline(block, vm, origin, snapshots)
        is FencedCodeBlock -> when(fenceKind(block)) {
            "mermaid" -> RichSandbox(block.literal, diagram=true)
            "html" -> RichSandbox(block.literal)
            "svg" -> SvgPreview(remember(block.literal) { block.literal.toByteArray(Charsets.UTF_8) },uiText("Inline SVG"),origin?.key.orEmpty())
            else -> CodeBlock(block.info,block.literal,vm)
        }
        is IndentedCodeBlock -> CodeBlock("", block.literal, vm)
        is BlockQuote -> Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = androidx.compose.foundation.shape.RoundedCornerShape(BeaconCorners.Field)) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { calloutLabel(block)?.let { Text(it, color=MaterialTheme.colorScheme.primary, style=MaterialTheme.typography.titleSmall) }; block.children().forEach { MarkdownBlock(it, vm, origin, snapshots) } } }
        is BulletList, is OrderedList -> {
            val reading = LocalChecklist.current
            val outside = androidx.compose.ui.platform.LocalLayoutDirection.current
            val entries = remember(block, outside) { block.children().map {
                val words = it.plain()
                Triple(it, checklistItem(it, words), sideOf(words, outside))
            } }
            val tasks = entries.mapNotNull { it.second }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if(tasks.isNotEmpty()) { val done=tasks.count { reading.values[it.key] ?: it.checked }; Text(uiText("{0}/{1} done").replace("{0}","$done").replace("{1}","${tasks.size}"), style=MaterialTheme.typography.labelMedium); BeaconThread(done.toFloat()/tasks.size, Modifier.fillMaxWidth(), kind = BeaconMeterKind.Progress) }
                // The bullet, number or box stands where its item's words begin; what is inside the item keeps the interface's direction.
                entries.forEachIndexed { i,(item,task,side) ->
                    CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides side) { Row(verticalAlignment=androidx.compose.ui.Alignment.Top) {
                        if(task != null) Checkbox(checked=reading.values[task.key] ?: task.checked, onCheckedChange={ reading.toggle(task.key to it) }, enabled=reading.ready, modifier=Modifier.semantics { contentDescription=task.label })
                        else Text(if(block is OrderedList) "${block.startNumber+i}. " else "• ", color=LocalMarkdownLinkInk.current ?: MaterialTheme.colorScheme.primary)
                        CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides outside) { Column(Modifier.weight(1f)) {
                            item.children().forEach { child ->
                                PartOfBubble(last = child === block.lastChild.lastChild, child) { MarkdownBlock(child,vm,origin,snapshots) }
                            }
                        } }
                    } }
                }
            }
        }
        is ThematicBreak -> HorizontalDivider()
        is TableBlock -> {
            val cells=block.children().flatMap { if(it is TableHead || it is TableBody) it.children() else listOf(it) }.filterIsInstance<TableRow>().map { it.children() }
            NativeTable(cells.map { row -> row.map { it.plain() } }, vm = vm) { row,column ->
                cells[row].getOrNull(column)?.let { cell -> RichInline(cell,vm,origin,snapshots,MaterialTheme.typography.bodyMedium.copy(textAlign=when((cell as? TableCell)?.alignment?.name) { "CENTER" -> TextAlign.Center; "RIGHT" -> TextAlign.Right; else -> TextAlign.Start })) }
            }
        }
        is HtmlBlock -> if(block.literal.trimStart().startsWith("<svg", ignoreCase=true)) SvgPreview(remember(block.literal) { block.literal.toByteArray(Charsets.UTF_8) }, uiText("Inline SVG"), origin?.key.orEmpty()) else RichSandbox(block.literal)
        else -> block.plain().takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodyLarge.contentDirection()) }
    }
}
private val calloutPrefix = Regex("^\\[![A-Za-z]+\\]\\s*")
@Composable private fun RichInline(node: Node, vm: BeaconViewModel, origin: Scope?, snapshots: Map<String, String>, style: TextStyle = MaterialTheme.typography.bodyLarge) {
    // Idea 83: a web link opens inside Beacon, in Beacon's colours, so Back returns to the same place in the chat.
    val context = androidx.compose.ui.platform.LocalContext.current
    // Which link is open, saved for an unfold: the link itself can hold a whole picture, and its place moves when dates and names become links too.
    var openLink by rememberSaveable(origin?.key) { mutableStateOf<Int?>(null) }
    val links = { node.descendants().filterIsInstance<org.commonmark.node.Link>() }
    val needsConversation = uiText("Open this from its chat.")
    val attachmentLabel = uiText("Attachment")
    val linkFailed = uiText("This link could not be opened")
    val fileTags = LocalFileTags.current
    val finishedReply = LocalFinishedReply.current
    if (showsParagraphText(node, fileTags)) MathParagraph(node, origin?.key ?: vm.client?.scope?.key.orEmpty(), style, fileTags != FileTags.Typed) { destination ->
        // A link naming a file on the Hermes computer by its path opens that file's card, as Hermes' desktop does (markdown-text.tsx
        // MarkdownLink); Hermes' own file links (/api/file/raw) keep their viewer.
        val named = sessionLink(destination)
        val entity = if (finishedReply) messageLinkTargetForDestination(destination) else null
        if (named != null) vm.openSessionLink(named)
        else if (entity != null) { if (!startMessageLink(context, entity)) vm.notice(linkFailed) }
        else if (origin == null) android.net.Uri.parse(destination).let { uri ->
            // A bot room has no chat behind it: a web link opens all the same, anything else still says where it can.
            if (uri.scheme?.lowercase() in setOf("http", "https")) runCatching { openInBeaconTab(context, uri) }.onFailure { vm.notice(linkFailed) }
            else vm.notice(needsConversation)
        } else tappedLink(destination, origin, snapshots).let { (reference) -> when (reference) {
            is NativeReference.Conversation, is NativeReference.Workspace -> vm.followNativeReference(reference, origin)
            is NativeReference.LocalMedia, is NativeReference.DataImage -> openLink = destination.hashCode()
            is NativeReference.ExternalLink -> runCatching { openInBeaconTab(context, android.net.Uri.parse(reference.url)) }.onFailure { vm.notice(linkFailed) }
            is NativeReference.Unsupported -> vm.notice(linkFailed)
            else -> Unit
        } }
    }
    mediaUnder(node, fileTags).forEachIndexed { index, media ->
        val reference = if (media is org.commonmark.node.Image) media.destination else (media as NativeMediaNode).reference
        // Not by the node: each word of a reply being written parses new ones, and a download would start again and an opened picture close.
        key(index, reference, origin?.key) {
            val label = if (media is org.commonmark.node.Image) media.plain().ifBlank { media.title?.takeIf(String::isNotBlank) ?: reference } else (media as NativeMediaNode).source
            if (origin != null) {
                val delivered = media is NativeMediaNode && media.mediaTag
                val resolved = if (delivered) resolveMediaTag(reference, origin, snapshots) else resolveNativeReference(reference, origin, snapshots)
                // A file Hermes delivered is a card: name, type, size, Open, Save, Share (a picture also shows inline).
                if (delivered && resolved is NativeReference.LocalMedia) ReceivedFileCard(vm, resolved, origin)
                else if (resolved is NativeReference.ExternalMedia && mediaKindOf(resolved.url.encodedPath) == MediaKind.Video) {
                    InlineChatVideo(vm, origin, resolved, resolved.url.pathSegments.last().ifBlank { uiText("Video") }, fetchPoster = false)
                }
                else if (resolved is NativeReference.ExternalMedia && externalMediaNeedsTap(resolved, origin.origin.toHttpUrl())) {
                    var loadExternalImage by remember { mutableStateOf(false) }
                    if (loadExternalImage) NativeReferencePreview(vm, resolved, label, origin)
                    else OutlinedButton(onClick = { loadExternalImage = true }) { Text(uiText(if (media is org.commonmark.node.Image) "Load image from" else "Load media from") + " " + resolved.url.host) }
                } else NativeReferencePreview(vm, resolved, label, origin)
            } else Text(uiText("Open this from its chat."), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (fileTags == FileTags.Cards && origin != null) {
        val videoLinks = remember(node) { node.descendants().filterIsInstance<org.commonmark.node.Link>().distinctBy { it.destination }.toList() }
        videoLinks.forEach { link ->
            key(origin.key, link.destination) {
                val id = youtubeVideoId(link.destination)
                if (id != null) {
                    YouTubeVideoCard(id, link.plain().takeUnless { it == link.destination }.orEmpty())
                } else {
                    val source = resolveNativeReference(link.destination, origin, snapshots)
                    val filename = referenceFilename(source, "")
                    if ((source is NativeReference.LocalMedia || source is NativeReference.ExternalMedia) &&
                        mediaKindOf(filename) == MediaKind.Video
                    ) {
                        InlineChatVideo(vm, origin, source, receivedFileName(filename), fetchPoster = source is NativeReference.LocalMedia)
                    }
                }
            }
        }
    }
    if (openLink != null && origin != null) links().firstOrNull { it.destination.hashCode() == openLink }?.let { link ->
        val (reference, card) = tappedLink(link.destination, origin, snapshots)
        val label = link.plain().ifBlank { attachmentLabel }
        AlertDialog(onDismissRequest = { openLink = null }, title = { Text(label.take(160)) }, text = { Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) { if (card && reference is NativeReference.LocalMedia) ReceivedFileCard(vm, reference, origin) else NativeReferencePreview(vm, reference, label, origin) } }, confirmButton = { TextButton(onClick = { openLink = null }) { Text(uiText("Close")) } }) }
}
@Composable private fun MathParagraph(node: Node, scopeKey: String, style: TextStyle = MaterialTheme.typography.bodyLarge, fileNames: Boolean = true, onLink: (String) -> Unit) {
    val math = remember(node) { node.descendants().filterIsInstance<MathNode>().take(64).toList() }
    val density = LocalDensity.current
    val sizePx = with(density) { style.fontSize.toPx() }
    val primary = MaterialTheme.colorScheme.primary
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val contentKey = Triple(math.map { it.expression }, sizePx, color)
    val rendered by produceState<PreparedContent<List<Bitmap?>>?>(null, scopeKey, contentKey) {
        value = null
        val output = withContext(Dispatchers.Default) { val budget = MathBitmapBudget(); math.map { formula ->
            runCatching {
                require(formula.expression.length <= 4096)
                BeaconMathDefinitions.render {
                    val drawable = JLatexMathDrawable.builder(formula.expression).textSize(sizePx).color(color).padding(2).build()
                    require(budget.reserve(drawable.intrinsicWidth, drawable.intrinsicHeight)) { "Math preview exceeds the paragraph pixel budget" }
                    Bitmap.createBitmap(drawable.intrinsicWidth, drawable.intrinsicHeight, Bitmap.Config.ARGB_8888).also { bitmap -> drawable.setBounds(0, 0, bitmap.width, bitmap.height); drawable.draw(android.graphics.Canvas(bitmap)) }
                }
            }.getOrNull()
        } }
        value = PreparedContent(scopeKey, contentKey, output)
    }
    val bitmaps = rendered?.forContext(scopeKey, contentKey).orEmpty()
    val ids = math.mapIndexedNotNull { i, formula -> if (bitmaps.getOrNull(i) != null) formula to "math:$i" else null }.toMap()
    val inline = math.indices.mapNotNull { i -> bitmaps.getOrNull(i)?.let { bitmap ->
        "math:$i" to InlineTextContent(Placeholder(with(density) { bitmap.width.toSp() }, with(density) { bitmap.height.toSp() }, PlaceholderVerticalAlign.Center)) { Image(bitmap.asImageBitmap(), math[i].source) }
    } }.toMap()
    val annotated = inlineAnnotations(node, primary, ids, onLink, MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), fileNames, link = LocalMarkdownLinkInk.current ?: primary)
    val prefix = when {
        node !is org.commonmark.node.Paragraph -> 0
        checklistChecked(node.parent) != null -> 4
        node.parent is BlockQuote && node === node.parent.firstChild && calloutLabel(node.parent as BlockQuote) != null ->
            calloutPrefix.find(annotated.text)?.value?.length ?: 0
        else -> 0
    }
    val maxLines = LocalMarkdownMaxLines.current
    val cut = LocalMarkdownCut.current
    val last = remember { LastLine() }
    Text(if(prefix > 0 && annotated.length >= prefix) annotated.subSequence(prefix,annotated.length) else annotated, inlineContent = inline, style = style.contentDirection(), modifier = Modifier.keepsReadingLine(last).then(if (LocalEndsBubble.current) last.modifier else Modifier).fillMaxWidth(),
        maxLines = maxLines, overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis, onTextLayout = { last.words = it; if (it.hasVisualOverflow) cut() })
}
private fun richCopyFailureText(error: Throwable): String {
    android.util.Log.w("Beacon", "Copying rich content failed (${error.javaClass.simpleName})")
    return "Couldn't copy all of it. Select part of the text and copy that."
}

/** A block nothing in is selected while a hold on it drags it or opens its message's menu; [BlockWords], its own words, are selectable everywhere else. */
@Composable private fun HeldBlock(content: @Composable () -> Unit) = if (heldByMessage()) DisableSelection(content) else content()
@Composable private fun BlockWords(content: @Composable () -> Unit) = if (heldByMessage()) DisableSelection(content) else SelectionContainer(content = content)
@Composable internal fun CopyCodeButton(source: String, vm: BeaconViewModel?, onFailure: (String) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val copied = uiText("Copied")
    IconButton(onClick={ runCatching { ensureClipboardFits(source); writeClipboardText(context, "Code", source) }.onSuccess { if (copyNoticeNeeded()) vm?.notice(copied) }.onFailure { onFailure(richCopyFailureText(it)) } }) { Icon(Icons.Rounded.ContentCopy,uiText("Copy code")) }
}
internal data class CodeColours(val word: Color, val comment: Color, val added: Color, val removed: Color)
@Composable internal fun codeColours() = with(MaterialTheme.colorScheme) { CodeColours(primary, onSurfaceVariant, if(background.luminance() < .5f) Color(0xFF81C995) else Color(0xFF206A3B), error) }
private val CodeWords = Regex("(?m)(#[^\n]*|//[^\n]*|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|\\b(?:fun|val|var|class|def|return|if|else|import|from|for|while|const|let|async|await|public|private|true|false|null|None|SELECT|FROM|WHERE)\\b)")
/** Code in its colours, the same wherever it stands. Slow for a long text: never on the main thread. */
internal fun colouredCode(text: String, language: String, colours: CodeColours): AnnotatedString = buildAnnotatedString {
    append(text)
    if(language.trim().lowercase() in listOf("diff","patch")) { var offset=0; text.lineSequence().forEach { line -> if(line.startsWith("+") || line.startsWith("-")) addStyle(SpanStyle(color=if(line.startsWith("+")) colours.added else colours.removed),offset,offset+line.length); offset+=line.length+1 } }
    CodeWords.findAll(text).forEach { match -> addStyle(SpanStyle(color = if (match.value.startsWith('#') || match.value.startsWith("//")) colours.comment else colours.word), match.range.first, match.range.last + 1) }
}
/** Only for code that runs past its edge. */
@Composable internal fun WrapButton(side: ScrollState, wrap: Boolean, onWrap: (Boolean) -> Unit) {
    if(wrap || side.maxValue in 1 until Int.MAX_VALUE) IconButton(onClick={ onWrap(!wrap) }) { Icon(Icons.AutoMirrored.Rounded.WrapText,uiText(if(wrap) "No wrap" else "Wrap"),tint=if(wrap) MaterialTheme.colorScheme.primary else LocalContentColor.current) }
}
/** A bubble shows this many lines of its code; more are one tap away. */
internal const val CutCodeLines = 18
/** [vm], when given, lets a copy say "Copied". */
@Composable fun CodeBlock(language: String, source: String, vm: BeaconViewModel? = null, labelled: Boolean = true) {
    var expanded by rememberSaveable(source.take(100), language) { mutableStateOf(false) }
    var wrap by rememberSaveable(language) { mutableStateOf(false) }
    var copyError by remember(source) { mutableStateOf("") }
    // Unset until the first layout; the Wrap button appears only for a block that really runs past the edge.
    val sideScroll = rememberScrollState()
    val lineCount=remember(source) { source.count { it == '\n' } + 1 }
    val shown = if(expanded) source.take(256_000) else source.lineSequence().take(CutCodeLines).joinToString("\n").take(256_000)
    val colours = codeColours()
    val settings = LocalBeaconSettings.current
    val structured by produceState<Any?>(null, source, language) { value = withContext(Dispatchers.Default) { runCatching { if (source.length > 256_000) null else if (language.lowercase().startsWith("jsonl")) org.json.JSONArray(source.lineSequence().filter(String::isNotBlank).take(200).map { org.json.JSONTokener(it).nextValue() }) else org.json.JSONTokener(source).nextValue() }.getOrNull()?.takeIf { it is JSONObject || it is org.json.JSONArray } } }
    var treeChoice by rememberSaveable(language) { mutableStateOf<Boolean?>(null) }
    val tree = treeChoice ?: structuredTreeDefault(structured != null, settings.string("structured_code_default_view", "auto"), lineCount, settings.optInt("structured_code_auto_tree_lines", 12))
    val code by produceState(AnnotatedString(shown), shown, language, colours) { value = withContext(Dispatchers.Default) { colouredCode(shown.trimEnd(), language, colours) } }
    val dragLabel = uiText("Code")
    val dragSource = Modifier.chatDragSource(
        enabled = LocalWideDragDrop.current,
        menuAction = false,
        export = { ChatDragExport(codeDragName(language), dragLabel, source.toByteArray(Charsets.UTF_8)) },
    )
    HeldBlock {
        Surface(modifier = dragSource, color = MaterialTheme.colorScheme.surfaceContainer, shape = androidx.compose.foundation.shape.RoundedCornerShape(BeaconCorners.Card)) {
            Column(Modifier.fillMaxWidth()) {
                val showingTree = tree && structured != null
                Row(Modifier.padding(start=12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                    Text(if (labelled) language.ifBlank { uiText("Code") } else "",Modifier.weight(1f),style=MaterialTheme.typography.labelMedium)
                    if(!showingTree) WrapButton(sideScroll,wrap) { wrap=it }
                    if(structured != null) IconButton(onClick={ treeChoice=!tree }) { Icon(if(tree) Icons.Rounded.Code else Icons.Rounded.AccountTree,uiText(if(tree) "Source" else "Tree")) }
                    FullScreenContentButton(FullScreenContentKind.CODE, source = source, language = language)
                    CopyCodeButton(source, vm) { copyError=it }
                }
                if(copyError.isNotBlank()) Text(uiText(copyError),Modifier.padding(horizontal=12.dp),color=MaterialTheme.colorScheme.error)
                // Code reads left to right in every language, so a long line is also scrolled from its beginning at the left. A text file begins where its own words do.
                CompositionLocalProvider(LocalLayoutDirection provides fileBlockDirection(language, shown)) {
                    if(showingTree) Column(Modifier.fillMaxWidth().padding(12.dp)) { structured?.let { JsonTree(it) } }
                    else Box(Modifier.fillMaxWidth()) { BlockWords { Text(code,(if(wrap) Modifier.fillMaxWidth() else Modifier.horizontalScroll(sideScroll)).padding(16.dp),fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodyMedium.fileDirection(language)) } }
                }
                if(lineCount>CutCodeLines) TextButton(onClick={ expanded=!expanded }) { Text(if(expanded) uiText("Collapse code") else "${uiText("Show all lines")} ($lineCount)") }
                if(source.length>256_000) Text(uiText("Only the start of this code is shown"),Modifier.padding(12.dp),style=MaterialTheme.typography.labelSmall)
            }
        }
    }
}

internal fun tableFadeEdges(forward: Boolean, backward: Boolean, rtl: Boolean): Pair<Boolean, Boolean> =
    if (rtl) forward to backward else backward to forward

/** A table wider than the bubble fades at the side that has more columns, so it reads as scrollable. */
internal fun Modifier.scrollEdgeFade(state: androidx.compose.foundation.ScrollState): Modifier =
    graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val fade = 40.dp.toPx().coerceAtMost(size.width / 4)
        val (left, right) = tableFadeEdges(state.canScrollForward, state.canScrollBackward, layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl)
        if (right) drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - fade, endX = size.width),
            topLeft = androidx.compose.ui.geometry.Offset(size.width - fade, 0f), size = androidx.compose.ui.geometry.Size(fade, size.height), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
        if (left) drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = fade),
            size = androidx.compose.ui.geometry.Size(fade, size.height), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
    }
/** Column widths in dp, measured, so amounts and dates stay on one line at any font size; very long lines just take the widest column. */
@Composable internal fun rememberTableColumns(rows: List<List<String>>, style: androidx.compose.ui.text.TextStyle): List<Int> {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    return remember(rows, style, density) { tableColumnWidths(rows) { line -> if (line.length > 80) 1000 else with(density) { measurer.measure(line, style, softWrap = false, maxLines = 1).size.width.toDp().value.toInt() + 4 } } }
}
/** [vm], when given, lets a copy say "Copied". */
@Composable fun NativeTable(rows: List<List<String>>, vm: BeaconViewModel? = null, cellContent: (@Composable (Int,Int) -> Unit)? = null) {
    if(rows.isEmpty()) return
    val context=androidx.compose.ui.platform.LocalContext.current
    val copied=uiText("Copied")
    val rowLabel=uiText("Row")
    val density=LocalDensity.current
    val fonts=LocalFontFamilyResolver.current
    val cellStyle=MaterialTheme.typography.bodyMedium.copy(fontWeight=FontWeight.SemiBold)
    val widths=rememberTableColumns(rows,cellStyle)
    var column by remember(rows) { mutableStateOf<Int?>(null) }
    var descending by remember(rows) { mutableStateOf(false) }
    val order=remember(rows,column,descending) { tableRowOrder(rows,column,descending) }
    val sorted=remember(rows,order) { order.map(rows::get) }
    var visible by remember(rows) { mutableIntStateOf(24) }
    val shown=remember(sorted,visible) { sorted.take(visible) }
    var copyError by remember(rows) { mutableStateOf("") }
    val horizontal=rememberScrollState()
    val scroller=rememberCoroutineScope()
    // The first column stands where the heading's own words begin: at the right for an Arabic table, whatever language Beacon is in.
    val side=sideOf(rows.first().joinToString(" "), LocalLayoutDirection.current)
    Column {
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Text(uiText(if(rows.size==2) "1 row" else "{0} rows").replace("{0}","${rows.size-1}"), Modifier.weight(1f), style=MaterialTheme.typography.labelSmall)
            // Wider than its bubble: say so, and move one screen of columns on a tap (the edge fade alone was missed, D20).
            if(horizontal.canScrollForward) TextButton(onClick={ scroller.launch { horizontal.animateScrollTo(horizontal.value+(horizontal.viewportSize*.8f).toInt()) } }, modifier=Modifier.testTag("table-more-columns"), contentPadding=PaddingValues(horizontal=8.dp)) {
                Text(uiText("More columns"), style=MaterialTheme.typography.labelLarge)
                CompositionLocalProvider(LocalLayoutDirection provides side) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp)) }
            }
            FullScreenContentButton(FullScreenContentKind.TABLE, rows = rows)
            IconButton(onClick={ runCatching { writeClipboardText(context, "Table", tableClipboard(sorted)) }.onSuccess { if (copyNoticeNeeded()) vm?.notice(copied) }.onFailure { copyError=richCopyFailureText(it) } }) { Icon(Icons.Rounded.ContentCopy,uiText("Copy table")) }
        }
        if(copyError.isNotBlank()) Text(uiText(copyError),color=MaterialTheme.colorScheme.error)
        CompositionLocalProvider(LocalLayoutDirection provides side) { BoxWithConstraints {
        val fitted = remember(widths, maxWidth, shown, cellStyle, density, fonts) {
            if (!constraints.hasBoundedWidth) widths
            else tableFitWidths(widths, maxWidth.value.toInt() - 2) { column, width ->
                val textWidth = with(density) { width.dp.roundToPx() - 2 * 12.dp.roundToPx() }
                shown.all { row ->
                    val cell = row.getOrNull(column).orEmpty()
                    ParagraphIntrinsics(cell, cellStyle, annotations = emptyList(), density = density, fontFamilyResolver = fonts)
                        .minIntrinsicWidth <= textWidth
                }
            }
        }
        Column(Modifier.scrollEdgeFade(horizontal).horizontalScroll(horizontal).border(1.dp,MaterialTheme.colorScheme.outlineVariant)) {
            shown.forEachIndexed { index,row ->
                Row(Modifier.background(if(index==0) MaterialTheme.colorScheme.surfaceContainerHigh else Color.Transparent)) {
                    widths.indices.forEach { col ->
                        val cell=row.getOrNull(col).orEmpty()
                        val modifier=Modifier.width(fitted[col].dp).heightIn(min=48.dp).testTag("table-cell:$index:$col")
                        if(index==0) TextButton(onClick={ if(column==col) descending=!descending else { column=col; descending=false } }, modifier=modifier) { Text(cell + if(column==col) if(descending) " ↓" else " ↑" else "", fontWeight=FontWeight.SemiBold) }
                        else Column(modifier.padding(12.dp).semantics(mergeDescendants = true) { contentDescription="${rows.first().getOrNull(col).orEmpty()}, $rowLabel $index: $cell" }) { if(cellContent != null) cellContent(order[index],col) else Text(cell,style=MaterialTheme.typography.bodyMedium) }
                    }
                }
                HorizontalDivider()
            }
        }
        } }
        if(visible<rows.size) TextButton(onClick={ visible+=24 }) { Text(uiText("Show next 24 rows")) }
    }
}
internal fun structuredTreeDefault(ready: Boolean, preference: String, lines: Int, threshold: Int): Boolean = ready && (preference == "on" || preference == "auto" && lines >= threshold)
internal fun imagePanOffset(scale: Float, offset: androidx.compose.ui.geometry.Offset, pan: androidx.compose.ui.geometry.Offset): androidx.compose.ui.geometry.Offset = if (scale <= 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
/** In a message the image is inline; a tap opens it full screen, where [fullScreen] fills the window with the same zoom. [sharper], when given, decodes the picture at full size once it is opened full screen (the inline one is decoded for its box only). */
@Composable fun ZoomImage(bitmap: Bitmap, description: String, fullScreen: Boolean = false, sharper: (suspend () -> Bitmap?)? = null) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    var viewing by rememberSaveable { mutableStateOf(false) }
    val state = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = imagePanOffset(scale, offset, pan)
    }
    val open = uiText("View full screen")
    // Unfolded, the drag source around an inline picture takes the finger, so only TalkBack's way to the menu is added there.
    val held = if (LocalWideDragDrop.current) Modifier.messageMenuAction() else Modifier.messageMenuHold()
    Column(if (fullScreen) Modifier.fillMaxSize() else Modifier) {
        Box((if (fullScreen) Modifier.weight(1f) else Modifier).fillMaxWidth().clipToBounds()) {
            Image(bitmap.asImageBitmap(), description, (if (fullScreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 440.dp).clickable(onClickLabel = open) { viewing = true }.then(held)).graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y).transformable(state, canPan = { scale > 1f }))
        }
        if (scale > 1f || offset != androidx.compose.ui.geometry.Offset.Zero) TextButton(onClick = { scale = 1f; offset = androidx.compose.ui.geometry.Offset.Zero }, colors = ButtonDefaults.textButtonColors(contentColor = if (fullScreen) Color.White else Color.Unspecified)) { Text(uiText("Reset zoom")) }
    }
    if (viewing) Dialog(onDismissRequest = { viewing = false }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = Color.Black.copy(alpha = .94f)) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                val shown by produceState(bitmap, bitmap, sharper) { value = bitmap; sharper?.invoke()?.let { value = it } }
                ZoomImage(shown, description, fullScreen = true)
                IconButton(onClick = { viewing = false }, Modifier.align(androidx.compose.ui.Alignment.TopEnd)) { Icon(Icons.Rounded.Close, uiText("Close"), tint = Color.White) }
            }
        }
    }
}
/** Whether a file sent in a message has a preview here: a picture, a PDF, audio or video Hermes can hand back. A .docx, a .zip or a file this phone cannot name on Hermes is only its chip. */
internal fun sentFileHasPreview(attachment: JSONObject, reference: NativeReference): Boolean = when (reference) {
    is NativeReference.HistoryImage, is NativeReference.DataImage, is NativeReference.ExternalMedia -> true
    is NativeReference.LocalMedia -> receivedFileMime(attachment.string("name").ifBlank { reference.path.substringAfterLast('/').substringAfterLast('\\') }, attachment.string("mime"))
        .let { it.startsWith("image/") || it.startsWith("video/") || it.startsWith("audio/") || it == "application/pdf" }
    else -> false
}

@Composable fun SecureAttachment(vm: BeaconViewModel, attachment: JSONObject, origin: Scope? = vm.authenticatedScope(), snapshots: Map<String, String> = emptyMap()) {
    var open by remember(attachment, origin?.key) { mutableStateOf(false) }
    val name = attachment.string("name", attachment.string("filename", uiText("Attachment")))
    val reference = remember(attachment, origin?.key, snapshots) { origin?.let { resolveAttachmentReference(attachment, it, snapshots) } }
    val mime = attachment.string("mime")
    val video = (reference is NativeReference.LocalMedia || reference is NativeReference.ExternalMedia) &&
        (mime.startsWith("video/") || mediaKindOf(referenceFilename(requireNotNull(reference), name)) == MediaKind.Video)
    if (video && origin != null) {
        NativeReferencePreview(vm, reference, name, origin, knownAspect(attachment.optInt("width"), attachment.optInt("height")),
            mime = mime)
        return
    }
    // A preview opens under its own card, never over it (attach-chips); a file with no preview here takes no tap, so a tap never ends in an error.
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SentFileCard(name, sentFileSize(attachment), onClick = { open = !open }.takeIf { reference != null && sentFileHasPreview(attachment, reference) })
        if (open && origin != null && reference != null) NativeReferencePreview(vm, reference, name, origin, knownAspect(attachment.optInt("width"), attachment.optInt("height")))
    }
}
@Composable fun MediaPreview(vm: BeaconViewModel, path: String, name: String = path, endpoint: String = "/api/file/raw", origin: Scope? = vm.authenticatedScope()) {
    if (origin != null) NativeReferencePreview(vm, NativeReference.LocalMedia(path, origin.session, null, endpoint), name, origin)
}
/** A cached copy of a file, but only where fetching it would be allowed: a private file needs its signed-in profile. */
private fun cachedMedia(key: MediaKey, reference: NativeReference, signedIn: Boolean): NativeMediaBytes? =
    if (reference is NativeReference.ExternalMedia || signedIn && (reference is NativeReference.LocalMedia || reference is NativeReference.HistoryImage)) MediaCache.payloads.get(key) else null
private fun referenceFilename(reference: NativeReference, name: String): String = when (reference) { is NativeReference.LocalMedia -> reference.path; is NativeReference.ExternalMedia -> reference.url.pathSegments.lastOrNull().orEmpty(); else -> name }
/**
 * [aspect] is the picture's width / height when the message says it; the placeholder reserves that shape while the file loads. [received]: a
 * file card's picture, which shows from the card's copy on this phone when there is one; every other preview reads Hermes as before.
 * [shown]: bytes already in hand, drawn as they are.
 */
@Composable internal fun NativeReferencePreview(vm: BeaconViewModel, reference: NativeReference, name: String, origin: Scope,
    aspect: Float? = null, received: Boolean = false, mime: String = "", shown: NativeMediaBytes? = null,
) {
    val filename = referenceFilename(reference, name)
    // What a file or link whose name does not say so turned out to be, once it was read.
    var detected by remember(origin, reference) { mutableStateOf<String?>(null) }
    val type = detected ?: mime
    if (reference is NativeReference.LocalMedia || reference is NativeReference.ExternalMedia) {
        val kinds = listOf(mediaKindOf(filename), mediaKindOf(name))
        if (type.startsWith("video/") || MediaKind.Video in kinds) {
            InlineChatVideo(vm, origin, reference, name, type, aspect, fetchPoster = reference is NativeReference.LocalMedia)
            return
        }
        if (type.startsWith("audio/") || MediaKind.Audio in kinds) {
            LocalAudio(vm, origin, reference)
            return
        }
    }
    val active = vm.client
    val resultClient = active.takeIf { reference is NativeReference.LocalMedia || reference is NativeReference.HistoryImage }
    val client = remember(origin.key, active) { active?.takeIf { it.scope == origin.copy(session = "") }?.detached() }
    var error by remember(reference, origin.key, resultClient) { mutableStateOf("") }
    var retry by remember(reference, origin.key, resultClient) { mutableIntStateOf(0) }
    val cacheKey = remember(origin.key, reference) { MediaKey(origin.key, reference) }
    val cached = remember(cacheKey, client != null, shown) { shown ?: cachedMedia(cacheKey, reference, client != null) }
    val loaded by produceState<PreparedContent<NativeMediaBytes>?>(cached?.let { PreparedContent(origin.key, reference, it, resultClient) }, reference, origin.key, resultClient, retry) {
        error = ""
        (shown ?: cachedMedia(cacheKey, reference, client != null))?.let { hit -> value = PreparedContent(origin.key, reference, hit, resultClient); return@produceState }
        value = null
        try { val payload = when (reference) {
            // A received file already on this phone shows from its copy, offline too.
            is NativeReference.LocalMedia -> (if (received) receivedPreviewBytes(vm, origin, reference) else null) ?: run { require(client != null) { PREVIEW_OTHER_PROFILE }; NativeMediaBytes(client.bytes(reference.endpoint, reference.query())) }
            is NativeReference.HistoryImage -> { require(client != null) { PREVIEW_OTHER_PROFILE }; client.historyImage(reference) }
            is NativeReference.DataImage -> withContext(Dispatchers.Default) { NativeMediaBytes(reference.bytes(), reference.mime) }
            is NativeReference.ExternalMedia -> externalMediaBytes(reference)
            is NativeReference.Unsupported -> kotlin.error(reference.reason)
            else -> kotlin.error("This reference opens a conversation or workspace rather than a media preview")
        }
        // A file whose name does not say so, but whose own type does, plays as a video or a recording.
        if (reference is NativeReference.LocalMedia && (payload.mime.startsWith("audio/") || payload.mime.startsWith("video/"))) throw ExternalVideoPreviewRequired(payload.mime)
        if (reference !is NativeReference.DataImage) MediaCache.payloads.put(cacheKey, payload, payload.bytes.size.toLong()); value = PreparedContent(origin.key, reference, payload, resultClient) } catch (e: Throwable) { if (e is CancellationException) throw e; if (e is ExternalVideoPreviewRequired) detected = e.mime else error = if (fileTooLarge(e) || e is ApiFailure && e.status == 413) PREVIEW_TOO_LARGE else e.message?.takeIf { it == PREVIEW_OTHER_PROFILE } ?: PREVIEW_FAILED }
    }
    if (error.isNotBlank()) { Text(uiText(error), color = MaterialTheme.colorScheme.error); if (reference !is NativeReference.Unsupported && error != PREVIEW_TOO_LARGE) TextButton(onClick = { retry++ }) { Text(uiText("Retry preview")) }; return }
    val payload = loaded?.forContext(origin.key, reference, resultClient) ?: run { MediaPlaceholder(placeholderShape(mediaKindOf(filename), aspect)); return }
    val data = payload.bytes
    val extension = when (payload.mime.lowercase(java.util.Locale.ROOT)) { "image/svg+xml" -> "svg"; "image/gif" -> "gif"; "application/pdf" -> "pdf"; else -> filename.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) }
    when {
        extension == "svg" -> SvgPreview(data, name, origin.key, aspect)
        extension == "gif" -> AnimatedPreview(data, name, !rememberNativeMotionEnabled(), origin.key, aspect)
        extension == "pdf" || data.take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-" -> PdfPreview(vm, data, origin.key, reference, aspect)
        else -> BitmapPreview(data, name, payload.mime, origin.key, reference, aspect)
    }
}
/** A picture decoded for the box it is drawn in (the column's width, at most [InlineImageMaxHeightDp] high), not for a fixed 1440 px; full screen decodes it at full size once opened. */
@Composable private fun BitmapPreview(data: ByteArray, name: String, mime: String, scopeKey: String, reference: NativeReference, aspect: Float?) {
    val imageLabel = name.ifBlank { uiText("Image") }
    // Upright the picture itself hands a hold on to its message's menu (ZoomImage).
    val dragSource = if (LocalWideDragDrop.current) Modifier.chatDragSource(enabled = data.isNotEmpty()) { ChatDragExport(imageDragName(name, mime), imageLabel, data) } else Modifier
    BoxWithConstraints(Modifier.fillMaxWidth().then(dragSource)) {
        val maxHeight = with(LocalDensity.current) { InlineImageMaxHeightDp.dp.roundToPx() }
        val width = if (constraints.hasBoundedWidth) constraints.maxWidth else 0
        val key = MediaKey(scopeKey, reference, width)
        val fullKey = MediaKey(scopeKey, reference, 0)
        val rendered by produceState<PreparedContent<DecodedBitmap>?>(MediaCache.picture(key, data)?.let { PreparedContent(scopeKey, data, DecodedBitmap(it)) }, data, scopeKey, key) {
            val hit = MediaCache.picture(key, data)
            if (hit != null) { value = PreparedContent(scopeKey, data, DecodedBitmap(hit)); return@produceState }
            value = null
            val bitmap = withContext(Dispatchers.Default) { boundedBitmap(data, width, maxHeight) }
            if (bitmap != null) MediaCache.putPicture(key, data, bitmap)
            value = PreparedContent(scopeKey, data, DecodedBitmap(bitmap))
        }
        val full = remember(data, scopeKey, key) { suspend { MediaCache.picture(fullKey, data) ?: withContext(Dispatchers.Default) { sharperBitmap(data, width, maxHeight) }?.also { MediaCache.putPicture(fullKey, data, it) } } }
        val result = rendered?.forContext(scopeKey, data)
        if (result == null) MediaPlaceholder(placeholderShape(MediaKind.Image, aspect)) else result.bitmap?.let { ZoomImage(it, name, sharper = full) } ?: SelectionContainer { Text(uiText("Can't show this file."), style = MaterialTheme.typography.bodyMedium) }
    }
}
/** The loading state of a preview, reserving the shape it will fill so nothing around it jumps when it arrives. */
@Composable internal fun MediaPlaceholder(shape: PlaceholderShape) {
    Box((if (shape.fixedHeightDp != null) Modifier.fillMaxWidth().height(shape.fixedHeightDp.dp) else Modifier.fillMaxWidth().heightIn(max = InlineImageMaxHeightDp.dp).aspectRatio(shape.aspect))
        .clip(MaterialTheme.shapes.small).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .05f)).testTag("media-placeholder"), contentAlignment = androidx.compose.ui.Alignment.Center) { GoldThread(true, Modifier.fillMaxWidth()) }
}
@Composable private fun AnimatedPreview(data: ByteArray, name: String, reducedMotion: Boolean, scopeKey: String, aspect: Float? = null) {
    val imageLabel = name.ifBlank { uiText("Image") }
    var error by remember(data, scopeKey) { mutableStateOf("") }
    val decoded by produceState<PreparedContent<Drawable>?>(null, data, scopeKey) { value = null; try { value = PreparedContent(scopeKey, data, withContext(Dispatchers.Default) { ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ -> val scale = minOf(1f, 2048f / info.size.width, 2048f / info.size.height); decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1)) } }) } catch (e: Throwable) { if (e is CancellationException) throw e; error = "Can't show this image." } }
    val drawable = decoded?.forContext(scopeKey, data)
    if (error.isNotBlank()) Text(uiText(error), color = MaterialTheme.colorScheme.error)
    else if (drawable == null) MediaPlaceholder(placeholderShape(MediaKind.Image, aspect))
    drawable?.let { image -> AndroidView(factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true; contentDescription = name } }, update = { it.contentDescription = name; if (it.drawable !== image) (it.drawable as? AnimatedImageDrawable)?.stop(); it.setImageDrawable(image); (image as? AnimatedImageDrawable)?.let { animation -> if (reducedMotion) animation.stop() else animation.start() } }, onRelease = { (it.drawable as? AnimatedImageDrawable)?.stop() }, modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 440.dp).then(Modifier.chatDragSource(enabled = LocalWideDragDrop.current && data.isNotEmpty(), export = { ChatDragExport(imageDragName(name, "image/gif"), imageLabel, data) }))) }
}
@Composable private fun SvgPreview(data: ByteArray, name: String, scopeKey: String, aspect: Float? = null) {
    var error by remember(data, scopeKey) { mutableStateOf("") }
    val rendered by produceState<PreparedContent<Bitmap>?>(null, data, scopeKey) {
        value = null
        try { val bitmap = withContext(Dispatchers.Default) {
            require(data.size <= 2 * 1024 * 1024) { "SVG exceeds the 2 MiB preview limit" }
            val source = data.toString(Charsets.UTF_8)
            require(!Regex("<!DOCTYPE|<!ENTITY|<script|<foreignObject|@import|https?://|file://", RegexOption.IGNORE_CASE).containsMatchIn(source.replace(Regex("xmlns(?::[\\w-]+)?=[\"'][^\"']*[\"']"), ""))) { "SVG external assets, scripts and entities are not permitted in a native preview" }
            SVG.setInternalEntitiesEnabled(false)
            SVG.deregisterExternalFileResolver()
            require(!Regex("(?:xlink:)?href\\s*=\\s*[\"'](?!#)", RegexOption.IGNORE_CASE).containsMatchIn(source)) { "SVG external and embedded asset references are not supported" }
            require(Regex("<[a-zA-Z]").findAll(source).take(5001).count() <= 5000) { "SVG contains too many elements for a native preview" }
            val svg = SVG.getFromString(source)
            val ratio = svg.documentAspectRatio.takeIf { it.isFinite() && it > 0 } ?: 1f
            val width = if (ratio >= 1) 1440 else (1440 * ratio).toInt().coerceAtLeast(1)
            val height = if (ratio <= 1) 1440 else (1440 / ratio).toInt().coerceAtLeast(1)
            svg.setDocumentWidth(width.toFloat()); svg.setDocumentHeight(height.toFloat())
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also { svg.renderToCanvas(android.graphics.Canvas(it)) }
        }; value = PreparedContent(scopeKey, data, bitmap) } catch (e: Throwable) { if (e is CancellationException) throw e; error = "Can't show this image." }
    }
    val bitmap = rendered?.forContext(scopeKey, data)
    if (error.isNotBlank()) { Text(uiText(error), color = MaterialTheme.colorScheme.error); Disclosure(uiText("SVG source"), data.take(2 * 1024 * 1024).toByteArray().toString(Charsets.UTF_8)) } else if (bitmap == null) MediaPlaceholder(placeholderShape(MediaKind.Image, aspect)) else {
        val imageLabel = name.ifBlank { uiText("Image") }
        val dragSource = if (LocalWideDragDrop.current) Modifier.chatDragSource(enabled = data.isNotEmpty()) { ChatDragExport(imageDragName(name, "image/svg+xml"), imageLabel, data) } else Modifier
        Box(dragSource) { ZoomImage(bitmap!!, name) }
    }
}
/** Each text takes its whole row: Android measures a text by its first letter, so one that begins with an Arabic key would come out too narrow and break. The isolate keeps a number behind such a key. */
@Composable private fun JsonTree(value: Any, label: String = "", depth: Int = 0) {
    if (depth > 12) { Text(uiText("View source for more")); return }
    if (value is JSONObject || value is org.json.JSONArray) {
        var expanded by rememberSaveable(label, depth) { mutableStateOf(depth == 0) }
        val count = if (value is JSONObject) value.length() else (value as org.json.JSONArray).length()
        TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 4.dp)) { Icon(if (expanded) Icons.Rounded.ExpandMore else Icons.AutoMirrored.Rounded.KeyboardArrowRight, null); Text("${isolateBidi(label)} ${if (value is JSONObject) "{ $count }" else "[ $count ]"}", Modifier.weight(1f), fontFamily = FontFamily.Monospace) }
        if (expanded) Column(Modifier.padding(start = 16.dp)) { if (value is JSONObject) value.keys().asSequence().take(24).forEach { key -> JsonTree(value.opt(key) ?: JSONObject.NULL, key, depth + 1) } else (0 until minOf((value as org.json.JSONArray).length(), 24)).forEach { index -> JsonTree(value.opt(index) ?: JSONObject.NULL, "[$index]", depth + 1) }; if (count > 24) Text(uiText("View source for more")) }
    } else BlockWords { Text("${label.takeIf(String::isNotBlank)?.let { isolateBidi(it) + ": " }.orEmpty()}$value", Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace) }
}
private data class DecodedBitmap(val bitmap: Bitmap?)
private data class PdfPage(val bitmap: Bitmap, val count: Int, val index: Int)
@Composable private fun PdfPreview(vm: BeaconViewModel, data: ByteArray, scopeKey: String, reference: NativeReference, aspect: Float? = null) {
    var page by rememberSaveable(scopeKey, reference) { mutableIntStateOf(0) }
    val contentKey = data to page
    var error by remember(contentKey, scopeKey) { mutableStateOf("") }
    val rendered by produceState<PreparedContent<PdfPage>?>(null, scopeKey, contentKey) {
        value = null
        try { val result = withContext(Dispatchers.IO) {
            val file = File.createTempFile("preview", ".pdf", vm.app.cacheDir)
            try { file.writeBytes(data); currentCoroutineContext().ensureActive(); ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor -> PdfRenderer(descriptor).use { renderer ->
                require(renderer.pageCount > 0) { "PDF has no pages" }
                val index = contentKey.second.coerceIn(0, renderer.pageCount - 1)
                renderer.openPage(index).use { p -> require(p.width > 0 && p.height > 0) { "PDF has an invalid page" }; val scale = minOf(1440f / p.width, 2400f / p.height, 2f); val bitmap = Bitmap.createBitmap((p.width * scale).toInt().coerceAtLeast(1), (p.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE); p.render(this, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }; PdfPage(bitmap, renderer.pageCount, index) }
            } } } finally { file.delete() }
        }; value = PreparedContent(scopeKey, contentKey, result) } catch (e: Throwable) { if (e is CancellationException) throw e; error = "Can't show this PDF." }
    }
    val result = rendered?.forContext(scopeKey, contentKey)
    // UX-121 P3-9: a page stays until the next is drawn, in a box of the first page's ratio, so paging never resizes the viewer.
    var shown by remember(scopeKey, data) { mutableStateOf<PdfPage?>(null) }
    var firstRatio by remember(scopeKey, data) { mutableStateOf<Float?>(null) }
    SideEffect { if (result != null) { shown = result; if (firstRatio == null) firstRatio = result.bitmap.width.toFloat() / result.bitmap.height } }
    val page0 = result ?: shown
    Column {
        if (error.isNotBlank()) SelectionContainer { Text(uiText(error), color = MaterialTheme.colorScheme.error) }
        else if (page0 == null) MediaPlaceholder(placeholderShape(MediaKind.Pdf, aspect))
        if (error.isBlank()) page0?.let { current ->
            Box(Modifier.fillMaxWidth().heightIn(max = 440.dp).aspectRatio(firstRatio ?: (current.bitmap.width.toFloat() / current.bitmap.height)).testTag("pdf-page-box"), contentAlignment = androidx.compose.ui.Alignment.Center) {
                ZoomImage(current.bitmap, "${uiText("PDF page")} ${current.index + 1}")
            }
            val previousLabel = uiText("Previous PDF page")
            val nextLabel = uiText("Next PDF page")
            if (current.count > 1) Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                TextButton(onClick = { page = current.index - 1 }, enabled = current.index > 0, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pdf-previous").semantics { contentDescription = previousLabel }) { Text(uiText("Previous"), style = MaterialTheme.typography.bodyLarge) }
                Text("${current.index + 1} / ${current.count}", Modifier.padding(horizontal = 8.dp).testTag("pdf-page-count"), style = MaterialTheme.typography.bodyLarge.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr))
                TextButton(onClick = { page = current.index + 1 }, enabled = current.index + 1 < current.count, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pdf-next").semantics { contentDescription = nextLabel }) { Text(uiText("Next"), style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}
/** A recording plays from its first bytes, as a video does: from the copy on this phone, else read from Hermes while it plays. Off the screen it keeps its place and nothing else. */
@Composable internal fun LocalAudio(vm: BeaconViewModel, origin: Scope, reference: NativeReference) {
    val call by vm.app.calls.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    val client = vm.client?.takeIf { it.scope == origin.copy(session = "") }
    var retry by remember(origin.key, reference) { mutableIntStateOf(0) }
    // The place outlives a retry, so a lost connection does not start a long recording over.
    var position by remember(origin.key, reference) { mutableFloatStateOf(0f) }
    var player by remember(origin.key, reference, retry) { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember(origin.key, reference, retry) { mutableStateOf(false) }
    var duration by remember(origin.key, reference, retry) { mutableIntStateOf(0) }
    var mediaError by remember(origin.key, reference, retry) { mutableStateOf("") }
    fun playbackFailed() { playing = false; mediaError = "Audio playback failed" }
    LaunchedEffect(origin.key, reference, retry, lifecycleOwner) { lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
        mediaError = ""
        var openedPlayer: MediaPlayer? = null
        var stream: VideoStream? = null
        try {
            val opened = MediaPlayer().also { openedPlayer = it }
            opened.setOnPreparedListener {
                try { duration = it.duration; if (position > 0f) it.seekTo(position.toInt()); player = it }
                catch (_: IllegalStateException) { playbackFailed() }
            }
            opened.setOnCompletionListener { playing = false; if (stream?.broken == true) playbackFailed() }
            opened.setOnErrorListener { _, _, _ -> playbackFailed(); true }
            val file = withContext(Dispatchers.IO) { ChatVideoCache.received(vm.app, origin, reference) }
            if (file == null) {
                require(client != null || reference is NativeReference.ExternalMedia) { PREVIEW_OTHER_PROFILE }
                stream = ChatVideoCache.stream(vm.app, origin, reference, client, ChatVideoCache.version(origin, videoKey(origin, reference)))
            }
            withContext(Dispatchers.IO) { if (file != null) file.inputStream().use { opened.setDataSource(it.fd) } else opened.setDataSource(requireNotNull(stream)) }
            opened.prepareAsync()
            awaitCancellation()
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { mediaError = e.message?.takeIf { it == PREVIEW_OTHER_PROFILE } ?: "Audio playback failed" }
        finally {
            player = null
            playing = false
            stream?.cancel()
            runCatching { openedPlayer?.release() }
            runCatching { stream?.close() }
        }
    } }
    LaunchedEffect(client != null) { if (client != null && mediaError == PREVIEW_OTHER_PROFILE) retry++ }
    LaunchedEffect(call.active) { if (call.active) { runCatching { player?.pause() }; playing = false } }
    LaunchedEffect(player, playing) {
        while (playing) {
            try { position = player?.currentPosition?.toFloat() ?: 0f }
            catch (_: IllegalStateException) { playbackFailed(); break }
            delay(250)
        }
    }
    Column {
        if (mediaError.isNotBlank()) {
            SelectionContainer { Text(uiText(mediaError), color = MaterialTheme.colorScheme.error) }
            TextButton(onClick = { retry++ }) { Text(uiText("Retry preview")) }
        } else if (player == null) MediaPlaceholder(placeholderShape(MediaKind.Audio))
        else {
            if (call.active) Text(uiText("End the call to play attachments."), style = MaterialTheme.typography.bodySmall)
            val place = uiText("Audio")
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) { FilledIconButton(onClick = { runCatching { if (playing) player?.pause() else player?.start(); playing = !playing }.onFailure { playbackFailed() } }, enabled = duration > 0 && !call.active) { Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, uiText(if (playing) "Pause audio" else "Play audio")) }; Slider(position, { position = it; try { player?.seekTo(it.toInt()) } catch (_: IllegalStateException) { playbackFailed() } }, valueRange = 0f..duration.coerceAtLeast(1).toFloat(), modifier = Modifier.weight(1f).semantics { contentDescription = place }, enabled = duration > 0 && !call.active, colors = beaconSliderColors()); Text("${(position / 1000).toInt()}s", style = MaterialTheme.typography.bodySmall) }
        }
    }
}

private fun bitmapBounds(data: ByteArray): Pair<Int, Int>? { val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(data, 0, data.size, bounds); return if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else bounds.outWidth to bounds.outHeight }
/** Decoded for a [targetWidth]x[targetHeight] box (0 = none: only the 1440 px cap applies). */
private fun boundedBitmap(data: ByteArray, targetWidth: Int = 0, targetHeight: Int = 0): Bitmap? { val (width, height) = bitmapBounds(data) ?: return null; return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = imageSampleSize(width, height, targetWidth, targetHeight) }) }
/** The full-size decode of a picture that was decoded smaller for its box; null when the box already got the full size. */
private fun sharperBitmap(data: ByteArray, targetWidth: Int, targetHeight: Int): Bitmap? { val (width, height) = bitmapBounds(data) ?: return null; return if (imageSampleSize(width, height, targetWidth, targetHeight) == imageSampleSize(width, height)) null else boundedBitmap(data) }
