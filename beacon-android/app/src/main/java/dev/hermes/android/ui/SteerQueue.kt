package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import dev.hermes.android.fileNotSent
import dev.hermes.android.inBox
import dev.hermes.android.TURN_STOPPED
import dev.hermes.android.notSent
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.AltRoute
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.QueueBoxAction
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.CHAT_GONE_OUTCOME
import dev.hermes.android.queueBoxAction
import dev.hermes.android.savingLocally
import dev.hermes.android.queueBoxSaysNotSent
import dev.hermes.android.queueButtonLabel
import dev.hermes.android.sendAtPending
import dev.hermes.android.waitingForConnection
import dev.hermes.android.waitsForBeaconReopen
import dev.hermes.android.isNoteCompletion
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin

/*
 * queue-design-129: how a message sent while Beacon replies looks and moves.
 *
 * - The composer says what a tap will do: an intent chip (Steer in the accent, Queue in the info color) that one tap flips, and a send
 *   button whose glyph and tone follow it.
 * - Waiting messages are ghosts of the owner's own bubbles: the same shape and side, translucent gold, numbered in send order, in a tray
 *   docked on the composer: the next messages waiting to go.
 * - When one goes (Steer, Send, Retry, the drain after a reply) its ghost shows a running line while Hermes takes it, then lifts off and
 *   flies to its place in the chat, turning solid gold on the way; a steer typed straight in flies from the field. One continuous hand-off.
 * - The reply a steer joined quotes it at its top, the way a chat quotes what it answers, and glows once when Hermes takes it.
 * Motion off: all instant. Nothing here changes what is posted to Hermes or when.
 */

// ---------------------------------------------------------------- presentation rules (JVM: SteerQueuePresentationTest)

/** What the composer's send does while a reply runs. */
internal enum class BusyIntent { Steer, Queue, Command }

/**
 * The intent for these words: a typed /queue queues, a slash command runs, files can only wait, and so does anything typed while Hermes asks a
 * question (a steer would sit unseen behind the question card); otherwise the owner's choice.
 */
internal fun busyIntent(slash: Boolean, hasFiles: Boolean, busyAction: String, explicitQueue: Boolean, question: Boolean = false): BusyIntent = when {
    explicitQueue -> BusyIntent.Queue
    slash -> BusyIntent.Command
    hasFiles || question || busyAction == "queue" -> BusyIntent.Queue
    else -> BusyIntent.Steer
}

/** The intent chip flips Steer and Queue only when both are possible: never for a command, a typed /queue, files or while Hermes asks a question. */
internal fun busyIntentFlips(slash: Boolean, hasFiles: Boolean, explicitQueue: Boolean, question: Boolean = false): Boolean = !slash && !hasFiles && !explicitQueue && !question

/**
 * A box row's one action. While Hermes asks a question a waiting message is not offered as a steer (steerQueued would leave it queued); a message
 * that never left the phone (offline) goes by itself once Hermes answers, so it has no Retry (Root msg_79062e2ac91f): swipe or Remove still work.
 */
internal fun queueRowAction(item: QueuedMessage, replying: Boolean, question: Boolean, refused: Boolean = false, maySteer: Boolean = !question): QueueBoxAction = when {
    // Row 512: a message the plugin itself refused with a 403 offers Hermes' own connection check, and only while it waits (once sent, removed or
    // cancelled it is an ordinary row again: Retry or nothing).
    item.waitingForConnection() && item.held.isNotBlank() && !item.waitsForBeaconReopen() ->
        if (replying || item.sendAtPending()) QueueBoxAction.None else QueueBoxAction.Send
    refused && item.waitingForConnection() -> QueueBoxAction.CheckConnection
    item.waitingForConnection() -> QueueBoxAction.None
    else -> queueBoxAction(item, replying).let { if (!maySteer && it == QueueBoxAction.Steer) QueueBoxAction.None else it }
}

/** Row 512: the line of a message the plugin itself refused (a 403 at the door), and the button beside it, which opens Hermes' own connection check (Settings). */
internal const val SOCKET_REFUSED_LINE = "Not sent yet. Hermes refuses the connection."
internal const val SOCKET_REFUSED_ACTION = "Check connection"

/**
 * The words at the foot of a box row's ghost, where a sent bubble shows its time (Root msg_79062e2ac91f): "Not sent" alone for a message Hermes
 * cancelled before it started, "Not sent · <why>" for a file that did not get through or a deleted chat, "Offline" or "Waiting" for one that never left the
 * phone; none for a held one or one behind a reply. Each word is a catalogue key. Row 512: a message the plugin itself refused (a 403 at the door) says so
 * instead of Offline, while it waits to go by itself, and the ones queued behind it say nothing rather than the phone's own Offline beside it.
 */
internal fun queueRowNote(item: QueuedMessage, refused: Boolean = false, behindRefusal: Boolean = false, offline: Boolean = true): List<String> = when {
    item.waitingForConnection() && item.held.isBlank() && refused -> listOf(SOCKET_REFUSED_LINE)
    // The saved retry reason outlives the outage while the box drains, and Hermes can answer while its live link does not: the row still says it waits.
    // One typed while Beacon's chat still opens waits as well: an opening that fails makes it a "Not sent" row of its own.
    item.waitingForConnection() && (item.held.isBlank() || item.waitsForBeaconReopen()) -> if (behindRefusal) emptyList() else listOf(if (offline) "Offline" else "Waiting")
    // 214 (UX-IDEAS-R2): an upload cannot fail for a row with no file. A text-only row whose link was spent three times is plainly Not sent,
    // which is the same words a cancelled message gets, because the owner's next step is the same: Send it again.
    item.fileNotSent() && item.attachments.isEmpty() -> listOf("Not sent")
    item.fileNotSent() -> listOf("Not sent", "Upload failed")
    item.notSent() && item.outcome == CHAT_GONE_OUTCOME -> listOf("Not sent", "Its chat was deleted")
    item.notSent() -> listOf("Not sent")
    else -> emptyList()
}

/** How a row of the box reads. */
internal enum class QueueRowLook { Waiting, Held, NotSent, Offline }

/**
 * 214 (UX-IDEAS-R2): what a row whose file could not get through can still do beside its Send, which tries that same file again. Its words can go
 * without it ([SendWithoutFile]); a row that holds only the file has no words to send, and its file cannot pass, so it offers to remove it
 * ([RemoveFile]). Nothing else has a file action.
 */
internal enum class QueueFileAction { SendWithoutFile, RemoveFile, None }

internal fun queueFileAction(item: QueuedMessage): QueueFileAction = when {
    !item.fileNotSent() || item.attachments.isEmpty() -> QueueFileAction.None
    item.text.isNotBlank() -> QueueFileAction.SendWithoutFile
    else -> QueueFileAction.RemoveFile
}

