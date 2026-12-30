package dev.hermes.android.ui

import android.content.Context
import android.view.WindowManager
import android.view.View
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import dev.hermes.android.data.REACTION_EMOJIS
import kotlin.math.roundToInt

internal data class MessageAction(
    val label: String,
    val icon: ImageVector,
    val tag: String,
    val keepOpen: Boolean = false,
    val confirmCopy: (() -> Boolean)? = null,
    val run: () -> Unit = {},
) {
    fun perform(): Boolean {
        if (confirmCopy != null) return confirmCopy.invoke()
        run()
        return true
    }
}

/** 508: Hermes' six reactions, one line at the top of a message's menu. [chosen] is the owner's own, which a second tap takes back. */
internal class MessageReactionLine(val id: String, val chosen: @Composable () -> String?, val react: (String) -> Unit)

/** What TalkBack says for each of [REACTION_EMOJIS], in their order. */
@Composable private fun reactionNames() =
    listOf(uiText("Thumbs up"), uiText("Heart"), uiText("Laughing"), uiText("Surprised"), uiText("Sad"), uiText("Thanks"))

@Composable
private fun ReactionLine(line: MessageReactionLine, pick: (String) -> Unit) {
    val names = reactionNames()
    val chosen = line.chosen()
    // The emoji follows its 48 dp tap target, not the text size, so the six stay on one line at any size.
    val size = with(LocalDensity.current) { 24.dp.toSp() }
    Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp).selectableGroup(), horizontalArrangement = Arrangement.SpaceEvenly) {
        REACTION_EMOJIS.forEachIndexed { index, emoji ->
            Box(
                Modifier.size(48.dp).clip(CircleShape)
                    .background(if (emoji == chosen) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                    .selectable(selected = emoji == chosen, role = Role.Button) { pick(emoji) }
                    .testTag("message-react:$emoji:${line.id}")
                    .semantics { contentDescription = names[index] },
                contentAlignment = Alignment.Center,
            ) { Text(emoji, Modifier.clearAndSetSemantics {}, fontSize = size) }
        }
    }
}

private val LocalMessageMenuBackdrop = staticCompositionLocalOf<MutableState<Any?>?> { null }

@Composable
internal fun MessageMenuBackdrop(content: @Composable () -> Unit) {
    val active = remember { mutableStateOf<Any?>(null) }
    CompositionLocalProvider(LocalMessageMenuBackdrop provides active) {
        Box(Modifier.fillMaxSize().blur(if (active.value == null) 0.dp else 10.dp)) { content() }
    }
}

/** The pressed bubble and the part of the screen clear of system bars, both in screen pixels. */
private data class MenuLift(val bubble: Rect, val safe: Rect)

private fun menuLift(view: View, coordinates: LayoutCoordinates): MenuLift {
    val at = IntArray(2).also(view::getLocationOnScreen)
    val root = view.rootView
    val rootAt = IntArray(2).also(root::getLocationOnScreen)
    val bars = ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()) ?: Insets.NONE
    return MenuLift(coordinates.boundsInRoot().translate(at[0].toFloat(), at[1].toFloat()),
        Rect((rootAt[0] + bars.left).toFloat(), (rootAt[1] + bars.top).toFloat(), (rootAt[0] + root.width - bars.right).toFloat(), (rootAt[1] + root.height - bars.bottom).toFloat()))
}

private class MessageAnchorPosition { var node: MessageAnchorNode? = null }

private class MessageAnchorNode(var position: MessageAnchorPosition) : Modifier.Node() {
    override fun onAttach() { position.node = this }
    override fun onDetach() { if (position.node === this) position.node = null }
    fun update(next: MessageAnchorPosition) {
        if (position === next) return
        if (position.node === this) position.node = null
        position = next
        if (isAttached) position.node = this
    }
    fun coordinates(): LayoutCoordinates? = if (isAttached) requireLayoutCoordinates() else null
}

private data class MessageAnchorElement(val position: MessageAnchorPosition) : ModifierNodeElement<MessageAnchorNode>() {
    override fun create() = MessageAnchorNode(position)
    override fun update(node: MessageAnchorNode) = node.update(position)
}

