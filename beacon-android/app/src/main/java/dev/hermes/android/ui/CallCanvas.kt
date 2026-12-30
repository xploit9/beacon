package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.chipSubject

/** Completed tool results, newest first; running or failed receipts never become canvas cards. */
internal fun callCanvasReceipts(receipts: List<CallToolReceipt>): List<CallToolReceipt> =
    receipts.asReversed().filter { it.status == "completed" && it.hasResult }

/** Live call canvas: finished tool results rise from the dust as tappable cards. */
@Composable
internal fun CallCanvas(call: CallState, motionEnabled: Boolean, modifier: Modifier = Modifier, onOpen: () -> Unit) {
    val receipts = remember(call.toolReceipts) { callCanvasReceipts(call.toolReceipts) }
    if (receipts.isEmpty()) return
    val done = uiText("Done")
    val riseDistance = with(LocalDensity.current) { 28.dp.toPx() }
    BoxWithConstraints(modifier) {
        val maxCards = when { maxHeight >= 280.dp -> 3; maxHeight >= 170.dp -> 2; else -> 1 }
        Column(
            Modifier.align(Alignment.BottomCenter).widthIn(max = 520.dp).fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            receipts.take(maxCards).forEach { receipt ->
                key(receipt.requestId) {
                    val rise = remember { Animatable(if (motionEnabled) 0f else 1f) }
                    LaunchedEffect(receipt.requestId, motionEnabled) {
                        if (motionEnabled) rise.animateTo(1f, tween(BeaconMotion.Emphasis, easing = FastOutSlowInEasing)) else rise.snapTo(1f)
                    }
                    Surface(
                        modifier = Modifier.fillMaxWidth()
                            .graphicsLayer {
                                alpha = rise.value
                                translationY = (1f - rise.value) * riseDistance
                                scaleX = .94f + .06f * rise.value
                                scaleY = .94f + .06f * rise.value
                            }
                            .clip(RoundedCornerShape(BeaconCorners.Card))
                            .clickable(role = Role.Button) { onOpen() }
                            .testTag("beacon-call-canvas-card:${receipt.requestId}"),
                        shape = RoundedCornerShape(BeaconCorners.Card),
                        color = CallSurfaceRaised,
                        contentColor = CallText,
                        border = BorderStroke(1.dp, CallGold.copy(alpha = .24f)),
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(receipt.chipSubject(uiTextLookup()), style = MaterialTheme.typography.labelSmall, color = CallGoldBright,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(receipt.resultText.ifBlank { done }, style = MaterialTheme.typography.bodyMedium, color = CallText,
                                maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
