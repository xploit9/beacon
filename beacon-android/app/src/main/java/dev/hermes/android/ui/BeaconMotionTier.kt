package dev.hermes.android.ui

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat

/**
 * How much motion Beacon may spend (round 3, idea 320, extending #74). Motion used to be all or nothing, so loops kept turning
 * on Battery Saver and on a phone that was already hot.
 *
 * - [Full] everything the setting allows.
 * - [Calm] every one-time moment stays, because those are feedback; each loop plays one cycle and then holds still.
 * - [Still] Android's "Remove animations" is on: nothing moves, glyphs swap in place.
 */
internal enum class MotionTier { Full, Calm, Still }

/** Whether [tier] lets a loop keep turning. A loop is only ever for real, visible work. */
internal fun MotionTier.loops(): Boolean = this == MotionTier.Full

/** Whether [tier] draws a one-time moment at all. Calm keeps them: they are the feedback. */
internal fun MotionTier.moments(): Boolean = this != MotionTier.Still

/**
 * The tier from the facts it depends on, so the rule is testable without a phone: the system's animation setting, Battery
 * Saver, a thermal status of moderate or above, a low-RAM device, the "Calm motion" switch and a screen reader, whose every
 * question to the page waits for the frame that is being drawn.
 */
internal fun motionTierFor(
    motionAllowed: Boolean,
    batterySaver: Boolean = false,
    thermalModerate: Boolean = false,
    lowRamDevice: Boolean = false,
    calmChosen: Boolean = false,
    screenReader: Boolean = false,
): MotionTier = when {
    !motionAllowed -> MotionTier.Still
    batterySaver || thermalModerate || lowRamDevice || calmChosen || screenReader -> MotionTier.Calm
    else -> MotionTier.Full
}

private val LocalMotionTier = compositionLocalOf<MotionTier?> { null }

/** The tier the theme resolved once, so every part below reads the same answer without registering its own listener. */
@Composable
internal fun MotionTierProvider(motionEnabled: Boolean, content: @Composable () -> Unit) {
    val tier = observeMotionTier(motionEnabled)
    androidx.compose.runtime.CompositionLocalProvider(LocalMotionTier provides tier, content = content)
}

@Composable
internal fun rememberMotionTier(): MotionTier = LocalMotionTier.current ?: observeMotionTier(rememberNativeMotionEnabled())

/** The live facts behind the tier: Battery Saver, the thermal status (Android 10+) and a low-RAM device. */
@Composable
private fun observeMotionTier(motionEnabled: Boolean): MotionTier {
    val context = LocalContext.current
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    val activity = remember(context) { context.getSystemService(ActivityManager::class.java) }
    var batterySaver by remember(power) { mutableStateOf(power?.isPowerSaveMode == true) }
    var thermalModerate by remember(power) { mutableStateOf(power.thermalModerate()) }
    val lowRam = remember(activity) { activity?.isLowRamDevice == true }
    // The chat's own switch, read here so one tier serves the whole app; off means the person asked for calm.
    val calmChosen = !LocalBeaconSettings.current.optBoolean("animate_background", true)
    DisposableEffect(power) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(source: Context?, intent: Intent?) { batterySaver = power?.isPowerSaveMode == true }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        var thermalListener: Any? = null
        if (power != null) {
            val listener = PowerManager.OnThermalStatusChangedListener { status -> thermalModerate = status >= PowerManager.THERMAL_STATUS_MODERATE }
            power.addThermalStatusListener(listener)
            thermalListener = listener
        }
        onDispose {
            runCatching { context.unregisterReceiver(receiver) }
            if (thermalListener is PowerManager.OnThermalStatusChangedListener) {
                runCatching { power?.removeThermalStatusListener(thermalListener) }
            }
        }
    }
    return motionTierFor(motionEnabled, batterySaver, thermalModerate, lowRam, calmChosen, rememberScreenReader())
}

/** Whether a screen reader reads the page by touch now. */
@Composable
internal fun rememberScreenReader(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var on by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { on = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        on = manager?.isTouchExplorationEnabled == true
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return on
}

/** A phone at moderate heat or above holds every loop still. */
private fun PowerManager?.thermalModerate(): Boolean =
    this != null && getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE
