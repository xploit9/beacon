// Beacon's own design: Hermes Relay has no agent card. The halo is BeaconSignal's motion (Components.kt) around ChatAvatar's mark.
package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.HelpersAtWork
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * What the persistent assistant is doing, most relevant first. One value feeds the chat header, the drawer card and every
 * History row (idea 320/336): a chat that thinks, writes, runs a tool or waits on you says so by its ring, not by a spinner.
 */
internal enum class BeaconPresence { Idle, Thinking, Writing, Tool, NeedsYou, OnCall, Offline }

/** The living mark is a 72% avatar; on a call it grows into the state, with the ring kept around it. */
internal fun beaconMarkAvatarSize(size: Dp, presence: BeaconPresence): Dp = size * when (presence) {
    BeaconPresence.OnCall -> .88f
    else -> .72f
}

/** The words for a live state; [idle] (the last message, or the tagline) when there is none. */
@Composable internal fun beaconStatus(presence: BeaconPresence, idle: String): String = when (presence) {
    BeaconPresence.OnCall -> uiText("On a call")
    BeaconPresence.NeedsYou -> uiText("Needs you")
    BeaconPresence.Tool -> uiText("Using a tool")
    BeaconPresence.Writing -> uiText("Writing…")
    BeaconPresence.Thinking -> uiText("Thinking…")
    BeaconPresence.Offline -> uiText("Offline")
    BeaconPresence.Idle -> idle
}

/**
 * Whether the assistant is on a call or running a turn. The flows are cut down to two booleans, so a streamed token or a call
 * meter reading does not recompose the history list. [historyPresence] is the same History state the row shows.
 */
@Composable internal fun rememberBeaconPresence(vm: BeaconViewModel, assistantSessionId: String, historyPresence: BeaconPresence = BeaconPresence.Idle, connected: Boolean = true): BeaconPresence {
    val onCall by remember(vm) { vm.app.calls.state.map { it.active }.distinctUntilChanged() }.collectAsStateWithLifecycle(vm.app.calls.state.value.active)
    val live by remember(vm, assistantSessionId, connected) {
        vm.chat.map { chat -> if (assistantSessionId.isNotBlank() && chat.sessionId == assistantSessionId) chatPresenceOf(chat, false, connected) else BeaconPresence.Idle }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(BeaconPresence.Idle)
    return when {
        onCall -> BeaconPresence.OnCall
        live != BeaconPresence.Idle -> live
        historyPresence != BeaconPresence.Idle -> historyPresence
        !connected -> BeaconPresence.Offline
        else -> BeaconPresence.Idle
    }
}

/**
 * The 2 dp presence ring: a breathing gold halo while thinking, the kit's turning arc while writing or running a tool, an
 * amber arc at one o'clock for a question, a still sage ring on a call, and a dashed grey outline offline. Idle draws nothing.
 * Only Full loops; Calm plays one pass; Still holds the end state, and nothing draws a frame once it settles.
 * A working ring that goes idle closes its circle once (row 336); [chat] says whose it is, so another chat's never closes here.
 */
@Composable
internal fun BeaconPresenceRing(presence: BeaconPresence, diameter: Dp = 48.dp, modifier: Modifier = Modifier, animate: Boolean = true, label: String? = null, tier: MotionTier? = null, chat: String = "") {
    var worked by remember(chat) { mutableStateOf(false) }
    val working = presence == BeaconPresence.Thinking || presence == BeaconPresence.Writing || presence == BeaconPresence.Tool
    if (presence != BeaconPresence.Idle) SideEffect { worked = working }
    if (presence == BeaconPresence.Idle) {
        if (worked && animate && (tier ?: rememberMotionTier()).moments()) BeaconRingClose(diameter, modifier) { worked = false }
        return
    }
    val activeTier = tier ?: rememberMotionTier()
    val hues = rememberBeaconHues()
    val gold = MaterialTheme.colorScheme.primary
    val outline = MaterialTheme.colorScheme.outline
    when (presence) {
        BeaconPresence.Writing, BeaconPresence.Tool -> Box(modifier.size(diameter).testTag("presence-ring")) {
            BeaconWorkingRing(diameter = diameter, working = true, modifier = Modifier.matchParentSize(), tier = if (animate) activeTier else MotionTier.Still, label = label)
        }
        BeaconPresence.Thinking -> {
            val clock = rememberBeaconClock(animate && activeTier == MotionTier.Full)
            Canvas(modifier.size(diameter).testTag("presence-ring").then(if (label.isNullOrBlank()) Modifier else Modifier.clearAndSetSemantics { contentDescription = label.orEmpty() })) {
                val stroke = 2.dp.toPx()
                val alpha = if (animate && activeTier == MotionTier.Full) .25f + .1f * kotlin.math.sin(clock.floatValue * 2.618f) else .3f
                drawCircle(gold.copy(alpha = alpha), radius = (size.minDimension - stroke) / 2f, style = Stroke(stroke))
            }
        }
        BeaconPresence.NeedsYou -> Canvas(modifier.size(diameter).testTag("presence-ring")) {
            val stroke = 2.5.dp.toPx()
            drawArc(hues.attention, -82f, 72f, false, Offset(stroke / 2f, stroke / 2f), Size(size.width - stroke, size.height - stroke), style = Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
        BeaconPresence.OnCall -> Canvas(modifier.size(diameter).testTag("presence-ring")) {
            val stroke = 2.dp.toPx()
            drawCircle(hues.ok.copy(alpha = .8f), (size.minDimension - stroke) / 2f, style = Stroke(stroke))
        }
        BeaconPresence.Offline -> Canvas(modifier.size(diameter).testTag("presence-ring")) {
            val stroke = 1.5.dp.toPx()
            drawCircle(outline.copy(alpha = .7f), (size.minDimension - stroke) / 2f, style = Stroke(stroke, pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx()))))
        }
        BeaconPresence.Idle -> Unit
    }
}

/** The reply landed: the circle closes over the first two thirds, then fades; nothing draws after that. */
@Composable private fun BeaconRingClose(diameter: Dp, modifier: Modifier, onClosed: () -> Unit) {
    val gold = MaterialTheme.colorScheme.primary
    val closed = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        closed.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Moment))
        onClosed()
    }
    Canvas(modifier.size(diameter).testTag("presence-ring-closing")) {
        val stroke = 2.dp.toPx()
        drawArc(gold.copy(alpha = (3f * (1f - closed.value)).coerceIn(0f, 1f)), -90f, (closed.value * 1.5f).coerceAtMost(1f) * 360f, false,
            Offset(stroke / 2f, stroke / 2f), Size(size.width - stroke, size.height - stroke), style = Stroke(stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round))
    }
}

