package dev.hermes.android.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PhoneCallback
import androidx.compose.material.icons.rounded.SettingsInputAntenna
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.rows
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.push.KeepConnectedService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal const val CALLBACK_JOB_PATH = "/api/plugins/beacon/mobile/callback-jobs"
internal const val CALLBACK_CANCELLED_SHOW_MS = 600L

internal data class PendingCallback(
    val jobId: String,
    val callId: String,
    val conversationId: String,
    val title: String,
    val cancelUnconfirmed: Boolean = false,
) {
    companion object {
        fun from(value: JSONObject): PendingCallback? {
            val jobId = value.optString("job_id").trim()
            val callId = value.optString("call_id").trim()
            val conversationId = value.optString("conversation_id").trim()
            if (jobId.isBlank() || jobId.length > 160 || callId.isBlank() || callId.length > 160 || conversationId.isBlank() || conversationId.length > 256) return null
            val title = value.optString("title").trim().replace(Regex("\\s+"), " ").take(140)
            return PendingCallback(jobId, callId, conversationId, title, value.optBoolean("cancel_unconfirmed"))
        }
    }
}

internal fun pendingCallbacks(value: JSONObject?): List<PendingCallback> =
    value?.rows("pending_callbacks").orEmpty().mapNotNull(PendingCallback::from)

internal fun pendingCallbackCache(response: JSONObject): JSONArray = JSONArray().also { rows ->
    response.rows("pending_callbacks").forEach { item ->
        val callback = PendingCallback.from(item) ?: return@forEach
        rows.put(JSONObject().put("job_id", callback.jobId).put("call_id", callback.callId)
            .put("conversation_id", callback.conversationId).put("title", callback.title)
            .put("cancel_unconfirmed", callback.cancelUnconfirmed))
    }
}

internal enum class CallbackPhase { Idle, Cancelling, Cancelled, Unconfirmed, Unreachable }

internal fun callbackRowText(phase: CallbackPhase, localize: (String) -> String): String =
    localize(when (phase) {
        CallbackPhase.Cancelling -> "Cancelling…"
        CallbackPhase.Cancelled -> "Cancelled"
        CallbackPhase.Unreachable -> "Couldn't reach Hermes"
        CallbackPhase.Unconfirmed -> "Couldn't cancel"
        CallbackPhase.Idle -> "Calling you back"
    })

/** Hermes' own error answers are refusals; a transport failure means the callback is still standing. */
internal fun callbackFailurePhase(failure: Exception): CallbackPhase =
    if (failure is ApiFailure) CallbackPhase.Unconfirmed else CallbackPhase.Unreachable

@Composable internal fun CallingBackRows(
    callbacks: List<PendingCallback>, client: BeaconClient?,
    onRemoved: (String) -> Unit, onUnconfirmed: (String) -> Unit, onKeepConnected: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (callbacks.isEmpty()) return
    val context = LocalContext.current.applicationContext
    var notifications by remember(context) { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    var keepConnectedEnabled by remember(context) { mutableStateOf(KeepConnectedService.isEnabled(context)) }
    LifecycleResumeEffect(context) {
        notifications = NotificationManagerCompat.from(context).areNotificationsEnabled()
        keepConnectedEnabled = KeepConnectedService.isEnabled(context)
        onPauseOrDispose { }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        notifications = allowed || NotificationManagerCompat.from(context).areNotificationsEnabled()
        if (notifications) { onKeepConnected(); keepConnectedEnabled = KeepConnectedService.isEnabled(context) }
    }
    val app = context as? BeaconApplication
    val registered = client?.let { active -> app?.firebaseConfigured == true && app.push.registeredTarget(active.scope) != null } == true
    val canReceive = notifications && (registered || KeepConnectedService.status(context) == KeepConnectedService.STATUS_CONNECTED)
    Column(modifier.fillMaxWidth().testTag("calling-back-rows"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        callbacks.forEachIndexed { index, callback ->
            CallingBackRow(callback, client, onRemoved, onUnconfirmed)
            if (index == 0 && !canReceive && !keepConnectedEnabled) {
                SettingsSwitchRow(
                    uiText("Keep connected"), false,
                    onCheckedChange = { enabled ->
                        if (enabled) {
                            if (Build.VERSION.SDK_INT >= 33 && !notifications) permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else { onKeepConnected(); keepConnectedEnabled = KeepConnectedService.isEnabled(context) }
                        }
                    },
                    icon = Icons.Rounded.SettingsInputAntenna,
                    summary = uiText("Calls while Beacon is closed"),
                    testTag = "callback-keep-connected",
                )
            }
        }
    }
}

@Composable private fun CallingBackRow(
    callback: PendingCallback, client: BeaconClient?, onRemoved: (String) -> Unit, onUnconfirmed: (String) -> Unit,
) {
    var phase by remember(callback.jobId, callback.cancelUnconfirmed) {
        mutableStateOf(if (callback.cancelUnconfirmed) CallbackPhase.Unconfirmed else CallbackPhase.Idle)
    }
    val settling = phase == CallbackPhase.Cancelling || phase == CallbackPhase.Cancelled
    val scope = rememberCoroutineScope()
    fun cancel() {
        if (settling || client == null) return
        phase = CallbackPhase.Cancelling // the call still comes until Hermes says otherwise
        scope.launch {
            val outcome = try {
                val answer = client.post("$CALLBACK_JOB_PATH/${callback.jobId}/cancel", JSONObject())
                if (answer.optBoolean("cancelled")) CallbackPhase.Cancelled else CallbackPhase.Unconfirmed
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { callbackFailurePhase(failure) }
            phase = outcome
            if (outcome == CallbackPhase.Cancelled) { delay(CALLBACK_CANCELLED_SHOW_MS); onRemoved(callback.jobId) }
            else if (outcome == CallbackPhase.Unconfirmed) onUnconfirmed(callback.jobId)
        }
    }
    val label = callbackRowText(phase, uiTextLookup())
    Surface(Modifier.fillMaxWidth().clip(RoundedCornerShape(BeaconCorners.Card)).testTag("calling-back:${callback.jobId}"),
        shape = RoundedCornerShape(BeaconCorners.Card), color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Row(Modifier.heightIn(min = 60.dp).padding(start = 12.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingsIconTile(Icons.AutoMirrored.Rounded.PhoneCallback)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                if (callback.title.isNotBlank() && phase != CallbackPhase.Cancelled) Text(callback.title, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!settling) TextButton(onClick = ::cancel, enabled = client != null,
                modifier = Modifier.heightIn(min = 48.dp).testTag("calling-back-cancel:${callback.jobId}")) { Text(uiText(if (phase == CallbackPhase.Unreachable) "Retry" else "Cancel")) }
        }
    }
}
