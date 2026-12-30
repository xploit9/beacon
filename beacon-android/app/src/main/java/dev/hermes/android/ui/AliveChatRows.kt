@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CalendarMonth
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.CreditCard
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Language
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.PendingActions
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.LearningNote
import dev.hermes.android.Message
import dev.hermes.android.ScheduledFooterState
import dev.hermes.android.headline
import dev.hermes.android.core.string
import dev.hermes.android.core.sha256
import dev.hermes.android.core.Scope
import dev.hermes.android.approvalReceiptDetail
import dev.hermes.android.approvalReceiptSaved
import dev.hermes.android.approvalReceiptText
import dev.hermes.android.noteDecision
import dev.hermes.android.pluginCardInfo
import dev.hermes.android.reasoningWords
import dev.hermes.android.replyOutcomes
import dev.hermes.android.skillAfter
import dev.hermes.android.skillBefore
import dev.hermes.android.learnedSkillName
import dev.hermes.android.scheduledFooterState
import dev.hermes.android.waitingChange
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.HERMES_DISK_FULL_ERROR
import dev.hermes.android.data.NativeLearningGraph
import dev.hermes.android.data.failureWords
import dev.hermes.android.data.NativeLearningNode
import dev.hermes.android.isLearnedCardNote
import dev.hermes.android.tasks.scheduleNextRun
import dev.hermes.android.tasks.scheduleNextRunAt
import dev.hermes.android.tasks.schedulePaused
import dev.hermes.android.tasks.ScheduleWhenWords
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.launch
import org.json.JSONObject

/**
 * The alive-chat rows (round 3, 333-352). The kit's parts are used as they are: [BeaconPresenceRing] around avatars,
 * [BeaconWorkingCore] and [GoldThread] for real work, [EventTile] for every event tile, [BeaconDone]/[BeaconFailed] moments,
 * and [learnedMoment]/[needsYouOutline] for the two moments a transcript earns.
 */

/** A live tool with no recorded finish yet: the one thing that makes the presence read Tool rather than Thinking. */
internal fun liveToolRunning(tool: JSONObject): Boolean =
    !tool.has("result") && !tool.has("output") && tool.has("is_error").not() &&
        tool.string("status").lowercase() !in setOf("completed", "failed", "cancelled", "canceled", "stopped", "done", "error", "dispatched")

/** One presence source for the assistant's header, drawer card and rows. */
internal fun chatPresenceOf(chat: dev.hermes.android.ChatState, onCall: Boolean, connected: Boolean = true): BeaconPresence = when {
    onCall -> BeaconPresence.OnCall
    chat.approval != null || chat.clarification != null -> BeaconPresence.NeedsYou
    chat.streamId.isBlank() && sendReceived(chat) -> BeaconPresence.Thinking
    chat.streamId.isBlank() -> if (connected) BeaconPresence.Idle else BeaconPresence.Offline
    chat.liveTools.any { liveToolRunning(it) } -> BeaconPresence.Tool
    chat.liveText.isNotBlank() -> BeaconPresence.Writing
    else -> BeaconPresence.Thinking
}

/**
 * A finished reasoning block reads how long the phone watched it think, from the map keyed by the stored message id.
 * History with no timing reads plainly "Thought". A tap opens the whole text.
 */
@Composable
internal fun ReasoningDisclosure(reasoning: String, messageId: String, vm: dev.hermes.android.BeaconViewModel, scope: Scope?, seconds: Int? = null) {
    // Known by its own words, a thought he opened stays open when its reply begins and when the saved row takes the live one's place.
    // Android keeps this name with the screen, so it carries no words of the chat.
    val openedLive = LocalOpenedLiveTools.current
    val thought = "thought:" + reasoning.trim().take(200).hashCode()
    var open by rememberSaveable(thought) { mutableStateOf(openedLive?.contains(thought) == true) }
    val label = reasoningWords(seconds, uiTextLookup())
    Column(Modifier.widthIn(max = 560.dp).testTag("message-reasoning:$messageId")) {
        val toggle = uiText(if (open) "Hide {0}" else "Show {0}").replace("{0}", label)
        TextButton(onClick = { open = !open; if (open) openedLive?.add(thought) else openedLive?.remove(thought) }, modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = toggle }.testTag("reasoning-toggle:$messageId")) {
            Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
        if (open) SelectionContainer { Markdown(reasoning, vm, scope, interactive = false) }
    }
}

internal data class LearnedRowItem(
    val notes: List<LearningNote>,
    val kind: BeaconEventKind,
    val label: String,
    val detail: String,
    val name: String = "",
    val old: String = "",
    val new: String = "",
    val waiting: dev.hermes.android.data.WaitingChange? = null,
    /** How many later notes of the same newly created skill joined this row. */
    val updates: Int = 0,
)

private val learningSkillEditActions = setOf("create", "add", "write_file", "patch", "edit")

private fun learningMemoryTarget(note: LearningNote): String =
    when (note.detail.string("target").lowercase()) {
        "user" -> "profile"
        "memory" -> "memory"
        else -> if (note.kind == "user" || note.kind == "profile") "profile" else "memory"
    }

/** A note can name a graph node only when it is a saved skill create or edit with a name, or a saved memory entry with its text. */
internal fun learningNoteHasNode(note: LearningNote): Boolean {
    if (waitingChange(note) != null && noteDecision(note) != "applied") return false
    return when (note.kind) {
        "skill" -> note.detail.string("action").lowercase() in learningSkillEditActions && learnedSkillName(note).isNotBlank()
        "memory", "user", "profile" -> note.detail.string("content").isNotBlank()
        else -> false
    }
}

internal fun learningNoteMatchesNode(node: NativeLearningNode, note: LearningNote): Boolean = when (node.kind) {
    "skill" -> {
        val name = learnedSkillName(note)
        name.isNotBlank() && (node.id.equals(name, ignoreCase = true) || node.id.substringAfterLast(':').equals(name, ignoreCase = true) || node.label.equals(name, ignoreCase = true))
    }
    "memory" -> {
        val content = note.detail.string("content").trim()
        content.isNotBlank() && node.memorySource == learningMemoryTarget(note) &&
            node.id.endsWith(":" + sha256(content.toByteArray()).take(12))
    }
    else -> false
}

