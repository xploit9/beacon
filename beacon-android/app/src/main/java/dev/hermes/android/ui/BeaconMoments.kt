package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

/** How many specks the learned moment settles into its tile. */
internal const val LearnedSpecks = 12

/** How long a needs-you outline breathes: two 700 ms breaths, then it holds. */
internal const val NeedsYouBreathMillis = 1_400L

/** How far a freshly failed live row nudges, in each direction. */
internal const val RowFailureNudgeDp = 4f

/** One failure nudge is two quiet side-to-side beats, back at rest at either end. */
internal fun failureNudgeAt(progress: Float): Float =
    if (progress <= 0f || progress >= 1f) 0f else sin(progress * 4f * kotlin.math.PI.toFloat()) * RowFailureNudgeDp

/** Done: a gold ring draws its check while one ripple leaves it, then both settle. Under Still the check is simply there. */
@Composable
internal fun BeaconDone(title: String, modifier: Modifier = Modifier, testTag: String = "beacon-done", titleTag: String = "") {
    val hues = rememberBeaconHues()
    val tier = rememberMotionTier()
    val ripple = remember { Animatable(if (tier.moments()) 0f else 1f) }
    LaunchedEffect(ripple) { ripple.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Moment)) }
    Row(
        modifier.heightIn(min = SettingsKit.TouchMin).clip(RoundedCornerShape(BeaconCorners.Card)).testTag(testTag)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Canvas(Modifier.size(48.dp)) {
                val centre = Offset(size.width / 2f, size.height / 2f)
                val radius = size.minDimension * .34f
                val progress = ripple.value
                drawCircle(hues.ok.copy(alpha = .12f), radius, centre)
                if (progress < 1f) drawCircle(hues.ok.copy(alpha = (1f - progress) * .55f), radius * (.4f + .6f * progress), centre, style = Stroke(2.dp.toPx()))
                drawCircle(hues.ok, radius * .72f, centre, style = Stroke(2.dp.toPx()))
            }
            Icon(Icons.Rounded.Check, null, Modifier.size(18.dp).graphicsLayer {
                val progress = ripple.value
                alpha = .35f + .65f * progress
                scaleX = .8f + .2f * progress
                scaleY = scaleX
            }, tint = hues.ok)
        }
        Text(title, Modifier.then(if (titleTag.isBlank()) Modifier else Modifier.testTag(titleTag)), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** Failed: the error glyph in a rose tile, a two-word cause and one fix. No paragraph, no red sentence. */
@Composable
internal fun BeaconFailed(cause: String, modifier: Modifier = Modifier, fix: String = "", onFix: (() -> Unit)? = null, testTag: String = "beacon-failed", fixTestTag: String = "") {
    val hues = rememberBeaconHues()
    Row(
        modifier.heightIn(min = SettingsKit.TouchMin).clip(RoundedCornerShape(BeaconCorners.Card)).testTag(testTag)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(13.dp)).background(hues.error.copy(alpha = BeaconStateFill)), contentAlignment = Alignment.Center) {
            Icon(Icons.Rounded.ErrorOutline, null, Modifier.size(20.dp), tint = hues.error)
        }
        Text(cause, Modifier.weight(1f).testTag("$testTag-cause"), style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (onFix != null && fix.isNotBlank()) {
            FilledTonalButton(onClick = onFix, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag(fixTestTag.ifBlank { "$testTag-fix" })) { Text(fix, maxLines = 1) }
        }
    }
}

/** A live job that just failed nudges its row once: a live transition only, never history or a reopened screen. */
@Composable
internal fun Modifier.rowFailureNudge(outcome: ToolOutcome, key: String, owned: Boolean): Modifier {
    val tier = rememberMotionTier()
    var previous by remember(key) { mutableStateOf(outcome) }
    val nudge = remember(key) { Animatable(1f) }
    var playing by remember(key) { mutableStateOf(false) }
    LaunchedEffect(key, outcome) {
        val failedNow = previous == ToolOutcome.Running && outcome == ToolOutcome.Failed
        previous = outcome
        if (!failedNow || !owned || !tier.moments()) { playing = false; return@LaunchedEffect }
        playing = true
        nudge.snapTo(0f)
        nudge.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Emphasis))
        playing = false
    }
    if (!playing) return this
    return graphicsLayer { translationX = failureNudgeAt(nudge.value).dp.toPx() }
}

/**
 * The learned moment: [LearnedSpecks] gold specks drift in and settle onto the tile, then a gold sweep crosses the title, in about
 * [BeaconMotion.Moment] plus a quarter. It plays once per [eventId] and never from a cache or on reopen, which the caller decides by
 * passing a fresh id only for an event that arrived live. Still skips it entirely.
 */
