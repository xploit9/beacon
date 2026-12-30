package dev.hermes.android.ui

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.core.graphics.ColorUtils
import dev.hermes.android.Message
import dev.hermes.android.PromptSettleWindow
import dev.hermes.android.core.Scope
import dev.hermes.android.data.NativePromptSuggestion
import kotlin.math.abs
import kotlin.math.sin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** The newest visible transcript row is still an assistant reply (not a user row, tool row, card or failure). */
internal fun newestMessageIsReply(messages: List<Message>): Boolean {
    val last = messages.lastOrNull { it.displayKind != "hidden" } ?: return false
    return last.role == "assistant" && last.displayKind.isBlank() && last.completion == null &&
        !last.automatic && last.text.isNotBlank()
}

/**
 * The next-message guess to paint in the empty composer, or null. One decision for every condition the
 * Hermes composer rule and Beacon's composer share: scope/binding identity, an empty plain draft, idle chat
 * and no blocking card or call.
 */
internal fun shownPromptSuggestion(
    suggestion: NativePromptSuggestion?,
    scope: Scope?,
    storedSessionId: String,
    runtimeSessionId: String,
    draftText: String,
    hasQuote: Boolean = false,
    hasFiles: Boolean = false,
    hasCommandChip: Boolean = false,
    goalArmed: Boolean = false,
    readOnly: Boolean = false,
    editable: Boolean = true,
    callActive: Boolean = false,
    dictating: Boolean = false,
    offline: Boolean = false,
    signedOut: Boolean = false,
    replyRunning: Boolean = false,
    sendInFlight: Boolean = false,
    hasWaitingRow: Boolean = false,
    hasCard: Boolean = false,
    newestRowIsReply: Boolean = true,
): String? {
    if (suggestion == null || suggestion.text.isBlank()) return null
    if (scope == null || suggestion.scope != scope.copy(session = "")) return null
    if (suggestion.storedSessionId != storedSessionId) return null
    if (runtimeSessionId.isNotBlank() && suggestion.runtimeSessionId != runtimeSessionId) return null
    if (draftText.isNotEmpty() || hasQuote || hasFiles || hasCommandChip || goalArmed) return null
    if (readOnly || !editable || callActive || dictating || offline || signedOut) return null
    if (replyRunning || sendInFlight || hasWaitingRow || hasCard || !newestRowIsReply) return null
    return suggestion.text
}

internal enum class PromptSuggestionOffer { None, EditOnly, Pair }

/** Which of [pair][PromptSuggestionOffer.Pair], [put in only][PromptSuggestionOffer.EditOnly] or nothing stands for a guess. A command is put in first, so it runs as a typed one does. */
internal fun promptSuggestionOffer(shown: String?, fits: Boolean): PromptSuggestionOffer = when {
    shown == null -> PromptSuggestionOffer.None
    fits && !shown.startsWith("/") -> PromptSuggestionOffer.Pair
    else -> PromptSuggestionOffer.EditOnly
}

/** A tap in the first moments after the buttons appeared was meant for what stood there before: the box, "/" or the call, never Send. Longer than a card's window: nobody reads the words sooner. */
internal fun promptSuggestionTapSettles(readyAtMs: Long, nowMs: Long): Boolean = nowMs - readyAtMs < maxOf(700L, PromptSettleWindow.ms)

/** A send of one suggestion goes once, even if a double tap arrives before the pair leaves the next frame. */
internal class PromptSuggestionSendGuard {
    private var used: String? = null
    fun take(key: String): Boolean {
        if (used == key) return false
        used = key
        return true
    }
}

internal fun promptSuggestionKey(suggestion: NativePromptSuggestion): String =
    listOf(suggestion.sourceId.toString(), suggestion.scope.origin, suggestion.scope.owner, suggestion.scope.profile,
        suggestion.scope.session, suggestion.storedSessionId, suggestion.runtimeSessionId,
        suggestion.turnId.orEmpty(), suggestion.text).joinToString("\u0000")

/** Remembers which guesses already played their entrance across folds, rotation and a return to the chat. */
internal object PromptSuggestionEntrance {
    private val seen = object : LinkedHashMap<String, Boolean>(16, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean = size > 24
    }
    fun claim(key: String): Boolean = synchronized(seen) {
        if (seen.containsKey(key)) false else { seen[key] = true; true }
    }
}

