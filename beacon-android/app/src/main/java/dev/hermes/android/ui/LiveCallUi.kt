package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.animation.*
import androidx.compose.animation.core.*

import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.automirrored.rounded.ForwardToInbox
import androidx.compose.material.icons.automirrored.rounded.PhoneCallback
import kotlinx.coroutines.delay




import androidx.compose.foundation.*

import androidx.compose.foundation.layout.*

import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape

import androidx.compose.material.icons.Icons

import androidx.compose.material.icons.rounded.*

import androidx.compose.material3.*

import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.hermes.android.BeaconApplication
import dev.hermes.android.HelpersAtWork
import dev.hermes.android.agentphone.CallPhoneView
import dev.hermes.android.agentphone.callHandOffClient
import dev.hermes.android.agentphone.callPhoneClient
import androidx.compose.ui.Alignment

import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha

import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect



import androidx.compose.ui.graphics.*

import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback

import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode

import androidx.compose.ui.semantics.*

import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntSize

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp



import dev.hermes.android.assist.ContentDirection
import dev.hermes.android.voice.*



val LocalPersistentNavigation = staticCompositionLocalOf { false }

private fun CallState.muteIcon() = if (held) Icons.Rounded.PlayArrow else if (muted) Icons.Rounded.MicOff else Icons.Rounded.Mic

/** The call's compact in-app bar: the glass pill over other tabs, with its three whole controls. */
@Composable internal fun CallPill(
    call: CallState, onOpen: () -> Unit, onMute: () -> Unit, onHangUp: () -> Unit, modifier: Modifier = Modifier,
) {
    var now by remember(call.callId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(call.callId) { while (true) { now = System.currentTimeMillis(); delay(1000) } }
    val muteLabel = uiText(call.muteLabel())
    val muteState = uiText(call.microphoneLabel())
    GlassPanel(modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp).testTag("beacon-call-pill"),
        GlassMaterial.Thick, RoundedCornerShape(BeaconCorners.Sheet)) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            TextButton(onClick = onOpen, modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("beacon-call-pill-open")) {
                Text(listOf(call.callerName.ifBlank { LocalAssistantName.current }, callStatusText(call), callTimerLabel(call.timerStartedAt(), now)).joinDots(),
                    style = LocalTextStyle.current.copy(fontFeatureSettings = "tnum"), maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            IconButton(onClick = onMute, modifier = Modifier.size(48.dp).testTag("beacon-call-pill-mute").semantics {
                selected = call.muted && !call.held; stateDescription = muteState; contentDescription = muteLabel
            }) { Icon(call.muteIcon(), null) }
            IconButton(onClick = onHangUp, modifier = Modifier.size(48.dp).testTag("beacon-call-pill-hang-up")) {
                Icon(Icons.Rounded.CallEnd, uiText("End call"))
            }
        }
    }
}

@Composable internal fun AdaptiveCallNavigation(drawer: DrawerState, showNavigation: Boolean, fitCall: Boolean = false, listWidthDp: Float? = null, onDismissNavigation: (() -> Unit)? = null, closeOnBack: Boolean = true, listIsPage: Boolean = false, bookWidth: Dp? = null, navigation: @Composable (Boolean) -> Unit, content: @Composable () -> Unit) {
    val scale = LocalDensity.current.fontScale
    val windowShortcuts = LocalWindowShortcuts.current
    val drawerEscapeOwner = remember { Any() }
    val dismissNavigation by rememberUpdatedState(onDismissNavigation)
    Box(Modifier.fillMaxSize()) {
        val wide = bookWidth != null || persistentNavigationFits(currentWindowWidthDp(), scale, fitCall, listWidthDp)
        val persistent = bookWidth != null || wide && showNavigation
        val listWidth = bookWidth ?: persistentCallNavigationWidthDp.dp
        // On a folded phone home is as wide as the window, and nothing in the list moves when Bot Mode's drawer takes its place.
        val drawerWidth = if (navigationLayout(currentWindowWidthDp(), currentWindowHeightDp(), scale, fitCall, listWidthDp) == NavigationLayout.Page) Modifier.fillMaxWidth() else Modifier.widthIn(max = 360.dp)
        val modalDrawerOpen = !wide && showNavigation && onDismissNavigation != null
        DisposableEffect(windowShortcuts, modalDrawerOpen) {
            if (windowShortcuts != null && modalDrawerOpen) windowShortcuts.register(drawerEscapeOwner, 25) { event ->
                if (keyboardShortcut(event) == KeyboardShortcut.Dismiss) { dismissNavigation?.invoke(); true } else false
            }
            onDispose { windowShortcuts?.unregister(drawerEscapeOwner) }
        }
        val glass = LocalGlassEnabled.current
    val motion = rememberNativeMotionEnabled()
        val entry = if (wide) {
            Modifier.contentEntry(persistent, from = DpOffset(if (persistent) (-8).dp else 8.dp, 0.dp))
        } else Modifier
        val closedDrawer = rememberDrawerState(DrawerValue.Closed)
        val drawerBackState = if (closeOnBack && motion) drawer else closedDrawer
        CompositionLocalProvider(LocalPersistentNavigation provides persistent) {
            // Keep the content at one composition location when navigation changes.
            ModalNavigationDrawer(drawerState = if (wide) closedDrawer else drawer, gesturesEnabled = !wide && !listIsPage, drawerContent = {
                if (!wide && !listIsPage) ModalDrawerSheet(drawerState = drawerBackState, modifier = drawerWidth, drawerContainerColor = if (glass) Color.Transparent else MaterialTheme.colorScheme.surfaceContainer) {
                    if (glass) GlassPanel(Modifier.fillMaxSize(), GlassMaterial.Thick, RoundedCornerShape(topEnd = BeaconCorners.Sheet, bottomEnd = BeaconCorners.Sheet)) { Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) { navigation(false) } }
                    else Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) { navigation(false) }
                }
                // Home has no drawer, but its room stays: without a width open and closed are one place, and it settles as open, which brings home over the chat.
                else if (listIsPage) Spacer(drawerWidth)
            }) {
                Row(Modifier.fillMaxSize().then(entry).testTag("beacon-adaptive-navigation")) {
                    if (persistent) {
                        if (glass) GlassPanel(Modifier.width(listWidth).fillMaxHeight().testTag("beacon-persistent-navigation"), GlassMaterial.Thick, RoundedCornerShape(topEnd = BeaconCorners.Sheet, bottomEnd = BeaconCorners.Sheet)) {
                            Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) { navigation(true) }
                        }
                        else Surface(Modifier.width(listWidth).fillMaxHeight().testTag("beacon-persistent-navigation"), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Box(Modifier.windowInsetsPadding(WindowInsets.safeDrawing)) { navigation(true) }
                        }
                        VerticalDivider()
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) { content() }
                }
            }
        }
    }
}

/**
 * The call window: always exactly as tall as the space it is given, so the window itself never scrolls.
 * [CallDockFloor] is kept for the [controls] before anything is measured, so Mute and End call are always whole at the bottom. The rest goes in this order:
 * the [header], the [notices] (tool window, sharing and error lines), what more the controls can use, then the [captions] (they scroll inside their own card when they do not fit, and keep [minCaptions] even if the presence has to give way), and the [presence] takes the rest.
 * The presence is kept at [minPresence] while the captions can still shrink.
 * Without a presence (the landscape side pane) the stack is centred.
 */
