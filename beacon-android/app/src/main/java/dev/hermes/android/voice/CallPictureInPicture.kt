package dev.hermes.android.voice

import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import dev.hermes.android.BeaconActivity

internal enum class CallPipActionKind { Mute, End }

internal data class CallPipIntentSpec(val action: String, val callId: String, val requestCode: Int)

internal data class CallPipActionSpec(val kind: CallPipActionKind, val label: String, val intent: CallPipIntentSpec)

internal data class CallPipSpec(val autoEnter: Boolean, val actions: List<CallPipActionSpec>)

// Keep the page out of the last frame while Android closes the ended call.
internal fun CallState.showCallInPip(inPip: Boolean, lockChosen: Boolean = false) = inPip && (active || state == "ending" || lockChosen)

internal fun callPictureInPicture(call: CallState): CallPipSpec {
    val live = call.active && call.callId.isNotBlank() && call.state != "idle" && call.state != "ending"
    val actions = if (!live) emptyList() else listOf(
        CallPipActionSpec(CallPipActionKind.Mute, call.muteLabel(), CallPipIntentSpec(if (call.held) BeaconCallService.RESUME else BeaconCallService.MUTE, call.callId, 22)),
        CallPipActionSpec(CallPipActionKind.End, "End call", CallPipIntentSpec(BeaconCallService.HANGUP, call.callId, 23)),
    )
    return CallPipSpec(autoEnter = live, actions = actions)
}

private fun callPictureInPictureParams(context: Context, spec: CallPipSpec): PictureInPictureParams {
    val builder = PictureInPictureParams.Builder()
    if (Build.VERSION.SDK_INT >= 31) builder.setAutoEnterEnabled(spec.autoEnter)
    val actions = spec.actions.map { action ->
        val label = callText(context, action.label)
        val icon = when (action.kind) {
            CallPipActionKind.Mute -> when (action.label) {
                "Resume" -> android.R.drawable.ic_media_play
                "Unmute" -> android.R.drawable.ic_lock_silent_mode_off
                else -> android.R.drawable.ic_lock_silent_mode
            }
            CallPipActionKind.End -> android.R.drawable.ic_menu_close_clear_cancel
        }
        val service = Intent(context, BeaconCallService::class.java).setAction(action.intent.action)
            .putExtra(BeaconCallService.EXTRA_CALL_ID, action.intent.callId)
            .setData(Uri.Builder().scheme("beacon-call").authority(context.packageName)
                .appendPath(action.intent.callId).appendPath(action.intent.action).build())
        val pending = PendingIntent.getService(context, action.intent.requestCode, service,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        RemoteAction(Icon.createWithResource(context, icon), label, label, pending)
    }
    builder.setActions(actions)
    return builder.build()
}

private fun BeaconActivity.supportsCallPictureInPicture() = packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

internal fun BeaconActivity.updateCallPictureInPicture(call: CallState) {
    if (!supportsCallPictureInPicture()) return
    val spec = callPictureInPicture(call)
    setPictureInPictureParams(callPictureInPictureParams(this, spec))
    // Android's public Activity API has no exit call; closing the PiP window also clears the ended-call surface.
    if (!spec.autoEnter && isInPictureInPictureMode && !isFinishing) finish()
}

internal fun BeaconActivity.enterCallPictureInPicture(call: CallState): Boolean {
    if (Build.VERSION.SDK_INT >= 31 || isInPictureInPictureMode || !supportsCallPictureInPicture()) return false
    val spec = callPictureInPicture(call)
    if (!spec.autoEnter) return false
    return runCatching { enterPictureInPictureMode(callPictureInPictureParams(this, spec)) }.getOrDefault(false)
}