/** A long press leaves inline controls such as links independently reachable. The menu is a modal window for touch and TalkBack. */
@Composable
internal fun MessageActionAnchor(
    id: String,
    own: Boolean,
    actions: List<MessageAction>,
    preview: @Composable (Modifier) -> Unit,
    scope: Scope?,
    moreActions: List<MessageAction> = emptyList(),
    // False when what is held is not a bubble (the queue's full-width row): its copy then keeps its own width.
    asWide: Boolean = true,
    reactions: MessageReactionLine? = null,
    content: @Composable (Modifier, Modifier) -> Unit,
) {
    var window by remember(id, scope) { mutableStateOf<MutableTransitionState<Boolean>?>(null) }
    val heading = Modifier.testTag("message-heading:$id")
    if (actions.isEmpty() && moreActions.isEmpty() && reactions == null) {
        content(Modifier, heading)
        return
    }

    val position = remember(id, scope) { MessageAnchorPosition() }
    // UX-REVIEW-FINAL-129 P1-1: where the bubble is on screen when pressed, and whether its lifted copy has drawn in the menu's window yet.
    var lift by remember(id, scope) { mutableStateOf<MenuLift?>(null) }
    var drawn by remember(id, scope) { mutableStateOf(false) }
    val haptic = LocalHapticFeedback.current
    val view = LocalView.current
    // The menu window measures the copy with the chat's own density and direction, so it is drawn exactly like its bubble.
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val open by rememberUpdatedState { tick: Boolean ->
        if (window?.targetState != true) {
            lift = position.node?.coordinates()?.let { menuLift(view, it) }
            drawn = false
            if (tick) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            window = MutableTransitionState(false).apply { targetState = true }
        }
    }
    val title = uiText("Message actions")
    val more = uiText("More message actions")
    val reactionActions = reactions?.let { line ->
        reactionNames().mapIndexed { index, name -> CustomAccessibilityAction(name) { line.react(REACTION_EMOJIS[index]); true } }
    }.orEmpty()
    val accessibilityActions = (actions + moreActions).map { item -> CustomAccessibilityAction(item.label, item::perform) } +
        reactionActions + CustomAccessibilityAction(more) { open(true); true }
    val shown = window?.takeIf { it.targetState || it.currentState }
    val backdrop = LocalMessageMenuBackdrop.current
    val anchor = remember(id, scope) { Any() }
    // The bubble stays on screen until its copy has drawn over it in the menu's window; the chat blurs at the same moment.
    val lifted = shown != null && drawn
    if (lifted) DisposableEffect(backdrop, anchor) {
        backdrop?.value = anchor
        onDispose { backdrop?.takeIf { it.value === anchor }?.value = null }
    }
    val hold = remember(id, scope) { MessageHold(view) { open(false) } }
    CompositionLocalProvider(LocalMessageHold provides hold) {
        content(Modifier.alpha(if (lifted) 0f else 1f).then(MessageAnchorElement(position))
            .pointerInput(id, scope) { detectTapGestures(onLongPress = { if (!hold.draggable) open(true) }) },
            heading.semantics {
                onLongClick(title) { open(true); true }
                customActions = accessibilityActions
            })
    }

    shown?.let { visibility ->
        val dismiss = { visibility.targetState = false }
        val motion = rememberNativeMotionEnabled()
        val haptics = rememberBeaconHaptics()
        var expanded by remember(visibility) { mutableStateOf(false) }
        var copied by remember(visibility) { mutableStateOf<String?>(null) }
        val pulse = remember(visibility) { Animatable(1f) }
        LaunchedEffect(copied, motion) {
            if (copied != null) {
                if (motion) {
                    pulse.snapTo(.94f)
                    pulse.animateTo(1f, keyframes {
                        durationMillis = 210
                        1.20f at 85
                    })
                }
                window = null
            }
        }
        Dialog(onDismissRequest = dismiss, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
            val dialogView = LocalView.current
            SideEffect {
                (dialogView.parent as? DialogWindowProvider)?.window?.apply {
                    clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    setWindowAnimations(0)
                }
            }
            val rtl = direction == LayoutDirection.Rtl
            val marginY = with(density) { 12.dp.toPx() }
            // The menu window's own place on screen (none when it covers the screen): the bubble's screen place minus it is where its copy draws.
            var origin by remember(visibility) { mutableStateOf(Offset.Zero) }
            var panelHeight by remember(visibility) { mutableIntStateOf(0) }
            val place = lift
            val targetY = place?.let { p ->
                val top = p.safe.top - origin.y + marginY
                (p.bubble.top - origin.y).coerceIn(top, maxOf(top, p.safe.bottom - origin.y - marginY - panelHeight))
            }
            // The copy starts on its bubble and moves to where the actions fit over the panel's own 170 ms reveal, never in one jump. A long reply whose
            // top is above the screen starts at the top of what is visible, never off screen.
            val y = remember(visibility) { Animatable(place?.let { maxOf(it.bubble.top, it.safe.top + marginY) } ?: 0f) }
            LaunchedEffect(targetY, motion) { if (targetY != null) { if (motion) y.animateTo(targetY, tween(170)) else y.snapTo(targetY) } }
            CompositionLocalProvider(LocalDensity provides density, LocalLayoutDirection provides direction) {
            Box(Modifier.fillMaxSize().onGloballyPositioned {
                val at = IntArray(2).also(dialogView::getLocationOnScreen)
                origin = Offset(at[0].toFloat(), at[1].toFloat())
            }) {
                AnimatedVisibility(
                    visibleState = visibility,
                    enter = EnterTransition.None,
                    exit = ExitTransition.None,
                ) {
                    Box(Modifier.fillMaxSize()) {
                        val close = uiText("Close")
                        Box(Modifier.fillMaxSize()
                            .animateEnterExit(enter = if (motion) fadeIn(tween(140)) else EnterTransition.None,
                                exit = if (motion) fadeOut(tween(100)) else ExitTransition.None)
                            .background(Color.Black.copy(alpha = .52f))
                            .pointerInput(Unit) { detectTapGestures { dismiss() } }
                            .semantics { onClick(close) { dismiss(); true } })
                        Layout(
                            content = {
                                Column(
                                    Modifier.verticalScroll(rememberScrollState()).onSizeChanged { panelHeight = it.height },
                                    horizontalAlignment = if (own) Alignment.End else Alignment.Start,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    // 502: the copy is as wide as its bubble; its words alone are narrower than the words with their time, a picture or a file.
                                    val width = place?.takeIf { asWide }?.let { Modifier.width(with(density) { it.bubble.width.toDp() }) } ?: Modifier
                                    preview(width.testTag("message-action-preview:$id").drawWithContent {
                                        drawContent()
                                        if (!drawn) dialogView.post { drawn = true }
                                    })
                                    Surface(
                                        // Six 48 dp reactions need a little more than the menu's own width.
                                        Modifier.widthIn(max = if (reactions == null) 262.dp else 296.dp).fillMaxWidth()
                                            .animateEnterExit(
                                                enter = if (motion) expandVertically(tween(170), expandFrom = Alignment.Top) else EnterTransition.None,
                                                exit = if (motion) shrinkVertically(tween(105), shrinkTowards = Alignment.Top) else ExitTransition.None,
                                            )
                                            .testTag("message-actions:$id").semantics { paneTitle = title },
                                        shape = RoundedCornerShape(BeaconCorners.Bubble),
                                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                        shadowElevation = 12.dp,
                                    ) {
                                        Column(Modifier.padding(vertical = 4.dp)) {
                                            @Composable fun row(action: MessageAction) {
                                                DropdownMenuItem(
                                                    text = { Text(action.label) },
                                                    onClick = {
                                                        if (visibility.targetState && copied == null) {
                                                            if (action.confirmCopy != null) {
                                                                // With motion off the check pulse is skipped, so the menu closes at once (REVIEW-5LANES-129 finding 11).
                                                                if (action.perform() && motion) copied = action.tag else window = null
                                                            } else {
                                                                if (!action.keepOpen) window = null
                                                                action.perform()
                                                            }
                                                        }
                                                    },
                                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(action.tag),
                                                    leadingIcon = {
                                                        when {
                                                            copied == action.tag -> Icon(Icons.Rounded.Check, uiText("Message copied"),
                                                                Modifier.graphicsLayer { scaleX = pulse.value; scaleY = pulse.value },
                                                                tint = MaterialTheme.colorScheme.primary)
                                                            action.keepOpen && motion -> ChangingMessageActionIcon(action.icon)
                                                            else -> Icon(action.icon, contentDescription = null)
                                                        }
                                                    },
                                                )
                                            }
                                            reactions?.let { line ->
                                                ReactionLine(line) { emoji ->
                                                    if (visibility.targetState && copied == null) {
                                                        window = null
                                                        haptics.send()
                                                        line.react(emoji)
                                                    }
                                                }
                                            }
                                            actions.forEach { row(it) }
                                            if (moreActions.isNotEmpty()) {
                                                val expansion = uiText(if (expanded) "Expanded" else "Collapsed")
                                                DropdownMenuItem(
                                                    text = { Text(uiText("More")) },
                                                    onClick = { if (copied == null) expanded = !expanded },
                                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                                        .testTag("message-actions-more:$id").semantics { stateDescription = expansion },
                                                    leadingIcon = {
                                                        Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
                                                    },
                                                )
                                                AnimatedVisibility(expanded,
                                                    enter = if (motion) expandVertically(tween(140)) else EnterTransition.None,
                                                    exit = if (motion) shrinkVertically(tween(95)) else ExitTransition.None) {
                                                    Column { moreActions.forEach { row(it) } }
                                                }
                                            }
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxSize(),
                        ) { measurables, constraints ->
                            // Screen pixels made local to this window; the copy stays clear of the system bars. Sideways it keeps its bubble's own inset from
                            // the edge (the chat's 12 dp), so only a menu with no bubble to sit on keeps the old 16 dp.
                            val marginX = if (place == null) 16.dp.roundToPx() else 0
                            val left = (place?.safe?.left?.minus(origin.x)?.roundToInt() ?: 0) + marginX
                            val right = (place?.safe?.right?.minus(origin.x)?.roundToInt() ?: constraints.maxWidth) - marginX
                            val top = (place?.safe?.top?.minus(origin.y)?.roundToInt() ?: 0) + marginY.roundToInt()
                            val bottom = (place?.safe?.bottom?.minus(origin.y)?.roundToInt() ?: constraints.maxHeight) - marginY.roundToInt()
                            val panel = measurables.single().measure(Constraints(maxWidth = (right - left).coerceAtLeast(0), maxHeight = (bottom - top).coerceAtLeast(0)))
                            // The copy keeps its bubble's own edge, the trailing one for the owner's words and the leading one for replies, on any width (P2-3).
                            val x = place?.bubble?.let { b -> (if (own != rtl) b.right - origin.x - panel.width else b.left - origin.x).roundToInt() }
                                ?: (constraints.maxWidth - panel.width) / 2
                            layout(constraints.maxWidth, constraints.maxHeight) {
                                panel.place(x.coerceIn(left, maxOf(left, right - panel.width)),
                                    if (place == null) (constraints.maxHeight - panel.height) / 2 else y.value.roundToInt())
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun ChangingMessageActionIcon(icon: ImageVector) {
    AnimatedContent(icon, transitionSpec = {
        (fadeIn(tween(135)) + scaleIn(tween(135), initialScale = .85f))
            .togetherWith(fadeOut(tween(BeaconMotion.Quick)) + scaleOut(tween(BeaconMotion.Quick), targetScale = .85f))
    }, modifier = Modifier.size(24.dp), label = "read-aloud icon") { shown ->
        val blur by transition.animateFloat(transitionSpec = { tween(130) }, label = "icon blur") {
            if (it == EnterExitState.Visible) 0f else 3f
        }
        Icon(shown, null, Modifier.blur(blur.dp))
    }
}

@Composable
internal fun MessagePreviewText(text: String, formatted: Boolean = false, typed: Boolean = false) {
    // The bubble's own body style (OwnMessageText, BubbleText), so the lifted copy reads as the same message; the menu scrolls if it is long.
    val words = remember(text, formatted, typed) { if (formatted) liftedWords(text, typed) else AnnotatedString(text) }
    BubbleWords(words, maxLines = 12)
}

/** A formatted message as its lifted copy shows it: the bubble's words, never their Markdown source. Its links are only words here. [typed]: the owner's own message. */
internal fun liftedWords(text: String, typed: Boolean = false): AnnotatedString {
    if (isPlainChatText(text)) return AnnotatedString(text)
    val words = markdownWords((MediaCache.markdown.get(text) ?: parseNativeMarkdown(text)).children(), Color.Unspecified, fileNames = !typed) { }
    if (words.isBlank()) return AnnotatedString(text)
    return buildAnnotatedString { append(words.text); words.spanStyles.forEach { addStyle(it.item, it.start, it.end) } }
}

@Composable
internal fun MessageTextSelection(id: String, text: String, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("Select text")) },
        text = {
            SelectionContainer {
                Text(text, Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
                    style = MaterialTheme.typography.bodyMedium.contentDirection())
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("select-text-done:$id")) { Text(uiText("Done")) } },
    )
}

/** 433: true while a copy still has to say so — Android 13 shows the clip in its own preview. */
internal fun copyNoticeNeeded(): Boolean = android.os.Build.VERSION.SDK_INT < 33

internal fun copyMessage(context: Context, vm: BeaconViewModel, label: String, text: String, formatted: Boolean = false): Boolean =
    runCatching {
        if (formatted) {
            val (plain, html) = formattedClipboard(text)
            writeClipboardText(context, label, plain, html)
        } else {
            ensureClipboardFits(text)
            writeClipboardText(context, label, text)
        }
    }.onSuccess {
        // 433: Android 13 and newer previews the clip itself, so only older releases need the line.
        if (copyNoticeNeeded()) vm.notice(if (formatted) "Formatted message copied" else "Message copied")
    }.onFailure {
        vm.notice("Couldn't copy all of it. Select part of the text and copy that.")
    }.isSuccess
