package dev.hermes.android.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.graphics.pdf.PdfRenderer
import android.media.MediaPlayer
import android.os.ParcelFileDescriptor
import android.widget.VideoView
import android.widget.ImageView
import com.caverock.androidsvg.SVG
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.NativeMediaBytes
import dev.hermes.android.data.externalMediaBytes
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

/**
 * What a person, the assistant or Hermes wrote reads in its own direction: the first strong character decides, so English inside the Arabic interface
 * keeps its punctuation on the right side ("Call me now." not ".Call me now"). The interface's own labels keep the layout direction.
 */
internal fun androidx.compose.ui.text.TextStyle.contentDirection(): androidx.compose.ui.text.TextStyle = copy(textDirection = androidx.compose.ui.text.style.TextDirection.Content)

/** Lines a rendered paragraph may take before it ends in an ellipsis; unbounded unless a card (a folded Memory note) asks for fewer. */
/** What a preview says when it cannot be shown: one plain line, never the exception's own words. */
private const val PREVIEW_FAILED = "Can't show this preview."
private const val PREVIEW_OTHER_PROFILE = "Switch to the profile this came from to see it."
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

@Composable fun Markdown(source: String, vm: BeaconViewModel, origin: Scope? = vm.authenticatedScope(), snapshots: Map<String, String> = emptyMap(), documentKey: String = "", interactive: Boolean = true) {
    val checklist = checklistReading(vm, origin, documentKey, source, interactive)
    val scopeKey = origin?.key ?: vm.client?.scope?.key.orEmpty()
    // A row that scrolls back in finds its parse in the cache and draws at full height on its first frame.
    val parsed by produceState<PreparedContent<Node>?>(MediaCache.markdown.get(source)?.let { PreparedContent(scopeKey, source, it) }, source, scopeKey) {
        val node = MediaCache.markdown.get(source) ?: withContext(Dispatchers.Default) { parseNativeMarkdown(source) }.also { MediaCache.markdown.put(source, it) }
        value = PreparedContent(scopeKey, source, node)
    }
    // Retain the same message's rendered prefix while streaming text is parsed; avoid a zero-height frame.
    val document = parsed?.forGrowingText(scopeKey, source)
    CompositionLocalProvider(LocalChecklist provides checklist) { SelectionContainer { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) { document?.children()?.let { blocks ->
        // Only a document holding a table runs wider than a bubble: its table may use the whole (capped) width, its prose keeps a line length
        // people can read on a wide screen. Everything else renders as before.
        val wide = blocks.any { it is TableBlock || tableText(it)?.let(::holdsTableText) == true }
        blocks.forEach { block -> if (!wide || block is TableBlock) MarkdownBlock(block, vm, origin, snapshots) else Box(Modifier.widthIn(max = ReadableWidth)) { MarkdownBlock(block, vm, origin, snapshots) } }
    } } } }
}
@Composable private fun MarkdownBlock(block: Node, vm: BeaconViewModel, origin: Scope?, snapshots: Map<String, String>) {
    when (block) {
        is Heading -> RichInline(block, vm, origin, snapshots, when (block.level) { 1 -> MaterialTheme.typography.headlineMedium; 2 -> MaterialTheme.typography.headlineSmall; else -> MaterialTheme.typography.titleLarge })
        is org.commonmark.node.Paragraph -> tableText(block)?.let(::tableRowsFromText)?.let { rows ->
            // A table a reply wrote with aligned spaces, or with pipes but no delimiter row, still shows as a table (D21).
            NativeTable(rows, vm = vm)
        } ?: RichInline(block, vm, origin, snapshots)
        is FencedCodeBlock -> when(block.info.trim().substringBefore(' ').lowercase()) {
            "mermaid" -> RichSandbox(block.literal, diagram=true)
            "html" -> RichSandbox(block.literal)
            "svg" -> SvgPreview(remember(block.literal) { block.literal.toByteArray(Charsets.UTF_8) },uiText("Inline SVG"),origin?.key.orEmpty())
            else -> CodeBlock(block.info,block.literal,vm)
        }
        is IndentedCodeBlock -> CodeBlock("", block.literal, vm)
        is BlockQuote -> Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp)) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { calloutLabel(block)?.let { Text(it, color=MaterialTheme.colorScheme.primary, style=MaterialTheme.typography.titleSmall) }; block.children().forEach { MarkdownBlock(it, vm, origin, snapshots) } } }
        is BulletList, is OrderedList -> {
            val reading = LocalChecklist.current
            val entries = remember(block) { block.children().map { it to checklistItem(it) } }
            val tasks = entries.mapNotNull { it.second }
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if(tasks.isNotEmpty()) { val done=tasks.count { reading.values[it.key] ?: it.checked }; Text(uiText("{0}/{1} done").replace("{0}","$done").replace("{1}","${tasks.size}"), style=MaterialTheme.typography.labelMedium); LinearProgressIndicator(progress={ done.toFloat()/tasks.size }, modifier=Modifier.fillMaxWidth()) }
                entries.forEachIndexed { i,(item,task) ->
                    Row(verticalAlignment=androidx.compose.ui.Alignment.Top) {
                        if(task != null) Checkbox(checked=reading.values[task.key] ?: task.checked, onCheckedChange={ reading.toggle(task.key to it) }, enabled=reading.ready, modifier=Modifier.semantics { contentDescription=task.label })
                        else Text(if(block is OrderedList) "${block.startNumber+i}. " else "• ", color=MaterialTheme.colorScheme.primary)
                        Column(Modifier.weight(1f)) {
                            item.children().forEach { child ->
                                MarkdownBlock(child,vm,origin,snapshots)
                            }
                        }
                    }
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
        else -> if (block.plain().isNotBlank()) Text(block.plain(), style = MaterialTheme.typography.bodyLarge.contentDirection())
    }
}
@Composable private fun RichInline(node: Node, vm: BeaconViewModel, origin: Scope?, snapshots: Map<String, String>, style: TextStyle = MaterialTheme.typography.bodyLarge) {
    val uriHandler = LocalUriHandler.current
    var linkedMedia by remember(node, origin?.key) { mutableStateOf<Triple<NativeReference, String, Boolean>?>(null) }
    val needsConversation = uiText("Open this from its chat.")
    val attachmentLabel = uiText("Attachment")
    val linkFailed = uiText("This link could not be opened")
    val fileTags = LocalFileTags.current
    if (showsParagraphText(node, fileTags)) MathParagraph(node, origin?.key ?: vm.client?.scope?.key.orEmpty(), style, fileTags != FileTags.Typed) { destination ->
        // A link naming a file on the Hermes computer by its path opens that file's card, as Hermes' desktop does (markdown-text.tsx
        // MarkdownLink); Hermes' own file links (/api/file/raw) keep their viewer.
        if (origin == null) vm.notice(needsConversation) else tappedLink(destination, origin, snapshots).let { (reference, card) -> when (reference) {
            is NativeReference.Conversation, is NativeReference.Workspace -> vm.followNativeReference(reference, origin)
            is NativeReference.LocalMedia, is NativeReference.DataImage -> linkedMedia = Triple(reference, node.descendants().filterIsInstance<org.commonmark.node.Link>().firstOrNull { it.destination == destination }?.plain().orEmpty().ifBlank { attachmentLabel }, card)
            is NativeReference.ExternalLink -> runCatching { uriHandler.openUri(reference.url) }.onFailure { vm.notice(linkFailed) }
            is NativeReference.Unsupported -> vm.notice(linkFailed)
            else -> Unit
        } }
    }
    mediaUnder(node, fileTags).forEach { media ->
        key(media, origin?.key) {
            val reference = if (media is org.commonmark.node.Image) media.destination else (media as NativeMediaNode).reference
            val label = if (media is org.commonmark.node.Image) media.plain().ifBlank { media.title?.takeIf(String::isNotBlank) ?: reference } else (media as NativeMediaNode).source
            if (origin != null) {
                val delivered = media is NativeMediaNode && media.mediaTag
                val resolved = if (delivered) resolveMediaTag(reference, origin, snapshots) else resolveNativeReference(reference, origin, snapshots)
                // A file Hermes delivered is a card: name, type, size, Open, Save, Share (a picture also shows inline).
                if (delivered && resolved is NativeReference.LocalMedia) ReceivedFileCard(vm, resolved, origin)
                else if (resolved is NativeReference.ExternalMedia && externalMediaNeedsTap(resolved, origin.origin.toHttpUrl())) {
                    var loadExternalImage by remember { mutableStateOf(false) }
                    if (loadExternalImage) NativeReferencePreview(vm, resolved, label, origin)
                    else OutlinedButton(onClick = { loadExternalImage = true }) { Text(uiText(if (media is org.commonmark.node.Image) "Load image from" else "Load media from") + " " + resolved.url.host) }
                } else NativeReferencePreview(vm, resolved, label, origin)
            } else Text(uiText("Open this from its chat."), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    linkedMedia?.let { (reference, label, card) -> AlertDialog(onDismissRequest = { linkedMedia = null }, title = { Text(label.take(160)) }, text = { Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState())) { if (origin != null) { if (card && reference is NativeReference.LocalMedia) ReceivedFileCard(vm, reference, origin) else NativeReferencePreview(vm, reference, label, origin) } } }, confirmButton = { TextButton(onClick = { linkedMedia = null }) { Text(uiText("Close")) } }) }
}
@Composable private fun MathParagraph(node: Node, scopeKey: String, style: TextStyle = MaterialTheme.typography.bodyLarge, fileNames: Boolean = true, onLink: (String) -> Unit) {
    val math = remember(node) { node.descendants().filterIsInstance<MathNode>().take(64).toList() }
    val density = LocalDensity.current
    val sizePx = with(density) { style.fontSize.toPx() }
    val primary = MaterialTheme.colorScheme.primary
    val color = MaterialTheme.colorScheme.onSurface.toArgb()
    val contentKey = Triple(node, sizePx, color)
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
    val annotated = inlineAnnotations(node, primary, ids, onLink, MaterialTheme.colorScheme.onSurface.copy(alpha = .08f), fileNames)
    val prefix = if(node is org.commonmark.node.Paragraph && checklistItem(node.parent) != null) 4 else if(node is org.commonmark.node.Paragraph && node.parent is BlockQuote && calloutLabel(node.parent as BlockQuote) != null && node === node.parent.firstChild) Regex("^\\[![A-Za-z]+\\]\\s*").find(annotated.text)?.value?.length ?: 0 else 0
    val maxLines = LocalMarkdownMaxLines.current
    val cut = LocalMarkdownCut.current
    Text(if(prefix > 0 && annotated.length >= prefix) annotated.subSequence(prefix,annotated.length) else annotated, inlineContent = inline, style = style.contentDirection(), modifier = Modifier.fillMaxWidth(),
        maxLines = maxLines, overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis, onTextLayout = { if (it.hasVisualOverflow) cut() })
}
private fun richCopyFailureText(error: Throwable): String {
    android.util.Log.w("Beacon", "Copying rich content failed (${error.javaClass.simpleName})")
    return "Couldn't copy all of it. Select part of the text and copy that."
}

/** [vm], when given, lets a copy say "Copied". */
@Composable fun CodeBlock(language: String, source: String, vm: BeaconViewModel? = null) {
    var expanded by rememberSaveable(source.take(100), language) { mutableStateOf(false) }
    var wrap by rememberSaveable(language) { mutableStateOf(false) }
    var copyError by remember(source) { mutableStateOf("") }
    val copied = uiText("Copied")
    // Unset until the first layout; the Wrap button appears only for a block that really runs past the edge.
    val sideScroll = rememberScrollState()
    val lineCount=remember(source) { source.count { it == '\n' } + 1 }
    val shown = if(expanded) source.take(256_000) else source.lineSequence().take(18).joinToString("\n").take(256_000)
    val context = androidx.compose.ui.platform.LocalContext.current
    val accent = MaterialTheme.colorScheme.primary
    val comment = MaterialTheme.colorScheme.onSurfaceVariant
    val additions = if(MaterialTheme.colorScheme.background.luminance() < .5f) Color(0xFF81C995) else Color(0xFF206A3B)
    val removals = MaterialTheme.colorScheme.error
    val settings = LocalBeaconSettings.current
    val structured by produceState<Any?>(null, source, language) { value = withContext(Dispatchers.Default) { runCatching { if (source.length > 256_000) null else if (language.lowercase().startsWith("jsonl")) org.json.JSONArray(source.lineSequence().filter(String::isNotBlank).take(200).map { org.json.JSONTokener(it).nextValue() }) else org.json.JSONTokener(source).nextValue() }.getOrNull()?.takeIf { it is JSONObject || it is org.json.JSONArray } } }
    var treeChoice by rememberSaveable(language) { mutableStateOf<Boolean?>(null) }
    val tree = treeChoice ?: structuredTreeDefault(structured != null, settings.string("structured_code_default_view", "auto"), lineCount, settings.optInt("structured_code_auto_tree_lines", 12))
    val code by produceState(AnnotatedString(shown), shown, language, accent, comment, additions, removals) { value = withContext(Dispatchers.Default) { buildAnnotatedString { append(shown.trimEnd()); if(language.trim().lowercase() in listOf("diff","patch")) { var offset=0; shown.lineSequence().forEach { line -> if(line.startsWith("+") || line.startsWith("-")) addStyle(SpanStyle(color=if(line.startsWith("+")) additions else removals),offset,minOf(offset+line.length,length)); offset+=line.length+1 } }; Regex("(?m)(#[^\n]*|//[^\n]*|\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|\\b(?:fun|val|var|class|def|return|if|else|import|from|for|while|const|let|async|await|public|private|true|false|null|None|SELECT|FROM|WHERE)\\b)").findAll(shown).forEach { match -> if (match.range.last < length) addStyle(SpanStyle(color = if (match.value.startsWith('#') || match.value.startsWith("//")) comment else accent), match.range.first, match.range.last + 1) } } } }
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp)) {
        Column(Modifier.fillMaxWidth()) {
            val showingTree = tree && structured != null
            Row(Modifier.padding(start=12.dp),verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
                Text(language.ifBlank { uiText("Code") },Modifier.weight(1f),style=MaterialTheme.typography.labelMedium)
                if(!showingTree && (wrap || sideScroll.maxValue in 1 until Int.MAX_VALUE)) IconButton(onClick={ wrap=!wrap }) { Icon(Icons.AutoMirrored.Rounded.WrapText,uiText(if(wrap) "No wrap" else "Wrap"),tint=if(wrap) accent else LocalContentColor.current) }
                if(structured != null) IconButton(onClick={ treeChoice=!tree }) { Icon(if(tree) Icons.Rounded.Code else Icons.Rounded.AccountTree,uiText(if(tree) "Source" else "Tree")) }
                IconButton(onClick={ runCatching { ensureClipboardFits(source); (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("Code",source)) }.onSuccess { vm?.notice(copied) }.onFailure { copyError=richCopyFailureText(it) } }) { Icon(Icons.Rounded.ContentCopy,uiText("Copy code")) }
            }
            if(copyError.isNotBlank()) Text(uiText(copyError),Modifier.padding(horizontal=12.dp),color=MaterialTheme.colorScheme.error)
            if(showingTree) Column(Modifier.padding(12.dp)) { structured?.let { JsonTree(it) } }
            else SelectionContainer { Text(code,(if(wrap) Modifier.fillMaxWidth() else Modifier.horizontalScroll(sideScroll)).padding(16.dp),fontFamily=FontFamily.Monospace,style=MaterialTheme.typography.bodyMedium) }
            if(lineCount>18) TextButton(onClick={ expanded=!expanded }) { Text(if(expanded) uiText("Collapse code") else "${uiText("Show all lines")} ($lineCount)") }
            if(source.length>256_000) Text(uiText("Only the start of this code is shown"),Modifier.padding(12.dp),style=MaterialTheme.typography.labelSmall)
        }
    }
}