@Composable
internal fun Modifier.learnedMoment(eventId: String?, tier: MotionTier = rememberMotionTier(), color: Color = Color.Unspecified): Modifier {
    if (eventId == null || !tier.moments()) return this
    val gold = if (color == Color.Unspecified) MaterialTheme.colorScheme.primary else color
    val played = remember(eventId) { Animatable(0f) }
    LaunchedEffect(eventId) { played.snapTo(0f); played.animateTo(1f, BeaconMotion.standard<Float>(BeaconMotion.Moment + BeaconMotion.Quick)) }
    return drawWithContent {
        drawContent()
        val t = played.value
        if (t <= 0f || t >= 1f) return@drawWithContent
        // Specks settle inward over the first two thirds; the sweep crosses the title over the last third.
        val settle = (t / .66f).coerceIn(0f, 1f)
        val tile = 32.dp.toPx()
        repeat(LearnedSpecks) { index ->
            val angle = index / LearnedSpecks.toFloat() * 6.2832f
            val from = tile * 1.6f
            val to = tile * .18f
            val distance = from + (to - from) * settle
            val fade = if (settle < 1f) settle else (1f - (t - .66f) / .34f).coerceIn(0f, 1f)
            drawCircle(
                gold.copy(alpha = .85f * fade),
                radius = (1f + (index % 2)) * .7.dp.toPx(),
                center = Offset(tile / 2f + cos(angle) * distance, size.height / 2f + sin(angle) * distance),
            )
        }
        val sweep = ((t - .66f) / .34f).coerceIn(0f, 1f)
        if (sweep > 0f && sweep < 1f) {
            val x = size.width * sweep
            drawRect(
                Brush.horizontalGradient(listOf(Color.Transparent, gold.copy(alpha = .35f), Color.Transparent), startX = x - 40.dp.toPx(), endX = x + 40.dp.toPx()),
                topLeft = Offset(0f, 0f),
                size = androidx.compose.ui.geometry.Size(size.width, size.height),
            )
        }
    }
}

/**
 * 328: which items arrived while this page was up: the ones not in the first list it showed, which may be the saved copy.
 * Each is claimed once, so scrolling back to it never plays its moment again.
 */
internal class Arrivals {
    private var known: Set<String>? = null
    private val claimed = mutableSetOf<String>()
    /** [own] is a change made on this phone, so it joins what was already there. */
    fun see(ids: Collection<String>, own: Boolean = false) {
        val before = known
        if (before == null) { if (ids.isNotEmpty()) known = ids.toSet() } else if (own) known = before + ids
    }
    fun claim(id: String): Boolean = known?.contains(id) == false && claimed.add(id)
}

/** 328: a Settings row in its learned moment when it just arrived; the tag is only there while it has one. */
@Composable internal fun LearnedArrival(arrivals: Arrivals, id: String, eligible: Boolean = true, content: @Composable () -> Unit) {
    val tier = rememberMotionTier()
    val arrived = remember(arrivals, id) { eligible && arrivals.claim(id) }
    val plays = arrived && tier.moments()
    Box((if (plays) Modifier.testTag("learned-moment") else Modifier).learnedMoment(id.takeIf { plays }, tier)) { content() }
}

/** Whether a learning event is worth its moment: only one that arrived live, never a reopened chat or a cached row. */
internal fun learnedMomentId(eventId: String?, live: Boolean): String? = if (live) eventId else null

/**
 * Needs you: an amber outline breathes twice and then holds as a still hairline, [NeedsYouBreathMillis] in all. It is the one
 * moment every waiting thing wears (an approval, a question, a staged memory), and it replaces a pulse that never stopped.
 */
@Composable
internal fun Modifier.needsYouOutline(waiting: Boolean, tier: MotionTier = rememberMotionTier(), corner: Dp = 16.dp): Modifier {
    if (!waiting) return this
    val hues = rememberBeaconHues()
    val alpha = rememberNeedsYouAlpha(tier)
    return drawWithContent {
        drawContent()
        drawRoundRect(
            hues.attention.copy(alpha = alpha.value),
            cornerRadius = CornerRadius(corner.toPx()),
            style = Stroke(1.5.dp.toPx()),
        )
    }
}

/** Two breaths when the tier may move; otherwise the still hairline, which is where every breath ends anyway. */
@Composable
private fun rememberNeedsYouAlpha(tier: MotionTier): State<Float> {
    if (!tier.moments()) return remember { mutableFloatStateOf(.55f) }
    val breath = remember { Animatable(.55f) }
    LaunchedEffect(tier) {
        breath.snapTo(.55f)
        // Two breaths, then the hairline holds: the animation is finished, so nothing reads the clock after it.
        breath.animateTo(.95f, BeaconMotion.enter<Float>((NeedsYouBreathMillis / 4).toInt()))
        breath.animateTo(.55f, BeaconMotion.exit<Float>((NeedsYouBreathMillis / 4).toInt()))
        breath.animateTo(.95f, BeaconMotion.enter<Float>((NeedsYouBreathMillis / 4).toInt()))
        breath.animateTo(.55f, BeaconMotion.exit<Float>((NeedsYouBreathMillis / 4).toInt()))
    }
    return remember(breath) { derivedStateOf { breath.value } }
}