/** A chat's own constellation: only nodes matched to its learned notes survive. */
internal fun chatLearningGraph(graph: NativeLearningGraph, notes: List<LearningNote>): NativeLearningGraph {
    val nodes = graph.nodes.filter { node -> notes.any { learningNoteMatchesNode(node, it) } }
    val known = nodes.mapTo(mutableSetOf()) { it.id }
    return NativeLearningGraph(nodes, graph.edges.filter { it.source in known && it.target in known })
}

internal fun openLearningSkill(vm: dev.hermes.android.BeaconViewModel, name: String) {
    // The page first: coming to Settings from a chat starts its pages afresh, an open skill included.
    vm.more("Skills")
    vm.phoneSettings.openSkill(NativeSkill(name = name, description = "", category = "", enabled = true, provenance = ""), alone = true)
}

internal fun openLearningNote(vm: dev.hermes.android.BeaconViewModel, note: LearningNote) {
    val name = learnedSkillName(note)
    when {
        name.isNotBlank() -> openLearningSkill(vm, name)
        note.kind in setOf("memory", "user", "profile") || note.detail.string("content").isNotBlank() -> vm.more("Memory")
    }
}

internal fun openLearningNode(vm: dev.hermes.android.BeaconViewModel, node: NativeLearningNode) {
    when (node.kind) {
        "memory" -> { vm.more("Memory"); vm.rememberLearningNode("Memory", node.id) }
        "skill" -> openLearningSkill(vm, node.id.removePrefix("skill:"))
    }
}

private fun learnedItem(note: LearningNote): LearnedRowItem {
    val action = dev.hermes.android.learnedSkillAction(note)
    val name = learnedSkillName(note)
    val isSkill = note.kind == "skill" || name.isNotBlank()
    val kind = when (note.kind) {
        "user", "profile" -> BeaconEventKind.Profile
        else -> if (isSkill) when (action) {
            "create", "add" -> BeaconEventKind.Skill
            "delete", "remove" -> BeaconEventKind.SkillRemoved
            // Hermes writes, patches and removes files only inside a skill that is already there (tools/skill_manager_tool.py _locate_for_write).
            else -> BeaconEventKind.SkillEdited
        } else BeaconEventKind.Memory
    }
    val change = waitingChange(note)
    val label = when {
        change != null -> if (note.kind in setOf("memory", "user", "profile")) "Memory tidy-up" else "Skill change"
        isSkill -> kind.title
        note.kind == "memory" -> "Remembered"
        note.kind == "user" || note.kind == "profile" -> "About you"
        else -> "Learned"
    }
    val remembered = note.detail.string("content").ifBlank { note.text }
    return LearnedRowItem(
        notes = listOf(note),
        kind = kind,
        label = label,
        detail = if (note.kind == "memory" || note.kind == "user" || note.kind == "profile") remembered else name.ifBlank { note.text },
        name = name,
        old = skillBefore(note),
        new = skillAfter(note),
        waiting = change,
    )
}

internal fun learnedRows(notes: List<LearningNote>): List<LearnedRowItem> {
    return dev.hermes.android.groupLearnedNotes(notes).map { group ->
        val items = group.map(::learnedItem)
        // A skill Hermes deleted is gone, whatever came before; one it created this turn is new, however often it changed since.
        if (items.last().kind == BeaconEventKind.SkillRemoved) return@map items.last()
        val face = items.firstOrNull { it.kind == BeaconEventKind.Skill } ?: items.first()
        items.first().copy(
            notes = group,
            kind = face.kind,
            label = face.label,
            old = items.firstOrNull { it.old.isNotBlank() }?.old.orEmpty(),
            new = items.lastOrNull { it.new.isNotBlank() }?.new.orEmpty(),
            updates = if (face.kind == BeaconEventKind.Skill) group.size - 1 else 0,
        )
    }
}

/**
 * A1/A2/A3/A4/A5: one Learned card under the reply, each row on the kit's event card. A staged memory batch or skill change
 * offers Apply and Discard in place; a saved memory shows the line Hermes kept.
 */
@Composable
internal fun LearnedCard(notes: List<LearningNote>, vm: dev.hermes.android.BeaconViewModel, scope: Scope?, live: Boolean, maxWidth: Dp = 560.dp, tier: MotionTier = rememberMotionTier()) {
    if (notes.isEmpty()) return
    val rows = learnedRows(notes)
    // Collapsed on every open and on History: expanding is only for the screen the owner is looking at now.
    var showAll by remember(notes.first().id) { mutableStateOf(false) }
    var showLearning by remember(notes.first().id) { mutableStateOf(false) }
    val canOpenLearning = notes.any(::learningNoteHasNode)
    val shown = if (showAll || rows.size <= 3) rows else rows.take(3)
    val momentId = learnedMomentId(notes.first().id, live)
    val flightId = learnedFlightId(notes.first().id, live, tier)
    val dustHost = LocalLearnedDustFlight.current ?: LearnedDustFlightBus.host
    Surface(
        Modifier.widthIn(max = maxWidth).fillMaxWidth().onGloballyPositioned { at -> flightId?.let { dustHost.play(it, at.boundsInRoot()) } }.learnedMoment(momentId, tier)
            .needsYouOutline(waiting = rows.any { it.waiting != null && noteDecision(it.notes.first()).isBlank() }, tier = tier)
            .testTag("learned-card:" + notes.first().id),
        shape = RoundedCornerShape(BeaconCorners.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                EventTile(BeaconEventKind.Skill, BeaconEventState.None, Modifier.testTag("learned-tile"))
                Text(uiText("Learned"), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Medium, color = MaterialTheme.colorScheme.primary)
                if (rows.size >= 2) Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary.copy(alpha = .14f)) {
                    Text(rows.size.toString(), Modifier.padding(horizontal = 8.dp, vertical = 2.dp).testTag("learned-count"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                }
                if (canOpenLearning) TextButton(onClick = { showLearning = true }, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("learned-learning-open")) { Text(uiText("Open")) }
            }
            shown.forEach { item -> LearnedRowView(item, vm, scope, tier) }
            if (!showAll && rows.size > 3) TextButton(onClick = { showAll = true }, modifier = Modifier.testTag("learned-more")) {
                Text(uiText("and {0} more").replace("{0}", (rows.size - 3).toString()))
            }
        }
    }
    if (showLearning) {
        val chatNotes by vm.chat.collectAsStateWithLifecycle()
        ChatLearningSheet(vm, chatNotes.learningNotes.filter(::isLearnedCardNote)) { showLearning = false }
    }
}

