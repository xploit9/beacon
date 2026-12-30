package dev.hermes.android.agentphone

import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.os.Build
import android.util.Rational
import kotlin.math.roundToInt

internal data class AgentPhonePipSpec(val aspectWidth: Int, val aspectHeight: Int, val autoEnter: Boolean)

/** Android accepts PiP ratios from 0.419 through 2.39; a missing frame stays square until the first one arrives. */
internal fun agentPhonePipSpec(frameWidth: Int, frameHeight: Int, watching: Boolean, live: Boolean,
    finishing: Boolean, pipSupported: Boolean): AgentPhonePipSpec {
    val ratio = if (frameWidth > 0 && frameHeight > 0) frameWidth.toDouble() / frameHeight else 1.0
    val width = (ratio.coerceIn(0.419, 2.39) * 1000.0).roundToInt().coerceIn(419, 2390)
    return AgentPhonePipSpec(width, 1000, autoEnter = watching && live && !finishing && pipSupported)
}

internal fun AgentPhoneActivity.setWatchPictureInPicture(spec: AgentPhonePipSpec) {
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
    val builder = PictureInPictureParams.Builder().setAspectRatio(Rational(spec.aspectWidth, spec.aspectHeight))
    if (Build.VERSION.SDK_INT >= 31) builder.setAutoEnterEnabled(spec.autoEnter)
    runCatching { setPictureInPictureParams(builder.build()) }
}

internal fun AgentPhoneActivity.enterWatchPictureInPicture(spec: AgentPhonePipSpec): Boolean {
    if (!spec.autoEnter || isInPictureInPictureMode || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
    val params = PictureInPictureParams.Builder().setAspectRatio(Rational(spec.aspectWidth, spec.aspectHeight)).build()
    return runCatching { enterPictureInPictureMode(params) }.getOrDefault(false)
}
