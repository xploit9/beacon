package dev.hermes.android.ui

import androidx.compose.animation.core.withInfiniteAnimationFrameNanos
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.HelpersAtWork
import dev.hermes.android.phone.isolateBidi
import kotlin.math.cos
import kotlin.math.sin

internal const val ORBIT_DRAWN = 6
/** Seconds: one round of the ball, a helper gathering out of it, one rejoining it, one fading where it is. */
internal const val ORBIT_ROUND = 12f
internal const val ORBIT_GATHER = BeaconMotion.Moment / 1000f
internal const val ORBIT_REJOIN = (BeaconMotion.Moment + BeaconMotion.Emphasis) / 1000f
internal const val ORBIT_FADE = BeaconMotion.Breath / 1000f
private const val FULL_TURN = 6.2832f
private const val MOTE_SPECKS = 22
/** Each speck's distance, turn and size, scattered as in the working core. */
private val Specks = kotlin.random.Random(11).let { random -> FloatArray(MOTE_SPECKS * 3) { random.nextFloat() } }
/** The places on the ring in the order they fill, so two helpers stand opposite each other. */
private val OrbitPlaces = intArrayOf(0, 3, 1, 4, 2, 5)

/** One drawn helper. The times are the orbit clock's seconds; [leftAt] is when it ended. One that failed fades [fadesAt] that far out; without it, it rejoins. */
internal data class HelperMote(val id: String, val place: Int, val bornAt: Float, val leftAt: Float? = null, val fadesAt: Float? = null) {
    val fades get() = fadesAt != null
    fun gone(now: Float) = leftAt != null && now - leftAt >= if (fades) ORBIT_FADE else ORBIT_REJOIN
}

/**
 * [motes] after [helpers]: a helper keeps its place on the ring until it is gone, and at most six are drawn. Without [moments] nothing gathers or leaves, the
 * motes only stand or do not.
 */
internal fun orbitAfter(motes: List<HelperMote>, helpers: HelpersAtWork, now: Float, moments: Boolean): List<HelperMote> {
    val standing = now - ORBIT_GATHER
    val kept = motes.filterNot { it.gone(now) }.mapNotNull { mote ->
        when {
            mote.id in helpers.running -> if (mote.leftAt == null) mote else HelperMote(mote.id, mote.place, standing)
            !moments -> null
            // Hermes can say that it failed after its dust set out for the ball: while that is still fully lit it stops there and fades.
            mote.id in helpers.faded && !mote.fades && (mote.leftAt == null || now - mote.leftAt < ORBIT_REJOIN * .75f) -> mote.copy(leftAt = now, fadesAt = moteReach(mote, now))
            mote.leftAt != null -> mote
            else -> mote.copy(leftAt = now)
        }
    }
    val free = (0 until ORBIT_DRAWN) - kept.map { it.place }.toSet()
    val new = helpers.running.filter { id -> kept.none { it.id == id } }.zip(free) { id, place -> HelperMote(id, place, if (moments) now else standing) }
    return kept + new
}

internal fun moteAngle(mote: HelperMote, now: Float): Float = (OrbitPlaces[mote.place] / ORBIT_DRAWN.toFloat() + now / ORBIT_ROUND) * FULL_TURN

/** How far out it stands: 0 is the ball's heart, 1 the ring. A failed helper stays where it was. */
internal fun moteReach(mote: HelperMote, now: Float): Float {
    mote.fadesAt?.let { return it }
    val gathered = BeaconMotion.Enter.transform((((mote.leftAt ?: now) - mote.bornAt) / ORBIT_GATHER).coerceIn(0f, 1f))
    return if (mote.leftAt == null) gathered else gathered * (1f - BeaconMotion.Exit.transform(((now - mote.leftAt) / ORBIT_REJOIN).coerceIn(0f, 1f)))
}

/** A failed helper dims all the way; one that rejoins melts into the ball at the end of its way. */
internal fun moteAlpha(mote: HelperMote, now: Float): Float {
    val gathered = (((mote.leftAt ?: now) - mote.bornAt) / ORBIT_GATHER).coerceIn(0f, 1f)
    val left = mote.leftAt ?: return gathered
    return gathered * if (mote.fades) (1f - (now - left) / ORBIT_FADE).coerceIn(0f, 1f) else ((1f - (now - left) / ORBIT_REJOIN) * 4f).coerceIn(0f, 1f)
}

/** The number beside the motes: those past the six. Where nothing moves no mote is drawn, and it is all of them. */
internal fun helperCount(running: Int, still: Boolean): String = when {
    running == 0 -> ""
    still -> "$running"
    running > ORBIT_DRAWN -> "+${running - ORBIT_DRAWN}"
    else -> ""
}

/** The helpers of [profile], asked for while this is on screen and [shown]. */
@Composable internal fun rememberHelpersAtWork(vm: BeaconViewModel, origin: String, owner: String, profile: String, shown: Boolean = true): HelpersAtWork {
    if (!shown) return remember { HelpersAtWork() }
    val helpers by remember(vm, origin, owner, profile) { vm.helpersAtWork(origin, owner, profile) }.collectAsStateWithLifecycle()
    return helpers
}