@Composable internal fun CallFit(
    modifier: Modifier = Modifier,
    minPresence: Dp = 96.dp,
    minCaptions: Dp = 88.dp,
    header: @Composable () -> Unit = {},
    presence: (@Composable () -> Unit)? = null,
    notices: @Composable () -> Unit = {},
    captions: @Composable () -> Unit = {},
    controls: @Composable () -> Unit = {},
) {
    Layout({
        Box(contentAlignment = Alignment.TopCenter) { header() }
        Box(contentAlignment = Alignment.TopCenter) { presence?.invoke() }
        Box(contentAlignment = Alignment.TopCenter) { notices() }
        Box(contentAlignment = Alignment.TopCenter) { captions() }
        Box(contentAlignment = Alignment.TopCenter) { controls() }
    }, modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val gap = 8.dp.roundToPx()
        val hasPresence = presence != null
        val presenceFloor = if (hasPresence) minPresence.roundToPx() else 0
        var left = height
        fun slot(index: Int, room: Int): Placeable = measurables[index].measure(Constraints(minWidth = width, maxWidth = width, maxHeight = room.coerceAtLeast(0)))
        fun Placeable.spend(): Placeable { left -= this.height + if (this.height > 0) gap else 0; return this }
        val floor = CallDockFloor.roundToPx() + gap
        val head = slot(0, left - floor).spend()
        val note = slot(2, left - floor).spend()
        val foot = slot(4, left).spend()
        // Captions keep their minimum while there is room, but never squeeze the presence under 56 dp: on a very short screen
        // at large text the captions give way instead (they scroll inside their card).
        val presenceMin = if (hasPresence) 56.dp.roundToPx() + gap else 0
        val caps = slot(3, minOf(left, maxOf(left - presenceFloor - gap, minOf(minCaptions.roundToPx(), left - presenceMin)))).spend()
        val body = measurables[1].measure(Constraints.fixed(width, if (hasPresence) left.coerceAtLeast(0) else 0))
        layout(width, height) {
            val stack = listOf(head, body, note, caps).filter { it.height > 0 }
            val used = stack.sumOf { it.height } + foot.height + gap * (stack.size - if (foot.height > 0) 0 else 1).coerceAtLeast(0)
            var y = if (hasPresence) 0 else ((height - used) / 2).coerceAtLeast(0)
            stack.forEach { it.placeRelative(0, y); y += it.height + gap }
            foot.placeRelative(0, if (hasPresence) height - foot.height else y)
        }
    }
}

internal fun captionAnnounces(line: CallTranscript): Boolean = line.role == "user" && line.final

@Composable internal fun LiveCallCaptions(call: CallState, modifier: Modifier = Modifier, compact: Boolean = false) {
    if (!call.active) return
    val ordered = remember(call.transcripts) { callRowLines(call.transcripts) }
    val lines = ordered.takeLast(if (compact) 2 else 4)
    if (lines.isEmpty()) return
    val motion = rememberNativeMotionEnabled()
    val scroll = rememberScrollState()
    // The card is taller than its cap at large text, so keep the newest words in view as it grows.
    LaunchedEffect(scroll.maxValue) { if (motion) scroll.animateScrollTo(scroll.maxValue) else scroll.scrollTo(scroll.maxValue) }
    Surface(
        modifier.widthIn(max = 680.dp).fillMaxWidth().testTag("beacon-live-captions"),
        shape = RoundedCornerShape(BeaconCorners.Panel),
        color = CallSurface,
        contentColor = CallText,
    ) {
        // TalkBack jumps here by heading: its own node in the card's top padding, as one on the column would replace what a live region reads out.
        val captions = uiText("Captions")
        Box(Modifier.fillMaxWidth().height(16.dp).semantics { heading(); contentDescription = captions })
        Column(
            // Scrolled, the first line would be half cut at the card's top edge: it fades out instead.
            Modifier.padding(horizontal = 20.dp, vertical = 16.dp).heightIn(max = if (compact) 128.dp else 236.dp).verticalScrollFade(scroll, top = true)
                .verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 12.dp),
        ) {
            lines.forEachIndexed { index, line ->
                key(line.eventId) {
                    val latest = index == lines.lastIndex
                    val latestForRole = index == lines.indexOfLast { it.role == line.role }
                    val dimmed = line.interrupted || !latest
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = if (line.role == "user") Arrangement.End else Arrangement.Start) {
                        Column(Modifier.widthIn(max = 620.dp).fillMaxWidth(.94f).alpha(if (dimmed) .7f else 1f)) {
                            Text(
                                if (line.role == "user") uiText("You") else LocalAssistantName.current,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (dimmed) CallMuted else CallGoldBright,
                            )
                            Text(
                                line.text,
                                color = if (dimmed) CallMuted else CallText,
                                // Each line reads in its own direction, whatever the interface language, as the overlay's captions do.
                                style = (if (latest) MaterialTheme.typography.bodyLarge else MaterialTheme.typography.bodyMedium).merge(ContentDirection),
                                // The newest line is whole: the card scrolls, so cutting it would hide words the owner can reach anyway.
                                maxLines = if (latest) Int.MAX_VALUE else if (compact) 2 else 6,
                                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                modifier = (if (latestForRole && line.role == "user") Modifier.testTag("beacon-user-caption")
                                    else if (latestForRole) Modifier.testTag("beacon-assistant-caption") else Modifier)
                                    .then(if (captionAnnounces(line)) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
                            )
                        }
                    }
                }
            }
        }
    }
}

internal data class CallUiActions(
    val mute: () -> Unit,
    val camera: () -> Unit,
    val flip: () -> Unit,
    val allowBubble: () -> Unit,
    val end: () -> Unit,
    val route: (String) -> Unit,
    val screen: () -> Unit = {},
)

@Composable private fun CallFailureFrame(reason: String, onClose: () -> Unit, modifier: Modifier = Modifier, action: @Composable () -> Unit) {
    Box(modifier.fillMaxSize().background(CallBackground).testTag("beacon-call-failure-screen"), contentAlignment = Alignment.Center) {
        Surface(Modifier.widthIn(max = 480.dp).fillMaxWidth().padding(24.dp).testTag("beacon-call-failure-panel"),
            shape = RoundedCornerShape(BeaconCorners.Sheet), color = CallSurface) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(reason, Modifier.testTag("beacon-call-failure-reason").semantics { liveRegion = LiveRegionMode.Polite },
                    color = Color(0xffffb4ab), style = MaterialTheme.typography.bodyLarge)
                action()
                // The panel is dark in either theme, so Close cannot take the theme's own colours.
                OutlinedButton(onClose, Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("beacon-call-failure-close"),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = CallText),
                    border = BorderStroke(1.dp, CallMuted.copy(alpha = .5f))) { Text(uiText("Close")) }
            }
        }
    }
}