/**
 * Row 424: what Hermes just learned gathers into the mark while the learned card's dust flies to it
 * ([LearnedDustFlightHost], Full motion only). No lesson, no frames.
 */
@Composable private fun BeaconDustGather(modifier: Modifier) {
    val lesson = (LocalLearnedDustFlight.current ?: LearnedDustFlightBus.host).flight.value?.id
    var heard by remember { mutableStateOf<String?>(null) }
    if (lesson != null) SideEffect { heard = lesson }
    var over by remember(heard) { mutableStateOf(false) }
    if (heard == null || over) return
    val gold = MaterialTheme.colorScheme.primary
    val gathered = remember(heard) { Animatable(0f) }
    LaunchedEffect(heard) {
        gathered.animateTo(1f, BeaconMotion.standard<Float>(LEARNED_FLIGHT_MILLIS + BeaconMotion.Emphasis))
        over = true
    }
    Canvas(modifier.testTag("beacon-dust-gather")) {
        val t = gathered.value
        val from = size.minDimension * .8f
        val distance = from + (size.minDimension * .36f - from) * t
        repeat(LearnedSpecks) { index ->
            val angle = index / LearnedSpecks.toFloat() * 6.2832f + t
            drawCircle(gold.copy(alpha = .85f * kotlin.math.sin(t * kotlin.math.PI.toFloat()).coerceAtLeast(0f)), (1f + (index % 2)) * .7.dp.toPx(),
                center + Offset(kotlin.math.cos(angle) * distance, kotlin.math.sin(angle) * distance))
        }
    }
}