/**
 * A Stop holds what waits behind the stopped reply until the owner's Send (Root msg_3131d7be908c: never stuck). Its row says it waits for them, not the
 * reply's "Interrupted", which stays on the reply.
 */
internal fun heldForYou(held: String): Boolean = dev.hermes.android.data.TurnLine.decode(held).phone == TURN_STOPPED

internal fun queueRowLook(item: QueuedMessage, nowMs: Long = System.currentTimeMillis()): QueueRowLook = when {
    // A row on its way to the chat (sending, or Hermes has it) is the owner's message going, never "Not sent" (UX-REVIEW-FINAL-129 P0-1).
    !item.inBox() -> QueueRowLook.Waiting
    item.held.isNotBlank() && !item.waitsForBeaconReopen() && !item.fileNotSent() -> QueueRowLook.Held
    item.waitingForConnection() -> QueueRowLook.Offline
    queueBoxSaysNotSent(item) -> QueueRowLook.NotSent
    item.sendAtPending(nowMs) -> QueueRowLook.Held
    else -> QueueRowLook.Waiting
}

/** The send order of each waiting row (1, 2, 3 ..., oldest first); a row that was not sent, or is held, has no number. */
internal fun queueOrder(items: List<QueuedMessage>): Map<String, Int> {
    var next = 0
    return items.mapNotNull { item -> if (queueRowLook(item) == QueueRowLook.Waiting) item.id to ++next else null }.toMap()
}

/** How long a box row's last place still starts a hand-off. */
internal const val HAND_OFF_SOURCE_MS = 1_200L
/** How old a steer typed straight in may be when its bubble first shows and still fly from the field (a busy phone can take a second to draw it). */
internal const val HAND_OFF_FIELD_MS = 3_000L

/**
 * Where a new own bubble flies in from, or null when it simply appears: its box row, still on screen or gone within [HAND_OFF_SOURCE_MS] ([row] = its
 * place and when it was last on screen), or (a steer typed straight in) the composer's field when that steer is that new. A bubble already claimed,
 * or an older one scrolled back into view, never flies.
 */
internal fun handOffFrom(message: QueuedMessage, nowMs: Long, row: Pair<Rect, Long>?, field: Rect?, claimed: Boolean): Rect? = when {
    claimed -> null
    message.state !in setOf("sending", "accepted", "unknown", "sent", "settled") -> null
    row != null && nowMs - row.second <= HAND_OFF_SOURCE_MS -> row.first
    message.kind == "steer" && message.state == "sending" && field != null && nowMs - message.createdAt in 0..HAND_OFF_FIELD_MS -> field
    else -> null
}

/** How long a sending row stays in the tray, its line running, for Hermes' answer before it flies anyway (its bubble then shows one grey tick). */
internal const val HOLD_MAX_MS = 1_200L

/** Whether a sending row held in the tray should go now: Hermes answered (any state but "sending"), or it waited [HOLD_MAX_MS]. */
internal fun holdEnds(state: String, heldForMs: Long): Boolean = state != "sending" || heldForMs >= HOLD_MAX_MS

/** A message that came back to the box ("queued": the steer was refused safely, or the send stopped before it went) does not fly. */
internal fun handOffCancelled(state: String): Boolean = state == "queued"

/**
 * The rows that just left the box for the chat and that the chat draws as the phone's own copy ([ownCopies]: [localCopies], the bubble their ghost
 * flies to), so the tray keeps
 * them, with their running line, until their flight starts: last frame's box ids now on their way, in any state out of the box (a fast Hermes
 * answers within the frame: fixrev-queue2's drain went queued -> accepted in two frames). One Hermes already shows as its saved row has no bubble
 * to fly to, so it is not kept (fixrev-queue2: the box's Send drew it there and in the tray for 2 s). Removed or edited away: not in the list.
 */
internal fun departingRows(shownBefore: Collection<String>, boxIds: Set<String>, ownCopies: Set<String>): List<String> =
    shownBefore.filter { it !in boxIds && it in ownCopies }

/**
 * The steer the running reply quotes: the newest steer Hermes took and has not saved as a row yet, and only when nothing the owner prompted
 * since (a saved prompt row, or a message of theirs that went after it) started a newer turn: an older copy that outlived its turn never
 * quotes into a later reply. Null when there is none or no reply runs.
 */
internal fun joinedSteer(queued: List<QueuedMessage>, messages: List<Message>, replying: Boolean): QueuedMessage? {
    if (!replying) return null
    val steer = queued.lastOrNull { it.kind == "steer" && it.state == "accepted" && it.rowId.isBlank() && it.text.isNotBlank() } ?: return null
    val since = maxOf(steer.createdAt, steer.sentAt)
    val newerPrompt = messages.any { (it.isNoteCompletion || it.role == "user" && it.displayKind != "steer") && epochMillis(it.recordedAt) > since } ||
        queued.any { it.kind == "queue" && it.state in setOf("sending", "accepted", "sent", "settled") && it.createdAt > since }
    return steer.takeUnless { newerPrompt }
}

/** The ghost's place at [t] between its two places. */
internal fun lerpRect(a: Rect, b: Rect, t: Float): Rect =
    Rect(a.left + (b.left - a.left) * t, a.top + (b.top - a.top) * t, a.right + (b.right - a.right) * t, a.bottom + (b.bottom - a.bottom) * t)

// ---------------------------------------------------------------- the hand-off (one state per chat screen)

/**
 * How a hand-off moves (owner's reference, Root msg_dd4c5f07ab49: the more often an action happens, the less it should animate). A plain send
 * (the drain, Send, Retry) is the most frequent: a short, low glide. A steer is rarer and changes the running reply: the fuller arc.
 */
internal data class HandOffMotion(val durationMs: Int, val liftDp: Float, val shadowDp: Float)
internal fun handOffMotion(kind: String): HandOffMotion = if (kind == "steer") HandOffMotion(460, 22f, 12f) else HandOffMotion(240, 6f, 4f)

internal class HandOffFlight(val id: String, val text: String, from: Rect, val fromRow: Boolean, val motion: HandOffMotion = handOffMotion("queue")) {
    var from by mutableStateOf(from)
    var target by mutableStateOf<Rect?>(null)
    var state by mutableStateOf("sending")
    var flying by mutableStateOf(false)
    var landed by mutableStateOf(false)
}

@Stable internal class HandOffState {
    private val rows = HashMap<String, Rect>()
    private val present = HashSet<String>()
    private val leftAt = HashMap<String, Long>()
    private val claimed = HashSet<String>()
    /** The composer field's place, for a steer typed straight in. */
    var field: Rect? = null
    var origin by mutableStateOf(Offset.Zero)
    val flights = mutableStateListOf<HandOffFlight>()
    /** Rows that left the box for the chat and stay in the tray, sending, until their flight starts (id -> since when). */
    val holding = mutableStateMapOf<String, Long>()

