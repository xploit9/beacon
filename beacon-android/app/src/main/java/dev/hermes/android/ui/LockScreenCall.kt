package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.delay

/**
 * The lock-screen call after Answer (round 3, idea 404): the call screen's own [CallFit] layout with the name, status and timer, a
 * Locked chip, the dust, and the call dock with an Open call pill. Captions and tool chips stay behind the unlock: this surface never
 * draws them, whatever the call holds. 173's failure reason and Open Beacon sit where the header meets the notices.
 */
@Composable
internal fun LockScreenCall(
    call: CallState,
    name: String,
    status: String,
    failure: String = "",
    live: Boolean,
    motionEnabled: Boolean,
    onMute: () -> Unit,
    onEnd: () -> Unit,
    onRoute: (String) -> Unit = {},
    onOpenCall: () -> Unit,
    onCallBack: () -> Unit,
    modifier: Modifier = Modifier,
    clock: () -> Long = System::currentTimeMillis,
) {
    var now by remember(call.callId, call.startedAt) { mutableLongStateOf(clock()) }
    val tick by rememberUpdatedState(clock)
    LaunchedEffect(call.active, live) {
        if (!live) return@LaunchedEffect
        while (true) { now = tick(); delay(1000) }
    }
    val actions = CallUiActions(mute = onMute, camera = {}, flip = {}, allowBubble = {}, end = onEnd, route = onRoute)
    val shown = if (live) call else CallState(active = false, state = "idle", startedAt = call.startedAt, liveAt = call.liveAt, callId = call.callId)
    CallFit(
        modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 12.dp).testTag("beacon-lock-call-surface"),
        header = {
            Column(Modifier.fillMaxWidth().testTag("beacon-lock-header"), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(name, style = MaterialTheme.typography.headlineSmall, color = CallText, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(status, Modifier.testTag(if (failure.isNotBlank()) "beacon-lock-call-failure" else "beacon-lock-call-state"),
                        color = CallGoldBright, textAlign = TextAlign.Center, style = MaterialTheme.typography.labelLarge)
                    Row(Modifier.clip(RoundedCornerShape(50)).background(CallSurfaceRaised).padding(horizontal = 8.dp, vertical = 4.dp).testTag("beacon-lock-chip"),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Icon(Icons.Rounded.Lock, null, Modifier.size(14.dp), tint = CallGoldBright)
                        Text(uiText("Locked"), style = MaterialTheme.typography.labelSmall, color = CallText)
                    }
                }
                if (live) CallTimerSlot(call, now, motionEnabled)
            }
        },
        presence = { VoicePresence(if (live) call else CallState(), Modifier.fillMaxSize().testTag("beacon-lock-presence"), motionEnabled) },
        notices = {
            // 173: the reason stays readable, and Open Beacon leads to where the chat and voice key live.
            if (failure.isNotBlank()) TextButton({ onCallBack() }, modifier = Modifier.testTag("beacon-lock-call-back")) { Text(uiText("Open Beacon")) }
        },
        controls = {
            Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().testTag("beacon-lock-controls"), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                LiveCallDock(shown, actions, motionEnabled, Modifier.fillMaxWidth(), compact = true, locked = true)
                if (live) FilledTonalButton(onClick = onOpenCall, enabled = call.callId.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp).testTag("beacon-lock-open-call"),
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = CallSurfaceRaised, contentColor = CallGoldBright)) {
                    Icon(Icons.Rounded.LockOpen, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(uiText("Open call"))
                }
            }
        },
    )
}
