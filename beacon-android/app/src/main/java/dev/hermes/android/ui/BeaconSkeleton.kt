package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Skeletons and empty states that preview the real thing (round 3, idea 332). A skeleton carries one soft sheen that crosses
 * at most [SkeletonSheenPasses] times and then rests; an empty page shows a faint ghost of what it will hold ([BeaconEmpty]).
 */

/** How many times the skeleton's sheen crosses before it rests, and never again. */
internal const val SkeletonSheenPasses = 3

/** One pass across the row, in the kit's own [moment][BeaconMotion.Moment]: two of them, so a row reads as alive, not slow. */
internal val SkeletonSheenMillis = BeaconMotion.Moment * 2

/** Where the sheen sits at [elapsedMillis] of a sheen that started when the row appeared: null once the passes are spent. */
internal fun skeletonSheenAt(elapsedMillis: Long, widthPx: Float = 1000f, headPx: Float = 240f): Float? {
    if (elapsedMillis < 0) return null
    val pass = elapsedMillis / SkeletonSheenMillis
    if (pass >= SkeletonSheenPasses) return null
    val within = (elapsedMillis % SkeletonSheenMillis) / SkeletonSheenMillis.toFloat()
    // From just off the start edge to just past the end, so the highlight enters and leaves instead of popping.
    return -headPx + (widthPx + headPx * 2f) * within
}

/** The soft sheen one skeleton row carries: three passes at most, then nothing. */
@Composable
private fun Modifier.sheen(): Modifier {
    val motion = rememberNativeMotionEnabled()
    val tier = rememberMotionTier()
    if (!motion || !tier.moments()) return this
    val elapsed = remember { Animatable(0f) }
    LaunchedEffect(Unit) { elapsed.animateTo((SkeletonSheenMillis * SkeletonSheenPasses).toFloat(), BeaconMotion.standard((SkeletonSheenMillis * SkeletonSheenPasses))) }
    val tint = if (MaterialTheme.colorScheme.background.luminance() > .5f) Color.White else Color.White.copy(alpha = .5f)
    return drawWithContent {
        drawContent()
        val at = elapsed.value.toLong()
        val head = skeletonSheenAt(at, size.width) ?: return@drawWithContent
        val half = 120.dp.toPx()
        drawRect(
            Brush.horizontalGradient(listOf(Color.Transparent, tint.copy(alpha = .28f), Color.Transparent), startX = head - half, endX = head + half),
            topLeft = Offset.Zero,
            size = Size(size.width, size.height),
        )
    }
}

/**
 * First-load rows: the tile-and-bar shape of a Settings row, with the one sheen. [count] rows, divided like the rows they stand in
 * for. It is one composable for every page that used to draw its own flat bars.
 */
@Composable
internal fun BeaconSkeletonRows(count: Int = 3, modifier: Modifier = Modifier, testTag: String = "beacon-skeleton", rowTagPrefix: String? = null) {
    val bar = MaterialTheme.colorScheme.onSurface
    Column(modifier.fillMaxWidth().testTag(testTag).clearAndSetSemantics {}) {
        repeat(count.coerceAtLeast(1)) { index ->
            if (index > 0) HorizontalDivider(Modifier.padding(start = SettingsKit.DividerStart, end = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
            Row(
                Modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeightTwoLine).sheen().padding(horizontal = 16.dp, vertical = 12.dp)
                    .then(if (rowTagPrefix != null) Modifier.testTag("$rowTagPrefix:$index") else Modifier),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Box(Modifier.size(SettingsKit.TileSize).clip(RoundedCornerShape(SettingsKit.TileCorner)).background(bar.copy(alpha = .08f)))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Box(Modifier.fillMaxWidth(if (index % 2 == 1) .42f else .58f).height(12.dp).clip(RoundedCornerShape(BeaconCorners.Chip)).background(bar.copy(alpha = .08f)))
                    Box(Modifier.fillMaxWidth(.78f).height(9.dp).clip(RoundedCornerShape(BeaconCorners.Chip)).background(bar.copy(alpha = .05f)))
                }
            }
        }
    }
}

/**
 * An empty page that previews what will be there: a 40% [ghost] of the real item, the still dust mark, a two-to-four-word [title]
 * and one [action]. [ghost] is optional when the page already draws its own picture (Kanban's mini board is its first user).
 */
@Composable
internal fun BeaconEmpty(
    title: String,
    modifier: Modifier = Modifier,
    line: String = "",
    action: String = "",
    onAction: (() -> Unit)? = null,
    ghost: (@Composable () -> Unit)? = null,
    testTag: String = "beacon-empty",
    actionTestTag: String = "",
) {
    Column(
        modifier.fillMaxWidth().padding(24.dp).testTag(testTag),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (ghost != null) {
            Box(Modifier.fillMaxWidth().heightIn(max = 140.dp).testTag("$testTag-ghost"), contentAlignment = Alignment.Center) {
                // A ghost is the real item at 40%: the page shows what belongs here without pretending it is already here.
                Box(Modifier.graphicsLayer { alpha = .40f }.clearAndSetSemantics {}) { ghost() }
            }
        }
        BeaconDustMark(48.dp)
        Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
        if (line.isNotBlank()) Text(line, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        if (onAction != null && action.isNotBlank()) {
            Button(onClick = onAction, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag(actionTestTag.ifBlank { "$testTag-action" })) { Text(action, maxLines = 1) }
        }
    }
}
