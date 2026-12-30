package dev.hermes.android.ui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.LearningNote
import dev.hermes.android.data.LearningCellDp
import dev.hermes.android.data.LearningSky
import dev.hermes.android.data.LearningSkyMap
import dev.hermes.android.data.LearningStar
import dev.hermes.android.data.NativeLearningGraph
import dev.hermes.android.data.NativeLearningNode
import dev.hermes.android.data.learningGraphHeight
import dev.hermes.android.data.learningGraphLayout
import dev.hermes.android.data.learningTimeline
import dev.hermes.android.data.parseLearningGraph
import dev.hermes.android.data.shownLearningSky
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import org.json.JSONObject

internal const val LearningGraphSettleNanos = 400_000_000L

@Composable internal fun learningSummaryLabel(skills: Int, notes: Int): String =
    uiText("{0} skills · {1} notes").replace("{0}", skills.toString()).replace("{1}", notes.toString())

/** Null means the 400 ms ceiling has been reached: the caller settles on one final frame and stops asking for frames. */
internal fun learningFrameProgress(startedNanos: Long, nowNanos: Long): Float? {
    val elapsed = nowNanos - startedNanos
    if (elapsed >= LearningGraphSettleNanos) return null
    return (elapsed.coerceAtLeast(0L).toFloat() / LearningGraphSettleNanos.toFloat()).coerceIn(0f, 1f)
}

private val LearningCardHeight = 108.dp
private val LearningPageHeight = 224.dp
/** What [SettingsList] keeps free above and below its content. */
private val LearningPageEdges = 40.dp

private data class LearningGraphRead(
    val record: JSONObject?,
    val loading: Boolean,
    val error: String,
    val retry: () -> Unit,
    val scope: String,
)

/** The account/profile scope of the open Learning graph: its client scope key, restored before a client exists. */
internal fun learningScope(vm: BeaconViewModel): String =
    (vm.client?.scope ?: vm.restoredScope())?.key.orEmpty()

/** The learning graph read shared by the Learning page and a chat's sheet: cache-first, refreshed in the background. */
@Composable private fun rememberLearningGraphRead(vm: BeaconViewModel): LearningGraphRead {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val refreshingKeys by vm.refreshing.collectAsStateWithLifecycle()
    val profile = vm.client?.scope?.profile ?: ui.profile
    val query = remember(profile) { mapOf("profile" to profile) }
    val scope = learningScope(vm)
    val record = data[LearningGraphKey]
    val refreshing = LearningGraphKey in refreshingKeys
    val loading = refreshing || record == null && ui.connected && (vm.client?.scope != null || vm.restoredScope() != null)
    val error = recordError(record).ifBlank { if (!ui.connected && record == null) "Reconnect to Hermes" else "Unavailable" }
    val retry = { vm.load(LearningGraphKey, LearningGraphPath, query, force = true, quiet = true); Unit }
    LaunchedEffect(ui.origin, ui.owner, profile, ui.connected, vm.client) {
        vm.load(LearningGraphKey, LearningGraphPath, query, force = false, quiet = true)
    }
    return LearningGraphRead(record, loading, error, retry, scope)
}

