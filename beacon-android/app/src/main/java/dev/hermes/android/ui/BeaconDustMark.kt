package dev.hermes.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin

private const val DustMarkSpecks = 10

/**
 * The dust, held still (round 3, idea 322). [BeaconDustCore] means "working" and nothing else: it used to turn in the Bot Mode
 * header, on the empty Projects page and behind the missing-plugin picture, where nothing is working. Those places draw this
 * mark instead, so the turning core stays the one sign of real work and three always-on loops go.
 *
 * It is the same disc, ring and specks as the core, at its clock's zero: the same mark, not moving, no frames.
 */
@Composable
internal fun BeaconDustMark(size: Dp, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.primary) {
    val specks = remember { val random = kotlin.random.Random(11); FloatArray(DustMarkSpecks * 3) { random.nextFloat() } }
    Canvas(modifier.size(size).testTag("dust-mark")) {
        val r = this.size.minDimension / 2f
        val unit = this.size.minDimension / 24.dp.toPx()
        drawCircle(color.copy(alpha = color.alpha * .16f), r)
        drawCircle(color.copy(alpha = color.alpha * .45f), r - .75.dp.toPx() * unit, style = Stroke(1.5.dp.toPx() * unit))
        for (i in 0 until DustMarkSpecks) {
            val orbit = r * (.32f + .5f * specks[i * 3])
            val angle = specks[i * 3 + 1] * 6.2832f
            val speck = ((.9f + .8f * specks[i * 3 + 2]) * unit).dp.toPx().coerceAtLeast(.8.dp.toPx())
            drawCircle(color, speck, center + Offset(cos(angle) * orbit, sin(angle) * orbit))
        }
        drawCircle(color, r * .2f)
    }
}

/**
 * The dust, held still and dimmed: a working thing that has stopped for now (the setup page's own picture). [alpha] dims the
 * same mark rather than inventing a second one.
 */
@Composable
internal fun BeaconDustMarkIdle(size: Dp, modifier: Modifier = Modifier, alpha: Float = .55f) {
    BeaconDustMark(size, modifier, MaterialTheme.colorScheme.primary.copy(alpha = alpha))
}
