package dev.hermes.android

import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry

/** Runs [block] with Android's animator scale at 0 ("Remove animations"), and puts the phone's own value back. */
internal fun withAnimationsOff(block: () -> Unit) = withAnimatorScale("0", block)

/** The same for any scale: a test of motion needs 1 on a rig that keeps animations off. */
internal fun withAnimatorScale(scale: String, block: () -> Unit) = withPhoneSetting("global animator_duration_scale", scale, block)

/** Runs [block] with the phone's [setting] (its table and name) at [value], and puts the phone's own value back. */
internal fun withPhoneSetting(setting: String, value: String, block: () -> Unit) {
    fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }
    val prior = shell("settings get $setting")
    shell("settings put $setting $value")
    try {
        block()
    } finally {
        shell(if (prior.isBlank() || prior == "null") "settings delete $setting" else "settings put $setting $prior")
    }
}
