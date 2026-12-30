package dev.hermes.android.ui

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Lane fixes stage 1, item 41 on the device: in a chat the first Back opens History and the app answers it; for the *leaving* Back no
 * Beacon callback is enabled any more, so the leaving Back is Android's own. Before the fix the drawer handler stayed enabled (History
 * alone) and pressed `hostActivity.finish()`, which destroyed the activity and cleared its ViewModel; here that would show up as a
 * still-enabled callback.
 *
 * The leaving Back is not pressed: what Android does with an unhandled Back depends on how the task was launched — the platform moves
 * the task to the back only when the *home app* launched the root (`ActivityClientController`, and the `Activity#onBackPressed`
 * javadoc, platform S on) — and this host is started by the instrumentation, so Android would simply finish it. The app-side fact,
 * nothing of Beacon's runs on that Back, is what this pins.
 */
class LaneFixesS1BackTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    private fun await(what: String, timeoutMs: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (condition()) return
            SystemClock.sleep(100)
        }
        throw AssertionError("$what did not arrive in $timeoutMs ms")
    }

    @Test(timeout = 180_000) fun backInAChatOpensHistoryThenLeavesTheLeavingBackToAndroid() = withClientlessVm(rule) { vm ->
        rule.runOnIdle {
            vm.openSyntheticChat("s1-back-chat", "Back test")
            vm.appFlow.value = vm.appFlow.value.copy(
                origin = "https://lane-fixes.example.com", owner = "synthetic", authenticated = true, connected = true, loading = false,
                // A blank origin starts the VM in the wizard, and the wizard has a Back handler of its own.
                setupWizard = false, setupComplete = true,
                tab = "Chat", showSessions = false, bootstrap = json("optional_features" to json("plugin" to "available")),
            )
        }
        rule.setContent {
            val settings by vm.data.collectAsState()
            val prefs by vm.preferences.collectAsState()
            CompositionLocalProvider(LocalBeaconSettings provides (settings["profile-settings"] ?: JSONObject()), LocalAssistantName provides prefs.assistantName) {
                NativeLocalization("en") { BeaconTheme(dark = true) { NativeWindowLayout(rule.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } } }
            }
        }
        val activity = rule.activity
        await("the chat on screen", 20_000) { vm.ui.value.tab == "Chat" && !vm.ui.value.showSessions }

        // The first Back: History opens, and the app answers it itself.
        shell("input keyevent KEYCODE_BACK")
        await("History opened by Back", 10_000) { vm.ui.value.showSessions }
        // The recomposition that turns the drawer handler off has to land before the next Back, or it would only close History again.
        rule.waitForIdle()
        SystemClock.sleep(300)
        assertFalse("the first Back must not finish Beacon", activity.isFinishing)
        assertFalse("the first Back must not finish the app's window", activity.isDestroyed)

        // The fix, on the device: for the leaving Back nothing of Beacon's is left to run, so the leaving Back is Android's own.
        assertFalse("no Beacon Back callback is enabled for the leaving Back", activity.onBackPressedDispatcher.hasEnabledCallbacks())
        assertTrue("History stands open where the first Back left it", vm.ui.value.showSessions)
    }
}