    fun noteRow(id: String, bounds: Rect) { if (bounds.width > 0f && bounds.height > 0f) rows[id] = bounds }
    fun rowPlace(id: String): Rect? = rows[id]
    /** A box row is on screen (it may sit still for minutes, so presence, not its last move, says its place is current). */
    fun rowShown(id: String) { present += id; leftAt.remove(id); claimed -= id }  // back in the box: its next departure flies again
    fun rowGone(id: String) { present -= id; leftAt[id] = System.currentTimeMillis() }
    fun hold(id: String) { if (id !in holding) holding[id] = System.currentTimeMillis() }
    fun release(id: String) { holding.remove(id) }
    fun claim(message: QueuedMessage): HandOffFlight? {
        val now = System.currentTimeMillis()
        val seen = if (message.id in present || message.id in holding) now else leftAt[message.id]
        val row = rows[message.id]?.let { place -> seen?.let { place to it } }
        val from = handOffFrom(message, now, row, field, message.id in claimed)
        claimed += message.id
        leftAt.remove(message.id)
        return from?.let { HandOffFlight(message.id, message.text, it, fromRow = row?.first == it, motion = handOffMotion(message.kind)) }
    }
    fun start(flight: HandOffFlight) { if (flights.none { it === flight }) flights += flight }
    fun land(flight: HandOffFlight) { flight.landed = true; flights.remove(flight); release(flight.id); rows.remove(flight.id) }
}

internal val LocalHandOff = staticCompositionLocalOf<HandOffState?> { null }

/** The tray the box and its ghosts sit on: one step under the composer, so the composer reads on top. */
@Composable private fun trayColor() = MaterialTheme.colorScheme.surfaceContainer

/** A waiting message uses a tint of the chat accent. Not sent warms toward the error tone; held or offline go quiet. */
@Composable private fun ghostColor(look: QueueRowLook): Color {
    val scheme = MaterialTheme.colorScheme
    val dark = scheme.background.luminance() < .5f
    return when (look) {
        QueueRowLook.NotSent -> lerp(trayColor(), scheme.error, if (dark) .2f else .12f)
        QueueRowLook.Offline, QueueRowLook.Held -> lerp(trayColor(), scheme.onSurface, .08f)
        QueueRowLook.Waiting -> lerp(trayColor(), scheme.primary, if (dark) .3f else .17f)
    }
}

/** The ghosts in flight, over the whole chat screen (the caller gives it the screen's bounds). */
@Composable internal fun HandOffOverlay(state: HandOffState, modifier: Modifier = Modifier, drawn: Set<String>? = null) {
    // The ghosts are placed by physical offsets from root bounds; in RTL a start-aligned zero-size child would sit at the right edge and throw
    // every ghost an overlay's width off screen (REVIEW-5LANES-129 #10), so the layer is anchored to the absolute top-left.
    Box(modifier.onGloballyPositioned { state.origin = it.positionInRoot() }, contentAlignment = AbsoluteAlignment.TopLeft) {
        // A ghost shows only while the chat draws the copy it flies to ([drawn]): in the frame Hermes' saved row takes that copy's place, it goes too.
        state.flights.forEach { flight -> key(flight) { HandOffGhost(state, flight, shown = drawn == null || flight.id in drawn) } }
    }
}