internal fun learnedCardEvent(item: LearnedRowItem, plural: (String, Int) -> String, actions: List<BeaconEventAction> = emptyList()): BeaconEvent {
    val note = item.notes.first()
    val decision = noteDecision(note)
    val spoken = item.notes.firstOrNull { it.text.isNotBlank() }?.text.orEmpty()
    val waiting = item.waiting
    val face = when {
        item.name.isNotBlank() -> item.name
        waiting != null -> waiting.name
        else -> item.detail
    }
    val preview = buildList {
        if (item.updates > 0) add(plural("updated {n} times", item.updates))
        item.detail.takeIf { it.isNotBlank() && it != face && it != spoken }?.let(::add)
        waiting?.gist?.takeIf { it.isNotBlank() && it != face && it != spoken }?.let(::add)
        item.old.takeIf(String::isNotBlank)?.let(::add)
        item.new.takeIf(String::isNotBlank)?.let(::add)
        if (decision.isNotBlank()) note.detail.string("answer").takeIf(String::isNotBlank)?.let(::add)
    }.joinToString("\n")
    return BeaconEvent(
        id = note.id,
        kind = item.kind,
        detail = face,
        state = when {
            decision == "applied" -> BeaconEventState.Done
            decision == "discarded" -> BeaconEventState.Failed
            waiting != null -> BeaconEventState.NeedsYou
            else -> BeaconEventState.None
        },
        spoken = spoken,
        preview = preview,
        actions = actions,
        title = when (decision) {
            "applied" -> "Applied"
            "discarded" -> "Discarded"
            else -> item.label
        },
    )
}

@Composable
private fun LearnedRowView(item: LearnedRowItem, vm: dev.hermes.android.BeaconViewModel, scope: Scope?, tier: MotionTier) {
    val note = item.notes.first()
    val decision = noteDecision(note)
    val busy = note.detail.optBoolean("decision_pending")
    val open = { openLearningNote(vm, item.notes.first()) }
    val canOpen = item.kind != BeaconEventKind.SkillRemoved && (item.name.isNotBlank() || item.notes.any { it.kind in setOf("memory", "user", "profile") })
    val change = item.waiting
    val actions = when {
        change != null && decision.isBlank() -> listOf(
            BeaconEventAction(uiText("Apply"), { vm.decideWaitingChange(note, change, approve = true) }, enabled = !busy, testTag = "learned-apply:" + note.id),
            BeaconEventAction(uiText("Discard"), { vm.decideWaitingChange(note, change, approve = false) }, enabled = !busy, testTag = "learned-discard:" + note.id),
        )
        canOpen -> listOf(BeaconEventAction(uiText("Open"), open))
        else -> emptyList()
    }
    val event = learnedCardEvent(item, pluralTextLookup(), actions)
    Box(Modifier.fillMaxWidth().testTag("learned-row:" + note.id)) {
        BeaconEventCard(event, initiallyOpen = change != null && decision.isBlank(), maxWidth = Dp.Infinity, animate = tier.moments(), outline = false)
    }
}