/** A live state is the brand gold; the last message stays muted. */
@Composable internal fun BeaconStatusText(text: String, presence: BeaconPresence, style: TextStyle, modifier: Modifier = Modifier) {
    val live = presence != BeaconPresence.Idle
    Text(text, modifier, color = if (live) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, style = style,
        fontWeight = if (live) FontWeight.Medium else null, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

/**
 * The assistant's mark: at rest while idle, in the halo of the turning gold dust core while it works or is on a call. The core is
 * still when the phone removes animations; [animate] is false while the mark is off screen.
 */
@Composable internal fun BeaconPresenceMark(
    title: String, presence: BeaconPresence, modifier: Modifier = Modifier, size: Dp = 60.dp,
    animate: Boolean = true, unread: Boolean = false, description: String? = null, helpers: HelpersAtWork = HelpersAtWork(),
    avatarModifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val avatar by animateDpAsState(beaconMarkAvatarSize(size, presence), if (animate) tween(BeaconMotion.Emphasis) else snap(), label = "beacon-mark-avatar")
    val avatarRadius = with(LocalDensity.current) { avatar.toPx() / 2f }
    Box(modifier.size(size).testTag("beacon-presence-mark"), contentAlignment = Alignment.Center) {
        // The avatar's disc is see-through, so the signal's own ring and dot are cut away behind it; only the halo shows around it.
        val halo = Modifier.drawWithContent { val content = this; clipPath(Path().apply { addOval(Rect(center, avatarRadius)) }, ClipOp.Difference) { content.drawContent() } }.testTag("beacon-dust-core")
        // The dust core is "working" and the living call state: an idle mark has no halo and draws no frames.
        if (animate && presence in setOf(BeaconPresence.Thinking, BeaconPresence.Writing, BeaconPresence.Tool, BeaconPresence.OnCall)) {
            if (presence == BeaconPresence.OnCall) BeaconDustCore(size * 1.08f, halo) else BeaconDustCore(size, halo)
        }
        ChatAvatar(title, "beacon", size = avatar, modifier = avatarModifier.testTag("beacon-presence-avatar"), beacon = true, description = description)
        BeaconPresenceRing(presence, avatar + 3.dp, Modifier.align(Alignment.Center), animate, label = description)
        if (animate) BeaconDustGather(Modifier.matchParentSize())
        HelperOrbit(helpers, Modifier.matchParentSize(), countAt = Alignment.BottomEnd, animate = animate, spoken = false)
        // Where the avatar's rim meets its top-right, cut from the card by a ring of the card's own surface.
        if (unread) Box(Modifier.align(Alignment.TopEnd).padding(top = size * .14f, end = size * .14f).size(12.dp)
            .border(2.dp, scheme.surfaceContainerHigh, CircleShape).padding(2.dp).clip(CircleShape).background(scheme.primary).testTag("unread-dot"))
    }
}

/**
 * Beacon in the drawer, above History: the always-there agent, not one more chat row. No pin, no time; the status line says what
 * it is doing, else the last message. [isOpen] outlines it in the brand gold while its tab is open.
 */
@Composable internal fun BeaconPresenceCard(
    title: String, idle: String, presence: BeaconPresence, unread: Boolean, isOpen: Boolean, animate: Boolean, onClick: () -> Unit,
    canCall: Boolean = false, onCall: () -> Unit = {}, modifier: Modifier = Modifier, helpers: HelpersAtWork = HelpersAtWork(),
    avatarModifier: Modifier = Modifier, titleModifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(BeaconCorners.Panel)
    val name = plainTitle(title)
    val status = beaconStatus(presence, idle)
    val unreadLabel = uiText("Unread reply")
    val spoken = listOf(name, status, helpersAtWorkWords(helpers)).filter(String::isNotBlank).joinToString(", ")
    // navigation-beacon is the tag of the drawer item this card replaces.
    Box(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 8.dp).testTag("navigation-beacon").then(modifier)) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 72.dp).clip(shape).background(scheme.surfaceContainerHigh)
                // A soft diagonal wash, strongest behind the mark and gone before the text, so the text keeps its contrast.
                .background(Brush.linearGradient(0f to scheme.primary.copy(alpha = .12f), .6f to scheme.primary.copy(alpha = .03f), 1f to scheme.primary.copy(alpha = 0f)))
                .border(if (isOpen) BorderStroke(1.5.dp, scheme.primary) else BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = .6f)), shape)
                .clickable(role = Role.Button, onClick = onClick)
                .semantics { if (isOpen) selected = true; contentDescription = spoken; if (unread) stateDescription = unreadLabel }
                .testTag("history-beacon-row")
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BeaconPresenceMark(title, presence, animate = animate, unread = unread, helpers = helpers, avatarModifier = avatarModifier)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(name, titleModifier, color = scheme.onSurface, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold), maxLines = 1, overflow = TextOverflow.Ellipsis)
                BeaconStatusText(status, presence, MaterialTheme.typography.bodyMedium)
            }
            Spacer(Modifier.width(10.dp))
            BeaconCallButton(enabled = canCall, onCall = onCall)
        }
    }
}

/** Calls the assistant straight from the drawer: a gold circle that gives a little under the finger. */
@Composable private fun BeaconCallButton(enabled: Boolean, onCall: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val press = remember { MutableInteractionSource() }
    val pressed by press.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .9f else 1f, label = "call-press")
    FilledIconButton(
        onClick = onCall, enabled = enabled, shape = CircleShape, interactionSource = press,
        colors = IconButtonDefaults.filledIconButtonColors(containerColor = scheme.primary, contentColor = scheme.onPrimary),
        modifier = Modifier.minimumInteractiveComponentSize().size(44.dp).graphicsLayer { scaleX = scale; scaleY = scale }.testTag("beacon-card-call"),
    ) { Icon(Icons.Rounded.Call, assistantText("Call Beacon"), Modifier.size(22.dp)) }
}
