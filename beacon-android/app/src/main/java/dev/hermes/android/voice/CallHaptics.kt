package dev.hermes.android.voice

import android.content.Context
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings

/** The phone's own touch-feedback setting; with it off, nothing in the app buzzes. */
internal fun hapticsEnabled(context: Context): Boolean = runCatching {
    Settings.System.getInt(context.contentResolver, Settings.System.HAPTIC_FEEDBACK_ENABLED, 1) == 1
}.getOrDefault(true)

/** Distinct system haptics for a call's live, approval and dropped transitions. */
internal fun callHapticEffect(event: CallHapticEvent): Int = when (event) {
    CallHapticEvent.Live -> VibrationEffect.EFFECT_CLICK
    CallHapticEvent.Approval -> VibrationEffect.EFFECT_HEAVY_CLICK
    CallHapticEvent.Dropped -> VibrationEffect.EFFECT_DOUBLE_CLICK
}

/** One call haptic goes through [vibrate] unless Android's touch-feedback setting is off ([enabled]). */
internal fun performCallHaptic(event: CallHapticEvent, enabled: Boolean, vibrate: (effect: Int) -> Unit) {
    if (!enabled) return
    vibrate(callHapticEffect(event))
}

/** Fires from the call controller, so a minimised call and a closed screen still buzz when the owner needs to know. */
internal fun performCallHaptic(context: Context, event: CallHapticEvent) {
    val vibrator = context.applicationContext.getSystemService(Vibrator::class.java) ?: return
    performCallHaptic(event, hapticsEnabled(context)) { pattern ->
        val effect = VibrationEffect.createPredefined(pattern)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33)
                vibrator.vibrate(effect, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_TOUCH))
            else vibrator.vibrate(effect)
        }
    }
}
