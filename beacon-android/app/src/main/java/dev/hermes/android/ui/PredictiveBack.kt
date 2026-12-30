package dev.hermes.android.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** Deeper pages arrive from the end edge; going back arrives from the start edge, flipped in RTL. */
internal fun pageEntryDirection(deeper: Boolean, rtl: Boolean, distance: Dp = 24.dp): DpOffset {
    val logical = if (deeper) distance.value else -distance.value
    return DpOffset((if (rtl) -logical else logical).dp, 0.dp)
}

/** The page follows a predictive-back swipe toward its end edge, and opposite in RTL. */
internal fun predictiveBackTranslation(progress: Float, widthPx: Float, rtl: Boolean): Float =
    progress.coerceIn(0f, 1f) * widthPx * (if (rtl) -1f else 1f)

internal fun settingsPageDepth(page: String, panel: Any?): Int = when {
    page.isBlank() -> 0
    panel is Pair<*, *> && panel.second == true -> 3
    panel != null || page == ADD_PROVIDER_PAGE || page == "Connection doctor" -> 2
    providerPageSlug(page) != null -> 3
    else -> 1
}

@Stable
internal class PredictiveBackState internal constructor(internal val progress: Animatable<Float, AnimationVector1D>, private val scope: CoroutineScope) {
    /** The finger has just carried a page away: the scene shows the next one as it is, and does not bring the old one back to leave again. */
    internal var carriedAway by mutableStateOf(false)
    /** This and [comeBack] take hold at the call: a move that waited its turn would run after the end of its own gesture and stand. */
    internal fun follow(finger: Float) { scope.launch(start = CoroutineStart.UNDISPATCHED) { progress.snapTo(finger) } }
    /** In the scope of the offset, not of the page that asks: pages share it, and one that leaves would take the way back along. */
    internal fun comeBack(motion: Boolean) {
        if (progress.value > 0f || progress.isRunning) scope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (motion) progress.animateTo(0f, tween(BeaconMotion.Quick)) else progress.snapTo(0f)
        }
    }
}

internal val LocalPredictiveBack = staticCompositionLocalOf<PredictiveBackState?> { null }

@Composable
internal fun rememberPredictiveBackState(enabled: Boolean, onBack: () -> Unit, onCarried: (Float) -> Unit = {}): PredictiveBackState {
    val scope = rememberCoroutineScope()
    val own = remember { PredictiveBackState(Animatable(0f), scope) }
    val state = LocalPredictiveBack.current ?: own
    val progress = state.progress
    val motion = rememberNativeMotionEnabled()
    val latestBack = rememberUpdatedState(onBack)
    val latestCarried = rememberUpdatedState(onCarried)
    PredictiveBackHandler(enabled = enabled) { events ->
        try {
            events.collect { event ->
                if (motion) progress.snapTo(event.progress.coerceIn(0f, 1f))
            }
            state.carriedAway = progress.value > 0f
            latestCarried.value(progress.value)
            progress.snapTo(0f)
            latestBack.value()
        } finally {
            state.comeBack(motion)
        }
    }
    return state
}

/**
 * A swipe towards the end edge anywhere on a chat, where nothing in it takes the swipe, goes home as it opened the drawer before: past half
 * a drawer's width or flung as fast. The chat [follows] the finger where home shows under it.
 */
@Composable
internal fun Modifier.swipeHome(enabled: Boolean, state: PredictiveBackState, follows: Boolean, onCarried: (Float) -> Unit, onHome: () -> Unit): Modifier {
    val follow = rememberNativeMotionEnabled() && follows
    val width = LocalWindowInfo.current.containerSize.width.toFloat()
    val far = with(LocalDensity.current) { minOf(width, 360.dp.toPx()) / 2f }
    val fast = with(LocalDensity.current) { 400.dp.toPx() }
    // Signed out in the middle, the chat is gone and its drag is told no end.
    DisposableEffect(state) { onDispose { state.comeBack(false) } }
    var dragged by remember { mutableFloatStateOf(0f) }
    return draggable(
        rememberDraggableState { delta ->
            dragged += delta
            if (follow) state.follow((dragged / width).coerceIn(0f, 1f))
        },
        Orientation.Horizontal, enabled, reverseDirection = LocalLayoutDirection.current == LayoutDirection.Rtl,
        onDragStarted = { dragged = 0f },
        onDragStopped = { speed ->
            // Turned off in the middle it ends here too: another page is open by then, and it stays.
            if (enabled && (speed >= fast || speed > -fast && dragged >= far)) {
                onCarried(state.progress.value)
                state.progress.snapTo(0f)
                onHome()
            } else state.comeBack(follow)
        },
    )
}

@Composable
internal fun Modifier.predictiveBackTransform(state: PredictiveBackState): Modifier {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val widthPx = LocalWindowInfo.current.containerSize.width.toFloat()
    return graphicsLayer {
        translationX = predictiveBackTranslation(state.progress.value, widthPx, rtl)
    }
}