@Composable internal fun CallFailurePanel(call: CallState, onSignIn: () -> Unit, onVoiceSettings: () -> Unit,
    onRetry: () -> Unit, onClose: () -> Unit, modifier: Modifier = Modifier, onOpen: (() -> Unit)? = null) {
    val signIn = uiText(CALL_SIGN_IN_EXPIRED)
    val recovery = callFailureAction(call.failureReason, signIn, ProviderRejectionLines.map { uiText(it) })
    val retryLabel = uiText(callRetryActionText(call, rememberNowEvery(BeaconSecondMs).toEpochMilli()))
    CallFailureFrame(call.failureReason, onClose, modifier) {
        when (recovery) {
            CallFailureAction.SignIn -> Button(onSignIn,
                Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("beacon-call-failure-sign-in")) { Text(uiText("Sign in")) }
            CallFailureAction.VoiceSettings -> Button(onVoiceSettings,
                Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("beacon-call-failure-voice-settings")) { Text(uiText("Voice settings")) }
            CallFailureAction.Retry -> Button(onRetry,
                Modifier.fillMaxWidth().heightIn(min = 52.dp).testTag("beacon-call-failure-retry")) { Text(retryLabel) }
        }
        CallReceiptChips(call.toolReceipts, Modifier.fillMaxWidth().testTag("call-failure-receipts"), onOpen = onOpen, labelColor = CallMuted)
    }
}

/**
 * One short word under a control, on two lines when a language needs them. The button carries the full name, so TalkBack does not read the caption
 * a second time; [testTag] keeps the caption findable for the layout checks. The caption fills its own control's width and no more (R2-F26): a long
 * Arabic word at 2x text then wraps or ends in an ellipsis under its own circle instead of growing into the next control's caption.
 * Where the dock has no room for words, [shown] runs to 0 and the caption folds away under its circle.
 */
@Composable private fun CallControlLabel(text: String, testTag: String, shown: Float) {
    if (text.isNotBlank() && shown > 0f) Text(text, Modifier.alpha(shown).layout { word, room ->
        val placed = word.measure(room)
        layout(placed.width, (placed.height * shown).toInt()) { placed.place(0, 0) }
    }.fillMaxWidth().padding(top = 4.dp).padding(horizontal = ControlCaptionGutter).testTag(testTag).clearAndSetSemantics {},
        color = CallText, style = MaterialTheme.typography.labelMedium, maxLines = 2,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
}

/** Whether no caption would break inside a word in a column of [room]: one that would takes the row's words with it, and the circles stand alone. */
@Composable private fun wholeWords(captions: List<String>, room: Dp): Boolean {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelMedium
    val width = with(LocalDensity.current) { room.toPx() }
    return remember(captions, measurer, style, width) {
        captions.all { caption -> caption.split(' ', '-').all { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width <= width } }
    }
}

/**
 * A round call control. [caption] is a single word kept visible at any text size; [description] is the full name for TalkBack.
 * Hang up is larger, red, and has no caption: the red phone is its own label.
 */
@Composable internal fun CallControl(
    caption: String,
    description: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tag: String,
    enabled: Boolean,
    selected: Boolean,
    stateDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    hangup: Boolean = false,
    size: Dp = CallControlSize,
    /** The circle sits centred in a box this tall, so controls of different sizes share one centre line whatever their captions need. */
    slot: Dp = Dp.Unspecified,
    words: Float = 1f,
) {
    val state = stateDescription
    val button = Modifier.size(size).testTag(tag).semantics { if (state.isNotBlank()) this.stateDescription = state }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        CallSlot(slot) {
            if (hangup) CallEndButton(onClick, description, button, enabled, size)
            else FilledIconToggleButton(
                selected, { onClick() }, button, enabled = enabled,
                colors = IconButtonDefaults.filledIconToggleButtonColors(
                    containerColor = CallControl,
                    contentColor = CallText,
                    disabledContainerColor = CallControlDisabledContainer,
                    disabledContentColor = CallControlDisabledContent,
                    checkedContainerColor = CallGoldBright,
                    checkedContentColor = CallBackground,
                ),
            ) { Icon(icon, description) }
        }
        CallControlLabel(caption, "$tag-caption", words)
    }
}

@Composable private fun CallSlot(slot: Dp, content: @Composable () -> Unit) {
    if (slot == Dp.Unspecified) content() else Box(Modifier.height(slot), contentAlignment = Alignment.Center) { content() }
}

/** The one red end-call circle: the live dock, the lock-screen card and the unfolded watching pane all use it. A firm tick confirms the tap. */
@Composable internal fun CallEndButton(onClick: () -> Unit, description: String, modifier: Modifier = Modifier, enabled: Boolean = true, size: Dp = CallCompactHangupSize) {
    val haptic = LocalHapticFeedback.current
    FilledIconButton(
        { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onClick() }, modifier.size(size), enabled = enabled,
        colors = IconButtonDefaults.filledIconButtonColors(
            containerColor = CallHangupRed,
            contentColor = CallText,
            disabledContainerColor = CallControlDisabledContainer,
            disabledContentColor = CallControlDisabledContent,
        ),
    ) { Icon(Icons.Rounded.CallEnd, description, Modifier.size(size / 2)) }
}

internal val LocalSpeakerMenu = compositionLocalOf<MutableState<Boolean>?> { null }

@Composable private fun CallSpeakerControl(call: CallState, actions: CallUiActions, modifier: Modifier, size: Dp, slot: Dp, words: Float) {
    val menu: MutableState<Boolean> = LocalSpeakerMenu.current ?: rememberSaveable(call.callId) { mutableStateOf(false) }
    var routes by menu
    val controlLabel = uiText("Speaker")
    val speakerLabel = uiText(call.speakerControlLabel())
    val routeLabel = call.routes.firstOrNull { it.id == call.route }?.name ?: uiText("Audio output")
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        CallSlot(slot) { Box {
            FilledIconButton(
                { routes = true },
                Modifier.size(size).testTag("beacon-speaker").semantics {
                    contentDescription = controlLabel
                    stateDescription = routeLabel
                },
                enabled = call.routes.isNotEmpty(),
                // Disabled colours of its own: the always-dark call surface must not inherit the (light) theme's near-white disabled fill.
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = CallControl, contentColor = CallText,
                    disabledContainerColor = CallControlDisabledContainer, disabledContentColor = CallControlDisabledContent),
            ) { Icon(Icons.AutoMirrored.Rounded.VolumeUp, null) }
            GlassDropdownMenu(routes, { routes = false }) {
                call.routes.forEach { route ->
                    DropdownMenuItem(
                        text = { Text(route.name) },
                        onClick = { routes = false; actions.route(route.id) },
                        leadingIcon = { if (call.route == route.id) Icon(Icons.Rounded.Check, null) },
                    )
                }
            }
        } }
        CallControlLabel(speakerLabel, "beacon-speaker-caption", words)
    }
}

/**
 * The gutter a caption keeps from the columns beside it (R2-F26). The caption may use its own column and no more, and this keeps two Arabic
 * captions at 2x text from meeting: without it the labels of two neighbouring controls draw edge to edge and read as one word.
 */
