package dev.hermes.android.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Cached
import androidx.compose.material.icons.rounded.Compress
import androidx.compose.material.icons.rounded.Repeat
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/** Each value's height in a trend, 0 at nothing and 1 at the highest. */
internal fun sparkHeights(values: List<Long>): List<Float> {
    val peak = (values.maxOrNull() ?: 0L).coerceAtLeast(1L)
    return values.map { (it.toFloat() / peak).coerceIn(0f, 1f) }
}

/**
 * 326: a 48x16 dp trend beside a figure: a still gold line with a dot on its highest point, redrawn only when the values change.
 * The figure says the number, so TalkBack hears nothing here. It runs in reading order, so right-to-left mirrors it.
 */
@Composable internal fun Spark(values: List<Long>, modifier: Modifier = Modifier) {
    val line = MaterialTheme.colorScheme.primary
    Canvas(modifier.size(48.dp, 16.dp).testTag("spark").clearAndSetSemantics {}) {
        val heights = sparkHeights(values)
        if (heights.size < 2) return@Canvas
        val inset = 2.dp.toPx()
        val points = heights.mapIndexed { index, height ->
            Offset(inset + index * (size.width - 2 * inset) / (heights.size - 1), size.height - inset - height * (size.height - 2 * inset))
        }
        scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
            val path = Path().apply {
                moveTo(points.first().x, points.first().y)
                points.drop(1).forEach { lineTo(it.x, it.y) }
            }
            drawPath(path, line, style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            if (values.any { it > 0 }) drawCircle(line, inset, points[heights.indexOf(heights.max())])
        }
    }
}

internal enum class UsagePictureKind { InOut, Cached, Speed, Calls, Compressions }

/**
 * 396: what a figure card draws. [amount] is a share from 0 to 1 for in/out (the input's part), cached and speed, and a count for
 * calls and compressions; null draws the empty track.
 */
internal data class UsagePicture(val kind: UsagePictureKind, val amount: Float?)

private const val UsageDots = 8

/** 396: a figure's glyph and its small still picture: a bar for a share, up to eight dots for a count. */
@Composable internal fun UsageCardPicture(picture: UsagePicture) {
    val gold = MaterialTheme.colorScheme.primary
    val track = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)
    val glyph = when (picture.kind) {
        UsagePictureKind.InOut -> Icons.Rounded.SwapVert
        UsagePictureKind.Cached -> Icons.Rounded.Cached
        UsagePictureKind.Speed -> Icons.Rounded.Speed
        UsagePictureKind.Calls -> Icons.Rounded.Repeat
        UsagePictureKind.Compressions -> Icons.Rounded.Compress
    }
    Row(Modifier.testTag("usage-picture:${picture.kind.name}").clearAndSetSemantics {},
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(glyph, null, Modifier.size(16.dp), tint = gold)
        Canvas(Modifier.size(46.dp, 6.dp)) {
            val amount = picture.amount
            scale(if (layoutDirection == LayoutDirection.Rtl) -1f else 1f, 1f) {
                if (picture.kind == UsagePictureKind.Calls || picture.kind == UsagePictureKind.Compressions) {
                    val radius = size.height / 2f
                    val step = (size.width - size.height) / (UsageDots - 1)
                    repeat(UsageDots) { dot -> drawCircle(if (dot < (amount ?: 0f)) gold else track, radius * .8f, Offset(radius + dot * step, radius)) }
                } else {
                    val round = CornerRadius(size.height / 2f)
                    // In/out is one whole in two parts, so what is not input is the output's paler gold.
                    drawRoundRect(if (picture.kind == UsagePictureKind.InOut && amount != null) gold.copy(alpha = .4f) else track, cornerRadius = round)
                    if (amount != null && amount > 0f) drawRoundRect(gold, size = Size(size.width * amount.coerceAtMost(1f), size.height), cornerRadius = round)
                }
            }
        }
    }
}