@Stable
internal class PromptSuggestionFrameState(
    val key: String,
    val firstArrival: Boolean,
    /** Typed words, or this guess before a fold, stood here: no call and no "/" that a quick tap could mean. */
    replacesWords: Boolean,
    now: Long = SystemClock.elapsedRealtime(),
) {
    // The first word stands at once: the box is never empty between the hint and the guess.
    val words = Animatable(if (firstArrival) .12f else 1f)
    val pair = Animatable(if (firstArrival) 0f else 1f)
    val halo = Animatable(if (firstArrival) 0f else 1f)
    var fits by mutableStateOf(true)
    /** The buttons stand; since when tells a tap that was meant for what stood there before. */
    var ready by mutableStateOf(!firstArrival)
        private set
    var readyAtMs = if (firstArrival) Long.MAX_VALUE else if (replacesWords) 0L else now
        private set
    fun stand() { if (!ready) { readyAtMs = SystemClock.elapsedRealtime(); ready = true } }
}

@Composable
internal fun rememberPromptSuggestionFrame(key: String?, shown: String?, typed: Boolean): PromptSuggestionFrameState? {
    val words = rememberSaveable { booleanArrayOf(false) }
    if (key == null || shown == null) { words[0] = typed; return null }
    val motion = rememberNativeMotionEnabled()
    val tier = rememberMotionTier()
    val covered = LocalCovered.current
    val first = remember(key) { PromptSuggestionEntrance.claim(key) }
    val state = remember(key) { PromptSuggestionFrameState(key, first && motion, words[0]) }
    words[0] = true
    LaunchedEffect(state, covered, tier) {
        if (!state.firstArrival) return@LaunchedEffect
        coroutineScope {
            launch { if (state.words.value < 1f) state.words.animateTo(1f, tween(400, easing = LinearEasing)) }
            delay(140)
            state.stand()
            launch { if (state.pair.value < 1f) state.pair.animateTo(1f, tween(BeaconMotion.Standard, easing = BeaconMotion.StandardCurve)) }
            launch {
                if (state.halo.value < 1f) {
                    if (tier == MotionTier.Still || covered) state.halo.snapTo(1f)
                    else state.halo.animateTo(1f, tween((if (tier == MotionTier.Calm) 1 else 3) * 1800, easing = LinearEasing))
                }
            }
        }
    }
    return state
}

@Composable
internal fun PromptSuggestionWords(
    text: String,
    state: PromptSuggestionFrameState,
    spoken: String,
    dismissLabel: String,
    maxTextHeight: Dp?,
    onDismiss: () -> Unit,
    onFit: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val appDirection = LocalLayoutDirection.current
    val wordDirection = sideOf(text, appDirection)
    val rtl = wordDirection == LayoutDirection.Rtl
    val style = LocalTextStyle.current.contentDirection().copy(color = MaterialTheme.colorScheme.onSurface.copy(alpha = .72f))
    val density = LocalDensity.current
    val limit = maxTextHeight?.let { with(density) { it.toPx() } }
    val wordsMask = Modifier
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithContent {
            drawContent()
            val p = state.words.value
            if (p >= 1f) return@drawWithContent
            val soft = 28.dp.toPx()
            val head = p * (size.width + soft)
            // Beyond both points the gradient keeps its end colours: words before the edge are whole, those after it unseen.
            val edge = if (rtl) size.width - head else head
            drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = if (rtl) edge + soft else edge - soft, endX = edge), blendMode = BlendMode.DstIn)
        }
    CompositionLocalProvider(LocalLayoutDirection provides wordDirection) {
        androidx.compose.material3.Text(
            // The spark after the last word says whose words these are, and no word moves when they are put in.
            text = buildAnnotatedString { append(text); append('\u00A0'); appendInlineContent("spark", "\u2728") },
            inlineContent = mapOf("spark" to InlineTextContent(Placeholder(1.em, 1.em, PlaceholderVerticalAlign.TextCenter)) {
                Icon(Icons.Rounded.AutoAwesome, null, Modifier.fillMaxSize(), tint = MaterialTheme.colorScheme.primary)
            }),
            modifier = modifier.fillMaxWidth().then(wordsMask)
                .semantics {
                    contentDescription = spoken
                    customActions = listOf(CustomAccessibilityAction(dismissLabel) { onDismiss(); true })
                }
                .testTag("composer-suggestion-hint"),
            style = style,
            maxLines = Int.MAX_VALUE,
            overflow = TextOverflow.Clip,
            onTextLayout = { result: TextLayoutResult ->
                val fits = (limit == null || result.size.height <= limit + .5f) && !result.hasVisualOverflow && !result.didOverflowHeight
                onFit(fits)
            },
        )
    }
}

