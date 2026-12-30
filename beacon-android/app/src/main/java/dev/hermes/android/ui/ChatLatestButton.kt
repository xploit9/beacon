package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Jump to the newest words. While a reply streams with all of it below the viewport, shows how many nonblank lines
 * it holds and pulses slowly on the frame clock; the count leaves once any of it is on the screen, and both once the
 * tail is reached or the stream ends. While this chat waits on a card, the count never stands: its words take the
 * count's place and wear the attention colour when no part of the card is on the screen, and the arrow stands alone
 * once the card shows.
 */
@Composable
internal fun BoxScope.ChatLatestButton(
    streaming: Boolean,
    liveText: () -> String,
    liveSealed: () -> List<String>,
    liveBelow: () -> Boolean,
    waiting: Boolean,
    needsYou: Boolean,
    motion: Boolean,
    bottom: Dp,
    onClick: () -> Unit,
    onLongClick: () -> Unit = {},
) {
    val currentLiveText by rememberUpdatedState(liveText)
    val currentLiveSealed by rememberUpdatedState(liveSealed)
    val currentLiveBelow by rememberUpdatedState(liveBelow)
    // Row 42: a figure only while none of the reply is on the screen, read here so a scrolled frame recomposes nothing.
    val hidden by remember(streaming) { derivedStateOf { if (streaming && currentLiveBelow()) liveReplyLineCount(currentLiveText(), currentLiveSealed()) else 0 } }
    // Row 42: what the control is for, in its own words, so TalkBack never reads "Scroll to latest" over a waiting card.
    val description = uiText(if (needsYou) "Waiting for your answer" else "Scroll to latest")
    val railLabel = uiText("Your messages")
    val tier = rememberMotionTier()
    val pulsing = streaming && motion && tier.moments() && !LocalCovered.current
    val pulse = if (pulsing) rememberTierPulse(tier, rest = 1f, peak = 1.06f, millis = 1_400) else null
    val hues = rememberBeaconHues()
    Box(
        modifier = Modifier.align(Alignment.BottomEnd)
            .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = bottom)
            .then(if (pulsing) Modifier.testTag("scroll-to-latest-pulse").graphicsLayer {
                pulse?.let { scaleX = it.value; scaleY = it.value }
            } else Modifier),
    ) {
        Surface(
            modifier = Modifier.minimumInteractiveComponentSize().testTag("scroll-to-latest").semantics { contentDescription = description }
                .combinedClickable(onClick = onClick, onLongClickLabel = railLabel, onLongClick = onLongClick, role = Role.Button),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            contentColor = if (needsYou) hues.attention else MaterialTheme.colorScheme.primary,
            shadowElevation = 6.dp,
        ) {
            // 40 dp at rest, and the words widen it to the left: the circle is round while it holds a figure or an arrow.
            Box(Modifier.defaultMinSize(minWidth = 40.dp, minHeight = 40.dp), contentAlignment = Alignment.Center) {
                if (needsYou) Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    // One line: at 2x text the pill grows to the left rather than over the reply.
                    Text(uiText("Needs you"), Modifier.testTag("scroll-to-latest-needs-you"),
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
                    Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp))
                } else if (!waiting && streaming && hidden > 0) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                        Text(if (hidden > 99) "99+" else hidden.toString(), Modifier.testTag("scroll-to-latest-count"),
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold), maxLines = 1)
                        Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp))
                    }
                } else Icon(Icons.Rounded.ExpandMore, null, Modifier.size(24.dp))
            }
        }
    }
}

/**
 * A pulse as far as the motion tier allows (320): Full keeps it going, Calm runs it once and holds still at [rest], Still never
 * leaves [rest]. [mode] Reverse breathes there and back; Restart runs rest to peak each time.
 */
@Composable
internal fun rememberTierPulse(tier: MotionTier, rest: Float, peak: Float, millis: Int, mode: RepeatMode = RepeatMode.Reverse): State<Float> {
    val spec = tween<Float>(millis, easing = FastOutSlowInEasing)
    // An infinite transition, so UI tests can idle while it runs.
    if (tier.loops()) return rememberInfiniteTransition(label = "tier-pulse").animateFloat(rest, peak, infiniteRepeatable(spec, mode), label = "tier-pulse-value")
    val once = remember { Animatable(rest) }
    LaunchedEffect(tier) {
        if (tier.moments()) {
            once.animateTo(peak, spec)
            if (mode == RepeatMode.Reverse) once.animateTo(rest, spec) else once.snapTo(rest)
        } else once.snapTo(rest)
    }
    return once.asState()
}