@Composable private fun HandOffGhost(state: HandOffState, flight: HandOffFlight, shown: Boolean) {
    val progress = remember(flight) { Animatable(0f) }
    LaunchedEffect(flight) {
        // A row kept in the tray while it sends goes when Hermes answers (or after HOLD_MAX_MS); one that came back to the box stays there.
        state.holding[flight.id]?.let { since ->
            while (!holdEnds(flight.state, System.currentTimeMillis() - since)) withFrameNanos { }
            state.rowPlace(flight.id)?.let { flight.from = it }
        }
        if (handOffCancelled(flight.state)) { state.land(flight); return@LaunchedEffect }
        // The bubble lays out in the frame it appears; a bubble that never lays out (scrolled away) just shows.
        repeat(3) { if (flight.target == null) withFrameNanos { } }
        if (flight.target != null) {
            flight.flying = true
            state.release(flight.id)
            progress.animateTo(1f, tween(flight.motion.durationMs, easing = CubicBezierEasing(.2f, 0f, 0f, 1f)))
        }
        state.land(flight)
    }
    if (!flight.flying || !shown) return
    val scheme = MaterialTheme.colorScheme
    val rowFill = ghostColor(QueueRowLook.Waiting)
    val density = LocalDensity.current
    val lift = with(density) { flight.motion.liftDp.dp.toPx() }
    Box(Modifier
        .layout { measurable, _ ->
            val t = progress.value
            val r = lerpRect(flight.from, flight.target ?: flight.from, t)
            val placeable = measurable.measure(Constraints.fixed(r.width.roundToInt().coerceAtLeast(1), r.height.roundToInt().coerceAtLeast(1)))
            // An arc: it rises a little above the straight line mid-flight, like a thrown card.
            layout(0, 0) { placeable.place((r.left - state.origin.x).roundToInt(), (r.top - state.origin.y - lift * sin(PI * progress.value).toFloat()).roundToInt()) }
        }
        .graphicsLayer {
            shadowElevation = flight.motion.shadowDp.dp.toPx() * sin(PI * progress.value).toFloat()
            shape = if (flight.fromRow) bubbleShape(own = true, joinedTop = false, tail = true) else fieldToBubble(progress.value)
            clip = true
        }
        .drawWithContent { drawRect(lerp(rowFill, scheme.primaryContainer, progress.value)); drawContent() }
        // The ghost is a picture of the message in motion: TalkBack and finders read the bubble it becomes, not it.
        .testTag("hand-off-ghost:${flight.id}").clearAndSetSemantics { }) {
        // The tray's words fade out as the bubble's fade in, each at its own width, so nothing reflows mid-flight.
        Text(flight.text, Modifier.align(Alignment.TopEnd).wrapContentSize(Alignment.TopEnd, unbounded = true).width(with(density) { flight.from.width.toDp() })
            .graphicsLayer { alpha = (1f - progress.value * 2.2f).coerceIn(0f, 1f) }.padding(start = 12.dp, end = 10.dp, top = 4.dp, bottom = 4.dp),
            style = MaterialTheme.typography.bodyMedium.contentDirection(), color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        flight.target?.let { to ->
            Text(flight.text, Modifier.align(Alignment.TopEnd).wrapContentSize(Alignment.TopEnd, unbounded = true).width(with(density) { to.width.toDp() })
                .graphicsLayer { alpha = ((progress.value - .3f) / .5f).coerceIn(0f, 1f) }.padding(start = 12.dp, end = 12.dp, top = 7.dp, bottom = 5.dp),
                style = MaterialTheme.typography.bodyLarge.contentDirection(), color = scheme.onPrimaryContainer)
        }
    }
}

/** A steer typed straight in leaves the composer's field (24 dp pill) and becomes the own bubble's shape. */
private fun fieldToBubble(t: Float): RoundedCornerShape {
    val round = (24f - 6f * t).dp
    return RoundedCornerShape(topStart = round, topEnd = round, bottomEnd = (24f - 20f * t).dp, bottomStart = round)
}

/** An own bubble that came out of the box (or the composer): hidden while its ghost flies, then it is the ghost. It tells the ghost its place. */
@Composable internal fun Modifier.handOffTarget(message: QueuedMessage): Modifier {
    val state = LocalHandOff.current ?: return this
    val motion = rememberNativeMotionEnabled()
    val flight = remember(message.id) { if (motion) state.claim(message) else null }
    if (flight == null) {
        // No flight: with motion off a row that left the box keeps its still line until the message stops sending; a typed message has no hold.
        if (motion) SideEffect { state.release(message.id) }
        else LaunchedEffect(message.state) { if (message.state != "sending") state.release(message.id) }
        return this
    }
    // Started once: a recomposition after it landed (its tick, its state) must never fly it again.
    SideEffect { flight.state = message.state; if (!flight.landed) state.start(flight) }
    // This copy can go before its ghost lands (Hermes' saved row took its place, or it scrolled away): the flight ends there, before it starts or
    // mid-air, so no ghost is drawn over the saved row.
    DisposableEffect(flight) { onDispose { if (!flight.landed) state.land(flight) } }
    return onGloballyPositioned { flight.target = it.boundsInRoot() }.graphicsLayer { alpha = if (flight.landed) 1f else 0f }
        .then(if (flight.landed) Modifier else Modifier.testTag("hand-off-waiting:${message.id}"))
}

// ---------------------------------------------------------------- the steer, quoted in the reply it joined

/**
 * The steer the running reply took, quoted at the top of that reply the way a chat quotes the message it answers: a gold bar, the steer's
 * glyph and its words on one line. It slides in when Hermes takes the steer.
 */
@Composable internal fun SteerQuote(steer: QueuedMessage) {
    val scheme = MaterialTheme.colorScheme
    val motion = rememberNativeMotionEnabled()
    val shown = remember(steer.id) { MutableTransitionState(!motion) }.apply { targetState = true }
    val description = uiText("Steer") + ": " + steer.text
    AnimatedVisibility(shown, enter = if (motion) expandVertically(tween(BeaconMotion.Emphasis, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) + fadeIn(tween(BeaconMotion.Standard, 80)) else EnterTransition.None, exit = ExitTransition.None) {
        Row(Modifier.padding(bottom = 6.dp).height(IntrinsicSize.Min).clip(RoundedCornerShape(BeaconCorners.Chip)).background(scheme.primary.copy(alpha = .13f))
            .testTag("steer-quote:${steer.id}").clearAndSetSemantics { contentDescription = description }, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(scheme.primary))
            Icon(Icons.AutoMirrored.Rounded.AltRoute, null, Modifier.padding(start = 8.dp).size(14.dp), tint = scheme.primary)
            Text(steer.text, Modifier.padding(start = 6.dp, end = 10.dp, top = 5.dp, bottom = 5.dp), style = MaterialTheme.typography.labelMedium.contentDirection(),
                color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** The steer mark at the foot of a steer's bubble: its glyph and the word, in the bubble's quiet ink. */
@Composable internal fun SteerMark(messageId: String) {
    val ink = LocalContentColor.current
    Row(Modifier.testTag("steer-marker:$messageId").clip(CircleShape).background(ink.copy(alpha = .1f)).padding(start = 4.dp, end = 6.dp, top = 1.dp, bottom = 1.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        Icon(Icons.AutoMirrored.Rounded.AltRoute, null, Modifier.size(12.dp), tint = ink.copy(alpha = .8f))
        Text(uiText("Steer"), style = nativeMetadataStyle(), color = ink.copy(alpha = .8f))
    }
}

// ---------------------------------------------------------------- the composer's intent

@Composable internal fun busyIntentTone(intent: BusyIntent?): Color =
    if (intent == BusyIntent.Queue) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary

/** Accepted, sent, answered: the tick pulses once as it changes (never on first show; motion off, none). */
@Composable internal fun Modifier.tickPulse(tick: Any?): Modifier {
    val motion = rememberNativeMotionEnabled()
    val scale = remember { Animatable(1f) }
    var seen by remember { mutableStateOf(tick) }
    LaunchedEffect(tick, motion) {
        if (tick != seen) {
            seen = tick
            if (motion) { scale.snapTo(1.35f); scale.animateTo(1f, spring(dampingRatio = .45f, stiffness = Spring.StiffnessMedium)) }
        }
    }
    return graphicsLayer { scaleX = scale.value; scaleY = scale.value }
}

/** The glyph of the composer's send for what it will do. */
internal fun busyIntentIcon(intent: BusyIntent?): ImageVector = when (intent) {
    BusyIntent.Steer -> Icons.AutoMirrored.Rounded.AltRoute
    BusyIntent.Queue -> Icons.AutoMirrored.Rounded.PlaylistAdd
    BusyIntent.Command, null -> Icons.Rounded.ArrowUpward
}

/**
 * At the top of the composer while a reply runs and words are typed: what Send will do. One tap flips Steer and Queue (the same choice as
 * Settings' "If you send while Beacon replies"), with a tick; a command, a typed /queue, files or a question card keep it fixed.
 */
@Composable internal fun BusyIntentChip(intent: BusyIntent, flips: Boolean, onFlip: (String) -> Unit, modifier: Modifier = Modifier) {
    val haptic = LocalHapticFeedback.current
    val motion = rememberNativeMotionEnabled()
    val tone by animateColorAsState(busyIntentTone(intent), if (motion) tween(BeaconMotion.Standard) else snap(), label = "intent-tone")
    val chip = lerp(MaterialTheme.colorScheme.surfaceContainerHigh, tone, .2f)
    val ink = readableInk(tone) { listOf(chip) }
    val flipLabel = uiText(if (intent == BusyIntent.Steer) "Queue" else "Steer")
    Row(modifier.minimumInteractiveComponentSize().clip(CircleShape).background(chip)
        .then(if (flips) Modifier.clickable(onClickLabel = flipLabel, role = Role.Button) {
            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick); onFlip(if (intent == BusyIntent.Steer) "queue" else "steer")
        } else Modifier)
        .semantics(mergeDescendants = true) { }
        .padding(start = 8.dp, end = if (flips) 7.dp else 10.dp, top = 4.dp, bottom = 4.dp).testTag("composer-queue-caption"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        AnimatedContent(intent, transitionSpec = { glyphSwap(motion) }, label = "intent") { shown ->
            Row(Modifier.glyphBlur(this, motion), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(busyIntentIcon(shown), null, Modifier.size(15.dp), tint = ink)
                Text(uiText(when (shown) { BusyIntent.Steer -> "Steer"; BusyIntent.Queue -> "Queue"; BusyIntent.Command -> "Run command" }),
                    style = MaterialTheme.typography.labelMedium, color = ink, maxLines = 1)
            }
        }
        if (flips) Icon(Icons.Rounded.SwapVert, null, Modifier.size(14.dp), tint = ink.copy(alpha = .75f))
    }
}

// ---------------------------------------------------------------- the tray: waiting messages as ghosts of the owner's bubbles

@Composable private fun QueueStackHeader(count: Int, forYou: Boolean, paused: Boolean, onResume: () -> Unit) {
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val label = uiText(if (paused) "Paused" else if (forYou) "Waiting for you" else "Queued")
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).heightIn(min = 18.dp).testTag("queue-header").clearAndSetSemantics {
            heading(); contentDescription = if (count == 0) label else "$label, $count"
        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Icon(if (paused || forYou) Icons.Rounded.Pause else Icons.AutoMirrored.Rounded.PlaylistAdd, null, Modifier.size(14.dp), tint = quiet)
            Text(label, style = MaterialTheme.typography.labelSmall, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (count > 0) Box(Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(horizontal = 6.dp)) {
                Text("$count", style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurface)
            }
        }
        if (paused) CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            QueueChip(Icons.Rounded.PlayArrow, uiText("Resume"), MaterialTheme.colorScheme.primary, "queue-resume", onResume)
        }
    }
}

/**
 * The messages the phone is holding, in a tray docked on the composer, oldest first and numbered in the order they will go. Each is a ghost
 * of the owner's own bubble, on the owner's side; a tap on it edits it, a long-press lifts it to drag it to another place in line, and a swipe
 * toward its start removes it (with Undo). Its one action (Steer while a reply runs, otherwise Send; Retry when it was not sent) and Remove sit on
 * the other side. [departing] rows are leaving for the chat: a running line and no actions. Nothing here has reached the agent.
 */
@Composable internal fun QueueStack(vm: BeaconViewModel, items: List<QueuedMessage>, replying: Boolean, maySteer: Boolean, departing: Set<String>, looking: String? = null,
                                    head: String?, onRemove: (QueuedMessage) -> Unit, modifier: Modifier = Modifier,
                                    justLeft: Set<String> = emptySet(), wide: Boolean = false, connected: Boolean = true, paused: Boolean = false) {
    val motion = rememberNativeMotionEnabled()
    val handOff = LocalHandOff.current
    // P0-1: a copy of a message on its way is drawn only while it waits for its flight (leaving this frame, or held); after that the chat draws the
    // message (its ghost, or its bubble), so the tray's copy, in the list or in the folding tray, is neither drawn nor read.
    fun hidden(id: String) = id in departing && handOff != null && id !in justLeft && id !in handOff.holding
    val haptic = LocalHapticFeedback.current
    val list = rememberLazyListState()
    // While a row is dragged (and until the view model's order catches up) the tray shows its own order.
    var dragging by remember { mutableStateOf<String?>(null) }
    var dragOffset by remember { mutableFloatStateOf(0f) }
    // On drop the lifted row springs back from wherever the finger left it (past the end of the line too) into its place.
    val settle = remember { Animatable(0f) }
    var settling by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    var localOrder by remember { mutableStateOf<List<String>?>(null) }
    val ids = items.map { it.id }
    LaunchedEffect(ids) { if (dragging == null) localOrder = null }
    val shown = localOrder?.let { order -> order.mapNotNull { id -> items.firstOrNull { it.id == id } } + items.filter { it.id !in order } } ?: items
    val waiting = shown.filterNot { it.id in departing }
    val order = queueOrder(waiting)
    val box = waiting.filter { it.inBox() }
    // Row 512: the place of the waiting row Hermes refused at the door, so the rows queued behind it stay quiet instead of saying Offline beside it.
    val offline = !connected || LocalOfflineBannerShown.current
    val refusedAt = box.indexOfFirst { vm.refusedAtTheDoor(it) && it.waitingForConnection() }
    fun movable(item: QueuedMessage) = item.id !in departing && queueRowLook(item) == QueueRowLook.Waiting && item.state == "queued"
    // The gesture outlives a composition: its handlers read the tray's order and rows now, never as they were at the first frame.
    val currentItems by rememberUpdatedState(items)
    val currentDeparting by rememberUpdatedState(departing)
    fun order(): List<String> = currentItems.map { it.id }.let { ids -> localOrder?.filter { it in ids }?.plus(ids.filter { it !in localOrder.orEmpty() }) ?: ids }
    fun drag(dy: Float) {
        val id = dragging ?: return
        dragOffset += dy
        val ids = order()
        val visible = list.layoutInfo.visibleItemsInfo
        // One place at a time: the list must have laid the row out where the last swap put it before the next swap is judged.
        val current = visible.firstOrNull { it.key == id }?.takeIf { it.index == ids.indexOf(id) } ?: return
        val centre = current.offset + dragOffset + current.size / 2f
        val target = visible.firstOrNull { it.key != id && centre >= it.offset && centre <= it.offset + it.size && it.key in ids && it.key !in currentDeparting } ?: return
        val next = ids.toMutableList()
        next.add(next.indexOf(target.key as String), next.removeAt(next.indexOf(id)))
        localOrder = next
        dragOffset += (current.offset - target.offset).toFloat()
        haptic.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
    }
    /** Past the first or last place there is nowhere to go: the row follows the finger with growing resistance (a rubber band). */
    fun visual(id: String, offset: Float): Float {
        val ids = order()
        val atEdge = offset < 0 && ids.firstOrNull() == id || offset > 0 && ids.lastOrNull() == id
        return if (atEdge) offset * .35f else offset
    }
    fun drop() {
        val id = dragging ?: return
        val from = visual(id, dragOffset)
        dragging = null; dragOffset = 0f
        haptic.performHapticFeedback(HapticFeedbackType.GestureEnd)
        val to = order().filter { row -> currentItems.firstOrNull { it.id == row }?.inBox() == true }.indexOf(id)
        if (to >= 0) vm.moveQueued(id, to)
        if (motion && from != 0f) scope.launch { settling = id; settle.snapTo(from); settle.animateTo(0f, spring(dampingRatio = .6f, stiffness = Spring.StiffnessMediumLow)); settling = null }
    }
    Surface(modifier.fillMaxWidth().testTag("queue-box"), shape = RoundedCornerShape(BeaconCorners.Card), color = trayColor()) {
        Column(Modifier.padding(top = 4.dp, bottom = 2.dp)) {
            // P0-1 fix 2: every row the tray shows counts, a leaving one too, so the count drops only when the row has gone.
            QueueStackHeader(shown.count { !hidden(it.id) }, forYou = box.isNotEmpty() && box.all { it.sendAtMs <= 0L && queueRowLook(it) == QueueRowLook.Held }, paused = paused) { vm.resumeQueue() }
            // P2-3: on a wide screen ([wide], the composer's width) a row's pill and × sit next to its message, not across the tray from it.
            Box {
            // Owner, 30 Nov (Root msg_47e0ddaa28f5): the box grows by one-line rows and scrolls past about three; it never lifts the chat by more.
            // The cap grows with the text, so three rows fit at any text size (Arabic at 1.3: a flat 126 dp cut the third and scrolled).
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 126.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)), state = list) {
                items(shown, key = { it.id }, contentType = { "queued" }) { item ->
                    val lifted = item.id == dragging || item.id == settling
                    val index = box.indexOfFirst { it.id == item.id }
                    val moves = RowMoves(
                        lift = if (movable(item)) ({ dragging = item.id; dragOffset = 0f; haptic.performHapticFeedback(HapticFeedbackType.LongPress) }) else null,
                        drag = ::drag, drop = ::drop,
                        up = if (movable(item) && index > 0) ({ vm.moveQueued(item.id, index - 1) }) else null,
                        down = if (movable(item) && index in 0 until box.lastIndex) ({ vm.moveQueued(item.id, index + 1) }) else null,
                    )
                    val motionModifier = if (motion && !lifted) Modifier.animateItem(fadeInSpec = tween(BeaconMotion.Standard), placementSpec = spring(stiffness = Spring.StiffnessMediumLow, visibilityThreshold = IntOffset.VisibilityThreshold), fadeOutSpec = if (item.id in departing) null else tween(BeaconMotion.Quick))
                        else Modifier.animateItem(null, null, null)
                    QueueStackRow(vm, item, replying, maySteer, order[item.id], item.id in departing, hidden(item.id), head, item.id == looking, wide, refusedAt >= 0 && index > refusedAt, offline, moves, onRemove, paused,
                        motionModifier.zIndex(if (lifted) 1f else 0f).graphicsLayer {
                            if (lifted) {
                                translationY = if (item.id == dragging) visual(item.id, dragOffset) else settle.value
                                val up = if (item.id == dragging) 1.03f else 1f + .03f * (kotlin.math.abs(settle.value) / 40f).coerceAtMost(1f)
                                scaleX = up; scaleY = up; shadowElevation = 8.dp.toPx()
                            } else if (dragging != null) alpha = .55f  // one row in focus: the rest steps back
                        })
                }
            }
            // P2-8: a cut edge fades into the tray, so a half-shown message reads as "more" and not as sliced.
            val tray = trayColor()
            if (list.canScrollBackward) Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(14.dp).background(Brush.verticalGradient(listOf(tray, Color.Transparent))).testTag("queue-fade-start"))
            if (list.canScrollForward) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(14.dp).background(Brush.verticalGradient(listOf(Color.Transparent, tray))).testTag("queue-fade-end"))
            }
        }
    }
}