private val ControlCaptionGutter = 6.dp
private val CallControlSize = 56.dp
private val CallSecondarySize = 48.dp
private val CallHangupSize = 68.dp
/** The least the controls are ever given: Mute and End call in one row, without words. */
internal val CallDockFloor = 68.dp
/** Five cells of [CallControlSize] and the dock's own edges. */
private val CallDockWidth = 304.dp
internal val CallCompactHangupSize = 60.dp
/** Where each row of call controls on screen stands in its window: a card that waits for an answer keeps clear of it. */
internal val CallDocks = mutableStateMapOf<Any, Rect>()
/** What each card standing beside a call takes of its window's end, in pixels: its column's width, and how far down it reaches. */
internal val CallCards = mutableStateMapOf<Any, IntSize>()

/** A row such a card reaches down to ends where the card's column begins. Both are read as the row is laid out, so nothing is composed again for it. */
@Composable internal fun Modifier.clearOfCallCards(): Modifier {
    val top = remember { mutableIntStateOf(Int.MAX_VALUE) }
    return onGloballyPositioned { top.intValue = it.positionInWindow().y.toInt() }.layout { row, constraints ->
        val taken = CallCards.values.maxOfOrNull { if (it.height > top.intValue) it.width else 0 } ?: 0
        val placed = row.measure(constraints.copy(minWidth = (constraints.minWidth - taken).coerceAtLeast(0), maxWidth = (constraints.maxWidth - taken).coerceAtLeast(0)))
        layout(placed.width + taken, placed.height) { placed.placeRelative(0, 0) }
    }
}

/**
 * Camera and screen share sit in a quiet group on top; Mute and Speaker are the main controls and the large red Hang up comes last.
 * In a short dock all five share a row only if there is room between their circles.
 * The call bubble permission is not asked here: it is asked once, when the owner comes back to a call that was minimized ([CallBubbleAskHost]).
 */
@Composable internal fun LiveCallDock(
    call: CallState,
    actions: CallUiActions,
    motionEnabled: Boolean,
    modifier: Modifier = Modifier,
    /** Prefer one row for a short screen so its captions and presence have room. */
    compact: Boolean = false,
    /**
     * 270: the dock drawn above the lock cover, where only the call's own controls belong — mute, speaker and hang up. Camera
     * and screen share need the app's vision switch, which is a screen behind the owner's unlock, so they are not offered here.
     */
    locked: Boolean = false,
) {
    val cameraOn = call.cameraSharing || call.cameraBusy || call.cameraStopPending
    val screenOn = call.screenSharing || call.screenBusy || call.screenStopPending
    @Composable fun CameraControl(modifier: Modifier, slot: Dp = Dp.Unspecified, words: Float = 1f) = CallControl(
        uiText("Camera"),
        if (cameraOn) uiText("Stop camera") else uiText("Camera"),
        Icons.Rounded.Videocam,
        "beacon-camera",
        call.active && (cameraOn || call.canStartSharing) && !call.screenSharing && !call.screenBusy && !call.screenStopPending,
        call.cameraSharing,
        if (call.cameraStopPending) uiText("Camera may still be on. Tap to stop.") else if (call.cameraBusy) uiText("Camera changing") else if (call.cameraSharing) uiText("Camera sharing") else uiText("Camera stopped"),
        actions.camera,
        modifier,
        size = CallSecondarySize,
        slot = slot,
        words = words,
    )
    @Composable fun ShareControl(modifier: Modifier, slot: Dp = Dp.Unspecified, words: Float = 1f) = CallControl(
        uiText("Share"),
        if (screenOn) uiText("Stop sharing") else uiText("Share screen"),
        Icons.Rounded.ScreenShare,
        "beacon-share-screen",
        call.active && (screenOn || call.canStartSharing && !call.cameraStopPending),
        call.screenSharing,
        if (call.screenStopPending) uiText("Screen may still be shared. Tap to stop.") else if (call.screenSharing) uiText("Screen sharing") else uiText("Screen stopped"),
        actions.screen,
        modifier,
        size = CallSecondarySize,
        slot = slot,
        words = words,
    )
    @Composable fun MuteControl(modifier: Modifier, size: Dp, slot: Dp, words: Float) = CallControl(
        uiText(call.muteLabel()),
        uiText(call.muteLabel()),
        call.muteIcon(),
        "beacon-mute",
        call.active,
        call.muted && !call.held,
        uiText(call.microphoneLabel()),
        actions.mute,
        modifier,
        size = size,
        slot = slot,
        words = words,
    )
    @Composable fun HangUpControl(modifier: Modifier, size: Dp, slot: Dp) = CallControl(
        "",
        uiText("End call"),
        Icons.Rounded.CallEnd,
        "beacon-hang-up",
        call.active,
        false,
        "",
        actions.end,
        modifier,
        hangup = true,
        size = size,
        slot = slot,
    )
    val dock = remember { Any() }
    DisposableEffect(dock) { onDispose { CallDocks.remove(dock) } }
    val pace = if (motionEnabled) 180 else 0
    BoxWithConstraints(modifier, propagateMinConstraints = true) {
        // The keyboard shortens this space, not the window. Two lines of words are counted under every button, so the shape fits in every language and text size.
        val line = with(LocalDensity.current) { MaterialTheme.typography.labelMedium.lineHeight.toDp() } * 2 + 4.dp
        val small = compact || maxHeight < 174.dp + line * 2
        val hangup by animateDpAsState(if (small) CallCompactHangupSize else CallHangupSize, tween(pace), label = "call-dock-size")
        val slot = minOf(if (locked) CallHangupSize else hangup, maxHeight)
        val edge = ((maxHeight - slot) / 2).coerceIn(0.dp, 14.dp)
        val cell = (maxWidth - 24.dp) / 5
        val five = small && !locked && cell >= CallSecondarySize + 8.dp
        val stopInMainRow = small && !locked && !five && (screenOn || cameraOn) && maxHeight < slot + CallSecondarySize + 30.dp
        // Five circles in one row stay apart.
        val most = if (five) minOf(maxHeight, cell - 8.dp) else maxHeight
        val button = minOf(CallControlSize, most)
        val whole = !five || wholeWords(listOf(uiText("Camera"), uiText("Share"), uiText(call.muteLabel()), uiText(call.speakerControlLabel())), cell - ControlCaptionGutter * 2)
        val words by animateFloatAsState(if (whole && maxHeight >= 28.dp + slot + line) 1f else 0f, tween(pace), label = "call-dock-words")
        val end = minOf(hangup, most)
        Column(
            Modifier.onGloballyPositioned { CallDocks[dock] = it.boundsInWindow() }.border(1.dp, CallGold.copy(alpha = .21f), RoundedCornerShape(BeaconCorners.Panel))
                .background(CallSurface, RoundedCornerShape(BeaconCorners.Panel)).padding(horizontal = 12.dp, vertical = edge).testTag("beacon-call-dock"),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Weighted, so it is measured after the row below: while it leaves, Mute and End call keep their room.
            AnimatedVisibility(
                !five && !locked && !stopInMainRow, Modifier.weight(1f, fill = false),
                enter = fadeIn(tween(pace)) + expandVertically(tween(pace), expandFrom = Alignment.Top),
                exit = fadeOut(tween(pace)) + shrinkVertically(tween(pace), shrinkTowards = Alignment.Top),
            ) {
                Row(
                    Modifier.padding(bottom = 14.dp).widthIn(min = 160.dp).background(CallSurfaceRaised.copy(alpha = .5f), RoundedCornerShape(BeaconCorners.Bubble)).padding(horizontal = 14.dp, vertical = 8.dp).testTag("beacon-call-share-group"),
                    horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Top,
                ) {
                    CameraControl(Modifier.widthIn(min = 64.dp, max = 120.dp))
                    ShareControl(Modifier.widthIn(min = 64.dp, max = 120.dp))
                }
            }
            // Every circle sits in a box as tall as the hang-up circle and the row aligns at the top: the circles share one centre line, even when a caption takes two lines.
            Row(Modifier.fillMaxWidth().then(if (locked) Modifier.testTag("beacon-locked-call") else Modifier), verticalAlignment = Alignment.Top) {
                if (stopInMainRow) {
                    if (screenOn) ShareControl(Modifier.weight(1f), slot, words)
                    else CameraControl(Modifier.weight(1f), slot, words)
                } else AnimatedVisibility(
                    five,
                    enter = fadeIn(tween(pace)) + expandHorizontally(tween(pace)),
                    exit = fadeOut(tween(pace)) + shrinkHorizontally(tween(pace)),
                ) {
                    Row(Modifier.width(cell * 2)) {
                        CameraControl(Modifier.weight(1f), slot, words)
                        ShareControl(Modifier.weight(1f), slot, words)
                    }
                }
                MuteControl(Modifier.weight(1f), button, slot, words)
                CallSpeakerControl(call, actions, Modifier.weight(1f), button, slot, words)
                HangUpControl(Modifier.weight(1f), end, slot)
            }
        }
    }
}