@Composable
internal fun PromptSuggestionPair(state: PromptSuggestionFrameState, offer: PromptSuggestionOffer, onEdit: () -> Unit, onBox: () -> Unit, onCommands: () -> Unit, call: @Composable () -> Unit) {
    if (offer == PromptSuggestionOffer.None) return
    Row(Modifier.width(96.dp).height(48.dp).graphicsLayer { alpha = state.pair.value }.testTag("composer-suggestion-pair"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.End) {
        // Send has the round button's place while the guess stands; the call stands where "/" did, the arrow over the box's end.
        EditSuggestionButton(state, onEdit, if (offer == PromptSuggestionOffer.Pair) onBox else onCommands)
        if (offer == PromptSuggestionOffer.Pair) call()
    }
}

@Composable private fun EditSuggestionButton(state: PromptSuggestionFrameState, onEdit: () -> Unit, onBefore: () -> Unit) {
    val label = uiText("Edit suggestion")
    IconButton(
        onClick = { if (promptSuggestionTapSettles(state.readyAtMs, SystemClock.elapsedRealtime())) onBefore() else onEdit() },
        modifier = Modifier.size(48.dp).testTag("composer-suggestion-edit").semantics { contentDescription = label },
    ) {
        Icon(Icons.Rounded.Edit, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** The round button while a guess stands: Send in its usual place, with a light that breathes three times and rests. A tap in the first moments was meant for the call. */
@Composable internal fun GlowingSendSuggestion(text: String, state: PromptSuggestionFrameState?, settled: Boolean, onSend: () -> Unit, onCall: () -> Unit) {
    val label = uiText("Send suggestion: {0}").replace("{0}", text)
    val covered = LocalCovered.current
    val accent = MaterialTheme.colorScheme.primary
    val bright = MaterialTheme.colorScheme.background.luminance() > .5f
    // On a light page the accent is dark, and dark light is a shadow: the same hue, lifted.
    val glow = remember(accent, bright) {
        if (!bright) accent else FloatArray(3).let { ColorUtils.colorToHSL(accent.toArgb(), it); it[2] = .56f; Color(ColorUtils.HSLToColor(it)) }
    }
    val tier = rememberMotionTier()
    // The light rises once the button stands: while the slot changes, its layer would cut it to a square.
    val light = animateFloatAsState(if (settled) 1f else 0f, if (rememberNativeMotionEnabled()) tween(BeaconMotion.Standard) else snap(), label = "suggestion-light")
    FilledIconButton(
        onClick = { if (state != null) { if (promptSuggestionTapSettles(state.readyAtMs, SystemClock.elapsedRealtime())) onCall() else onSend() } },
        shape = CircleShape,
        modifier = Modifier.minimumInteractiveComponentSize().size(composerActionSize).testTag("composer-suggestion-send").drawBehind {
            if (state == null || covered || light.value == 0f) return@drawBehind
            val v = state.halo.value
            val pulse = if (tier == MotionTier.Still || v >= 1f) 0f else sin(((v * (if (tier == MotionTier.Calm) 1 else 3)) % 1f) * Math.PI).toFloat().coerceIn(0f, 1f)
            val disc = size.minDimension / 2f
            val reach = disc + (10f + 5f * pulse).dp.toPx()
            val ink = (.32f + .24f * pulse) * (if (bright) 1.6f else 1f) * light.value
            // A hair inside the light's own end: at the very end some phones draw a dotted ring.
            drawCircle(Brush.radialGradient(disc / reach to glow.copy(alpha = ink), (disc / reach + 1f) / 2f to glow.copy(alpha = ink * .32f), 1f to glow.copy(alpha = 0f),
                center = center, radius = reach), radius = reach - 1.dp.toPx())
        },
    ) { Icon(Icons.Rounded.ArrowUpward, label, Modifier.size(composerActionIconSize)) }
}

/** Sideways swipe on the guess hides it until the next reply; observes without consuming so vertical scroll and edge swipes keep working. */
internal fun Modifier.promptSuggestionSwipe(enabled: Boolean, onDismiss: () -> Unit): Modifier =
    if (!enabled) this else pointerInput(enabled) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            var dx = 0f
            var dy = 0f
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val delta = change.positionChangeIgnoreConsumed()
                dx += delta.x
                dy += delta.y
                if (abs(dx) > 48.dp.toPx() && abs(dx) > abs(dy) * 1.5f) { onDismiss(); break }
                if (!change.pressed) break
            }
        }
    }