/** What a row can do to its place in line: lifted by a long-press and dragged (others make room), or moved one place by TalkBack. */
private class RowMoves(val lift: (() -> Unit)?, val drag: (Float) -> Unit, val drop: () -> Unit, val up: (() -> Unit)?, val down: (() -> Unit)?)

/** The Undo of a removed message, for a few seconds where the tray was: its word and one button. */
@Composable internal fun QueueUndo(onUndo: () -> Unit, modifier: Modifier = Modifier, message: String? = null,
    icon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Rounded.DeleteOutline) {
    Row(modifier.fillMaxWidth().clip(RoundedCornerShape(BeaconCorners.Bubble)).background(trayColor()).padding(start = 16.dp, end = 4.dp).heightIn(min = 48.dp).testTag("queue-undo"),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(message ?: uiText("Removed."), Modifier.weight(1f).padding(start = 8.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = onUndo, modifier = Modifier.testTag("queue-undo-button")) { Text(uiText("Undo")) }
    }
}

@Composable private fun QueueStackRow(vm: BeaconViewModel, item: QueuedMessage, replying: Boolean, maySteer: Boolean, number: Int?, departing: Boolean, hidden: Boolean, head: String?,
                                      looking: Boolean, wide: Boolean, behindRefusal: Boolean, offline: Boolean, moves: RowMoves, onRemove: (QueuedMessage) -> Unit, paused: Boolean, modifier: Modifier) {
    val look = queueRowLook(item)
    val refused = vm.refusedAtTheDoor(item)
    val scheme = MaterialTheme.colorScheme
    val words = item.text.ifBlank { uiText("Attachment") }
    val handOff = LocalHandOff.current
    val haptic = LocalHapticFeedback.current
    val motion = rememberNativeMotionEnabled()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    if (handOff != null) DisposableEffect(handOff, item.id) { handOff.rowShown(item.id); onDispose { handOff.rowGone(item.id) } }
    // The gesture handlers live as long as the row; they read this composition's message and callbacks, never the first one's.
    val currentItem by rememberUpdatedState(item)
    val currentMoves by rememberUpdatedState(moves)
    val currentRemove by rememberUpdatedState(onRemove)
    // A swipe toward the row's start removes it: it slides off over the remove colour, and Undo brings it back.
    val swipe = remember(item.id) { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var width by remember { mutableIntStateOf(1) }
    var height by remember { mutableIntStateOf(0) }
    var armed by remember(item.id) { mutableStateOf(false) }
    val toward = if (rtl) 1f else -1f
    val swipeable = !departing && !item.savingLocally()
    val proven = item.notSent() || item.fileNotSent()
    // Doherty (owner's reference): a tap on the row's pill answers in the same frame with the row's running line, but only while the view
    // model is still carrying that tap out (its claim, or the drain's look at Hermes; REVIEW-5LANES-129 #11). A tap it refused at once (its
    // notice says why) leaves the row as it was; the look ends with the tap's job. Send and Retry drain the queue's head, so only the head
    // shows it going, and only while it still is the head. Motion off: the same still line, with nothing moving.
    var carrying by remember(item.id) { mutableStateOf("") }
    val tapped = carrying == "steer" || carrying == "send" && head == item.id
    val leaving = departing || tapped || item.savingLocally()
    // steer-129 part 4 (UX review P0-2): the same running line while a reopened chat asks whether the reply before this row ended; its actions
    // stay, so a look that hangs never takes Send or Remove away.
    val lookingHere = looking && item.state == "queued" && !leaving
    val go: (Boolean, () -> Job?) -> Unit = { steer, action ->
        haptic.performHapticFeedback(HapticFeedbackType.Confirm)
        val job = action()
        if (job != null && job.isActive && (steer || head == item.id)) { carrying = if (steer) "steer" else "send"; job.invokeOnCompletion { carrying = "" } }
    }
    val removeFill = lerp(trayColor(), scheme.error, .55f)
    @Composable fun row(menu: Modifier, heading: Modifier) {
        Box(modifier.fillMaxWidth().onSizeChanged { width = it.width; height = it.height }) {
            if (swipe.value != 0f) Box(Modifier.matchParentSize().padding(horizontal = 8.dp, vertical = 3.dp).clip(RoundedCornerShape(BeaconCorners.Card))
                .background(lerp(trayColor(), scheme.error, if (armed) .55f else .25f)), contentAlignment = Alignment.CenterEnd) {
                Icon(Icons.Rounded.DeleteOutline, null, Modifier.padding(horizontal = 18.dp).size(20.dp), tint = readableInk(scheme.error) { listOf(removeFill) })
            }
            // A departing row is a picture of the message on its way: the chat's bubble is the message now (TalkBack and finders read that).
            Row(Modifier.fillMaxWidth().graphicsLayer { translationX = swipe.value }.heightIn(min = 36.dp).padding(start = 4.dp, end = 6.dp)
                .then(if (!swipeable) Modifier else Modifier.pointerInput(item.id) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            val gone = swipe.value * toward > width * .4f
                            scope.launch {
                                if (gone) { if (motion) swipe.animateTo(toward * width, tween(BeaconMotion.Quick)); currentRemove(currentItem) }
                                else if (motion) swipe.animateTo(0f, spring()) else swipe.snapTo(0f)
                                armed = false
                            }
                        },
                        onDragCancel = { scope.launch { swipe.snapTo(0f); armed = false } },
                    ) { change, amount ->
                        // Only toward the start: the other way does nothing.
                        val next = (swipe.value + amount).let { if (toward < 0) it.coerceIn(-width.toFloat(), 0f) else it.coerceIn(0f, width.toFloat()) }
                        change.consume()
                        scope.launch { swipe.snapTo(next) }
                        val past = next * toward > width * .4f
                        if (past != armed) { armed = past; if (past) haptic.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate) }
                    }
                })
                .then(menu)
                .then(if (departing) Modifier.testTag("queue-departing:${item.id}").clearAndSetSemantics { } else Modifier.testTag("queue-row:${item.id}").semantics { isTraversalGroup = true }),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = if (wide) Arrangement.End else Arrangement.Start) {
                // Owner, 30 Nov: smaller controls to see; Compose still widens each to 48 dp to touch (ViewConfiguration.minimumTouchTargetSize).
                if (!leaving) CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    IconButton(onClick = { onRemove(item) }, modifier = Modifier.size(32.dp).testTag("queue-remove:${item.id}")) {
                        Icon(Icons.Rounded.Close, queueButtonLabel(uiText("Remove"), words), Modifier.size(16.dp), tint = scheme.onSurfaceVariant)
                    }
                    // Row 512: a message Hermes refused at the door offers Hermes' own connection check instead of a Send that would only be refused again.
                    val action = if (paused && !offline && item.waitingForConnection() && !item.waitsForBeaconReopen() && !item.sendAtPending()) QueueBoxAction.Send
                        else queueRowAction(item, replying, question = offline || !maySteer, refused)
                    when (action) {
                        QueueBoxAction.CheckConnection -> QueueChip(Icons.Rounded.CheckCircle, uiText(SOCKET_REFUSED_ACTION), scheme.primary, "queue-check:${item.id}") { go(false) { vm.more("Connection doctor"); null } }
                        QueueBoxAction.Steer -> QueueChip(Icons.AutoMirrored.Rounded.AltRoute, uiText("Steer"), scheme.primary, "queue-steer:${item.id}") { go(true) { vm.steerQueued(item.id) } }
                        QueueBoxAction.Send -> QueueChip(Icons.Rounded.ArrowUpward, uiText("Send"), scheme.primary, "queue-send:${item.id}") { go(false) { vm.retryQueued(item.id) } }
                        QueueBoxAction.Retry -> QueueChip(Icons.Rounded.Refresh, uiText("Retry"), if (look == QueueRowLook.NotSent) scheme.error else scheme.primary, "queue-retry:${item.id}") { go(false) { vm.retryQueued(item.id) } }
                        QueueBoxAction.None -> Unit
                    }
                    // 214: a row whose file could not get through says what can still go; a row that holds only that file offers to drop it.
                    // REVIEW-LIVE-CHAT-S2 finding 9 (Root, 15 Dec): the chip says what it does, and TalkBack reads the same words.
                    when (queueFileAction(item)) {
                        QueueFileAction.SendWithoutFile -> QueueChip(Icons.Rounded.ArrowUpward, uiText("Send without file"), scheme.primary,
                            "queue-send-words:${item.id}") { go(false) { vm.sendQueuedWithoutFile(item.id) } }
                        QueueFileAction.RemoveFile -> QueueChip(Icons.Rounded.Close, uiText("Remove file"), scheme.error,
                            "queue-remove-file:${item.id}") { onRemove(item) }
                        QueueFileAction.None -> Unit
                    }
                }
                if (!wide) Spacer(Modifier.weight(1f))
                Box(Modifier.padding(start = 8.dp, top = 2.dp, bottom = 2.dp)) {
                    // Owner, 30 Nov: the row shows one line, so its label carries the whole message (the × and the pill name it shortly).
                    val editLabel = "${uiText("Edit")} $words"
                    val editAction = uiText("Edit")
                    val upLabel = uiText("Move up"); val downLabel = uiText("Move down"); val removeLabel = uiText("Remove")
                    // A tap on the row puts its words back in the composer (Edit); a long-press lifts a waiting message to drag it, or opens a refused one's menu:
                    // the tap here takes the finger, so the menu's own long-press on the row behind never hears it.
                    val openMenu = LocalMessageHold.current?.openMenu
                    // TalkBack reads one "Edit <words>" here, with Move up, Move down and Remove as its actions; the same row is the
                    // keyboard-focusable control, so its name and its focus belong to one node.
                    val spoken = if (leaving) null else Modifier.testTag("queue-edit:${item.id}").then(heading).semantics(mergeDescendants = true) {
                        contentDescription = editLabel
                        traversalIndex = -1f
                        if (!proven) customActions = listOfNotNull(
                            moves.up?.let { up -> CustomAccessibilityAction(upLabel) { up(); true } },
                            moves.down?.let { down -> CustomAccessibilityAction(downLabel) { down(); true } },
                            CustomAccessibilityAction(removeLabel) { onRemove(item); true },
                        )
                    }.combinedClickable(onClickLabel = editAction, onLongClick = openMenu) { vm.editQueued(item.id) }
                        .then(moves.lift?.let { lift -> Modifier.pointerInput(item.id) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                val held = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                                lift()
                                drag(held.id) { change -> currentMoves.drag(change.positionChange().y); change.consume() }
                                currentMoves.drop()
                            }
                        } } ?: Modifier)
                    GhostBubble(item, look, number, leaving || lookingHere, words, queueRowNote(item, refused, behindRefusal, offline), spoken = spoken, modifier = Modifier.onGloballyPositioned { handOff?.noteRow(item.id, it.boundsInRoot()) }
                        .then(if (tapped && !departing) Modifier.testTag("queue-sending:${item.id}") else if (lookingHere) Modifier.testTag("queue-looking:${item.id}") else Modifier))
                }
            }
        }
    }
    // A message proven not sent opens message-menu-129's menu (Copy, Select text, Retry, Delete) on a long-press; waiting ones keep the drag.
    if (hidden) Box(modifier.fillMaxWidth().height(with(LocalDensity.current) { height.toDp() }))
    else if (proven && !departing) FailedMessageActions(vm, item) { menu, heading -> row(menu, heading) } else row(Modifier, Modifier)
}