/**
 * True once: the call is still going, it was just minimized without the bubble permission, and the owner is back in the app.
 * Never after the call ended: a hang-up must not put a question on the screen.
 */
internal fun shouldAskCallBubble(wasMinimized: Boolean, bubbleWasMissing: Boolean, minimized: Boolean, active: Boolean, alreadyAsked: Boolean): Boolean =
    active && wasMinimized && !minimized && bubbleWasMissing && !alreadyAsked

/** On coming back to a call that was minimized for the first time: one short question, remembered so it is never asked again. */
@Composable internal fun CallBubbleAsk(call: CallState, asked: Boolean, onAsked: () -> Unit, onAllow: () -> Unit, minimizedSeen: Boolean = false, missingSeen: Boolean = false) {
    var wasMinimized by remember { mutableStateOf(call.active && call.minimized) }
    var missing by remember { mutableStateOf(call.active && call.overlayPermissionMissing) }
    var show by remember { mutableStateOf(false) }
    LaunchedEffect(call.active, call.minimized, call.overlayPermissionMissing, asked, minimizedSeen, missingSeen) {
        // The app was stopped while minimized: the host saw it, the stopped screen did not.
        if (call.active && minimizedSeen) wasMinimized = true
        if (call.active) missing = missing || call.overlayPermissionMissing || missingSeen
        if (shouldAskCallBubble(wasMinimized, missing, call.minimized, call.active, asked)) show = true
        if (!call.active) { missing = false; show = false }
        wasMinimized = call.active && call.minimized
    }
    if (show) {
        val close = { show = false; onAsked() }
        AlertDialog(
            onDismissRequest = close,
            icon = { Icon(Icons.Rounded.Call, null) },
            title = { Text(uiText("Allow call bubble")) },
            text = { Text(uiText("Show calls in a floating bubble.")) },
            confirmButton = { TextButton(onClick = { close(); onAllow() }, modifier = Modifier.heightIn(min = 48.dp).testTag("beacon-allow-bubble")) { Text(uiText("Allow")) } },
            dismissButton = { TextButton(onClick = close, modifier = Modifier.heightIn(min = 48.dp).testTag("beacon-allow-bubble-skip")) { Text(uiText("Not now")) } },
            modifier = Modifier.testTag("beacon-allow-bubble-dialog"),
        )
    }
}

/** Hosts [CallBubbleAsk] for the app: the answer is stored once on this phone and the permission screen opens through the activity. */
@Composable internal fun CallBubbleAskHost(call: CallState, states: kotlinx.coroutines.flow.Flow<CallState>? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("beacon_call_ui", android.content.Context.MODE_PRIVATE) }
    var asked by remember(prefs) { mutableStateOf(prefs.getBoolean("bubble_asked", false)) }
    // Collected outside the lifecycle: a stopped activity must still see the call minimize.
    var minimizedSeen by remember { mutableStateOf(false) }
    var missingSeen by remember { mutableStateOf(false) }
    LaunchedEffect(context) {
        (states ?: (context.applicationContext as BeaconApplication).calls.state).collect { state ->
            if (!state.active) { minimizedSeen = false; missingSeen = false }
            else if (state.minimized) { minimizedSeen = true; missingSeen = missingSeen || state.overlayPermissionMissing }
        }
    }
    CallBubbleAsk(call, asked, onAsked = { asked = true; prefs.edit().putBoolean("bubble_asked", true).apply() }, onAllow = {
        (context as? dev.hermes.android.BeaconActivity)?.openCallBubbleSettings()
    }, minimizedSeen = minimizedSeen, missingSeen = missingSeen)
}

/**
 * The three start stages: 6 dp specks for Hermes, voice and live, filled in gold as each one really passes (round 3, idea 398).
 * They carry no words of their own: the status line already says Connecting, so each speck is hidden from TalkBack rather than read
 * as a bare "selected" node (review Nice 3).
 */
@Composable internal fun CallStartDots(stage: Int, motionEnabled: Boolean, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        repeat(3) { index ->
            val reached = index + 1 <= stage
            val fill = animateFloatAsState(if (reached) 1f else 0f, if (motionEnabled) tween(BeaconMotion.Standard, easing = BeaconMotion.Enter) else snap(), label = "start-stage-${index + 1}")
            Box(Modifier.size(8.dp).testTag("beacon-start-dot-${index + 1}").semantics { selected = reached; invisibleToUser() }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(6.dp).background(if (reached) CallGoldBright.copy(alpha = .35f) else CallMuted.copy(alpha = .28f), CircleShape))
                if (fill.value > 0f) Box(Modifier.size(6.dp * fill.value).background(CallGoldBright, CircleShape))
            }
        }
    }
}