@Composable internal fun helpersAtWorkWords(helpers: HelpersAtWork): String =
    if (helpers.running.isEmpty()) "" else pluralTextLookup()("{n} helpers at work", helpers.running.size)

/**
 * Row 22: each running helper is a small gathering of dust that circles Beacon's ball, which this lies over. It rejoins the ball when it is done and fades when it
 * failed. Full keeps them circling, Calm goes one round and holds, Still draws only the count. With no helper there is nothing here and no frame is asked for.
 * [spoken] is false where the words are already part of what the ball's own row says.
 */
@Composable internal fun HelperOrbit(
    helpers: HelpersAtWork, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary, chip: Color = MaterialTheme.colorScheme.surfaceContainerHigh,
    countAt: Alignment = Alignment.BottomCenter, animate: Boolean = true, spoken: Boolean = true, tier: MotionTier = rememberMotionTier(),
) {
    val clock = remember { mutableFloatStateOf(0f) }
    var motes by remember { mutableStateOf(emptyList<HelperMote>()) }
    val latest by rememberUpdatedState(helpers)
    // Helpers already known when the ball comes into view stand there; only later ones gather.
    val seen = remember { booleanArrayOf(false) }
    val moves = animate && tier.moments()
    LaunchedEffect(helpers, moves, tier) {
        motes = if (tier == MotionTier.Still) emptyList() else orbitAfter(motes, helpers, clock.floatValue, moves && seen[0])
        seen[0] = moves
    }
    val turning = moves && motes.isNotEmpty() && !LocalCovered.current
    // Only Calm starts over with the helpers, for its one round.
    LaunchedEffect(turning, tier, helpers.takeUnless { tier.loops() }) {
        if (!turning) return@LaunchedEffect
        val holdAt = clock.floatValue + ORBIT_ROUND
        var last = withInfiniteAnimationFrameNanos { it }
        while (motes.isNotEmpty() && (tier.loops() || clock.floatValue < holdAt)) {
            val frame = withInfiniteAnimationFrameNanos { it }
            clock.floatValue += frameSeconds(frame - last)
            last = frame
            if (motes.any { it.gone(clock.floatValue) }) motes = orbitAfter(motes, latest, clock.floatValue, moments = true)
        }
    }
    if (helpers.running.isEmpty() && motes.isEmpty()) return
    val words = if (spoken) helpersAtWorkWords(helpers) else ""
    val count = helperCount(helpers.running.size, tier == MotionTier.Still)
    Box(modifier.testTag("helper-orbit")) {
        if (motes.isNotEmpty()) Box(Modifier.matchParentSize().drawWithCache {
            val mote = (size.minDimension * .032f).coerceIn(2.6.dp.toPx(), 9.dp.toPx())
            val ring = size.minDimension / 2f - mote * 1.6f
            val haze = Brush.radialGradient(0f to color.copy(alpha = .34f), .5f to color.copy(alpha = .12f), 1f to color.copy(alpha = 0f), center = Offset.Zero, radius = mote * 1.6f)
            onDrawBehind {
                // Read the clock only here, so a frame redraws without recomposing.
                val now = clock.floatValue
                for (helper in motes) {
                    val angle = moteAngle(helper, now)
                    val reach = ring * moteReach(helper, now)
                    translate(size.width / 2f + cos(angle) * reach, size.height / 2f + sin(angle) * reach) { drawGathering(mote, helper.place, now, color, haze, moteAlpha(helper, now)) }
                }
            }
        })
        // The words stand on the count's own small place: over the whole ball they would hide what TalkBack reads of the ball itself.
        Box(Modifier.align(countAt).defaultMinSize(20.dp, 20.dp).clearAndSetSemantics { if (words.isNotBlank()) contentDescription = words }, contentAlignment = Alignment.Center) {
            if (count.isNotEmpty()) Surface(shape = CircleShape, color = chip, contentColor = color) {
                Text(isolateBidi(count), Modifier.padding(horizontal = 6.dp, vertical = 1.dp), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

/** Loose dust round [DrawScope]'s origin: fine specks that turn and twinkle in a haze without an edge. */
private fun DrawScope.drawGathering(radius: Float, place: Int, now: Float, color: Color, haze: Brush, alpha: Float) {
    drawCircle(haze, radius * 1.6f, Offset.Zero, alpha = alpha)
    for (i in 0 until MOTE_SPECKS) {
        val out = Specks[i * 3]
        val turn = Specks[i * 3 + 1]
        val angle = turn * FULL_TURN + place + now * (1.8f - out)
        val twinkle = .6f + .4f * sin(now * 3.2f + turn * 40f + place)
        val speck = (radius * (.05f + .08f * Specks[i * 3 + 2])).coerceAtLeast(.4.dp.toPx())
        drawCircle(color.copy(alpha = alpha * twinkle), speck, Offset(cos(angle), sin(angle)) * (radius * 1.4f * out))
    }
}
