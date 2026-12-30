package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationVector1D
import androidx.compose.animation.core.spring
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

internal data class GlassSpringSpec(val dampingRatio: Float, val stiffness: Float)

internal fun glassSpringFor(tier: MotionTier): GlassSpringSpec? = when (tier) {
    MotionTier.Still -> null
    MotionTier.Calm -> GlassSpringSpec(dampingRatio = 1f, stiffness = 340f)
    MotionTier.Full -> GlassSpringSpec(dampingRatio = .78f, stiffness = 520f)
}

internal fun glassSurfaceScale(progress: Float): Float = .92f + .08f * progress.coerceIn(0f, 1f)

internal fun glassSurfaceAlpha(progress: Float): Float = .35f + .65f * progress.coerceIn(0f, 1f)

internal fun glassPresenceNeedsAnimation(shown: Boolean, progress: Float, present: Boolean): Boolean =
    shown || progress != 0f || present

internal class GlassPresence internal constructor(
    val visible: Boolean,
    val progress: State<Float>,
)

private class GlassProgress(
    private val anim: Animatable<Float, AnimationVector1D>,
    private val still: Float?,
) : State<Float> {
    override val value: Float get() = still ?: anim.value
}

@Composable
internal fun rememberGlassPresence(shown: Boolean, tier: MotionTier): GlassPresence {
    val anim = remember { Animatable(0f) }
    var present by remember { mutableStateOf(shown) }
    LaunchedEffect(shown, tier) {
        if (!glassPresenceNeedsAnimation(shown, anim.value, present)) return@LaunchedEffect
        if (shown) present = true
        val target = if (shown) 1f else 0f
        val spec = glassSpringFor(tier)
        if (spec == null) anim.snapTo(target)
        else anim.animateTo(target, spring(dampingRatio = spec.dampingRatio, stiffness = spec.stiffness))
        if (!shown) present = false
    }
    // With motion off the first frame already stands: a snap would come after it was drawn.
    val still = if (glassSpringFor(tier) == null) (if (shown) 1f else 0f) else null
    val progress = remember(anim, still) { GlassProgress(anim, still) }
    return remember(shown, present, progress) {
        GlassPresence(visible = shown || present, progress = progress)
    }
}
