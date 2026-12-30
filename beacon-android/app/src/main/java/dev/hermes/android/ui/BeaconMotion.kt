package dev.hermes.android.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Beacon's one motion vocabulary (round 3, idea 319). Thirty file-local durations made the same move feel slightly different
 * from screen to screen; these five serve every screen, and unifying mostly shortens them.
 *
 * Every kit motion reads one of these and nothing else, and every one of them follows the motion tier.
 */
internal object BeaconMotion {
    /** A press, a toggle, a chip filling. */
    const val Quick = 120
    /** A row entering or leaving, a card expanding, a glyph swapping. */
    const val Standard = 220
    /** A card arriving, a sheet opening. */
    const val Emphasis = 320
    /** A glow, a learned sweep, a completion ripple. */
    const val Moment = 700
    /** The one loop period an "alive" state may use. */
    const val Breath = 2400

    /** What arrives: fast off the mark, settling in. The curve the steer queue already used. */
    val Enter: Easing = CubicBezierEasing(.2f, 0f, 0f, 1f)

    /** What leaves: slow off the mark, gone. */
    val Exit: Easing = CubicBezierEasing(.3f, 0f, 1f, 1f)

    /** The everyday move. */
    val StandardCurve: Easing = FastOutSlowInEasing

    fun <T> enter(duration: Int = Standard) = tween<T>(duration, easing = Enter)

    fun <T> exit(duration: Int = Standard) = tween<T>(duration, easing = Exit)

    fun <T> standard(duration: Int = Standard) = tween<T>(duration, easing = StandardCurve)

    /** A one-shot that waits its turn before it moves, for a moment that follows another. */
    fun <T> after(delay: Int) = tween<T>(Moment, delayMillis = delay, easing = Exit)
}

/**
 * The first surface is visible immediately. Subsequent entries move a single composition in its existing layout slot, on the
 * Standard speed and Enter curve of the one vocabulary. Read only in the draw phase, so a frame redraws without recomposing.
 */
@Composable
internal fun Modifier.contentEntry(
    target: Any,
    motionEnabled: Boolean = rememberNativeMotionEnabled(),
    from: DpOffset = DpOffset(0.dp, 8.dp),
    flipForRtl: Boolean = true,
): Modifier {
    if (!motionEnabled) return this
    val lastShown = remember { mutableStateOf(target) }
    val progress = remember(target) { if (target == lastShown.value) null else Animatable(0f) }
    if (lastShown.value != target) SideEffect { lastShown.value = target }
    if (progress == null) return this
    var finished by remember(progress) { mutableStateOf(false) }
    LaunchedEffect(progress) {
        progress.animateTo(1f, BeaconMotion.enter<Float>(BeaconMotion.Standard))
        finished = true
    }
    if (finished) return this
    val horizontalDirection = if (from.x != 0.dp && flipForRtl && LocalLayoutDirection.current == LayoutDirection.Rtl) -1 else 1
    return graphicsLayer {
        val fraction = progress.value
        compositingStrategy = CompositingStrategy.ModulateAlpha
        alpha = .8f + .2f * fraction
        translationX = from.x.toPx() * horizontalDirection * (1f - fraction)
        translationY = from.y.toPx() * (1f - fraction)
    }
}

/**
 * A glyph or word changing in place (Steer, Queue, Send, Stop): it crossfades with a little scale, never a hard swap. Under
 * Still it swaps with no motion at all.
 */
internal fun glyphSwap(motion: Boolean): ContentTransform =
    if (!motion) EnterTransition.None togetherWith ExitTransition.None
    else (scaleIn(BeaconMotion.enter(BeaconMotion.Standard), .7f) + fadeIn(BeaconMotion.standard<Float>(BeaconMotion.Quick))) togetherWith
        (scaleOut(BeaconMotion.exit<Float>(BeaconMotion.Quick), .7f) + fadeOut(BeaconMotion.standard<Float>(BeaconMotion.Quick)))

/** The blur half of [glyphSwap]: sharp at rest, soft while it comes and goes (Android 12+; earlier phones get the scale and fade). */
@Composable
internal fun Modifier.glyphBlur(scope: AnimatedVisibilityScope, motion: Boolean): Modifier {
    if (!motion) return this
    val blur by scope.transition.animateDp(transitionSpec = { BeaconMotion.standard(BeaconMotion.Quick) }, label = "glyph-blur") {
        if (it == EnterExitState.Visible) 0.dp else 6.dp
    }
    return blur(blur, BlurredEdgeTreatment.Unbounded)
}

/**
 * One gold glow on the surface a change just landed on, keyed by that change: the steer glow, now the kit's [moment][BeaconMotion.Moment].
 * Nothing draws under Still, and the glow is one ring in the draw phase, never a layer.
 */
@Composable
internal fun Modifier.momentGlow(key: Any?, radius: Dp = 18.dp, color: Color = MaterialTheme.colorScheme.primary): Modifier {
    if (key == null) return this
    val motion = rememberNativeMotionEnabled()
    val glow = remember(key) { Animatable(if (motion) 1f else 0f) }
    LaunchedEffect(key, motion) { if (motion) glow.animateTo(0f, BeaconMotion.after<Float>(140)) }
    return drawWithContent {
        drawContent()
        val a = glow.value
        if (a > 0f) drawRoundRect(color.copy(alpha = .75f * a), cornerRadius = CornerRadius(radius.toPx()), style = Stroke((1.5f + 2.5f * a).dp.toPx()))
    }
}

/**
 * One gold ripple ring growing out of a glyph: the completion moment (idea 327) and the Settings OK state, on the kit's
 * [moment][BeaconMotion.Moment]. [trigger] restarts it; under Still it draws the settled dot only.
 */
@Composable
internal fun momentRipple(size: Dp, trigger: Any?, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val motion = rememberNativeMotionEnabled()
    val ripple = remember { Animatable(0f) }
    LaunchedEffect(trigger, motion) {
        if (motion) {
            ripple.snapTo(0f)
            ripple.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Moment))
        } else ripple.snapTo(1f)
    }
    Canvas(modifier.size(size)) {
        val centre = Offset(this.size.width / 2f, this.size.height / 2f)
        val radius = this.size.minDimension * .37f
        val stroke = (this.size.minDimension * .055f).coerceAtLeast(1.dp.toPx())
        val progress = if (motion) ripple.value else 1f
        drawCircle(color.copy(alpha = .12f), radius * .48f, centre)
        if (progress < 1f) drawCircle(color.copy(alpha = .62f * (1f - progress)), radius * (.2f + .8f * progress), centre, style = Stroke(stroke * (1.5f - progress)))
        drawCircle(color.copy(alpha = .9f), radius * .16f, centre)
    }
}
