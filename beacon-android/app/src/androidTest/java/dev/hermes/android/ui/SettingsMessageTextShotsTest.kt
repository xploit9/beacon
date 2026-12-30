package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * 274's settings screenshots, on the real page and the real glass theme: the alert-text switch in Notifications > Delivery, on and off,
 * in dark, light and Arabic. PNGs are written under the app's external files `battery-s5-274`; no network or Hermes connection is
 * touched (the view model is clientless, and the switch is the real row's own tap).
 *
 * One test per language: a string the page captured into its state on the first composition keeps that language, so a page that starts in
 * English would leave English words in the Arabic frame.
 */
class SettingsMessageTextShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "battery-s5-274").apply { mkdirs() } }

    /** One frame of the page: the look it is drawn in, and the state the switch is in. */
    private data class Look(val key: String, val dark: Boolean, val arabic: Boolean, val messageText: Boolean)

    private val look = mutableStateOf(Look("on-dark", dark = true, arabic = false, messageText = true))

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    /** Two frames, then a settled third: the press highlight of a tap has gone by the one that is kept. */
    private fun capture(name: String) {
        compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(600)
        compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun page(arabic: Boolean, vm: dev.hermes.android.BeaconViewModel) {
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, 1f),
                LocalLayoutDirection provides if (arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (arabic) "ar" else "en") {
                    BeaconTheme(dark = current.dark) {
                        Box(Modifier.fillMaxSize().statusBarsPadding()) { NotificationSettings(vm) }
                    }
                }
            }
        }
    }

    /** Draws the Delivery section, taps the real switch to the state asked for, and captures the page. */
    private fun shoot(vm: dev.hermes.android.BeaconViewModel, next: Look) {
        compose.runOnIdle { look.value = next }
        compose.waitForIdle()
        // The Delivery section is the second one down the page; the row is drawn there, under the status hero.
        runCatching { compose.onNodeWithTag("alert-message-text").performScrollTo() }
        compose.onNodeWithTag("alert-message-text").assertIsDisplayed()
        if (vm.preferences.value.alertMessageText != next.messageText) {
            compose.onNodeWithTag("alert-message-text").performClick()
            compose.waitUntil(5_000) { vm.preferences.value.alertMessageText == next.messageText }
        }
        compose.waitForIdle()
        capture("alert-text-${next.key}")
    }

    private fun signedIn(vm: dev.hermes.android.BeaconViewModel) = compose.runOnUiThread {
        vm.appFlow.value = AppState(origin = "https://beacon.example.com", owner = "owner", profile = "default", chatProfile = "default",
            authenticated = true, connected = true, loading = false, restoringSession = false, setupComplete = true)
    }

    @Test fun theAlertTextSwitchOnAndOff() = withClientlessVm(compose) { vm ->
        signedIn(vm)
        page(arabic = false, vm = vm)
        for (next in listOf(
            Look("on-dark", dark = true, arabic = false, messageText = true),
            Look("off-dark", dark = true, arabic = false, messageText = false),
            Look("on-light", dark = false, arabic = false, messageText = true),
            Look("off-light", dark = false, arabic = false, messageText = false),
        )) shoot(vm, next)
    }

    /** Arabic in its own page: the switched layout direction and language are the ones this frame was composed in. */
    @Test fun theAlertTextSwitchInArabic() = withClientlessVm(compose) { vm ->
        signedIn(vm)
        page(arabic = true, vm = vm)
        shoot(vm, Look("off-ar", dark = true, arabic = true, messageText = false))
        shoot(vm, Look("on-ar", dark = true, arabic = true, messageText = true))
    }
}
