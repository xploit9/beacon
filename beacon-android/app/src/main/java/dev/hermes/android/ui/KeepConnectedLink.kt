package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hermes.android.push.HeardMark
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.push.heardForTile
import dev.hermes.android.push.tileSubtitle

/**
 * What the Keep connected card draws beside its words (round 3, idea 413): the link as the dust, so the card shows the connection
 * rather than another coloured word. [Resting] is the still dust mark, [Gathering] the turning core (the link being rebuilt),
 * [Off] the same mark dimmed. Only [Gathering] may ever read a frame clock: a connected card never moves.
 */
internal enum class KeepConnectedLink { Resting, Gathering, Off }

/** The shape the Keep connected card draws for [status]. */
internal fun keepConnectedLinkShape(status: String): KeepConnectedLink = when (status) {
    KeepConnectedService.STATUS_CONNECTED -> KeepConnectedLink.Resting
    KeepConnectedService.STATUS_RECONNECTING, KeepConnectedService.STATUS_STARTING -> KeepConnectedLink.Gathering
    else -> KeepConnectedLink.Off
}

/**
 * The link itself: the dust mark held still (or dimmed when the link is off), and, while it is being rebuilt, the kit's turning
 * core with one gold arc sweeping round it. The arc is only drawn while [shape] is [KeepConnectedLink.Gathering], so a connected
 * card composes a still frame and reads no frame clock at all.
 */
@Composable
internal fun KeepConnectedLinkMark(shape: KeepConnectedLink, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 28.dp) {
    val gold = MaterialTheme.colorScheme.primary
    when (shape) {
        KeepConnectedLink.Resting -> BeaconDustMark(size, modifier.testTag("keep-connected-link-resting"), gold)
        KeepConnectedLink.Off -> BeaconDustMarkIdle(size, modifier.testTag("keep-connected-link-off"), .40f)
        KeepConnectedLink.Gathering -> Box(modifier.size(size).testTag("keep-connected-link-gathering"), contentAlignment = Alignment.Center) {
            BeaconDustCore(size, Modifier, gold)
            KeepConnectedArc(size)
        }
    }
}

/** The one gold arc that sweeps the turning core while the link is rebuilt; it holds still on battery saver as every loop does. */
@Composable
private fun KeepConnectedArc(size: androidx.compose.ui.unit.Dp) {
    val clock = rememberBeaconClock(rememberMotionTier().loops())
    val ink = MaterialTheme.colorScheme.primary
    // One turn every 1.1 s: fast enough to read as "rebuilding", slow enough not to look like a spinner.
    Canvas(Modifier.size(size)) {
        val width = 1.5.dp.toPx()
        val inset = width / 2f
        val sweep = Size(this.size.width - width, this.size.height - width)
        drawArc(ink, -90f + clock.floatValue * 327f, 70f, false, Offset(inset, inset), sweep, style = Stroke(width, cap = StrokeCap.Round))
    }
}

/** "Heard 2 min ago" from the call tile's own reading; with nothing heard yet, the link's state in the tile's words. */
internal fun heardLine(status: String, heardAtMillis: Long, nowMillis: Long, text: (String) -> String): String {
    val heard = heardForTile(heardAtMillis, nowMillis, text)
    return if (heard.isBlank()) tileSubtitle(status, 0L, nowMillis, text) else text("Heard {0} ago").replace("{0}", heard)
}

/** When Beacon last heard from Hermes ([heard]), and the past 24 hours as 48 half-hour bars: reception, quiet slots, and any dropped delivery. */
@Composable internal fun KeepConnectedHeardStrip(heard: String, marks: List<HeardMark>, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val received = scheme.primary
    val quiet = scheme.onSurfaceVariant.copy(alpha = .18f)
    val dropped = scheme.error
    val legend = listOf(heard, "${uiText("Heard")} ${marks.count { it == HeardMark.Heard }}",
        "${uiText("Quiet")} ${marks.count { it == HeardMark.Quiet }}",
        "${uiText("Missed alerts")} ${marks.count { it == HeardMark.Dropped }}").joinDots()
    Column(modifier.fillMaxWidth().testTag("keep-connected-heard-strip").semantics(mergeDescendants = true) { contentDescription = legend },
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(heard, Modifier.weight(1f), color = scheme.onSurface, style = MaterialTheme.typography.bodyMedium)
            Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = scheme.onSurfaceVariant)
        }
        Row(Modifier.fillMaxWidth().height(22.dp), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
            marks.forEachIndexed { index, mark ->
                Box(Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(BeaconCorners.Hair)).background(
                    when (mark) { HeardMark.Heard -> received; HeardMark.Dropped -> dropped; HeardMark.Quiet -> quiet }
                ).testTag("heard-slot:$index"))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            listOf(uiText("Heard") to received, uiText("Quiet") to quiet, uiText("Missed alerts") to dropped).forEach { (label, ink) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(ink))
                    Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