/** The header's timer slot: the three start specks until the call is live, then the running timer (round 3, idea 398). */
@Composable internal fun CallTimerSlot(call: CallState, now: Long, motionEnabled: Boolean, modifier: Modifier = Modifier) {
    val starting = call.isStarting()
    val timer: @Composable () -> Unit = {
        Text(callTimerLabel(call.timerStartedAt(), now), modifier.testTag("beacon-call-timer"), color = CallText,
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
    }
    val dots: @Composable () -> Unit = {
        CallStartDots(call.startStage, motionEnabled, modifier.height(24.dp).testTag("beacon-call-timer"))
    }
    if (!motionEnabled) { if (starting) dots() else timer() }
    else AnimatedContent(targetState = starting, transitionSpec = { glyphSwap(motionEnabled) }, label = "call-start-timer") { shown ->
        if (shown) dots() else timer()
    }
}

@Composable private fun movingCallContent(content: @Composable () -> Unit): @Composable () -> Unit {
    val current by rememberUpdatedState(content)
    return remember { movableContentOf { current() } }
}

@Composable internal fun rememberWatchPhone(call: CallState): () -> Unit = key(call.callId, call.active) {
    val context = LocalContext.current
    val app = context.applicationContext as BeaconApplication
    val controller = app.calls
    var showPhone by rememberSaveable { mutableStateOf(false) }
    if (showPhone && call.active) CompositionLocalProvider(LocalAssistantName provides rememberCallerDisplayName(call.conversationScope)) {
        // The view waits for the call's account when it opens: a hand-off a moment away must not leave this button dead for the rest
        // of the call (owner, 25 Nov: the button was there and did nothing).
        CallPhoneView({ callHandOffClient { callPhoneClient(app, call, controller) } }, call,
            actions = controller, onDismiss = { showPhone = false })
    }
    val open: () -> Unit = { showPhone = true }
    open
}

@Composable private fun CallHeader(call: CallState, watchPhone: () -> Unit, onConversation: (() -> Unit)?, onOpen: () -> Unit, onFlip: () -> Unit, motionEnabled: Boolean, modifier: Modifier = Modifier) {
    var now by remember(call.callId) { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(call.callId, call.active, call.startedAt, call.liveAt, call.handoffs) {
        if (!call.active) return@LaunchedEffect
        while (true) {
            now = System.currentTimeMillis()
            delay(1000)
        }
    }
    val name: @Composable (Int) -> Unit = { lines ->
        if (lines > 0) Text(LocalAssistantName.current, Modifier.testTag("beacon-call-name"), color = CallText,
            style = MaterialTheme.typography.headlineSmall, maxLines = lines, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
    val status: @Composable (Modifier) -> Unit = { area ->
        val words = callStatusText(call, withTool = false)
        // One node at rest; a state change fades through, so Connecting -> Listening is not a hard cut.
        if (!motionEnabled) Text(words, area.testTag("beacon-call-status"), color = CallGoldBright, style = MaterialTheme.typography.labelMedium)
        else AnimatedContent(
            targetState = words,
            modifier = area,
            transitionSpec = { glyphSwap(motionEnabled) },
            contentAlignment = Alignment.CenterStart,
            label = "call-status",
        ) { shown ->
            Text(shown, Modifier.testTag("beacon-call-status"), color = CallGoldBright, style = MaterialTheme.typography.labelMedium)
        }
    }
    val badge = callHandoffBadge(call.handoffs, now)
    val controls: @Composable RowScope.() -> Unit = {
        CallTimerSlot(call, now, motionEnabled)
        // The call has an id: the phone view resolves the account itself, so it can open even while the service is still taking over.
        val phoneEnabled = call.callId.isNotBlank()
        IconButton(onClick = watchPhone, enabled = phoneEnabled,
            modifier = Modifier.size(48.dp).testTag("beacon-call-phone")) {
            Icon(Icons.Rounded.Smartphone, uiText("View phone"), tint = if (phoneEnabled) CallGoldBright else CallMuted)
        }
        Box {
            if (onConversation != null) FilledTonalIconButton(
                onConversation,
                Modifier.size(48.dp).testTag("beacon-view-conversation"),
                colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = CallSurfaceRaised, contentColor = CallGoldBright),
            ) { Icon(Icons.Rounded.ChatBubbleOutline, uiText("View chat")) }
            if (badge != null) CallHandoffMark(badge, onOpen, if (onConversation == null) Modifier else Modifier.align(Alignment.TopEnd).offset(x = 8.dp, y = (-4).dp))
        }
    }
    BoxWithConstraints(modifier) {
        val largeNarrow = LocalDensity.current.fontScale >= 1.5f && maxWidth.value < callContentMinimumWidthDp * LocalDensity.current.fontScale
        // In a short pane a long name keeps one line, then only the status and the clock stay, then the header goes: the buttons need the room.
        val nameLines = with(LocalDensity.current) {
            val below = if (largeNarrow) 48.dp else MaterialTheme.typography.labelMedium.lineHeight.toDp()
            ((maxHeight - below) / MaterialTheme.typography.headlineSmall.lineHeight.toDp()).toInt().coerceIn(0, 2)
        }
        if (maxHeight >= 48.dp) Column {
            if (largeNarrow) {
                Column {
                    name(nameLines)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { status(Modifier.weight(1f)); controls() }
                }
            } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Column(Modifier.weight(1f)) { name(nameLines); status(Modifier) }
                controls()
            }
            if (badge?.chip == true) Row(Modifier.padding(top = 6.dp).clip(RoundedCornerShape(50)).background(CallSurfaceRaised.copy(alpha = .6f)).padding(horizontal = 10.dp, vertical = 4.dp)
                .testTag("beacon-handoff-notice").semantics { liveRegion = LiveRegionMode.Polite },
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.AutoMirrored.Rounded.ForwardToInbox, null, Modifier.size(14.dp), tint = CallGoldBright)
                Text(uiText("Handed to Hermes"), style = MaterialTheme.typography.labelSmall, color = CallText, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            if (call.cameraSharing) Surface(
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 6.dp).testTag("beacon-camera-sharing-status"),
                shape = RoundedCornerShape(50), color = CallSurface.copy(alpha = .96f), contentColor = CallText,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(assistantText(if (call.cameraRear) "Back camera shared with Beacon" else "Front camera shared with Beacon"),
                        style = MaterialTheme.typography.labelSmall, modifier = Modifier.weight(1f, fill = false).padding(horizontal = 10.dp, vertical = 5.dp))
                    if (call.cameraCanFlip) IconButton(onClick = onFlip, modifier = Modifier.testTag("beacon-camera-flip")) {
                        Icon(Icons.Rounded.FlipCameraAndroid, uiText("Flip camera"))
                    }
                }
            }
        }
    }
}

/** The chat button's hand-off badge: a count ringed by a dust core while the job runs, then a check or call-back mark for 4 s. */
@Composable private fun CallHandoffMark(badge: CallHandoffBadge, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    Box(modifier.clickable(role = Role.Button, onClick = onOpen).testTag("beacon-handoff-badge"), contentAlignment = Alignment.Center) {
        if (badge.kind == CallHandoffBadgeKind.Running) {
            BeaconDustCore(18.dp, Modifier.testTag("beacon-handoff-running"), color = CallGold)
            Surface(shape = CircleShape, color = CallGold, contentColor = CallBackground) {
                Text("${badge.count}", Modifier.padding(horizontal = 3.dp).testTag("beacon-handoff-count"), style = MaterialTheme.typography.labelSmall)
            }
        } else Surface(shape = CircleShape, color = CallSurfaceRaised, contentColor = CallGoldBright) {
            val (icon, words, tag) = when (badge.kind) {
                CallHandoffBadgeKind.Callback -> Triple(Icons.AutoMirrored.Rounded.PhoneCallback, "Call back", "beacon-handoff-callback")
                CallHandoffBadgeKind.Failed -> Triple(Icons.Rounded.PriorityHigh, when (badge.status) {
                    "not_sent" -> "Not sent"; "uncertain" -> "Not confirmed"; "cancelled" -> "Cancelled"; else -> "Failed"
                }, "beacon-handoff-failed")
                else -> Triple(Icons.Rounded.Check, "Done", "beacon-handoff-done")
            }
            Icon(icon, uiText(words), Modifier.padding(2.dp).size(16.dp).testTag(tag), tint = if (badge.kind == CallHandoffBadgeKind.Failed) ToolAttention else CallGoldBright)
        }
    }
}

/** The tool window and the sharing and error lines. Only this block scrolls, and only when it is given less height than its lines need. */
@Composable internal fun CallNotices(call: CallState, motionEnabled: Boolean, onOpenTool: () -> Unit) {
    val hasTools = call.toolReceipts.any { it.hasChip }
    val hasContent = hasTools || call.screenSharing || call.screenBusy || call.cameraBusy || call.error.isNotBlank()
    // The lines leave with the call they belonged to: keep the last non-empty state for the length of the collapse.
    var lastShown by remember { mutableStateOf<CallState?>(null) }
    SideEffect { if (hasContent) lastShown = call }
    val shown = if (hasContent) call else lastShown ?: call
    val lines: @Composable (CallState) -> Unit = { call ->
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (hasTools) CallToolStack(call.toolReceipts, unreachable = call.hermesUnreachable, motionEnabled = motionEnabled, onOpen = onOpenTool)
            if (call.screenSharing) Text(assistantText("Screen shared with Beacon"), color = CallText, style = MaterialTheme.typography.labelLarge)
            if (call.screenBusy) Text(uiText("Starting screen share…"), color = CallMuted, style = MaterialTheme.typography.labelLarge)
            if (call.cameraBusy) Text(uiText("Starting camera…"), color = CallMuted, style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("beacon-camera-starting"))
            if (call.error.isNotBlank()) Text(uiText(call.error), color = Color(0xffffb4ab), style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
    }
    AnimatedVisibility(
        visible = hasContent,
        enter = if (!motionEnabled) EnterTransition.None else fadeIn(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing)) + expandVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = Alignment.Top),
        exit = if (!motionEnabled) ExitTransition.None else fadeOut(tween(BeaconMotion.Quick, easing = FastOutSlowInEasing)) + shrinkVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top),
        label = "call-notices",
    ) { lines(shown) }
}