@Composable internal fun HermesLearningPage(vm: BeaconViewModel) {
    val reading = rememberLearningGraphRead(vm)
    val ui by vm.ui.collectAsStateWithLifecycle()
    val record = reading.record
    val graph = remember(record) { record?.takeIf { usableRead(it, "nodes") }?.let(::parseLearningGraph) }
    val loading = reading.loading
    val unavailable = unavailableOnHermes(record)
    val retry = reading.retry
    val profile = vm.client?.scope?.profile ?: ui.profile
    val scope = rememberCoroutineScope()
    var stars by remember { mutableStateOf(vm.learningStars) }
    val show: (Boolean) -> Unit = { stars = it; vm.learningStars = it }
    // Saved, so the note being edited is open again after the lock. Never looked up in the graph: Hermes puts a note's position
    // in its id, so one new memory renames the others, and it still finds the old id by its fingerprint.
    var editId by rememberSaveable { mutableStateOf("") }
    var editLabel by rememberSaveable { mutableStateOf("") }
    var deleteNode by remember { mutableStateOf<NativeLearningNode?>(null) }
    // Saved, like the note above: a turn of the phone rebuilds the window, and the Undo is the only way back from here.
    var undoId by rememberSaveable(profile) { mutableStateOf("") }
    var undoBusy by remember { mutableStateOf(false) }
    var messageKey by remember { mutableStateOf("") }
    var messageError by remember { mutableStateOf(false) }
    val reloadGraph: suspend () -> Unit = {
        vm.load(LearningGraphKey, LearningGraphPath, mapOf("profile" to profile), force = true, quiet = true).join()
    }
    // With no question in front of it, a second tap on the same row must not send a second delete and take the Undo with it.
    val deleting = remember { mutableSetOf<String>() }
    val delete: (NativeLearningNode) -> Unit = delete@{ node ->
        if (!deleting.add(node.id)) return@delete
        messageKey = ""
        messageError = false
        val client = vm.client
        scope.launch {
            val refused = if (client == null) "Couldn't delete. Refresh and try again." else deleteLearningTimelineNode(client, node, profile)
            if (refused == null) {
                if (node.kind == "memory") messageKey = "Memory deleted" else undoId = node.id
            } else {
                messageKey = refused
                messageError = true
            }
            reloadGraph()
            deleting -= node.id
        }
    }

    Column(Modifier.fillMaxHeight().fillMaxWidth()) {
        Header(uiText("Learning"), back = vm::backFromSettings, menu = LocalOpenNavigationMenu.current, actions = {
            SettingsIconButton(Icons.Rounded.Refresh, uiText("Refresh learning"), retry, enabled = !loading)
        })
        if (undoId.isNotBlank()) {
            val id = undoId
            LearningSkillUndoBanner(busy = undoBusy) {
                if (undoBusy) return@LearningSkillUndoBanner
                undoBusy = true
                val client = vm.client
                scope.launch {
                    val restored = if (client == null) false else undoLearningSkill(client, id)
                    undoBusy = false
                    if (undoId == id) undoId = "" // Another skill deleted meanwhile keeps its own Undo.
                    if (restored) {
                        messageKey = ""
                        messageError = false
                    } else {
                        messageKey = "Couldn't undo. Refresh and try again."
                        messageError = true
                    }
                    reloadGraph()
                }
            }
        }
        if (messageKey.isNotBlank()) LearningMessageBanner(messageKey, messageError)
        BoxWithConstraints(Modifier.weight(1f)) {
            val room = maxHeight - LearningPageEdges
            SettingsList(refreshing = loading && graph != null, testTag = "learning-page") {
                when {
                    graph == null && loading -> item { SettingsSection(testTag = "learning-loading") { SettingsSkeletonRows(4) } }
                    graph == null && unavailable -> item {
                        SettingsSection(testTag = "learning-unavailable") {
                            SettingsEmpty(uiText("Not available on this Hermes"), Icons.Rounded.AutoAwesome)
                        }
                    }
                    graph == null || failedAndEmpty(recordError(record), graph.nodes) -> item {
                        SettingsSection(testTag = "learning-error") {
                            ReadErrorRow(reading.error, retry, "learning-retry", saved = false)
                        }
                    }
                    graph.nodes.isEmpty() -> item {
                        SettingsSection(testTag = "learning-empty") { SettingsEmpty(uiText("Nothing learned yet"), Icons.Rounded.AutoAwesome) }
                    }
                    else -> {
                        item(key = "learning") {
                            // The sky takes the room the page has left and grows beyond it when its stars need more.
                            Column(if (stars) Modifier.heightIn(min = room).height(IntrinsicSize.Min) else Modifier, verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
                                SettingsSection(testTag = "learning-summary") {
                                    SettingsMetricRow(listOf(
                                        uiText("Skills") to graph.skills.toString(),
                                        uiText("Notes") to graph.notes.toString(),
                                    ))
                                }
                                LearningViewSwitch(timeline = !stars, onTimeline = { show(false) }, onConstellation = { show(true) })
                                if (stars) Glass(Modifier.weight(1f).testTag("learning-graph")) {
                                    LearningConstellation(
                                        graph = graph,
                                        height = LearningPageHeight,
                                        onNode = { openLearningNode(vm, it) },
                                        testTag = "learning-page-constellation",
                                        scope = reading.scope,
                                        modifier = Modifier.fillMaxHeight(),
                                    )
                                } else LearningTimelineSection(
                                    nodes = learningTimeline(graph.nodes),
                                    onEdit = { editId = it.id; editLabel = it.label },
                                    onDelete = { if (it.kind == "memory") deleteNode = it else delete(it) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (editId.isNotBlank()) {
        LearningNodeEditSheet(
            vm = vm,
            node = NativeLearningNode(editId, editLabel, kind = "", category = "", useCount = 0),
            profile = profile,
            onDismiss = { editId = "" },
            onSaved = {
                editId = ""
                scope.launch { reloadGraph() }
            },
        )
    }
    // 240: only a note asks first. A skill goes at once: Hermes archives it and the banner undoes it.
    deleteNode?.let { node ->
        LearningDeleteConfirm(
            note = node.label,
            onConfirm = { deleteNode = null; delete(node) },
            onDismiss = { deleteNode = null },
        )
    }
}

@Composable internal fun HermesLearningSettingsCard(
    vm: BeaconViewModel,
    graph: NativeLearningGraph,
    scope: String,
    onOpen: () -> Unit,
) {
    SettingsSection(
        title = uiText("Learning"),
        trailing = {
            TextButton(onClick = onOpen, modifier = Modifier.testTag("learning-settings-open")) { Text(uiText("Open")) }
        },
        testTag = "learning-settings-card",
    ) {
        val name = uiText("Learning")
        LearningConstellation(
            graph = graph,
            height = LearningCardHeight,
            onNode = null,
            testTag = "learning-settings-constellation",
            scope = scope,
            modifier = Modifier.clickable(onClickLabel = uiText("Open"), role = Role.Button, onClick = onOpen).semantics { contentDescription = name }.padding(12.dp, 8.dp),
        )
        SettingsDivider()
        SettingsValueRow(
            label = learningSummaryLabel(graph.skills, graph.notes),
            icon = Icons.Rounded.AutoAwesome,
            testTag = "learning-settings-summary",
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ChatLearningSheet(vm: BeaconViewModel, notes: List<LearningNote>, onDismiss: () -> Unit) {
    val reading = rememberLearningGraphRead(vm)
    val record = reading.record
    val graph = remember(record, notes) {
        record?.takeIf { usableRead(it, "nodes") }?.let(::parseLearningGraph)?.let { chatLearningGraph(it, notes) }
    }
    val loading = reading.loading
    val unavailable = unavailableOnHermes(record)
    val retry = reading.retry
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(Modifier.fillMaxWidth().testTag("chat-learning-sheet"), verticalAlignment = Alignment.CenterVertically) {
                TextReveal(uiText("Learning"), textKey = "chat-learning-title", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onDismiss, modifier = Modifier.testTag("chat-learning-close")) { Text(uiText("Close")) }
            }
            when {
                graph == null && loading -> SettingsSection(testTag = "chat-learning-loading") { SettingsSkeletonRows(4) }
                graph == null && unavailable -> SettingsSection(testTag = "chat-learning-unavailable") {
                    SettingsEmpty(uiText("Not available on this Hermes"), Icons.Rounded.AutoAwesome)
                }
                graph == null || failedAndEmpty(recordError(record), graph.nodes) -> SettingsSection(testTag = "chat-learning-error") {
                    ReadErrorRow(reading.error, retry, "chat-learning-retry", saved = false)
                }
                graph.nodes.isEmpty() -> SettingsSection(testTag = "chat-learning-empty") {
                    SettingsEmpty(uiText("Nothing learned yet"), Icons.Rounded.AutoAwesome)
                }
                else -> SettingsSection(title = uiText("Learned"), testTag = "chat-learning-graph") {
                    LearningConstellation(
                        graph = graph,
                        height = LearningPageHeight,
                        onNode = { openLearningNode(vm, it) },
                        testTag = "chat-learning-constellation",
                        scope = reading.scope,
                    )
                }
            }
        }
    }
}

/**
 * The sky is at least [height] high and grows until every star has [LearningCellDp] each way. A tap opens a star; holding one says its
 * whole name. Without [onNode] it is a picture: the stars alone, in [height].
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun LearningConstellation(
    graph: NativeLearningGraph,
    height: Dp,
    onNode: ((NativeLearningNode) -> Unit)?,
    testTag: String,
    scope: String,
    modifier: Modifier = Modifier,
) {
    val motion = rememberNativeMotionEnabled()
    val density = LocalDensity.current
    val textPaint = remember(density) { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = with(density) { 12.sp.toPx() } } }
    var size by remember { mutableStateOf(IntSize.Zero) }
    // Off the main thread: measuring and placing the names of 200 stars takes longer than a frame may.
    val named = onNode != null
    val map by produceState<LearningSkyMap?>(null, scope, graph, size, density, named) {
        if (size.width > 0) value = withContext(Dispatchers.Default) {
            val paint = Paint(textPaint)
            LearningSkyMap(scope, learningGraphLayout(graph, size.width.toFloat(), size.height.toFloat(), density.density, paint.descent() - paint.ascent(), if (named) paint::measureText else null))
        }
    }
    // A map answers only for its own account/profile: a scope switch never shows the previous stars,
    // and a same-scope refresh keeps the last completed sky until its replacement is ready. Drawing and taps read this one sky.
    val sky = shownLearningSky(map, scope) ?: LearningSky()
    val ready = sky.stars.isNotEmpty()
    // The entrance plays once for this scope: a refresh redraws in place and one new star is drawn lit, never replayed.
    var progress by rememberSaveable(scope) { mutableFloatStateOf(if (motion) 0f else 1f) }
    LaunchedEffect(scope, ready, motion) {
        if (!motion) progress = 1f
        if (!ready || progress >= 1f) return@LaunchedEffect
        val started = withFrameNanos { it - (progress * LearningGraphSettleNanos).toLong() }
        while (progress < 1f) progress = learningFrameProgress(started, withFrameNanos { it }) ?: 1f
    }
    val scheme = MaterialTheme.colorScheme
    var held by remember(sky) { mutableStateOf<LearningStar?>(null) }

    Box(modifier.fillMaxWidth().layout { measurable, constraints ->
        val needed = if (onNode == null) 0f else learningGraphHeight(graph.nodes.size, constraints.maxWidth.toFloat(), LearningCellDp.dp.toPx() * (1 + fontScale) / 2)
        val high = maxOf(constraints.minHeight, height.roundToPx(), needed.roundToInt())
        val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, high))
        layout(constraints.maxWidth, high) { placeable.place(0, 0) }
    }.onSizeChanged { size = it }.testTag(testTag)) {
        Canvas(Modifier.matchParentSize()) {
            // The stars light up one after the other, then the lines and the names.
            val names = learningEase((progress - .5f) / .5f)
            sky.links.forEach { (from, to) -> drawLine(scheme.primary.copy(alpha = .28f * names), from, to, 1.dp.toPx()) }
            sky.stars.forEachIndexed { index, star ->
                val lit = learningEase((progress - .5f * index / sky.stars.size) / .5f)
                val radius = star.radius * lit
                if (star.node.kind == "memory") {
                    drawCircle(scheme.primary.copy(alpha = .14f * lit), radius, star.center)
                    drawCircle(scheme.primary.copy(alpha = lit), radius, star.center, style = Stroke(width = 1.5.dp.toPx()))
                } else {
                    drawCircle(scheme.primary.copy(alpha = .16f * lit), radius * 2f, star.center)
                    drawCircle(scheme.primary.copy(alpha = lit), radius, star.center)
                }
                star.labelBox?.let { box ->
                    textPaint.color = (if (star.node.kind == "memory") scheme.onSurfaceVariant else scheme.onSurface).copy(alpha = names).toArgb()
                    drawContext.canvas.nativeCanvas.drawText(star.node.label, box.left, box.top - textPaint.ascent(), textPaint)
                }
            }
        }
        if (onNode == null) return@Box
        val tap = with(density) { sky.tap.toInt().toDp() }
        // Absolute, as the drawing is: in Arabic a mirrored offset put every tap area under another star.
        fun at(x: Float, y: Float) = Modifier.align(AbsoluteAlignment.TopLeft).absoluteOffset { IntOffset(x.roundToInt(), y.roundToInt()) }
        fun over(star: LearningStar) = at(star.center.x - sky.tap / 2, star.center.y - sky.tap / 2).size(tap)
        held?.let { star ->
            val name = rememberTooltipState(isPersistent = true)
            LaunchedEffect(star) { name.show(); held = null }
            Box(over(star)) {
                TooltipBox(
                    TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                    tooltip = { PlainTooltip { Text(star.node.label, Modifier.testTag("learning-star-name")) } },
                    state = name, enableUserInput = false,
                ) { Box(Modifier.size(tap)) }
            }
        }
        val open = uiText("Open")
        sky.stars.forEach { star ->
            Box(
                over(star).semantics { contentDescription = star.node.label }
                    .combinedClickable(null, ripple(bounded = false, radius = tap / 2), role = Role.Button, onClickLabel = open, onLongClick = { held = star }) { onNode(star.node) }
                    .testTag("learning-node:${star.node.id}"),
            )
        }
        // A name reaches into a neighbour's tap area and still opens its own star.
        sky.stars.forEach { star ->
            star.labelBox?.let { box -> Box(at(box.left, box.top).size(with(density) { box.size.toDpSize() })
                .pointerInput(star, onNode) { detectTapGestures(onLongPress = { held = star }) { onNode(star.node) } }) }
        }
    }
}

private fun learningEase(part: Float): Float = part.coerceIn(0f, 1f).let { 1f - (1f - it) * (1f - it) }