/** A17: a plugin's own directive draws a card; any directive this build does not know keeps its plugin id and Hermes' text. */
@Composable
internal fun PluginCardView(note: LearningNote, maxWidth: Dp = 560.dp) {
    val info = pluginCardInfo(note) ?: return
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    val url = info.attrs.string("url", info.attrs.string("href"))
    val known = info.directive.lowercase() in setOf("link", "open_url", "url") && url.startsWith("http")
    if (known) {
        val title = info.attrs.string("title").ifBlank { info.text.lineSequence().firstOrNull().orEmpty() }
        Surface(
            Modifier.widthIn(max = maxWidth).fillMaxWidth().clickable(onClickLabel = uiText("Open link")) { uri.openUri(url) }.testTag("plugin-card:" + note.id),
            shape = RoundedCornerShape(BeaconCorners.Card), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                EventTile(BeaconEventKind.Plugin, BeaconEventState.None)
                Column(Modifier.weight(1f)) {
                    Text(title.ifBlank { uiText("Plugin card") }, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(url.substringAfter("://").take(80), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Icon(Icons.Rounded.Language, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
            }
        }
        return
    }
    // Hermes' text stops at six lines; a card with more opens on a tap.
    var open by rememberSaveable(note.id) { mutableStateOf(false) }
    var cut by remember(note.text) { mutableStateOf(false) }
    val state = uiText(if (open) "Expanded" else "Collapsed")
    val toggle = if (cut || open) Modifier.clickable(onClickLabel = uiText(if (open) "Collapse" else "Expand")) { open = !open }
        .semantics { stateDescription = state } else Modifier
    Surface(Modifier.widthIn(max = maxWidth).fillMaxWidth().testTag("plugin-card:" + note.id), shape = RoundedCornerShape(BeaconCorners.Card), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(toggle.padding(12.dp), verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            EventTile(BeaconEventKind.Plugin, BeaconEventState.None)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BeaconEyebrow(uiText("Plugin card"), Modifier.weight(1f))
                    Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.surfaceVariant) {
                        Text(info.pluginId, Modifier.padding(horizontal = 8.dp, vertical = 2.dp).testTag("plugin-id"), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                Text(note.text, style = MaterialTheme.typography.bodyMedium, maxLines = if (open) Int.MAX_VALUE else 6,
                    overflow = TextOverflow.Ellipsis, onTextLayout = { if (!open) cut = it.hasVisualOverflow })
            }
        }
    }
}

/** Long receipts open in place so every group of jobs stays readable. */
@Composable
internal fun ReceiptRow(note: LearningNote, maxWidth: Dp = 560.dp) {
    val denied = note.detail.string("choice") in setOf("deny", "denied")
    val words = uiTextLookup()
    val text = approvalReceiptText(note, words)
    // ROW 523: a card whose jobs Hermes did not keep says so with the warning, not the gold check the answer alone earned.
    val saved = approvalReceiptSaved(note)
    val detail = approvalReceiptDetail(note, words)
    var open by rememberSaveable(note.id) { mutableStateOf(false) }
    var cut by remember(text) { mutableStateOf(false) }
    val toggle = if (cut || open) Modifier.clickable(onClickLabel = uiText(if (open) "Collapse" else "Expand")) { open = !open } else Modifier
    Row(
        Modifier.widthIn(max = maxWidth).fillMaxWidth().then(toggle).padding(start = 12.dp, top = 2.dp, bottom = 2.dp).testTag("receipt:" + note.id),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(when { denied -> Icons.Rounded.ErrorOutline; saved == false -> Icons.Rounded.Warning; saved == null -> Icons.Rounded.Info; else -> Icons.Rounded.CheckCircle }, null,
            Modifier.size(15.dp), tint = when { denied || saved == false -> MaterialTheme.colorScheme.error; saved == null -> MaterialTheme.colorScheme.onSurfaceVariant; else -> MaterialTheme.colorScheme.primary })
        Column {
            Text(text, Modifier.testTag("receipt-text:" + note.id), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = if (open) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis, onTextLayout = { if (!open) cut = it.hasVisualOverflow })
            if (detail.isNotBlank()) Text(detail, Modifier.testTag("receipt-detail:" + note.id), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** One kept line that is not "learned work": a plugin card, a receipt, a side answer or a backup switch. */
@Composable
internal fun ChatNoteView(note: LearningNote, maxWidth: Dp = 560.dp, onDismiss: () -> Unit = {}) {
    when (note.kind) {
        "plugin" -> PluginCardView(note, maxWidth)
        "approval-receipt" -> ReceiptRow(note, maxWidth)
        "btw", "background" -> {
            val (question, answer) = remember(note) { dev.hermes.android.sideAnswer(note).let { (asked, told) -> asked to withSessionNames(told) } }
            // A task still running, or one that ended with nothing to show, is drawn from its state in the owner's language.
            val pending = note.detail.optBoolean("pending")
            val said = when {
                note.detail.optBoolean("failed") -> uiText("No answer came back")
                pending -> if (note.kind == "btw") uiText("Running") else uiText("Running in background...")
                else -> ""
            }
            val dismiss = uiText("Dismiss")
            // #340: a quote with a gold bar; a long answer folds to six lines and opens on a tap.
            var open by rememberSaveable(note.id) { mutableStateOf(false) }
            var cut by remember(answer) { mutableStateOf(false) }
            val state = uiText(if (open) "Expanded" else "Collapsed")
            val toggle = if (cut || open) Modifier.clickable(onClickLabel = uiText(if (open) "Collapse" else "Expand")) { open = !open }
                .semantics { stateDescription = state } else Modifier
            val gold = MaterialTheme.colorScheme.primary
            Surface(Modifier.widthIn(max = maxWidth).fillMaxWidth().testTag("side-answer:" + note.id),
                shape = RoundedCornerShape(BeaconCorners.Field), color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = .45f)) {
                Column(toggle.drawBehind {
                    val bar = 3.dp.toPx()
                    drawRect(gold, Offset(if (layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl) size.width - bar else 0f, 0f), androidx.compose.ui.geometry.Size(bar, size.height))
                }.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Without a question its place is still held, so Dismiss stays at the end; a finished background task says so there.
                        if (question.isNotBlank()) Text(question, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.rowStart(), color = MaterialTheme.colorScheme.primary)
                        else if (note.kind != "background" || said.isNotBlank()) Spacer(Modifier.weight(1f))
                        else Text(uiText("Done in the background"), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium.rowStart(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        // Every card is the owner's to put away, running, closed or answered, and TalkBack tells the cards apart by what was asked.
                        val spoken = question.ifBlank { said.ifBlank { answer } }.take(120)
                        TextButton(onClick = onDismiss, Modifier.testTag("side-answer-dismiss:" + note.id).semantics {
                            contentDescription = dismiss + ": " + spoken
                        }) { Text(dismiss) }
                    }
                    if (said.isNotBlank()) Text(
                        said,
                        Modifier.fillMaxWidth().testTag("side-answer-state:" + note.id),
                        style = MaterialTheme.typography.bodyMedium.rowStart(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else {
                        if (note.kind == "background" && question.isNotBlank()) Text(uiText("Done in the background"), Modifier.fillMaxWidth(), style = MaterialTheme.typography.labelMedium.rowStart(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(answer, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium.rowStart(), maxLines = if (open) Int.MAX_VALUE else 6,
                            overflow = TextOverflow.Ellipsis, onTextLayout = { if (!open) cut = it.hasVisualOverflow })
                    }
                }
            }
        }
        "compaction" -> BeaconServicePill(uiText("Summarized above"), Modifier.padding(vertical = 6.dp).testTag("compaction:" + note.id))
        "fallback" -> BeaconEventRow(BeaconEvent(note.id, BeaconEventKind.Backup, detail = note.text.lineSequence().firstOrNull().orEmpty(), spoken = note.text), maxWidth = maxWidth)
        // A line this app wrote itself (an unsaved reply) is translated here, sentence by sentence; one of Hermes' own words passes through.
        else -> Text(
            uiText(note.text) + if (note.detail.optBoolean("disk")) " " + uiText(HERMES_DISK_FULL_ERROR) else "",
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 4.dp).testTag("learning-line:" + note.id),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** A helper's title already names its task, so its card shows the status instead of a contradictory kind label. */
internal fun completionKindLabel(kind: BeaconEventKind, translate: (String) -> String): String? =
    if (kind == BeaconEventKind.Helper) null else translate(kind.title)

/** A line cut by the fold fades out, so it reads as "there is more" and not as cut off. */
private fun Modifier.foldFade(): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    val top = size.height - 32.dp.toPx()
    drawRect(Brush.verticalGradient(listOf(Color.Black, Color.Transparent), startY = top, endY = size.height), Offset(0f, top), blendMode = BlendMode.DstIn)
}

/** A6/#337: a finished helper, process or local cron result is a card with its report, never an assistant bubble. */
@Composable
internal fun CompletionCard(message: Message, vm: dev.hermes.android.BeaconViewModel, scope: Scope?, maxWidth: Dp = 560.dp, scheduledJob: JSONObject? = null, findHit: FindHit = FindHit.None) {
    val completion = message.completion ?: return
    var open by rememberSaveable(message.id) { mutableStateOf(false) }
    val context = LocalContext.current
    val words = uiTextLookup()
    val note = completion.kind == "note"
    val kind = when (completion.kind) {
        "helper" -> BeaconEventKind.Helper
        "process" -> BeaconEventKind.Process
        "note" -> BeaconEventKind.Notice
        else -> BeaconEventKind.Cron
    }
    val schedule = kind == BeaconEventKind.Cron
    val failure = if (schedule) completion.failure else null
    val status = if (failure != null) dev.hermes.android.CompletionStatus.Failed else completion.status
    val state = if (note) BeaconEventState.None else when (status) {
        dev.hermes.android.CompletionStatus.Done -> BeaconEventState.Done
        dev.hermes.android.CompletionStatus.Failed -> BeaconEventState.Failed
        dev.hermes.android.CompletionStatus.Stopped -> BeaconEventState.None
    }
    val statusText = when (status) {
        dev.hermes.android.CompletionStatus.Done -> uiText("Done")
        dev.hermes.android.CompletionStatus.Failed -> uiText("Failed")
        dev.hermes.android.CompletionStatus.Stopped -> uiText("Stopped")
    }
    val kindLabel = if (note) null else completionKindLabel(kind, words)
    val title = failure?.name ?: completion.headline(words)
    val failureLine = failure?.let { failureWords(it, words) }
    val timeLabel = messageTimeLabel(message.recordedAt, java.util.TimeZone.getDefault(), uiLocale(), is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current))
    // #524: a schedule's result is the message, so its words stand in the card at six lines and open whole on a tap, as a side answer does.
    val density = LocalDensity.current
    val fold = with(density) { MaterialTheme.typography.bodyLarge.lineHeight.toPx() } * 6
    val foldHeight = with(density) { fold.toDp() }
    var full by remember(message.transcriptKey) { mutableIntStateOf(0) }
    val cut = schedule && full > fold
    val spoken = uiText(if (open) "Expanded" else "Collapsed")
    val cardTap = if (schedule && (cut || open || failure != null)) Modifier
        .clickable(onClickLabel = uiText(if (open) "Collapse" else "Expand")) { open = !open }
        .semantics { stateDescription = spoken } else Modifier
    val headTap = if (schedule) Modifier else Modifier.clickable(onClickLabel = uiText(if (open) "Hide details" else "Details")) { open = !open }
    Surface(
        Modifier.padding(top = 10.dp).widthIn(max = maxWidth).fillMaxWidth(),
        shape = RoundedCornerShape(BeaconCorners.Card), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = findBorder(findHit) ?: androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)),
    ) {
        // The tag rides the tap, so the card's own node says what a tap will do and whether it is open.
        Column(Modifier.testTag("completion-card:" + message.id).then(cardTap)) {
            Row(
                Modifier.fillMaxWidth().then(headTap).padding(12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                EventTile(kind, state)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(if (note) 0.dp else 1.dp)) {
                    if (note) {
                        Text(title, Modifier.testTag("completion-title:" + message.id), style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (kindLabel != null) BeaconEyebrow(kindLabel)
                            Text(statusText, Modifier.testTag("completion-status:" + message.id), style = nativeMetadataStyle(),
                                color = if (status == dev.hermes.android.CompletionStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                        Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (timeLabel != null) Text(timeLabel, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                // A schedule's result that fits leaves no arrow and no tap, so nothing says there is more to open.
                if (!schedule || cut || open || failure != null) Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (failure != null || (open || schedule) && completion.report.isNotBlank()) {
                Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp).then(if (failure == null) Modifier.testTag("completion-report:" + message.id) else Modifier), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (failure != null) {
                        failureLine?.let { Text(it, Modifier.fillMaxWidth().testTag("completion-failure:" + message.id), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        if (open && completion.report.isNotBlank()) SelectionContainer {
                            Text(completion.report, Modifier.fillMaxWidth().testTag("completion-report:" + message.id), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                        }
                    } else if (completion.kind == "process") {
                        Box(Modifier.fillMaxWidth().heightIn(max = 300.dp).clip(RoundedCornerShape(BeaconCorners.Field)).background(MaterialTheme.colorScheme.surfaceContainerLowest).verticalScroll(rememberScrollState()).padding(10.dp)) {
                            Text(completion.report, Modifier.fillMaxWidth().testTag("completion-log:" + message.id), style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace).codeDirection(), color = MaterialTheme.colorScheme.onSurface)
                        }
                    } else if (note) {
                        // Notice output stays plain text: Hermes' command output is never Markdown or a link.
                        Box(Modifier.fillMaxWidth().heightIn(max = 300.dp).clip(RoundedCornerShape(BeaconCorners.Field)).background(MaterialTheme.colorScheme.surfaceContainerLowest).verticalScroll(rememberScrollState()).padding(10.dp)) {
                            Text(completion.report, Modifier.fillMaxWidth().testTag("completion-note:" + message.id), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurface)
                        }
                    } else if (schedule) {
                        // The words stand on the first frame, so their parse waits in the renderer's own cache before it draws.
                        // shortcut: a result past 4 KB parses off the main thread and fills a frame later, as a long reply does; raise this if such a result must hold its six lines at once.
                        remember(completion.report) {
                            completion.report.also { text -> if (text.length <= 4096) MediaCache.markdown.put(text, MediaCache.markdown.get(text) ?: parseNativeMarkdown(text)) }
                        }
                        // Measured unbounded inside the fold, so six lines and a long result stand at the same height on their first frame.
                        Box(Modifier.fillMaxWidth().heightIn(max = if (open) Dp.Infinity else foldHeight).clipToBounds().then(if (cut && !open) Modifier.foldFade() else Modifier).testTag("completion-fold:" + message.id)) {
                            Box(Modifier.wrapContentHeight(Alignment.Top, unbounded = true).onSizeChanged { full = it.height }) {
                                Markdown(completion.report, vm, scope, interactive = false)
                            }
                        }
                    } else {
                        Box(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                            Markdown(completion.report, vm, scope, interactive = false)
                        }
                    }
                    if (failure != null) {
                        val id = scheduledJob?.string("id").orEmpty()
                        if (id.isNotBlank()) Button(onClick = { vm.openBotSchedule(scope?.profile ?: vm.ui.value.profile, id) }, modifier = Modifier.testTag("completion-open-schedule:" + message.id)) {
                            Text(uiText("Open schedule"))
                        }
                    } else Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        TextButton(onClick = { copyMessage(context, vm, "Report", withSessionNames(completion.report)) }, modifier = Modifier.testTag("completion-copy:" + message.id)) {
                            Icon(Icons.Rounded.ContentCopy, null, Modifier.size(16.dp)); Spacer(Modifier.width(6.dp)); Text(uiText("Copy report"))
                        }
                    }
                }
            }
            if (failure == null) scheduledJob?.let { ScheduledPostFooter(message.id, it, vm) }
        }
    }
}

/** The post's execution status or its next run in the phone's own zone. */
internal fun scheduledFooterLine(
    job: JSONObject, now: Instant, zone: ZoneId, is24Hour: Boolean, locale: Locale,
    words: ScheduleWhenWords, nextTemplate: String, notScheduled: String, paused: String, running: String = "Running",
): String = when (scheduledFooterState(job)) {
    ScheduledFooterState.None -> ""
    ScheduledFooterState.Paused -> paused
    ScheduledFooterState.Running -> running
    ScheduledFooterState.Active -> {
        val next = scheduleNextRun(scheduleNextRunAt(job), "", words, now, zone, is24Hour, locale)
        if (next.isBlank()) notScheduled else nextTemplate.replace("{0}", next)
    }
}

/** Row 351: the newest post of a matched job carries Next, Run now and Pause (Resume while paused), using the Schedules screen's actions. */
@Composable
private fun ScheduledPostFooter(messageId: String, job: JSONObject, vm: dev.hermes.android.BeaconViewModel) {
    val state = scheduledFooterState(job)
    if (state == ScheduledFooterState.None) return
    val id = job.string("id")
    var pending by remember(id) { mutableStateOf("") }
    var busy by remember(id) { mutableStateOf(ScheduleBusy.None) }
    val actionScope = rememberCoroutineScope()
    val format = rememberScheduleFormat()
    val whenWords = rememberScheduleWhen()
    val now = rememberNowEvery()
    val historyWhen = remember(whenWords) { ScheduleWhenWords(whenWords.due, whenWords.minutes, "{0}", whenWords.tomorrow) }
    val paused = schedulePaused(job)
    val line = scheduledFooterLine(job, now, ZoneId.systemDefault(), format.is24Hour, format.locale, historyWhen, uiText("Next {0}"), uiText("Not scheduled"), uiText("Paused"), uiText("Running"))
    Column(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 12.dp).testTag("completion-footer:$messageId"),
    ) {
        Text(
            line, Modifier.testTag("completion-next:$messageId"),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary,
        )
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            ScheduleRunNow(id, pending.isBlank(), busy = if (pending == id) busy else ScheduleBusy.None) {
                pending = id; busy = ScheduleBusy.Run
                actionScope.launch {
                    try { runSchedule(vm, job) { refreshSchedules(vm) }.join() } finally { pending = ""; busy = ScheduleBusy.None }
                }
            }
            TextButton(
                onClick = {
                    pending = id; busy = if (paused) ScheduleBusy.Resume else ScheduleBusy.Pause
                    actionScope.launch {
                        try { pauseSchedule(vm, job) { refreshSchedules(vm) }.join() } finally { pending = ""; busy = ScheduleBusy.None }
                    }
                },
                enabled = pending.isBlank(),
                modifier = Modifier.heightIn(min = 48.dp).testTag("schedule-pause:$id"),
            ) { Text(uiText(if (paused) "Resume" else "Pause")) }
        }
    }
}

/** A19/#349: chips under the reply, saying what its tools actually did; a tap opens the schedule, files or notes the chip names. */
@Composable
internal fun ReplyOutcomeChips(tools: List<JSONObject>, modifier: Modifier = Modifier, vm: dev.hermes.android.BeaconViewModel? = null,
    learned: List<LearningNote> = emptyList(), answers: List<String> = emptyList()) {
    val outcomes = remember(tools, answers, learned) {
        replyOutcomes(tools, answers) + listOfNotNull(learnedRows(learned).size.takeIf { it > 0 }?.let { dev.hermes.android.ReplyOutcome.Learned(it) })
    }
    if (outcomes.isEmpty()) return
    var showFiles by remember { mutableStateOf(false) }
    var showLearned by remember { mutableStateOf(false) }
    FlowRow(modifier.fillMaxWidth().padding(start = 2.dp, top = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        outcomes.forEach { outcome ->
            val (icon, text) = when (outcome) {
                is dev.hermes.android.ReplyOutcome.Schedule -> Icons.Rounded.CalendarMonth to (outcome.time.takeIf { it.isNotBlank() }?.let { joinDots(uiText("Scheduled job"), it) } ?: uiText("Scheduled job"))
                is dev.hermes.android.ReplyOutcome.Sent -> Icons.Rounded.Notifications to uiText("Sent to {0}").replace("{0}", outcome.target)
                is dev.hermes.android.ReplyOutcome.Files -> Icons.Rounded.FolderOpen to if (outcome.count == 1) uiText("1 file") else uiText("{0} files").replace("{0}", outcome.count.toString())
                is dev.hermes.android.ReplyOutcome.Learned -> Icons.Rounded.AutoAwesome to uiText("Learned") + " " + outcome.count
            }
            val open: (() -> Unit)? = if (vm == null) null else when (outcome) {
                is dev.hermes.android.ReplyOutcome.Schedule -> { { vm.openBotSchedule(vm.ui.value.profile, outcome.jobId) } }
                is dev.hermes.android.ReplyOutcome.Sent -> null
                is dev.hermes.android.ReplyOutcome.Files -> when (outcome.paths.size) {
                    0 -> null
                    1 -> { { vm.openFile(outcome.paths.single()) } }
                    else -> { { showFiles = true } }
                }
                is dev.hermes.android.ReplyOutcome.Learned -> if (learned.any(::learningNoteHasNode)) { { showLearned = true } } else null
            }
            Box {
                Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.then(if (open != null) Modifier.clickable(role = androidx.compose.ui.semantics.Role.Button, onClick = open) else Modifier).testTag("outcome-chip")) {
                    Row(Modifier.padding(horizontal = 9.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(icon, null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                        Text(text, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                if (outcome is dev.hermes.android.ReplyOutcome.Files) GlassDropdownMenu(showFiles, { showFiles = false }) {
                    outcome.paths.forEach { path ->
                        DropdownMenuItem({ Text(path.substringAfterLast('/').substringAfterLast('\\'), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                            { showFiles = false; vm?.openFile(path) }, Modifier.testTag("outcome-file:$path"))
                    }
                }
            }
        }
    }
    if (showLearned && vm != null) ChatLearningSheet(vm, learned) { showLearned = false }
}

/**
 * A20/#350: one gold mote rises from the ticks of the owner's own message, then fades. Still keeps one steady glow instead,
 * and the caller passes an active moment only for a live vibe event that is not in a call.
 */
@Composable
internal fun ReactionMote(active: Boolean, tier: MotionTier = rememberMotionTier(), modifier: Modifier = Modifier) {
    if (!active) return
    val gold = MaterialTheme.colorScheme.primary
    if (tier == MotionTier.Still || tier == MotionTier.Calm) {
        Box(modifier.size(18.dp).testTag("reaction-glow"), contentAlignment = Alignment.Center) {
            Box(Modifier.size(7.dp).clip(CircleShape).background(gold.copy(alpha = .55f)))
        }
        return
    }
    val rise = remember { Animatable(0f) }
    LaunchedEffect(Unit) { rise.snapTo(0f); rise.animateTo(1f, tween(BeaconMotion.Moment)) }
    Canvas(modifier.size(18.dp).testTag("reaction-mote")) {
        val t = rise.value
        if (t >= 1f) return@Canvas
        val y = size.height * .8f - 24.dp.toPx() * t
        drawCircle(gold.copy(alpha = (1f - t) * .9f), radius = (1.2f + .8f * t).dp.toPx(), center = Offset(size.width / 2f, y))
    }
}

/** A live row arrives once; history, a cache and a reopen are already settled. [play] is true only for a row earned live. */
@Composable
internal fun Modifier.arrivalMoment(play: Boolean): Modifier {
    if (!play) return this
    val arrive = remember { Animatable(0f) }
    LaunchedEffect(Unit) { arrive.animateTo(1f, tween(BeaconMotion.Standard)) }
    return graphicsLayer {
        alpha = .45f + .55f * arrive.value
        val scale = .98f + .02f * arrive.value
        scaleX = scale
        scaleY = scale
        translationY = (1f - arrive.value) * 4.dp.toPx()
    }
}

/**
 * #334/327: the tool's status glyph swaps through the kit, with one gold ripple when a running call finishes live. A card
 * reopened from history is already finished, so its first composition draws nothing. Still swaps the glyph with no motion.
 */
@Composable
internal fun ToolStatusMoment(outcome: ToolOutcome, key: String, modifier: Modifier = Modifier, content: @Composable (ToolOutcome) -> Unit) {
    val tier = rememberMotionTier()
    val gold = MaterialTheme.colorScheme.primary
    var previous by remember(key) { mutableStateOf(outcome) }
    val ripple = remember(key) { Animatable(1f) }
    LaunchedEffect(key, outcome) {
        val finished = outcome == ToolOutcome.Completed || outcome == ToolOutcome.Failed
        val animate = previous == ToolOutcome.Running && finished && tier.moments()
        previous = outcome
        if (animate) {
            ripple.snapTo(0f)
            ripple.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Moment))
        } else ripple.snapTo(1f)
    }
    Box(modifier.size(18.dp), contentAlignment = Alignment.Center) {
        AnimatedContent(
            targetState = outcome,
            transitionSpec = { glyphSwap(tier.moments()) },
            contentAlignment = Alignment.Center,
            label = "tool-status-glyph",
        ) { shown -> content(shown) }
        Canvas(Modifier.matchParentSize().testTag("tool-status-ripple")) {
            val t = ripple.value
            if (t <= 0f || t >= 1f) return@Canvas
            drawCircle(
                gold.copy(alpha = .5f * (1f - t)),
                radius = size.minDimension * (.35f + .5f * t),
                style = Stroke(1.5.dp.toPx()),
            )
        }
    }
}

/** A watched source's picture: the calendar and notifications, then the picture its tools have in Settings. */
internal fun watchSourceIcon(name: String): ImageVector = when {
    name.contains("calendar", ignoreCase = true) -> Icons.Rounded.CalendarMonth
    name.contains("notif", ignoreCase = true) -> Icons.Rounded.Notifications
    else -> toolFamilyGlyph(name, emptyList())
}

/** A22/#352: the pinned Beacon chat's welcome card, turning the watch on in place through the same route Settings uses. */
@Composable
internal fun BeaconWelcomeCard(body: String, onTurnOn: () -> Unit, onDismiss: () -> Unit, busy: Boolean = false, modifier: Modifier = Modifier, sources: List<String> = emptyList(), failure: String = "") {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier.fillMaxWidth().testTag("beacon-welcome-card"),
        shape = RoundedCornerShape(BeaconCorners.Bubble), color = scheme.surfaceContainerHigh,
        border = androidx.compose.foundation.BorderStroke(1.dp, scheme.primary.copy(alpha = .3f)),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BeaconDustMark(36.dp)
                Column(Modifier.weight(1f)) {
                    Text(uiText("Watch for me"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                    if (body.isNotBlank()) Text(body, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
                }
            }
            // The sources this watch reads, by name: many have no picture of their own.
            if (sources.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                sources.take(3).forEach { source ->
                    Row(Modifier.testTag("beacon-welcome-source:$source"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        Icon(watchSourceIcon(source), null, Modifier.size(18.dp), tint = scheme.onSurfaceVariant)
                        Text(ruleSourceLabel(source), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                if (sources.size > 3) Text("+${sources.size - 3}", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            if (failure.isNotBlank()) Text(uiText(failure), Modifier.testTag("beacon-welcome-failure").semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium, color = scheme.error)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onDismiss, enabled = !busy, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("beacon-welcome-not-now")) { Text(uiText("Not now")) }
                Button(onClick = onTurnOn, enabled = !busy, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("beacon-welcome-turn-on")) { Text(uiText("Turn on")) }
            }
        }
    }
}

/** A15/#345: one gold-outlined choice pill for a Hermes question. */
@Composable
internal fun ClarifyChoice(label: String, selected: Boolean = false, enabled: Boolean = true, tag: String = "clarify-choice", onClick: () -> Unit) {
    // The chosen one stays gold while its answer is on the way and nothing can be tapped.
    val gold = enabled || selected
    Surface(
        Modifier.heightIn(min = SettingsKit.TouchMin).clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick)
            .semantics { if (selected) this.selected = true }.testTag(tag),
        shape = RoundedCornerShape(999.dp),
        color = if (selected) MaterialTheme.colorScheme.primary.copy(alpha = .16f) else Color.Transparent,
        border = androidx.compose.foundation.BorderStroke(1.dp, if (gold) MaterialTheme.colorScheme.primary.copy(alpha = .75f) else MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(label, Modifier.wrapContentHeight().padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge, color = if (gold) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
    }
}

/** A12/#343: the words a Hermes approval's own kind earns; null for the ordinary command card. */
internal fun approvalKindKey(prompt: JSONObject): String? = when (prompt.string("approval_kind").trim().ifBlank { prompt.string("kind") }.lowercase()) {
    "access" -> "Open a folder"
    "network" -> "Visit a site"
    "schedule" -> "Schedule this job?"
    "schedule_edit" -> "Change this job?"
    else -> null
}

/** Every title [approvalKindKey] gives; the card shows them through uiText. */
internal val ApprovalKindStrings = listOf("Open a folder", "Visit a site", "Schedule this job?", "Change this job?")

/**
 * PLUGIN-S3: the "always" choice's own words. On a new-job card Hermes' "always" is the grant for new jobs that only message the person
 * (approval/schedule_card.py, tools/cronjob_consent.py CREATE_KEY), and Hermes' own Desktop names it "Always allow new jobs"
 * (apps/desktop/src/i18n/en_approval.ts); an edited job's grant is once-only (:744), so every other card's always allows that one request.
 */
internal fun approvalAlwaysLabel(prompt: JSONObject): String =
    if (approvalKindKey(prompt) == "Schedule this job?") "Always allow new jobs" else "Always allow"

@Composable
internal fun approvalKindTitle(prompt: JSONObject): String? = approvalKindKey(prompt)?.let { uiText(it) }

/** #343: each kind of approval has its picture. */
internal fun approvalPicture(prompt: JSONObject, payment: Boolean): ImageVector = when {
    payment -> Icons.Rounded.CreditCard
    approvalKindKey(prompt) == "Open a folder" -> Icons.Rounded.FolderOpen
    approvalKindKey(prompt) == "Visit a site" -> Icons.Rounded.Language
    approvalKindKey(prompt) in setOf("Schedule this job?", "Change this job?") -> Icons.Rounded.CalendarMonth
    isCommandApproval(prompt) -> Icons.Rounded.Terminal
    else -> Icons.Rounded.PendingActions
}

/** The approval card's title with its kind's picture beside it. */
@Composable
internal fun ApprovalHeading(prompt: JSONObject, title: String, payment: Boolean) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        BeaconEventTile(approvalPicture(prompt, payment), BeaconEventState.None, Modifier.testTag("approval-picture"))
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
    }
}

/** The mono path or host chip, the access chip, and Hermes' risk line, under an approval's title. */
@Composable
internal fun ApprovalKindDetails(prompt: JSONObject) {
    val kind = approvalKindKey(prompt)
    val path = prompt.string("path")
    val host = prompt.string("host", prompt.string("url").substringAfter("://").substringBefore('/'))
    val label = prompt.string("label")
    val access = prompt.string("access").lowercase()
    val risk = prompt.string("risk")
    val denied = prompt.optBoolean("smart_denied")
    val accessLabel = when {
        access in setOf("write", "read_write", "readwrite", "rw") -> uiText("Read & write")
        access == "read" || kind == "Open a folder" -> uiText("Read")
        else -> ""
    }
    if (path.isNotBlank()) ChipLine(path, accessLabel)
    if (host.isNotBlank()) ChipLine(host, label)
    if (risk.isNotBlank()) Row(Modifier.fillMaxWidth().testTag("approval-risk"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Rounded.Info, null, Modifier.size(15.dp), tint = if (denied) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        Text(risk, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = if (denied) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ChipLine(value: String, tag: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Surface(shape = RoundedCornerShape(BeaconCorners.Chip), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
            Text(value.take(160), Modifier.padding(horizontal = 8.dp, vertical = 4.dp).testTag("approval-chip"), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (tag.isNotBlank()) Surface(shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.primary.copy(alpha = .12f)) {
            Text(tag, Modifier.padding(horizontal = 8.dp, vertical = 2.dp), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.primary, maxLines = 1)
        }
    }
}