/** The controls: the one block that is always whole and pinned to the bottom. The call screen carries no explanatory lines; what the chat saved of the call is in its record afterwards. */
@Composable private fun CallControls(call: CallState, actions: CallUiActions, motionEnabled: Boolean, compact: Boolean) {
    Column(Modifier.testTag("beacon-call-controls"), horizontalAlignment = Alignment.CenterHorizontally) {
        LiveCallDock(call, actions, motionEnabled, Modifier.widthIn(max = 640.dp).fillMaxWidth(), compact)
    }
}

/** A block squeezed under 48 dp is only a sliver of itself: it fades with its height and is gone at 24 dp. */
private fun Modifier.goneWhenSqueezed() = graphicsLayer { alpha = ((size.height.toDp() - 24.dp) / 24.dp).coerceIn(0f, 1f) }

/**
 * A phone held sideways: the newer Android keyboards leave about 117 dp, and the status bar's 24, Mute and End call (48) and the message box (36 and its
 * line of text) need more. The status bar goes for as long. On Android 10 it stays: hiding it there can leave the window its height behind the keyboard.
 */
@Composable internal fun StatusBarGivesWay() {
    val screen = LocalActivity.current?.window ?: return
    val window = LocalWindowInfo.current
    val density = LocalDensity.current
    val keyboard = WindowInsets.ime
    LaunchedEffect(screen, window, density, keyboard) {
        if (android.os.Build.VERSION.SDK_INT < 30) return@LaunchedEffect
        val bars = WindowCompat.getInsetsController(screen, screen.decorView)
        var gone = false
        fun show() { if (gone) bars.show(WindowInsetsCompat.Type.statusBars()); gone = false }
        try {
            snapshotFlow { keyboard.getBottom(density).let { it > 0 && window.containerSize.height - it < with(density) { 108.dp.toPx() + 24.sp.toPx() } } }
                .collect { low -> if (low) { gone = true; bars.hide(WindowInsetsCompat.Type.statusBars()) } else show() }
        } finally { show() }
    }
}

/**
 * The live call window. It fits the space it is given and has no scroll of its own ([CallFit]): the presence shrinks first, the controls stay whole at the bottom,
 * and a short screen gets the one-row controls. Landscape puts the presence beside the notices, captions and controls, where both have the width for it.
 * [onConversation] is null where the chat already stands beside the call: View chat has nothing to open there.
 */
@Composable internal fun LiveCallSurface(
    call: CallState,
    actions: CallUiActions,
    motionEnabled: Boolean,
    modifier: Modifier = Modifier,
    onConversation: (() -> Unit)?,
    presenceMorph: PresenceMorphState? = null,
    onOpenResult: (() -> Unit)? = null,
    helpers: HelpersAtWork = HelpersAtWork(),
    watchPhone: () -> Unit = rememberWatchPhone(call),
    cameraPreview: @Composable (Modifier) -> Unit,
) {
    // Under the chat's own header the clock stands on the app's colour; only a call that reaches the top edge needs light icons.
    var underClock by remember { mutableStateOf(false) }
    if (underClock) SetupSystemBars()
    StatusBarGivesWay()
    CompositionLocalProvider(LocalAssistantName provides rememberCallerDisplayName(call.conversationScope)) {
        Box(modifier.fillMaxSize().onGloballyPositioned { underClock = it.positionInWindow().y <= 0f }.background(CallBackground).testTag("beacon-live-call-surface")) {
            if (call.cameraSharing || call.cameraBusy) {
                cameraPreview(Modifier.fillMaxSize())
                // The name, the status and the clock stay readable over a bright picture.
                Box(Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Brush.verticalGradient(0f to CallBackground.copy(alpha = .8f), .2f to Color.Transparent)))
            }
            // Insets the app already applied are not applied twice; on its own the window keeps clear of the bars and the cutout.
            BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
                // The keyboard's own height is counted in: opening it makes the pane shorter and never turns its layout.
                val keyboard = with(LocalDensity.current) { WindowInsets.ime.exclude(WindowInsets.navigationBars).getBottom(this).toDp() }
                val landscape = maxWidth > maxHeight + keyboard && maxWidth >= CallDockWidth + 168.dp
                val edge = ((maxHeight - CallDockFloor) / 2).coerceIn(0.dp, 12.dp)
                val tabletop = LocalTabletopPosture.current
                val compact = currentWindowClasses().height == WindowHeight.Short || tabletop
                val open = onConversation ?: onOpenResult ?: {}
                val header: @Composable () -> Unit = { CallHeader(call, watchPhone, onConversation, open, actions.flip, motionEnabled, Modifier.fillMaxWidth()) }
                val presence: @Composable () -> Unit = {
                    Box(Modifier.fillMaxSize().goneWhenSqueezed()) {
                        VoicePresence(call, Modifier.beaconShared(BeaconPresenceKey).fillMaxSize().testTag("beacon-call-hero"), motionEnabled, morph = presenceMorph)
                        HelperOrbit(helpers, Modifier.fillMaxSize(), color = CallGoldBright, chip = CallSurfaceRaised)
                        CallCanvas(call, motionEnabled, Modifier.fillMaxSize(), onOpen = onOpenResult ?: open)
                    }
                }
                val notices = movingCallContent { CallNotices(call, motionEnabled, open) }
                val captions: @Composable () -> Unit = { LiveCallCaptions(call, Modifier.goneWhenSqueezed(), compact) }
                val controls = movingCallContent { CallControls(call, actions, motionEnabled, compact) }
                if (tabletop) {
                    TabletopCallLayout(
                        modifier = Modifier.align(Alignment.Center).widthIn(max = 920.dp).fillMaxWidth().fillMaxHeight()
                            .padding(horizontal = if (maxWidth >= 720.dp) 32.dp else 16.dp, vertical = minOf(edge, 8.dp)),
                        header = header,
                        presence = presence,
                        notices = notices,
                        captions = captions,
                        controls = controls,
                    )
                } else if (landscape) {
                    // The header runs over both panes, so the timer and the buttons end at the screen's edge, not mid-screen.
                    val side = maxOf(CallDockWidth, (minOf(maxWidth, 1240.dp) - 72.dp) * (6 / 11f))
                    CallFit(
                        Modifier.align(Alignment.Center).widthIn(max = 1240.dp).fillMaxWidth().fillMaxHeight().padding(horizontal = 24.dp, vertical = edge),
                        header = header,
                        presence = {
                            Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(24.dp), verticalAlignment = Alignment.CenterVertically) {
                                CallFit(Modifier.weight(1f).fillMaxHeight(), presence = presence)
                                CallFit(
                                    Modifier.width(side).fillMaxHeight(),
                                    notices = notices,
                                    captions = captions,
                                    controls = controls,
                                )
                            }
                        },
                    )
                } else {
                    CallFit(
                        Modifier.align(Alignment.Center).widthIn(max = 920.dp).fillMaxWidth().fillMaxHeight()
                            .padding(horizontal = if (maxWidth >= 720.dp) 32.dp else 16.dp, vertical = minOf(edge, 8.dp)),
                        header = header,
                        presence = presence,
                        notices = notices,
                        captions = captions,
                        controls = controls,
                    )
                }
            }
            HandoffFlight(call, motionEnabled, Modifier.matchParentSize())
        }
    }
}

