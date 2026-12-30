package dev.hermes.android.uiux.platform

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.LocaleList
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.Release
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.normalized
import dev.hermes.android.updates.AppUpdateContent
import dev.hermes.android.updates.AppUpdateUi
import dev.hermes.android.updates.UpdateFailure
import dev.hermes.android.updates.UpdatePhase
import dev.hermes.android.updates.failureWithTime
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * 226, 257 and 263 on a device: the update screen's own words for a full phone, for a GitHub that names the time it answers
 * again, for an install Android's Advanced Protection refuses, and for the moment the tap has already handed the install to
 * Android. One PNG per state, saved under the app's external files `platform-shots/<case>/`, and the text the state must show
 * is checked before its picture is taken.
 *
 * The case is the phone's own configuration, set by the capture driver: `platformCase`, `platformTheme` and
 * `platformLocale`, with the real font scale. Run it through device-test.py with `--arg native_ui_probe=1`.
 */
class PlatformUpdateDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val args get() = InstrumentationRegistry.getArguments()
    private val theme get() = args.getString("platformTheme") ?: "dark"
    private val language get() = args.getString("platformLocale") ?: "en"
    private val case get() = args.getString("platformCase") ?: "dark"
    private val shots by lazy { File(app.filesDir, "platform-shots/$case").apply { mkdirs() } }
    private val problems = mutableListOf<String>()
    private val state = mutableStateOf(AppUpdateUi())
    /** What the previous state's picture came out as, so a stale frame is never saved as this state. */
    private var previousHero: IntArray? = null
    private var previousName = ""

    private val mb = 1024L * 1024
    private val release = Release(157, "1.2.11", "dev.hermes.android", "https://github.com/xploit9/beacon/releases/download/v1.2.11/Beacon-1.2.11.apk",
        "b".repeat(64), 24 * mb, "c".repeat(64), "1.2.11", "## What's new\n- Faster updates\n- Calmer update screen", "2026-12-15T09:00:00Z")
    private val now = 1_000_000_000_000L

    @Before fun prepare() {
        check(args.getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
        // The catalog is read before the first frame, so an Arabic shot never catches the English fallback.
        if (language != "en") kotlinx.coroutines.runBlocking { app.readTranslations(language) }
    }

    /** The text the phone's own language shows for [english]: the catalog's entry, or the English words on an English phone. */
    private fun said(english: String): String = if (language == "en") english else app.readTranslations(language).optString(normalized(english), english)

    private fun draw() = compose.setContent {
        val base = LocalConfiguration.current
        val configuration = Configuration(base).apply { setLocales(LocaleList(Locale.forLanguageTag(language))) }
        CompositionLocalProvider(
            LocalConfiguration provides configuration,
            LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            NativeLocalization(language) {
                BeaconTheme(dark = theme == "dark") {
                    Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().widthIn(max = 480.dp)) {
                        AppUpdateContent(state.value, "1.2.10", callBusy = false, now = now, onCheck = {}, onUpdate = {}, onRetry = {},
                            onCancel = {}, onAllow = {}, onFreeSpace = {})
                    } }
                }
            }
        }
    }

    /**
     * One PNG of the state [name]. The emulator renders in software, so a screenshot can arrive a frame or two behind the screen:
     * Retry while the update card still has the previous state's pixels; the status bar can change independently.
     */
    private fun capture(name: String) {
        var bytes: ByteArray? = null
        var hero: IntArray? = null
        for (attempt in 1..3) {
            compose.waitForIdle()
            InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4_000)
            Thread.sleep(700)
            val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
            val shot = java.io.ByteArrayOutputStream().also { assertTrue("Could not encode $name.png", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }.toByteArray()
            val top = bitmap.height / 30
            val height = bitmap.height / 5
            val pixels = IntArray(bitmap.width * height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, top, bitmap.width, height)
            bitmap.recycle()
            bytes = shot
            hero = pixels
            if (!pixels.contentEquals(previousHero) || name == previousName) break
            Thread.sleep(900L * attempt)
        }
        assertTrue("$name still shows the previous update state", name == previousName || !requireNotNull(hero).contentEquals(previousHero))
        File(shots, "$name.png").writeBytes(requireNotNull(bytes))
        previousHero = hero
        previousName = name
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun shown(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun expect(condition: Boolean, what: () -> String) { if (!condition) problems += what() }
    private fun finish() = assertTrue("Checks that failed:\n" + problems.joinToString("\n"), problems.isEmpty())

    /** The failure line the hero shows, taken from the app's own template so the phone's language is checked, not assumed. */
    private fun failureLine(failure: UpdateFailure, time: String = "") = failureWithTime(said(failure.text), time)

    /** One state, checked before its picture is taken. */
    private fun shot(name: String, next: AppUpdateUi, check: () -> Unit) {
        compose.runOnIdle { state.value = next }
        compose.waitForIdle()
        check()
        capture(name)
    }

    @Test fun everyCauseAndTheTapSayThemselves() {
        draw()
        // 226: a full phone offers the storage page, and a GitHub limit names when GitHub answers again.
        shot("update-no-space", AppUpdateUi(phase = UpdatePhase.Failed, release = release, latest = release, failure = UpdateFailure.NoSpace)) {
            expect(shown(failureLine(UpdateFailure.NoSpace))) { "no-space: ${failureLine(UpdateFailure.NoSpace)} is not on screen" }
            expect(exists("update-free-space")) { "no-space: no Free up space action" }
            expect(!exists("update-retry")) { "no-space: Try again repeats a download a full phone cannot take" }
        }
        shot("update-busy-until", AppUpdateUi(phase = UpdatePhase.Failed, release = release, latest = release,
            failure = UpdateFailure.BusyUntil, failureTime = "14:20")) {
            val busy = failureLine(UpdateFailure.BusyUntil, "14:20")
            expect(shown(busy)) { "busy: $busy is not on screen" }
            expect(!busy.contains("{0}")) { "busy: the placeholder survived into $busy" }
        }
        // 263: Android's own Advanced Protection refuses the install, so the release page is the one action left.
        shot("update-advanced-protection", AppUpdateUi(phase = UpdatePhase.Failed, release = release, latest = release,
            failure = UpdateFailure.AdvancedProtection)) {
            expect(shown(failureLine(UpdateFailure.AdvancedProtection))) { "advanced-protection: ${failureLine(UpdateFailure.AdvancedProtection)} is not on screen" }
            expect(exists("update-open-release")) { "advanced-protection: no Open release action" }
        }
        // 257: the tap has already been answered, so the screen only says the install is happening.
        shot("update-installing", AppUpdateUi(phase = UpdatePhase.Installing, release = release, latest = release)) {
            expect(shown(said("Installing…"))) { "installing: ${said("Installing…")} is not on screen" }
            expect(!exists("update-primary")) { "installing: an Update button is offered while it installs" }
        }
        // 257: an install approved at the tap waits for Beacon to leave the front, and says so instead of spinning.
        shot("update-installs-on-leave", AppUpdateUi(phase = UpdatePhase.Installing, release = release, latest = release, installsOnLeave = true)) {
            expect(shown(said("Installs when you leave Beacon"))) { "installs-on-leave: ${said("Installs when you leave Beacon")} is not on screen" }
            expect(!exists("update-progress")) { "installs-on-leave: a progress bar claims an install is running" }
        }
        finish()
    }
}