/** The owner's own bubble, waiting: its shape and side, translucent gold, its words, and at its foot where the time will be, its place in line or why it waits. */
@Composable private fun GhostBubble(item: QueuedMessage, look: QueueRowLook, number: Int?, departing: Boolean, words: String, note: List<String>, spoken: Modifier?, modifier: Modifier) {
    val scheme = MaterialTheme.colorScheme
    val fill = ghostColor(look)
    val clock = rememberB6Clock()
    val sendAt = item.sendAtMs.takeIf { it > 0L }
    // P2-1 (owner, 30 Nov): in dark a waiting ghost has a thin gold edge, so it reads as "your gold, waiting" and not as a disabled grey-brown.
    val edge = if (look == QueueRowLook.Waiting && scheme.background.luminance() < .5f) Modifier.border(1.dp, scheme.primary.copy(alpha = .6f), bubbleShape(own = true, joinedTop = false, tail = true)) else Modifier
    val quiet = readableInk(scheme.onSurfaceVariant) { listOf(fill) }
    val motion = rememberNativeMotionEnabled()
    val sweep = if (departing && motion) rememberInfiniteTransition(label = "sending").animateFloat(0f, 1f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "sweep") else null
    val gold = scheme.primary
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Column(modifier.widthIn(max = 300.dp).clip(bubbleShape(own = true, joinedTop = false, tail = true)).background(fill).then(edge)
        .drawWithContent {
            drawContent()
            if (departing) {
                // The running line: Hermes is taking it.
                val h = 2.dp.toPx()
                val y = size.height - h
                if (sweep == null) drawRect(gold.copy(alpha = .55f), Offset(0f, y), Size(size.width, h))
                else {
                    val w = size.width * .38f
                    val x = (size.width + w) * sweep.value - w
                    drawRect(gold, Offset(if (rtl) size.width - x - w else x, y), Size(w, h))
                }
            }
        }
        // The whole bubble is the Edit control; the line below its words is read on its own.
        .then(spoken ?: Modifier).padding(start = 12.dp, end = 10.dp, top = 4.dp, bottom = 4.dp)) {
        // Owner, 30 Nov (Root msg_47e0ddaa28f5): one line of words, ended with "…"; the whole message is its Edit label, and a tap opens it.
        // Hidden words must stand inside [spoken]: alone in a list's row they make TalkBack stop at the whole row, silently.
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (item.attachments.isNotEmpty()) Row(Modifier.padding(end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.AttachFile, null, Modifier.size(14.dp), tint = quiet)
                if (item.attachments.size > 1) Text("${item.attachments.size}", style = MaterialTheme.typography.labelSmall, color = quiet)
            }
            Text(words, Modifier.weight(1f, fill = false).testTag("queue-text:${item.id}")
                .then(if (spoken == null) Modifier else Modifier.semantics { hideFromAccessibility() }), style = MaterialTheme.typography.bodyMedium.contentDirection(),
                color = scheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            // P2-2: its place in line, in a small pill like the header's count, at the end of its line. The order is the list's own order for
            // TalkBack; the number is for the eye.
            if (look == QueueRowLook.Waiting && !departing && number != null)
                Box(Modifier.padding(start = 6.dp).clip(CircleShape).background(scheme.surfaceContainerHighest).padding(horizontal = 6.dp).testTag("queue-order:${item.id}")) {
                    Text("$number", Modifier.semantics { hideFromAccessibility() }, style = nativeMetadataStyle(), color = scheme.onSurface)
                }
        }
        // The held row names its next step alongside its own words.
        when (look) {
            QueueRowLook.Held -> Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Rounded.Pause, null, Modifier.size(12.dp), tint = quiet)
                if (sendAt != null) Text(uiText("Sends at {0}").replace("{0}", clock(sendAt)), Modifier.testTag("queue-held:${item.id}").semantics(mergeDescendants = true) { },
                    style = nativeMetadataStyle().contentDirection(), color = quiet)
                else Text(if (heldForYou(item.held)) uiText("Waiting for you") else turnLineText(item.held), Modifier.testTag("queue-held:${item.id}").semantics(mergeDescendants = true) { },
                    style = nativeMetadataStyle().contentDirection(), color = quiet)
            }
            QueueRowLook.NotSent, QueueRowLook.Offline -> if (note.isNotEmpty()) Row(Modifier.padding(top = 1.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                val ink = if (look == QueueRowLook.NotSent) readableInk(scheme.error) { listOf(fill) } else quiet
                Icon(if (look == QueueRowLook.NotSent) Icons.Rounded.ErrorOutline else if (note.first() == "Waiting") Icons.Rounded.Schedule else Icons.Rounded.CloudOff, null, Modifier.size(12.dp), tint = ink)
                Text(note.map { uiText(it) }.joinDots(),
                    Modifier.testTag("queue-not-sent:${item.id}").semantics(mergeDescendants = true) { }, style = nativeMetadataStyle(), color = ink)
            }
            QueueRowLook.Waiting -> Unit
        }
    }
}

/** A row's one action: a small tonal pill with its glyph and word, in the row's tone (at least 48 dp to touch). */
@Composable private fun QueueChip(icon: ImageVector, label: String, tone: Color, tag: String, onClick: () -> Unit) {
    val fill = lerp(trayColor(), tone, .2f)
    val ink = readableInk(tone) { listOf(fill) }
    Surface(onClick = onClick, shape = CircleShape, color = fill, contentColor = ink, modifier = Modifier.testTag(tag)) {
        Row(Modifier.heightIn(min = 30.dp).padding(start = 8.dp, end = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(icon, null, Modifier.size(14.dp))
            Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}
