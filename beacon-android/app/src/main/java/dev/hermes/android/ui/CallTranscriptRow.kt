package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.hermes.android.phone.isolateBidi
import dev.hermes.android.voice.CallTranscript
import dev.hermes.android.voice.displayText

/** One speech bubble's mark on a call's talk ribbon: gold when Beacon spoke, dim when the owner did, as wide as its words. */
internal data class CallRibbonSegment(val beacon: Boolean, val weight: Float, val at: Long)

/** The ribbon's segments: one per spoken line in the call's order, each weighted by its words (round 3, idea 402). */
internal fun callRibbonSegments(lines: List<CallTranscript>): List<CallRibbonSegment> {
    val spoken = lines.filter { it.text.isNotBlank() && !it.interrupted }
    if (spoken.isEmpty()) return emptyList()
    val counts = spoken.map { line ->
        line.text.indices.count { at -> !line.text[at].isWhitespace() && (at == 0 || line.text[at - 1].isWhitespace()) }
    }
    val total = counts.sum().coerceAtLeast(1)
    return spoken.mapIndexed { index, line ->
        CallRibbonSegment(line.role != "user", counts[index] / total.toFloat(), line.at)
    }
}

/**
 * Where tools ran on the ribbon: each mark sits after the segments whose line had begun by then, so it is the number of them. With a line of no
 * known time there is no saying where, and so no mark.
 */
internal fun callToolMarks(segments: List<CallRibbonSegment>, toolTimes: List<Long>): Set<Int> =
    if (segments.any { it.at <= 0 }) emptySet() else toolTimes.mapTo(mutableSetOf()) { time -> segments.count { it.at <= time } }

/**
 * The lines a call row can show: the ordered transcript without empty lines. An interrupted line keeps what was actually said,
 * so it stays in the expanded words; only the ribbon leaves it out (review 402 item 2).
 */
internal fun callRowLines(lines: List<CallTranscript>): List<CallTranscript> =
    lines.mapNotNull { line -> line.displayText().takeIf { it.isNotBlank() }?.let { line.copy(text = it) } }

/**
 * A call in the chat as a slim row (round 3, idea 402): a still dust medallion, the title and a talk ribbon of gold and dim
 * segments. A tap expands the words; a missed or failed call wears its own title and Call back.
 */
@Composable internal fun CallTranscriptRow(
    callId: String,
    lines: List<CallTranscript>,
    durationSeconds: Long? = null,
    provider: String? = null,
    assistantName: String = LocalAssistantName.current,
    state: String? = null,
    onCallBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    searchExpanded: Boolean = false,
    startedAt: Long = 0,
    toolTimes: List<Long> = emptyList(),
    liveOpen: Boolean? = null,
    onLiveToggle: () -> Unit = {},
    folding: Boolean = false,
    find: Map<String, List<IntRange>> = emptyMap(),
) {
    val ordered = remember(callId, lines) { callRowLines(lines) }
    val notMade = when (state) { "missed" -> "Missed call"; "failed" -> "Call failed"; else -> null }
    if (ordered.isEmpty() && notMade == null) return
    // The history's start of the call; its first line's time until that answer is here.
    val time = messageTimeLabel(startedAt.takeIf { it > 0 } ?: ordered.firstOrNull()?.at ?: 0, java.util.TimeZone.getDefault(), uiLocale(), is24Hour = phoneIs24Hour())
    var expanded by rememberSaveable(callId) { mutableStateOf(false) }
    val shown = searchExpanded || (liveOpen ?: expanded)
    // The plain chat replaces the call panel on hang-up. Start that first frame at the live row's height.
    val canToggle = !(ordered.isEmpty() || searchExpanded)
    val visible = remember(callId) { MutableTransitionState(shown || folding) }
    val motion = rememberNativeMotionEnabled()
    visible.targetState = shown
    val segments = remember(ordered) { callRibbonSegments(ordered) }
    val scheme = MaterialTheme.colorScheme
    val toggleState = uiText(if (shown) "Expanded" else "Collapsed")
    Surface(
        modifier.fillMaxWidth().testTag("call-transcript-row:$callId"),
        shape = RoundedCornerShape(BeaconCorners.Card),
        color = scheme.surfaceContainer,
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().then(if (!canToggle) Modifier else Modifier.clickable(role = Role.Button) {
                if (liveOpen == null) expanded = !expanded else onLiveToggle()
            }.semantics { stateDescription = toggleState }).testTag("call-row-toggle:$callId"),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                BeaconDustMark(24.dp, color = scheme.primary)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        // No-break spaces: a narrow row ended its line between the clock and "PM".
                        callTranscriptCardTitle(durationSeconds, provider, time?.let { isolateBidi(it.replace(' ', '\u00A0')) }, notMade ?: "Call") { uiText(it) },
                        style = MaterialTheme.typography.titleSmall,
                        color = if (notMade != null) scheme.error else scheme.onSurface,
                    )
                    if (segments.isNotEmpty()) CallTalkRibbon(segments, callToolMarks(segments, toolTimes), Modifier.fillMaxWidth().height(8.dp).testTag("call-row-ribbon"))
                }
                if (canToggle) Icon(Icons.Rounded.ExpandMore, null, Modifier.size(20.dp).rotate(if (shown) 180f else 0f), tint = scheme.onSurfaceVariant)
                // A missed or failed row only offers the call back where the caller can place it (review Nice 1).
                val callBack = onCallBack
                if (notMade != null && callBack != null) TextButton(onClick = callBack, modifier = Modifier.testTag("call-row-call-back")) { Text(uiText("Call back")) }
            }
            AnimatedVisibility(visible, enter = EnterTransition.None,
                exit = if (motion) shrinkVertically(BeaconMotion.standard(), shrinkTowards = Alignment.Top) else ExitTransition.None) {
                Column(Modifier.fillMaxWidth().padding(start = 34.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    ordered.forEach { line ->
                        val owner = line.role == "user"
                        Column(Modifier.fillMaxWidth().testTag("call-row-line:${line.eventId}")) {
                            val speaker = if (owner) uiText("You") else assistantName
                            Text(if (line.unconfirmed) joinDots(speaker, uiText("Not confirmed")) else speaker,
                                style = MaterialTheme.typography.labelSmall, color = if (owner) scheme.onSurfaceVariant else scheme.primary)
                            Text(findHighlighted(line.text, find[line.text].orEmpty()), style = MaterialTheme.typography.bodyMedium.contentDirection(), color = scheme.onSurface, textAlign = TextAlign.Start)
                        }
                    }
                }
            }
        }
    }
}

/** The talk ribbon: one rounded segment per spoken line, and a taller tick where a tool ran. Never moves. */
@Composable private fun CallTalkRibbon(segments: List<CallRibbonSegment>, marks: Set<Int>, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val tools = uiText("Tools used")
    // TalkBack says it once for the whole ribbon.
    Row(modifier.then(if (marks.isEmpty()) Modifier else Modifier.semantics(mergeDescendants = true) { contentDescription = tools }),
        verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for (place in 0..segments.size) {
            if (place in marks) Box(Modifier.width(3.dp).fillMaxHeight().background(scheme.onSurface, RoundedCornerShape(50)).testTag("call-row-ribbon-tool-$place"))
            segments.getOrNull(place)?.let { segment ->
                Box(Modifier.weight(segment.weight.coerceAtLeast(.01f)).height(6.dp)
                    .background(if (segment.beacon) scheme.primary else scheme.onSurfaceVariant.copy(alpha = .4f), RoundedCornerShape(50))
                    .testTag("call-row-ribbon-segment-$place"))
            }
        }
    }
}