/** A gold speck drifts from the dust to the chat button over 600 ms when a hand-off starts; Still draws none (round 3, idea 400). */
@Composable private fun HandoffFlight(call: CallState, motionEnabled: Boolean, modifier: Modifier) {
    val motion = motionEnabled && rememberMotionTier().moments()
    val running = call.handoffs.lastOrNull { it.running }
    var flying by remember { mutableStateOf(false) }
    val progress = remember { Animatable(0f) }
    LaunchedEffect(running?.requestId, motion) {
        flying = false
        if (running == null || running.flown) return@LaunchedEffect
        running.flown = true
        if (!motion) return@LaunchedEffect
        progress.snapTo(0f)
        flying = true
        progress.animateTo(1f, tween(600, easing = BeaconMotion.Exit))
        flying = false
    }
    if (!motion || !flying) return
    // The chat button is the header's last control: right in a left-to-right layout, left in a right-to-left one (review Nice 2).
    val rtl = androidx.compose.ui.platform.LocalLayoutDirection.current == androidx.compose.ui.unit.LayoutDirection.Rtl
    Canvas(modifier.testTag("beacon-handoff-flight")) {
        val p = progress.value
        val start = Offset(size.width / 2f, size.height * .52f)
        val end = Offset(if (rtl) 36.dp.toPx() else size.width - 36.dp.toPx(), 48.dp.toPx())
        drawCircle(CallGoldBright, 3.dp.toPx() * (1f - .3f * p), Offset(start.x + (end.x - start.x) * p, start.y + (end.y - start.y) * p))
    }
}

/** The ended call stays until the owner opens its chat, dismisses it, or leaves this surface. On the [locked] cover it leaves Unlock free. */
@Composable internal fun CallEndNotice(call: CallState, onOpen: (() -> Unit)? = null, locked: Boolean = false, onFinished: () -> Unit = {}) {
    val finish by rememberUpdatedState(onFinished)
    var observedActive by remember { mutableStateOf(false) }
    var dismissed by remember { mutableStateOf(false) }
    LaunchedEffect(call.active) {
        if (call.active) { observedActive = true; dismissed = false }
    }
    if (!call.active && call.failureReason.isBlank() && observedActive && !dismissed) {
        val dismiss = { dismissed = true; finish() }
        BackHandler(onBack = dismiss)
        // Its own layer beside the card's: only a direct sibling of the page can hand a tap on to it.
        if (!locked) Box(Modifier.fillMaxSize().then(TapBesideElement(dismiss)))
        Box(Modifier.fillMaxSize().safeDrawingPadding().testTag("beacon-call-ended"), contentAlignment = if (locked) Alignment.BottomCenter else Alignment.Center) {
            val model = callReceiptCard(call).let { if (onOpen == null) it.copy(conversationId = "") else it }
            CallReceiptCard(model, onOpen = { dismissed = true; onOpen?.invoke() }, Modifier.verticalScroll(rememberScrollState()), onDismiss = dismiss)
        }
    }
}

private data class TapBesideElement(val seen: () -> Unit) : ModifierNodeElement<TapBeside>() {
    override fun create() = TapBeside(seen)
    override fun update(node: TapBeside) { node.seen = seen }
}

/** A tap beside the ended call's card closes it and still reaches the page below. The second tap of a double tap on End call does neither. */
private class TapBeside(var seen: () -> Unit) : Modifier.Node(), PointerInputModifierNode {
    private val shownAt = android.os.SystemClock.uptimeMillis()
    private val settled get() = android.os.SystemClock.uptimeMillis() - shownAt >= dev.hermes.android.PromptSettleWindow.ms
    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) {
        if (pass == PointerEventPass.Main && pointerEvent.type == PointerEventType.Release && settled) seen()
    }
    override fun onCancelPointerInput() = Unit
    override fun sharePointerInputWithSiblings() = settled
}

internal val CallBackground = Color(0xff0b0b0a)
internal val CallSurface = Color(0xff171611)
internal val CallHangupRed = Color(0xffb83a36)
internal val CallSurfaceRaised = Color(0xff24221d)
private val CallControl = Color(0xff302d27)
internal val CallText = Color(0xfff5f4f0)
internal val CallMuted = Color(0xffcfc8bb)
/** A disabled round control on the call surface: its own dark fill and a muted glyph, in either app theme. */
internal val CallControlDisabledContainer = CallControl.copy(alpha = .55f)
internal val CallControlDisabledContent = CallMuted
internal val CallGold = Color(0xffd5a64a)
internal val CallGoldBright = Color(0xffffe2a0)

/**
 * The call status in the phone's language; a tool's status names its service, so the words are translated around the name.
 * [withTool] false is the state alone (Listening, Thinking, Speaking), for a place where the tool has a line of its own.
 */
@Composable internal fun callStatusText(call: CallState, withTool: Boolean = true): String =
    callStatusLabel(call, withTool, uiTextLookup())
