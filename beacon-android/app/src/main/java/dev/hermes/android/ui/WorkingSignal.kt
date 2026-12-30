package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * One "Beacon is working" signal everywhere (round 3, idea 321, extending #57). The same agent state used to be drawn six ways:
 * grey words in the header, a pulse, spinners, a grey bar and typing dots. The kit picks the drawing by place, and every one of
 * them runs only while the work runs and its row is on screen.
 *
 * Nothing here is a Material spinner or an indeterminate bar, and nothing here draws a frame when [working] is false.
 */

/** The dust core, never larger than 18 dp where it stands in for a word: a row, a strip, a button. */
@Composable
internal fun BeaconWorkingCore(size: Dp = 18.dp, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    BeaconDustCore(size.coerceAtMost(18.dp).coerceAtLeast(8.dp), modifier.testTag("working-core"), color)
}

/**
 * The gold thread: a 2 dp hairline with a soft highlight that slides along it, in place of Material's indeterminate bar. It moves
 * only while [working], plays one pass in Calm and then holds, and draws nothing at all once the work ends.
 */
@Composable
internal fun GoldThread(
    working: Boolean,
    modifier: Modifier = Modifier,
    tier: MotionTier = rememberMotionTier(),
    color: Color = MaterialTheme.colorScheme.primary,
    testTag: String = "gold-thread",
    label: String? = null,
) {
    val gold = color
    val track = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .35f)
    // The Full loop uses the shared clock, like rememberInfiniteTransition: UI tests can idle while it runs.
    val clock = rememberBeaconClock(working && tier == MotionTier.Full)
    val calm = remember { Animatable(0f) }
    // Calm plays one pass and holds; Still draws the hairline and stays.
    LaunchedEffect(working, tier) {
        if (!working) { calm.snapTo(0f); return@LaunchedEffect }
        if (tier == MotionTier.Calm) { calm.snapTo(0f); calm.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Breath)) }
    }
    val marked = modifier.height(2.dp).testTag(testTag).semantics {
        if (!label.isNullOrBlank()) contentDescription = label.orEmpty()
        if (working) progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate
    }
    Canvas(marked) {
        if (!working) return@Canvas
        drawRoundRect(track, cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f))
        // The highlight is one gradient rect: cheaper per frame than the two-segment Material bar it replaces.
        val head = size.width * when (tier) {
            MotionTier.Full -> (clock.floatValue / (BeaconMotion.Breath / 1000f)) % 1f
            MotionTier.Calm -> calm.value
            MotionTier.Still -> .5f
        }
        val half = 24.dp.toPx()
        val from = (head - half).coerceAtLeast(0f)
        val to = (head + half).coerceAtMost(size.width)
        if (to <= from) return@Canvas
        drawRect(
            Brush.horizontalGradient(listOf(Color.Transparent, gold.copy(alpha = .85f), Color.Transparent), startX = from, endX = to),
            topLeft = Offset(0f, 0f),
            size = Size(size.width, size.height),
        )
    }
}

/**
 * Three 5 dp gold dots after "typing" or "thinking", Telegram-style. They carry no clock when idle: with [working] false they are
 * simply not drawn.
 */
@Composable
internal fun TypingDots(working: Boolean = true, modifier: Modifier = Modifier, tier: MotionTier = rememberMotionTier(), color: Color = MaterialTheme.colorScheme.primary) {
    if (!working) return
    val clock = rememberBeaconClock(tier == MotionTier.Full)
    Canvas(modifier.width(22.dp).height(6.dp).testTag("typing-dots")) {
        // Read in the draw phase, so a frame redraws the dots without recomposing the header.
        val t = clock.floatValue
        val step = size.width / 3f
        repeat(3) { index ->
            // Calm holds the first dot lit; Full lets the light travel.
            val lit = if (tier == MotionTier.Full) .35f + .65f * ((kotlin.math.sin(t * 4f - index * .8f) + 1f) / 2f) else if (index == 0) 1f else .45f
            drawCircle(color.copy(alpha = lit), radius = 2.5.dp.toPx(), center = Offset(step * index + step / 2f, size.height / 2f))
        }
    }
}

/**
 * The working ring around an avatar: a 90 degree gold arc that orbits once per 1.6 s while the reply is being written or a tool
 * runs, and a still ring otherwise. It is one arc and one circle in a small box, and it turns only for real, visible work.
 */
@Composable
internal fun BeaconWorkingRing(diameter: Dp, working: Boolean, modifier: Modifier = Modifier, tier: MotionTier = rememberMotionTier(), label: String? = null) {
    val gold = MaterialTheme.colorScheme.primary
    val still = gold.copy(alpha = .35f)
    // One cycle in Calm, the Full loop only where the tier spends frames, nothing at all when idle.
    val spin = rememberBeaconClock(working && tier == MotionTier.Full)
    val calm = remember { Animatable(0f) }
    LaunchedEffect(working, tier) {
        if (!working) { calm.snapTo(0f); return@LaunchedEffect }
        if (tier == MotionTier.Calm) { calm.snapTo(0f); calm.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Breath)) }
    }
    val box = modifier.size(diameter).testTag("working-ring")
    Canvas(if (label.isNullOrBlank()) box else box.clearAndSetSemantics { contentDescription = label.orEmpty() }) {
        val stroke = 2.dp.toPx()
        val inset = stroke / 2f
        val arcSize = Size(this.size.width - stroke, this.size.height - stroke)
        if (!working) {
            drawArc(still, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
            return@Canvas
        }
        val start = when (tier) {
            MotionTier.Full -> -90f + (spin.floatValue / (BeaconMotion.Breath / 1000f) * 360f) % 360f
            MotionTier.Calm -> -90f + calm.value * 360f
            MotionTier.Still -> -90f + 90f
        }
        drawArc(gold.copy(alpha = .22f), 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
        drawArc(gold, start, 90f, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
    }
}
