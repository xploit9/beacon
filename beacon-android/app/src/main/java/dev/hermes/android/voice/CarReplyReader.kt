package dev.hermes.android.voice

import android.content.Context
import android.content.res.Configuration
import android.media.AudioDeviceInfo
import android.media.AudioManager

private const val CAR_REPLY_PREFS = "beacon_car_reply"
private const val CAR_REPLY_ENABLED = "read_replies_aloud"

internal fun carReplyReadAloudEnabled(context: Context): Boolean =
    context.getSharedPreferences(CAR_REPLY_PREFS, Context.MODE_PRIVATE).getBoolean(CAR_REPLY_ENABLED, false)

internal fun setCarReplyReadAloudEnabled(context: Context, enabled: Boolean) {
    context.getSharedPreferences(CAR_REPLY_PREFS, Context.MODE_PRIVATE).edit().putBoolean(CAR_REPLY_ENABLED, enabled).apply()
}

private val HeadsetOutputs = setOf(
    AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
    AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_BLE_HEADSET,
)

/** True only while the phone is in car mode or has a car or earbud output connected. */
internal fun carReplyAudioRoute(uiModeType: Int, outputTypes: Set<Int>): Boolean =
    uiModeType == Configuration.UI_MODE_TYPE_CAR || outputTypes.any { it in HeadsetOutputs }

internal fun carReplyAudioRoute(context: Context): Boolean {
    val uiModeType = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
    if (uiModeType == Configuration.UI_MODE_TYPE_CAR) return true
    val audio = context.getSystemService(AudioManager::class.java) ?: return false
    return carReplyAudioRoute(uiModeType, audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { it.type }.toSet())
}

internal fun carReplyShouldReadAloud(context: Context, callActive: Boolean): Boolean =
    !callActive && carReplyReadAloudEnabled(context) && carReplyAudioRoute(context)
