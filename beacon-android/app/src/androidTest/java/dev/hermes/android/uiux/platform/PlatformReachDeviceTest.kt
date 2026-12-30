package dev.hermes.android.uiux.platform

import android.content.Intent
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.LOCAL_NETWORK_TIMEOUT_ERROR
import dev.hermes.android.data.LocalNetworkHint
import dev.hermes.android.data.TAILSCALE_AUTOMATION
import dev.hermes.android.data.TAILSCALE_CONNECT_VPN
import dev.hermes.android.data.TAILSCALE_DISCONNECT_VPN
import dev.hermes.android.data.TailscaleHint
import dev.hermes.android.data.restartTailscale
import dev.hermes.android.preferences
import dev.hermes.android.ui.normalized
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/**
 * 262 and 296 on a device, on the app's own screen: the reach banner that names Android 17's nearby-devices grant for an address on
 * the phone's own Wi-Fi, and the same banner offering Tailscale's own off-and-on. Each state gets a PNG under the app's external
 * files `platform-shots/<case>/`, and the line it must read is checked before the picture.
 *
 * The state is the app's own: a fixture Hermes answers every request (so the app is signed in and connected the way it is after a
 * start), `HermesReach` is the app's own reach tracker and is told what a request that cannot connect tells it, and a Tailscale is
 * present through `TailscaleHint`, the two seams the app builds these lines from. The screen is the real activity drawing its own
 * view model, so nothing here is a mark a test left behind a republishing app.
 *
 * The case is the phone's own configuration, set by the capture driver: `platformCase`, `platformTheme` and
 * `platformLocale`. Run it through device-test.py with `--arg native_ui_probe=1`.
 *
 * The emulator has no Tailscale and no VPN, so the actions are watched as the two start attempts the phone records, which is what
 * row 296 asks for on an emulator; nothing on this phone can answer them.
 */
class PlatformReachDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<BeaconActivity>()
    private val app get() = compose.activity.application as BeaconApplication
    private val args get() = InstrumentationRegistry.getArguments()
    private val theme get() = args.getString("platformTheme") ?: "dark"
    private val language get() = args.getString("platformLocale") ?: "en"
    private val case get() = args.getString("platformCase") ?: "dark"
    private val shots by lazy { File(app.filesDir, "platform-shots/$case").apply { mkdirs() } }
    private val problems = mutableListOf<String>()
    private lateinit var vm: BeaconViewModel
    private lateinit var fixture: NativeExperienceFixture
    private var priorPreferences: androidx.datastore.preferences.core.Preferences? = null

    // A Hermes on the phone's own Wi-Fi (10.0.2.2 is the emulator's own network) that nothing answers, and a tailnet one: the two
    // addresses 262 has to tell apart. Both are https, which is the only scheme the app accepts for a Hermes at all, and the
    // fixture answers every request itself, so neither address is ever connected to.
    private val localOrigin = "https://10.0.2.2:9"
    private val tailnetOrigin = "https://100.101.102.103:8446"

    private fun said(english: String): String = if (language == "en") english else app.readTranslations(language).optString(normalized(english), english)
    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        FileInputStream(it.fileDescriptor).bufferedReader().readText()
    }

    // What the app ships, kept so the phone is put back exactly as it was found.
    private val stuck = TailscaleHint.stuck
    private val launch = TailscaleHint.launch
    private val restart by lazy { TailscaleHint.restart }
    private val missing = LocalNetworkHint.missing

    @Before fun prepare() {
        check(args.getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
        // The catalog is read before the first frame, so an Arabic shot never catches the English fallback.
        if (language != "en") runBlocking { app.readTranslations(language) }
        priorPreferences = runBlocking { app.preferences.data.first() }
        // The app starts with nothing saved: the fixture Hermes below is the only Hermes this case has, so no start of its own
        // connects somewhere else and rewrites what the screen draws.
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        compose.waitForIdle()
        // The screen's own view model: the one BeaconActivity draws, never a second one a test keeps to itself.
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        // Its own start has settled with nothing saved, so seeding below is the screen's state and not something a start rewrites.
        compose.waitUntil(30_000) { !vm.ui.value.restoringSession }
        if (args.getString("platformTheme") != null) {
            val saved = runBlocking { vm.nativePreferences(json("theme" to theme, "reduced_motion" to true)) }
            runBlocking { saved.join() }
            compose.waitUntil(30_000) { vm.preferences.value.theme == theme }
        }
    }

    @After fun restore() {
        TailscaleHint.stuck = stuck
        TailscaleHint.launch = launch
        TailscaleHint.restart = restart
        LocalNetworkHint.missing = missing
        runCatching { HermesReach.answered(localOrigin); HermesReach.answered(tailnetOrigin) }
        if (::vm.isInitialized) compose.runOnIdle { vm.profileSwitchClientFactoryForTest = null }
        if (::fixture.isInitialized) runBlocking { app.auth.remove(fixture.scope.origin) }
        priorPreferences?.let { prior -> runBlocking { app.preferences.updateData { prior } } }
        if (::fixture.isInitialized) compose.runOnUiThread { runCatching { fixture.client.closeNative() } }
    }

    private fun shown(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun exists(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    private fun expect(condition: Boolean, what: () -> String) { if (!condition) problems += what() }
    private fun finish() = assertTrue("Checks that failed:\n" + problems.joinToString("\n"), problems.isEmpty())

    private fun capture(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4_000)
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
        File(shots, "$name.png").outputStream().use { assertTrue("Could not write $name.png", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    /**
     * The app signed in to a Hermes at [origin] that has stopped answering. The fixture is that Hermes: it answers the bootstrap
     * that makes the app signed in and connected, then refuses every request from now on, which is a network that went away. The
     * app's own reach tracker is told exactly what a request that cannot connect tells it, so the banner is the app's answer and
     * stays there, because nothing answers to clear it.
     */
    private fun hermesWentAway(origin: String) {
        signedIn(origin)
        fixture.connectionFailure = "Synthetic: nothing answers"
        fixture.refuseConnection = true
        HermesReach.failed(origin, java.net.ConnectException("fixture: nothing answers $origin"))
    }

    private fun signedIn(origin: String) {
        fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}", origin)
        // The app's own record of the sign-in it would restore: the client below is that session's own client.
        runBlocking { app.auth.persist(fixture.client.auth) }
        compose.runOnIdle {
            vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
            vm.connect(origin)
        }
        compose.waitUntil(60_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.restoringSession }
        compose.runOnIdle { if (vm.ui.value.setupWizard) vm.finishSetupWizard() }
        compose.waitUntil(30_000) { !vm.ui.value.setupWizard }
    }

    /** 219: Hermes stops while Beacon is open and Tailscale answers for the computer: the bar names Hermes, not Tailscale, and goes by itself. */
    @Test fun aTailnetHermesThatAnswers502IsSaidNotToBeRunning() {
        signedIn(tailnetOrigin)
        // The bootstrap stands once Hermes itself confirmed the sign-in, not only the saved one.
        compose.waitUntil(20_000) { vm.ui.value.bootstrap.length() > 0 && !exists("beacon-offline-banner") }
        // The chat list is being read when Hermes stops: that read is cut, and the check after it meets the 502.
        aListReadIsCut { fixture.stoppedBehindTailscale = true; fixture.dropOpenSockets() }
        val stopped = said("Hermes isn't running on your computer")
        expect(runCatching { compose.waitUntil(20_000) { exists("beacon-offline-banner") && shown(stopped) } }.isSuccess) { "502: $stopped is not on screen" }
        expect(!shown(said("Tailscale is off")) && !exists("beacon-open-tailscale")) { "502: Tailscale is blamed" }
        capture("banner-not-running")
        fixture.stoppedBehindTailscale = false
        theBarGoes("502")
        finish()
    }

    /** 219: one read is lost and Hermes is slow for a moment, never out of reach: the bar goes by itself then too. */
    @Test fun aLostReadOnASlowHermesLeavesNoBarBehind() {
        signedIn(tailnetOrigin)
        compose.waitUntil(20_000) { vm.ui.value.bootstrap.length() > 0 && !exists("beacon-offline-banner") }
        // Longer than the 4 s the app gives its check.
        fixture.identityReadDelayMs = 6_000
        try {
            aListReadIsCut { }
            compose.waitUntil(10_000) { exists("beacon-offline-banner") }
            assertFalse("Hermes was never out of reach", tailnetOrigin in HermesReach.origins.value)
        } finally { fixture.identityReadDelayMs = 0 }
        theBarGoes("slow")
        finish()
    }

    /** One read of the chat list is under way, [meanwhile] happens, and its answer never comes: the app is not connected then. */
    private fun aListReadIsCut(meanwhile: () -> Unit) {
        val before = fixture.requests.size
        // An ordinary list read can also ask for empty threads and ignore a failure there.
        fixture.loseAnswerQuery = "archived" to "only"
        fixture.loseAnswerFor = "/api/sessions"
        try {
            compose.runOnIdle { vm.refreshSessions(archived = true, allProfiles = false) }
            compose.waitUntil(10_000) {
                fixture.requests.drop(before).any {
                    it.optString("path") == "/api/sessions" && "archived=only" in it.optString("query").split('&')
                }
            }
            meanwhile()
            fixture.answerLost.countDown()
            compose.waitUntil(15_000) { !vm.ui.value.connected }
        } finally {
            fixture.loseAnswerFor = null
            fixture.loseAnswerQuery = null
            fixture.answerLost.countDown()
        }
    }

    /** The check asks at most 10 s apart: what is over that is the answer, the line's own hold and a slow phone. */
    private fun theBarGoes(case: String) {
        val back = SystemClock.elapsedRealtime()
        val gone = runCatching { compose.waitUntil(20_000) { !exists("beacon-offline-banner") } }.isSuccess
        expect(gone) { "$case: the bar stays ${(SystemClock.elapsedRealtime() - back) / 1_000} s after Hermes is back: connected=${vm.ui.value.connected} marked=${tailnetOrigin in HermesReach.origins.value}" }
    }

    @Test fun aNearbyDevicesTimeoutSaysTheGrantAndNotTheConnection() {
        // 262: Android 17 withholds its nearby-devices grant, and Tailscale is not the reason either.
        LocalNetworkHint.missing = { true }
        TailscaleHint.stuck = { _, _ -> false }
        hermesWentAway(localOrigin)
        expect(runCatching { compose.waitUntil(20_000) { exists("beacon-offline-banner") } }.isSuccess) { "the reach banner did not appear" }
        val nearby = said(LOCAL_NETWORK_TIMEOUT_ERROR)
        expect(shown(nearby)) { "nearby-devices: $nearby is not on screen" }
        // A local timeout is not the connection, so the line that blames it must not be the one shown.
        expect(!shown(said("Can't reach Hermes · check your connection"))) { "nearby-devices: the connection line is shown instead" }
        expect(!exists("beacon-restart-tailscale")) { "nearby-devices: a Tailscale restart is offered for a local address" }
        capture("banner-nearby-devices")
        finish()
    }

    @Test fun aTailnetHermesGetsNoNearbyLineAndOffersTheRestart() {
        // 262: the same phone, a tailnet Hermes: the permission covers no VPN route, so that line must not appear at all.
        LocalNetworkHint.missing = { true }
        TailscaleHint.stuck = { _, _ -> true }
        // The emulator has never had Tailscale, so the app's "is it here" answer is replaced; everything after that answer is the
        // real function handing two intents to the real system (296), which records each attempt in logcat.
        TailscaleHint.launch = { Intent(Intent.ACTION_MAIN) }
        TailscaleHint.restart = { context -> restartTailscale(context, installed = true) }
        hermesWentAway(tailnetOrigin)
        val nearby = said(LOCAL_NETWORK_TIMEOUT_ERROR)
        val tailscale = said("Your computer may be asleep, or Tailscale is stuck.")
        expect(runCatching { compose.waitUntil(20_000) { shown(tailscale) && exists("beacon-restart-tailscale") } }.isSuccess) {
            "tailnet: the banner did not offer the Tailscale restart"
        }
        expect(!shown(nearby)) { "tailnet: a permission the VPN never uses is offered for $tailnetOrigin" }
        expect(!exists("beacon-open-tailscale")) { "tailnet: opening Tailscale is offered instead of the restart" }
        capture("banner-restart-tailscale")

        // 296: the button is the send, and the order is off then on, both to Tailscale's own automation activity.
        val tailscaleHere = app.packageManager.getLaunchIntentForPackage("com.tailscale.ipn") != null
        shell("logcat -c")
        compose.onNodeWithTag("beacon-restart-tailscale").performClick()
        compose.waitForIdle()
        val log = shell("logcat -d -v brief")
        File(shots, "restart-start-attempts.txt").writeText(
            "tailscale installed on this phone: $tailscaleHere (its answer was replaced above)\n" +
                log.lineSequence().filter { it.contains("tailscale") }.joinToString("\n"), Charsets.UTF_8)
        val off = log.indexOf(TAILSCALE_DISCONNECT_VPN)
        val on = log.indexOf(TAILSCALE_CONNECT_VPN)
        expect(off >= 0) { "the button never started $TAILSCALE_DISCONNECT_VPN:\n$log" }
        expect(on >= 0) { "the button never started $TAILSCALE_CONNECT_VPN:\n$log" }
        expect(off in 0 until on) { "the tunnel was brought up before it was taken down" }
        // The system log writes the component in its short form, `cmp=com.tailscale.ipn/.AutomationActivity`, which names the
        // same activity as the constant.
        expect(log.contains("cmp=com.tailscale.ipn/.AutomationActivity")) {
            "neither start names Tailscale's automation activity ($TAILSCALE_AUTOMATION)"
        }
        finish()
    }
}
