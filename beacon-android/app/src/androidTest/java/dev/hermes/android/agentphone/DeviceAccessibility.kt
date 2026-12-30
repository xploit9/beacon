package dev.hermes.android.agentphone

import android.app.UiAutomation
import androidx.test.platform.app.InstrumentationRegistry

/**
 * The harness's one automation connection (R2 #298). Android suppresses every other accessibility service as soon as an
 * instrumentation connects its own [UiAutomation]: on the pool that switched TalkBack's touch exploration off before the test
 * touched the screen (measured in pass 2). `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES` asks Android to leave them running, and it
 * only counts on the first call in the process, so every harness class that needs it asks here before anything else runs.
 */
internal object DeviceAccessibility {
    fun automation(): UiAutomation = InstrumentationRegistry.getInstrumentation()
        .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
}
