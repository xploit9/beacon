package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Rule
import org.junit.Test

class PlatformSplashUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun capture(name: String) {
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("shots") != "1") return
        compose.waitForIdle()
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 3_000)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot for $name" }
        val directory = java.io.File(requireNotNull(compose.activity.getExternalFilesDir(null)), "platform-b1-shots").apply { mkdirs() }
        val saved = java.io.File(directory, "$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
        check(saved) { "Could not save $name" }
    }

    @Test fun restoreShowsNoSecondLogoOrWordmarkAndKeepsFeedback() = withClientlessVm(compose) { vm ->
        var dark by mutableStateOf(true)
        compose.runOnIdle {
            vm.appFlow.value = vm.ui.value.copy(
                origin = "https://synthetic.example.com",
                owner = "synthetic-owner",
                profile = vm.preferences.value.assistantProfile,
                authenticated = true,
                loading = false,
                restoringSession = true,
                launchRestore = true,
                setupWizard = false,
                error = "Can't reach Hermes",
            )
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = dark) {
                    NativeWindowLayout(compose.activity) {
                        Box(Modifier.fillMaxSize()) { BeaconRoot(vm) }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("session-restore").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("session-restore").assertIsDisplayed()
        compose.onNodeWithTag("session-restore").assert(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate))
        compose.onNodeWithTag("restore-working").assertExists()
        compose.onNodeWithText("Beacon").assertDoesNotExist()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Can't reach Hermes").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Can't reach Hermes").assertExists()
        capture("restore-dark")
        compose.runOnIdle { dark = false }
        compose.waitForIdle()
        capture("restore-light")
    }
}
