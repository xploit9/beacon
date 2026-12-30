package dev.hermes.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.timerStartedAt

internal data class CallReceiptCardModel(
    val callId: String,
    val conversationId: String,
    val duration: String,
    val receipts: List<CallToolReceipt>,
    val saved: Boolean,
) {
    val canOpen: Boolean get() = callId.isNotBlank() && conversationId.isNotBlank()
}

internal fun callReceiptCard(call: CallState, now: Long = System.currentTimeMillis()): CallReceiptCardModel {
    val origin = call.timerStartedAt()
    val ended = call.endedAt.takeIf { it > 0L } ?: now
    val duration = if (origin > 0L && ended >= origin) formatCallDuration((ended - origin) / 1000) else ""
    return CallReceiptCardModel(call.callId, call.conversationScope?.session.orEmpty(), duration,
        call.toolReceipts, call.transcriptStatus == "saved")
}

@Composable internal fun CallReceiptCard(model: CallReceiptCardModel, onOpen: () -> Unit, modifier: Modifier = Modifier, onDismiss: (() -> Unit)? = null) {
    Box(modifier.widthIn(max = 420.dp)) {
        Surface(
            Modifier.fillMaxWidth().testTag("beacon-call-receipt-card")
                .then(if (model.canOpen) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            shape = RoundedCornerShape(BeaconCorners.Sheet),
            color = CallSurface,
            contentColor = CallText,
        ) {
            Column(Modifier.padding(start = 24.dp, end = if (onDismiss != null) 64.dp else 24.dp, top = 18.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(uiText("Call ended."), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                    if (model.saved) Icon(Icons.Rounded.CheckCircle, uiText("Saved to the chat"),
                        Modifier.testTag("beacon-call-receipt-saved"), tint = CallGoldBright)
                }
                if (model.duration.isNotBlank()) Text(model.duration, Modifier.testTag("beacon-call-receipt-duration"),
                    color = CallGoldBright, style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
                if (model.receipts.isNotEmpty()) CallReceiptChips(model.receipts,
                    Modifier.fillMaxWidth().padding(top = 6.dp).testTag("call-ended-receipts"), labelColor = CallMuted)
            }
        }
        if (onDismiss != null) IconButton(onClick = onDismiss,
            modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(48.dp).testTag("beacon-call-receipt-dismiss")) {
            Icon(Icons.Rounded.Close, uiText("Close"))
        }
    }
}
