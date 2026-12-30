package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * A state as a small dot instead of a repeated word (round 3, idea 324): "Running", "Not available" and "0 active agents" were
 * spelled out on row after row, so nothing could be read at a glance. A dot in its own hue says it in one glance; a word stays
 * where one is genuinely needed ("Add key"), which is what [SettingsStatusPill] is for.
 *
 * Only a dot for something running right now breathes, and only on the Full tier: Calm plays one breath and holds, and Still
 * draws it still.
 */
internal enum class DotBreath { None, Once, Loop }

/** What a dot is allowed to do: only a live dot breathes, and only where the tier spends frames. */
internal fun dotBreath(tier: MotionTier, live: Boolean): DotBreath = when {
    !live -> DotBreath.None
    tier == MotionTier.Still -> DotBreath.None
    tier == MotionTier.Calm -> DotBreath.Once
    else -> DotBreath.Loop
}

/** The alpha a breathing dot draws at. The clock is only started where [DotBreath] allows one. */
@Composable
private fun rememberDotBreath(breath: DotBreath): State<Float> {
    val once = remember(breath) { Animatable(1f) }
    LaunchedEffect(breath) {
        when (breath) {
            DotBreath.None -> once.snapTo(1f)
            DotBreath.Once -> {
                once.snapTo(1f)
                once.animateTo(.45f, BeaconMotion.standard<Float>(BeaconMotion.Breath / 2))
                once.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Breath / 2))
            }
            DotBreath.Loop -> once.snapTo(1f)
        }
    }
    if (breath != DotBreath.Loop) return remember(once) { derivedStateOf { once.value } }
    val transition = androidx.compose.animation.core.rememberInfiniteTransition(label = "status-dot")
    return transition.animateFloat(1f, .45f, infiniteRepeatable(BeaconMotion.standard<Float>(BeaconMotion.Breath), RepeatMode.Reverse), label = "status-dot-breath")
}

/**
 * [state]'s 8 dp dot with a 3 dp halo at 20%. [live] marks something running right now; [label] is what TalkBack reads in place
 * of the word the screen no longer prints.
 */
@Composable
internal fun StatusDot(
    state: BeaconState,
    modifier: Modifier = Modifier,
    live: Boolean = false,
    label: String? = null,
    dotSize: Dp = 8.dp,
    tier: MotionTier = rememberMotionTier(),
) {
    val ink = rememberBeaconHues().ink(state)
    val breath = rememberDotBreath(dotBreath(tier, live))
    val described = if (label.isNullOrBlank()) modifier else modifier.semantics { contentDescription = label }
    Canvas(described.size(dotSize * 1.75f).testTag("status-dot")) {
        // Read in the draw phase only, so a frame redraws the dot without recomposing the row.
        val alpha = if (live) breath.value else 1f
        val centre = Offset(this.size.width / 2f, this.size.height / 2f)
        val radius = dotSize.toPx() / 2f
        drawCircle(ink.copy(alpha = .20f * alpha), radius * 1.75f, centre)
        drawCircle(ink.copy(alpha = alpha), radius, centre)
    }
}