/** A table wider than the bubble fades at the side that has more columns, so it reads as scrollable. */
internal fun Modifier.scrollEdgeFade(state: androidx.compose.foundation.ScrollState): Modifier =
    graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }.drawWithContent {
        drawContent()
        val fade = 40.dp.toPx().coerceAtMost(size.width / 4)
        if (state.canScrollForward) drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - fade, endX = size.width),
            topLeft = androidx.compose.ui.geometry.Offset(size.width - fade, 0f), size = androidx.compose.ui.geometry.Size(fade, size.height), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
        if (state.canScrollBackward) drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = fade),
            size = androidx.compose.ui.geometry.Size(fade, size.height), blendMode = androidx.compose.ui.graphics.BlendMode.DstIn)
    }
/** [vm], when given, lets a copy say "Copied". */
@Composable fun NativeTable(rows: List<List<String>>, vm: BeaconViewModel? = null, cellContent: (@Composable (Int,Int) -> Unit)? = null) {
    if(rows.isEmpty()) return
    val context=androidx.compose.ui.platform.LocalContext.current
    val copied=uiText("Copied")
    val rowLabel=uiText("Row")
    val measurer=rememberTextMeasurer()
    val density=LocalDensity.current
    val fonts=LocalFontFamilyResolver.current
    val cellStyle=MaterialTheme.typography.bodyMedium.copy(fontWeight=FontWeight.SemiBold)
    // Measured, so amounts and dates stay on one line at any font size; very long lines just take the widest column.
    val widths=remember(rows,cellStyle,density) { tableColumnWidths(rows) { line -> if(line.length>80) 1000 else with(density) { measurer.measure(line,cellStyle,softWrap=false,maxLines=1).size.width.toDp().value.toInt()+4 } } }
    var column by remember(rows) { mutableStateOf<Int?>(null) }
    var descending by remember(rows) { mutableStateOf(false) }
    val order=remember(rows,column,descending) { tableRowOrder(rows,column,descending) }
    val sorted=remember(rows,order) { order.map(rows::get) }
    var visible by remember(rows) { mutableIntStateOf(24) }
    val shown=remember(sorted,visible) { sorted.take(visible) }
    var copyError by remember(rows) { mutableStateOf("") }
    val horizontal=rememberScrollState()
    val scroller=rememberCoroutineScope()
    Column {
        Row(verticalAlignment=androidx.compose.ui.Alignment.CenterVertically) {
            Text(uiText(if(rows.size==2) "1 row" else "{0} rows").replace("{0}","${rows.size-1}"), Modifier.weight(1f), style=MaterialTheme.typography.labelSmall)
            // Wider than its bubble: say so, and move one screen of columns on a tap (the edge fade alone was missed, D20).
            if(horizontal.canScrollForward) TextButton(onClick={ scroller.launch { horizontal.animateScrollTo(horizontal.value+(horizontal.viewportSize*.8f).toInt()) } }, modifier=Modifier.testTag("table-more-columns"), contentPadding=PaddingValues(horizontal=8.dp)) {
                Text(uiText("More columns"), style=MaterialTheme.typography.labelLarge)
                Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
            }
            IconButton(onClick={ runCatching { (context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("Table",tableClipboard(sorted))) }.onSuccess { vm?.notice(copied) }.onFailure { copyError=richCopyFailureText(it) } }) { Icon(Icons.Rounded.ContentCopy,uiText("Copy table")) }
        }
        if(copyError.isNotBlank()) Text(uiText(copyError),color=MaterialTheme.colorScheme.error)
        BoxWithConstraints {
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
                        else Column(modifier.padding(12.dp).semantics { contentDescription="${rows.first().getOrNull(col).orEmpty()}, $rowLabel $index: $cell" }) { if(cellContent != null) cellContent(order[index],col) else Text(cell,style=MaterialTheme.typography.bodyMedium) }
                    }
                }
                HorizontalDivider()
            }
        }
        }
        if(visible<rows.size) TextButton(onClick={ visible+=24 }) { Text(uiText("Show next 24 rows")) }
    }
}
internal fun structuredTreeDefault(ready: Boolean, preference: String, lines: Int, threshold: Int): Boolean = ready && (preference == "on" || preference == "auto" && lines >= threshold)
internal fun imagePanOffset(scale: Float, offset: androidx.compose.ui.geometry.Offset, pan: androidx.compose.ui.geometry.Offset): androidx.compose.ui.geometry.Offset = if (scale <= 1f) androidx.compose.ui.geometry.Offset.Zero else offset + pan
/** In a message the image is inline; a tap opens it full screen, where [fullScreen] fills the window with the same zoom. [sharper], when given, decodes the picture at full size once it is opened full screen (the inline one is decoded for its box only). */
@Composable fun ZoomImage(bitmap: Bitmap, description: String, fullScreen: Boolean = false, sharper: (suspend () -> Bitmap?)? = null) {
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    var viewing by remember(bitmap) { mutableStateOf(false) }
    val state = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = imagePanOffset(scale, offset, pan)
    }
    val open = uiText("View full screen")
    Column(if (fullScreen) Modifier.fillMaxSize() else Modifier) {
        Box((if (fullScreen) Modifier.weight(1f) else Modifier).fillMaxWidth().clipToBounds()) {
            Image(bitmap.asImageBitmap(), description, (if (fullScreen) Modifier.fillMaxSize() else Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 440.dp).clickable(onClickLabel = open) { viewing = true }).graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y).transformable(state))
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
    val size = attachment.optLong("size", -1L).takeIf { it >= 0 }?.let(::formatFileSize)
    val reference = remember(attachment, origin?.key, snapshots) { origin?.let { resolveAttachmentReference(attachment, it, snapshots) } }
    val label: @Composable RowScope.() -> Unit = {
        Icon(Icons.Rounded.AttachFile, null)
        Text(name, Modifier.padding(start = 8.dp).weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
        size?.let { Text(it, Modifier.padding(start = 8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1) }
    }
    // A preview opens under its own chip, never over it (attach-chips); a file with no preview here is a plain chip, so a tap never ends in an error.
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (reference != null && sentFileHasPreview(attachment, reference)) OutlinedButton(onClick = { open = !open }, content = label)
        else Surface(shape = ButtonDefaults.outlinedShape, color = Color.Transparent, border = ButtonDefaults.outlinedButtonBorder(), modifier = Modifier.semantics(mergeDescendants = true) {}) {
            Row(Modifier.heightIn(min = ButtonDefaults.MinHeight).padding(ButtonDefaults.ContentPadding), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, content = label)
        }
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
 */
@Composable internal fun NativeReferencePreview(vm: BeaconViewModel, reference: NativeReference, name: String, origin: Scope, aspect: Float? = null, received: Boolean = false) {
    val active = vm.client
    val resultClient = active.takeIf { reference is NativeReference.LocalMedia || reference is NativeReference.HistoryImage }
    val client = remember(origin.key, active) { active?.takeIf { it.scope == origin.copy(session = "") }?.detached() }
    var error by remember(reference, origin.key, resultClient) { mutableStateOf("") }
    var retry by remember(reference, origin.key, resultClient) { mutableIntStateOf(0) }
    val cacheKey = remember(origin.key, reference) { MediaKey(origin.key, reference) }
    val cached = remember(cacheKey, client != null) { cachedMedia(cacheKey, reference, client != null) }
    val loaded by produceState<PreparedContent<NativeMediaBytes>?>(cached?.let { PreparedContent(origin.key, reference, it, resultClient) }, reference, origin.key, resultClient, retry) {
        error = ""
        cachedMedia(cacheKey, reference, client != null)?.let { hit -> value = PreparedContent(origin.key, reference, hit, resultClient); return@produceState }
        value = null
        try { val payload = when (reference) {
            // A received file already on this phone shows from its copy, offline too.
            is NativeReference.LocalMedia -> (if (received) receivedPreviewBytes(vm, origin, reference) else null) ?: run { require(client != null) { PREVIEW_OTHER_PROFILE }; NativeMediaBytes(client.bytes(reference.endpoint, reference.query())) }
            is NativeReference.HistoryImage -> { require(client != null) { PREVIEW_OTHER_PROFILE }; client.historyImage(reference) }
            is NativeReference.DataImage -> withContext(Dispatchers.Default) { NativeMediaBytes(reference.bytes(), reference.mime) }
            is NativeReference.ExternalMedia -> externalMediaBytes(reference)
            is NativeReference.Unsupported -> kotlin.error(reference.reason)
            else -> kotlin.error("This reference opens a conversation or workspace rather than a media preview")
        }; if (reference !is NativeReference.DataImage) MediaCache.payloads.put(cacheKey, payload, payload.bytes.size.toLong()); value = PreparedContent(origin.key, reference, payload, resultClient) } catch (e: Throwable) { if (e is CancellationException) throw e; error = e.message?.takeIf { it == PREVIEW_OTHER_PROFILE } ?: PREVIEW_FAILED }
    }
    if (error.isNotBlank()) { Text(uiText(error), color = MaterialTheme.colorScheme.error); if (reference !is NativeReference.Unsupported) TextButton(onClick = { retry++ }) { Text(uiText("Retry preview")) }; return }
    val filename = referenceFilename(reference, name)
    val payload = loaded?.forContext(origin.key, reference, resultClient) ?: run { MediaPlaceholder(placeholderShape(mediaKindOf(filename), aspect)); return }
    val data = payload.bytes
    val extension = when (payload.mime.lowercase(java.util.Locale.ROOT)) { "image/svg+xml" -> "svg"; "image/gif" -> "gif"; "application/pdf" -> "pdf"; else -> filename.substringBefore('?').substringBefore('#').substringAfterLast('.', "").lowercase(java.util.Locale.ROOT) }
    when {
        extension == "svg" -> SvgPreview(data, name, origin.key, aspect)
        extension == "gif" -> AnimatedPreview(data, name, !rememberNativeMotionEnabled(), origin.key, aspect)
        extension == "pdf" || data.take(5).toByteArray().toString(Charsets.US_ASCII) == "%PDF-" -> PdfPreview(vm, data, origin.key, reference, aspect)
        payload.mime.startsWith("video/") || extension in setOf("mp4", "webm", "mkv", "mov") -> LocalMedia(vm, data, extension.ifBlank { "media" }, true, origin.key)
        payload.mime.startsWith("audio/") || extension in setOf("mp3", "wav", "m4a", "ogg", "flac", "aac") -> LocalMedia(vm, data, extension.ifBlank { "media" }, false, origin.key)
        else -> BitmapPreview(data, name, origin.key, reference, aspect)
    }
}
/** A picture decoded for the box it is drawn in (the column's width, at most [InlineImageMaxHeightDp] high), not for a fixed 1440 px; full screen decodes it at full size once opened. */
@Composable private fun BitmapPreview(data: ByteArray, name: String, scopeKey: String, reference: NativeReference, aspect: Float?) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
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
        .clip(androidx.compose.foundation.shape.RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.onSurface.copy(alpha = .05f)).testTag("media-placeholder"), contentAlignment = androidx.compose.ui.Alignment.Center) { LinearProgressIndicator() }
}
@Composable private fun AnimatedPreview(data: ByteArray, name: String, reducedMotion: Boolean, scopeKey: String, aspect: Float? = null) {
    var error by remember(data, scopeKey) { mutableStateOf("") }
    val decoded by produceState<PreparedContent<Drawable>?>(null, data, scopeKey) { value = null; try { value = PreparedContent(scopeKey, data, withContext(Dispatchers.Default) { ImageDecoder.decodeDrawable(ImageDecoder.createSource(ByteBuffer.wrap(data))) { decoder, info, _ -> val scale = minOf(1f, 2048f / info.size.width, 2048f / info.size.height); decoder.setTargetSize((info.size.width * scale).toInt().coerceAtLeast(1), (info.size.height * scale).toInt().coerceAtLeast(1)) } }) } catch (e: Throwable) { if (e is CancellationException) throw e; error = "Can't show this image." } }
    val drawable = decoded?.forContext(scopeKey, data)
    if (error.isNotBlank()) Text(uiText(error), color = MaterialTheme.colorScheme.error)
    else if (drawable == null) MediaPlaceholder(placeholderShape(MediaKind.Image, aspect))
    drawable?.let { image -> AndroidView(factory = { ImageView(it).apply { scaleType = ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true; contentDescription = name } }, update = { it.contentDescription = name; if (it.drawable !== image) (it.drawable as? AnimatedImageDrawable)?.stop(); it.setImageDrawable(image); (image as? AnimatedImageDrawable)?.let { animation -> if (reducedMotion) animation.stop() else animation.start() } }, onRelease = { (it.drawable as? AnimatedImageDrawable)?.stop() }, modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp, max = 440.dp)) }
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
    if (error.isNotBlank()) { Text(uiText(error), color = MaterialTheme.colorScheme.error); Disclosure(uiText("SVG source"), data.take(2 * 1024 * 1024).toByteArray().toString(Charsets.UTF_8)) } else if (bitmap == null) MediaPlaceholder(placeholderShape(MediaKind.Image, aspect)) else ZoomImage(bitmap!!, name)
}
@Composable private fun JsonTree(value: Any, label: String = "", depth: Int = 0) {
    if (depth > 12) { Text(uiText("View source for more")); return }
    if (value is JSONObject || value is org.json.JSONArray) {
        var expanded by rememberSaveable(label, depth) { mutableStateOf(depth == 0) }
        val count = if (value is JSONObject) value.length() else (value as org.json.JSONArray).length()
        TextButton(onClick = { expanded = !expanded }, contentPadding = PaddingValues(horizontal = 4.dp)) { Icon(if (expanded) Icons.Rounded.ExpandMore else Icons.AutoMirrored.Rounded.KeyboardArrowRight, null); Text("$label ${if (value is JSONObject) "{ $count }" else "[ $count ]"}", fontFamily = FontFamily.Monospace) }
        if (expanded) Column(Modifier.padding(start = 16.dp)) { if (value is JSONObject) value.keys().asSequence().take(24).forEach { key -> JsonTree(value.opt(key) ?: JSONObject.NULL, key, depth + 1) } else (0 until minOf((value as org.json.JSONArray).length(), 24)).forEach { index -> JsonTree(value.opt(index) ?: JSONObject.NULL, "[$index]", depth + 1) }; if (count > 24) Text(uiText("View source for more")) }
    } else SelectionContainer { Text("${label.takeIf(String::isNotBlank)?.plus(": ").orEmpty()}$value", style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace) }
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
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                TextButton(onClick = { page = current.index - 1 }, enabled = current.index > 0, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pdf-previous").semantics { contentDescription = previousLabel }) { Text(uiText("Previous"), style = MaterialTheme.typography.bodyLarge) }
                Text("${current.index + 1} / ${current.count}", Modifier.padding(horizontal = 8.dp).testTag("pdf-page-count"), style = MaterialTheme.typography.bodyLarge.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr))
                TextButton(onClick = { page = current.index + 1 }, enabled = current.index + 1 < current.count, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("pdf-next").semantics { contentDescription = nextLabel }) { Text(uiText("Next"), style = MaterialTheme.typography.bodyLarge) }
            }
        }
    }
}
@Composable internal fun LocalMedia(vm: BeaconViewModel, data: ByteArray, extension: String, video: Boolean, scopeKey: String) {
    val contentKey = Triple(data, extension, video)
    val call by vm.app.calls.state.collectAsStateWithLifecycle()
    val lifecycleOwner = LocalLifecycleOwner.current
    var fileError by remember(contentKey, scopeKey) { mutableStateOf("") }
    val produced by produceState<PreparedContent<File>?>(null, contentKey, scopeKey) {
        value = null
        var created: File? = null
        try {
            val file = withContext(Dispatchers.IO) { File.createTempFile("preview", ".$extension", vm.app.cacheDir).also { created = it; it.writeBytes(data); currentCoroutineContext().ensureActive() } }
            value = PreparedContent(scopeKey, contentKey, file)
            awaitDispose { created?.delete() }
        } catch (e: Throwable) { created?.delete(); if (e is CancellationException) throw e; fileError = "Can't show this file." }
    }
    if (fileError.isNotBlank()) { SelectionContainer { Text(uiText(fileError), color = MaterialTheme.colorScheme.error) }; return }
    val playable = produced?.forContext(scopeKey, contentKey) ?: run { MediaPlaceholder(placeholderShape(if (video) MediaKind.Video else MediaKind.Audio)); return }
    var player by remember(playable) { mutableStateOf<MediaPlayer?>(null) }
    var videoView by remember(playable) { mutableStateOf<VideoView?>(null) }
    var videoControls by remember(playable) { mutableStateOf<android.widget.MediaController?>(null) }
    var playing by remember(playable) { mutableStateOf(false) }
    var position by remember(playable) { mutableFloatStateOf(0f) }
    var duration by remember(playable) { mutableIntStateOf(0) }
    var mediaError by remember(playable) { mutableStateOf("") }
    DisposableEffect(playable) { if (!video) { runCatching { player = MediaPlayer().apply { setDataSource(playable.absolutePath); setOnPreparedListener { duration = it.duration }; setOnCompletionListener { playing = false }; setOnErrorListener { _, _, _ -> playing = false; mediaError = "Audio playback failed"; true }; prepareAsync() } }.onFailure { mediaError = "Audio playback failed" } }; onDispose { player?.release(); playable.delete() } }
    fun pausePreview() { runCatching { player?.pause() }; runCatching { videoView?.pause() }; videoControls?.hide(); playing = false }
    DisposableEffect(playable, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) pausePreview() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(call.active) { if (call.active) pausePreview() }
    LaunchedEffect(player, playing) { while (playing) { position = player?.currentPosition?.toFloat() ?: 0f; delay(250) } }
    if (call.active) Text(uiText("End the call to play attachments."), style = MaterialTheme.typography.bodySmall)
    if (mediaError.isNotBlank()) SelectionContainer { Text(uiText(mediaError), color = MaterialTheme.colorScheme.error) }
    if (video) key(scopeKey, data, playable.absolutePath) { AndroidView(factory = { context -> VideoView(context).apply { tag = playable.absolutePath; setVideoPath(playable.absolutePath); videoView = this; videoControls = android.widget.MediaController(context).also { setMediaController(it) }; setOnPreparedListener { duration = it.duration }; setOnErrorListener { _, _, _ -> mediaError = "Video playback failed"; true } } }, update = { it.setMediaController(if (call.active) null else videoControls); if (call.active) { it.pause(); videoControls?.hide() }; if (it.tag != playable.absolutePath) { it.stopPlayback(); it.tag = playable.absolutePath; it.setVideoPath(playable.absolutePath) } }, modifier = Modifier.fillMaxWidth().height(260.dp), onRelease = { it.stopPlayback(); if (videoView === it) videoView = null }) }
    else Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) { FilledIconButton(onClick = { runCatching { if (playing) player?.pause() else player?.start(); playing = !playing }.onFailure { mediaError = "Audio playback failed" } }, enabled = duration > 0 && !call.active && mediaError.isBlank()) { Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, uiText(if (playing) "Pause audio" else "Play audio")) }; Slider(position, { position = it; player?.seekTo(it.toInt()) }, valueRange = 0f..duration.coerceAtLeast(1).toFloat(), modifier = Modifier.weight(1f), enabled = duration > 0 && !call.active && mediaError.isBlank()); Text("${(position / 1000).toInt()}s", style = MaterialTheme.typography.bodySmall) }
}

private fun bitmapBounds(data: ByteArray): Pair<Int, Int>? { val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeByteArray(data, 0, data.size, bounds); return if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null else bounds.outWidth to bounds.outHeight }
/** Decoded for a [targetWidth]x[targetHeight] box (0 = none: only the 1440 px cap applies). */
private fun boundedBitmap(data: ByteArray, targetWidth: Int = 0, targetHeight: Int = 0): Bitmap? { val (width, height) = bitmapBounds(data) ?: return null; return BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = imageSampleSize(width, height, targetWidth, targetHeight) }) }
/** The full-size decode of a picture that was decoded smaller for its box; null when the box already got the full size. */
private fun sharperBitmap(data: ByteArray, targetWidth: Int, targetHeight: Int): Bitmap? { val (width, height) = bitmapBounds(data) ?: return null; return if (imageSampleSize(width, height, targetWidth, targetHeight) == imageSampleSize(width, height)) null else boundedBitmap(data) }
