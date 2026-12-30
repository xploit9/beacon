package dev.hermes.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * One meter for every meter (round 3, idea 325, extending #229 and #233). The context ring, the download bars and the call
 * countdown were each drawn their own way and none of them changed colour when it mattered. A budget or limit turns amber past
 * [BeaconMeterAttention] and red past [BeaconMeterDanger]; progress stays working gold to the end. Either moves only when its value
 * changes: no loop, ever.
 */
internal const val BeaconMeterAttention = .75f
internal const val BeaconMeterDanger = .90f

/** What a meter measures. Only a budget or limit has amber and red; a progress value stays gold all the way to 100%. */
internal enum class BeaconMeterKind { Progress, Budget }

/** What a meter at [value] of [kind] is telling you. A budget warns past attention and fails past danger; progress stays gold. */
internal fun beaconMeterState(value: Float, kind: BeaconMeterKind = BeaconMeterKind.Budget): BeaconState = when {
    kind == BeaconMeterKind.Progress -> BeaconState.Working
    value >= BeaconMeterDanger -> BeaconState.Error
    value >= BeaconMeterAttention -> BeaconState.Attention
    else -> BeaconState.Working
}

/** Clamped to 0..1: a meter is a fraction of a whole, and a caller's arithmetic never draws past it. */
internal fun beaconMeterFraction(value: Float): Float = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)

/**
 * A ring for a known fraction. It can hold a glyph or a number in the middle; a [label] is what TalkBack reads, so the number
 * itself is never the only thing said. The colour tweens on a change and then rests.
 *
 * [ink] replaces the colour the fill would choose. A countdown is the caller that needs it (round 3, row 363): a meter nearing its
 * end is a warning, while a healthy schedule nearing its next run is not, so the schedule passes the face's own ink and never the
 * amber and red a meter would draw.
 */
@Composable
internal fun BeaconRing(
    value: Float,
    modifier: Modifier = Modifier,
    size: Dp = 24.dp,
    stroke: Dp = 2.dp,
    label: String? = null,
    ink: Color? = null,
    kind: BeaconMeterKind = BeaconMeterKind.Budget,
    center: (@Composable () -> Unit)? = null,
) {
    val fraction = beaconMeterFraction(value)
    val hues = rememberBeaconHues()
    val target = ink ?: hues.ink(beaconMeterState(fraction, kind))
    val arc by animateColorAsState(target, BeaconMotion.standard<Color>(BeaconMotion.Emphasis), label = "meter-arc")
    val track = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .30f)
    val described = if (label.isNullOrBlank()) modifier else modifier.semantics { contentDescription = label }
    Box(described.size(size).testTag("beacon-ring"), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(size)) {
            val width = stroke.toPx()
            val inset = width / 2f
            val arcSize = Size(this.size.width - width, this.size.height - width)
            drawArc(track, 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(width, cap = StrokeCap.Round))
            if (fraction > 0f) drawArc(arc, -90f, 360f * fraction, false, Offset(inset, inset), arcSize, style = Stroke(width, cap = StrokeCap.Round))
        }
        center?.invoke()
    }
}

/** The ring's linear twin: a 2 dp thread over a 30% track, for a value that owns a row rather than a box. */
@Composable
internal fun BeaconThread(
    value: Float,
    modifier: Modifier = Modifier,
    label: String? = null,
    ink: Color? = null,
    trackColor: Color? = null,
    testTag: String = "beacon-thread",
    kind: BeaconMeterKind = BeaconMeterKind.Budget,
) {
    val fraction = beaconMeterFraction(value)
    val hues = rememberBeaconHues()
    val target = ink ?: hues.ink(beaconMeterState(fraction, kind))
    val arc by animateColorAsState(target, BeaconMotion.standard<Color>(BeaconMotion.Emphasis), label = "thread-arc")
    val track = trackColor ?: MaterialTheme.colorScheme.outlineVariant.copy(alpha = .30f)
    Box(modifier.fillMaxWidth().height(2.dp).testTag(testTag).semantics {
        progressBarRangeInfo = ProgressBarRangeInfo(fraction, 0f..1f)
        if (!label.isNullOrBlank()) contentDescription = label.orEmpty()
    }.drawBehind {
        drawRoundRect(track, cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f))
        if (fraction > 0f) drawRoundRect(arc, size = Size(size.width * fraction, size.height), cornerRadius = androidx.compose.ui.geometry.CornerRadius(size.height / 2f))
    })
}
