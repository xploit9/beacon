package dev.hermes.android.uiux.qa

import android.graphics.Bitmap
import android.content.ClipData
import android.content.ClipboardManager
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.VoicePreferences
import dev.hermes.android.loginLiveTest
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.settingsRoute
import dev.hermes.android.ui.voiceKeyPage
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.URI
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread

/**
 * Wave S3's own device evidence, on the demo Hermes or entirely synthetic state.
 *
 * `-e s3Shots=1 -e s3Case=<folder> -e s3Theme=dark|light` opens the Settings screens this wave changed through the app's own
 * navigation and saves one screenshot each into files/settings-s3/<case>/ (the theme and text size come from the caller, so Arabic
 * right-to-left and 1.3x text are the same walk in another language and size). Nothing is written on the server.
 *
 * The key page test hosts the page itself to check screenshot protection without a sign-in.
 */
class SettingsS3DeviceTest {
    @get:Rule val compose = createAndroidComposeRule<BeaconActivity>()
    private val args get() = InstrumentationRegistry.getArguments()
    private lateinit var vm: BeaconViewModel
    private val shots = JSONArray()

    private var previous: ByteArray? = null

    @Test(timeout = 60_000) fun testingPastedKeyClearsClipboardOnUnreachableProvider() {
        val context = compose.activity.applicationContext
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val priorClip = clipboard.primaryClip
        val store = VoiceKeyStore(context)
        val priorSelection = store.settings("default")
        val priorOpenAi = store.settings("default", "openai")
        val priorKey = store.key("openai")
        val silent = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val taken = CompletableFuture<Socket>()
        thread { runCatching { taken.complete(silent.accept()) } }
        val proxies = ProxySelector.getDefault()
        try {
            store.setSelection("default", VoicePreferences("openai", "synthetic/test-model", "marin", "balanced"))
            assertEquals("synthetic/test-model", store.settings("default", "openai").model)
            // Route the Test button's provider check to a quiet local socket, so the fake key never leaves the phone.
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> =
                    if (uri.host == "api.openai.com") listOf(Proxy(Proxy.Type.HTTP, silent.localSocketAddress)) else proxies.select(uri)
                override fun connectFailed(uri: URI, address: SocketAddress, error: IOException) = Unit
            })
            clipboard.setPrimaryClip(ClipData.newPlainText("synthetic", "fake-synthetic-key"))
            compose.activity.runOnUiThread {
                compose.activity.setContent {
                    NativeLocalization("en") { BeaconTheme {
                        Column {
                            val page = voiceKeyPage("default", "openai", {}, {}, {}, {})
                            page.content(this)
                            page.actions(this)
                        }
                    } }
                }
            }
            compose.onNodeWithContentDescription("Paste key").performClick()
            compose.onNodeWithTag("voice-key-test").performClick()
            compose.waitUntil(15_000) { taken.isDone && !clipboard.hasPrimaryClip() }
            assertTrue("The pasted key is removed after the provider cannot be reached", !clipboard.hasPrimaryClip())
            compose.onNodeWithText("Couldn't reach OpenAI").assertExists()
        } finally {
            ProxySelector.setDefault(proxies)
            silent.close()
            if (taken.isDone) taken.get().close()
            compose.activity.runOnUiThread { compose.activity.setContent { Surface {} } }
            compose.waitForIdle()
            if (priorKey == null) store.removeKey("openai") else store.saveKey("openai", priorKey)
            store.setSelection("default", priorOpenAi)
            store.setSelection("default", priorSelection)
            if (priorClip == null) clipboard.clearPrimaryClip() else clipboard.setPrimaryClip(priorClip)
        }
    }

    private fun capture(index: Int, name: String) {
        val dir = File(compose.activity.filesDir, "settings-s3/${args.getString("s3Case", "default")}").apply { mkdirs() }
        var bytes: ByteArray? = null
        // A frame that repeats the one before it is not a picture of this screen: the walk did not get there yet (the 15 Dec light and
        // Arabic cases saved the same image six times, which proves nothing). Wait for the screen instead, then give up honestly.
        for (attempt in 0 until 8) {
            compose.waitForIdle()
            Thread.sleep(2_500)  // lets a cache-first page answer before the picture
            compose.waitForIdle()
            // The emulator's software renderer can hand back the last frame it drew: ask for a new one instead of believing it.
            compose.activity.runOnUiThread { compose.activity.window?.decorView?.let { view -> view.invalidate(); view.requestLayout() } }
            val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
            val taken = java.io.ByteArrayOutputStream().also { image.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            image.recycle()
            val last = previous
            if (last == null || !last.contentEquals(taken)) { bytes = taken; break }
        }
        val shot = checkNotNull(bytes) { "The frame for $name is the one before it; the screen did not change" }
        previous = shot
        val file = "%02d-%s.png".format(index, name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-'))
        File(dir, file).writeBytes(shot)
        shots.put(JSONObject().put("file", file).put("screen", name))
        File(dir, "shots.json").writeText(shots.toString(2), Charsets.UTF_8)
    }

    @Test(timeout = 900_000) fun theSettingsScreensThisWaveChanged() {
        assumeTrue(args.getString("s3Shots") == "1")
        val credentials = JSONObject(File(compose.activity.filesDir, "live-auth.json").readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        val app = compose.activity.application as BeaconApplication
        compose.runOnIdle { vm = ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        val origin = credentials.getString("origin")
        require(android.net.Uri.parse(origin).let { it.scheme == "https" && it.port == 8446 }) { "The tour only runs against the demo Hermes" }
        runBlocking { loginLiveTest(app, origin, credentials) }
        compose.runOnIdle { vm.connect(origin) }
        compose.waitUntil(90_000) { vm.ui.value.authenticated && vm.client != null && !vm.ui.value.loading }
        compose.runOnIdle { vm.finishSetupWizard(keepConnected = false) }
        compose.waitUntil(30_000) { !vm.ui.value.setupWizard && !vm.ui.value.loading }
        args.getString("s3Theme")?.let { theme ->
            require(theme in setOf("dark", "light"))
            lateinit var saved: kotlinx.coroutines.Job
            compose.runOnIdle { saved = vm.nativePreferences(json("theme" to theme, "reduced_motion" to true)) }
            runBlocking { saved.join() }
            compose.waitUntil(30_000) { vm.preferences.value.theme == theme }
        }
        var index = 0
        /** Opens one screen and waits for the app to say it is there, so a slow cold start cannot photograph the screen before it. */
        fun screen(name: String, arrived: () -> Boolean, open: BeaconViewModel.() -> Unit) {
            compose.runOnIdle { vm.open() }
            compose.waitUntil(45_000) { arrived() }
            // The chat sidebar overlays a narrow window (1.3x text makes one of every phone): the screen, not the drawer, is the evidence.
            compose.runOnIdle { vm.toggleSessions(false) }
            compose.waitUntil(10_000) { !vm.ui.value.showSessions }
            args.getString("s3Theme")?.let { theme -> check(vm.preferences.value.theme == theme) { "Theme drifted to ${vm.preferences.value.theme} before $name" } }
            capture(++index, name)
        }
        // 76 + 77: the hub's two groups and the one row anatomy; 84 is the Language row on Appearance.
        screen("Settings hub", { vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank() }) { tab("More") }
        screen("Appearance", { vm.ui.value.morePage == settingsRoute("Appearance") }) { more(settingsRoute("Appearance")) }
        screen("Profiles", { vm.ui.value.morePage == settingsRoute("Profiles") }) { more(settingsRoute("Profiles")) }
        // 223 + 285: Health's "This computer" lines, drawn with Android's own contrast reads.
        screen("Health", { vm.ui.value.morePage == settingsRoute("Health") }) { more(settingsRoute("Health")) }
        // 233: the model picker with a provider's plan usage and a cooled model. The demo Hermes sends neither, so the two fields are
        // synthetic here (synthetic data only) on the catalogue it really sent: the frame shows 233's own drawing, not a fake page.
        compose.runOnIdle { vm.tab("Chat") }
        compose.runOnIdle { vm.toggleSessions(false) }
        compose.runOnIdle { vm.openCatalog("Model & provider") }
        compose.waitUntil(45_000) { vm.data.value["picker:models"] != null }
        // The sheet paints its saved copy first; the answer for this open must land before the synthetic fields are added, or it
        // replaces them a moment later and the frame shows neither.
        compose.waitUntil(45_000) { "picker:models" !in vm.refreshing.value }
        compose.runOnIdle {
            val live = vm.data.value["picker:models"]?.let { JSONObject(it.toString()) }
            val group = live?.optJSONArray("groups")?.optJSONObject(0)
            val model = group?.optJSONArray("models")?.optJSONObject(0)?.optString("id").orEmpty()
            if (group != null && model.isNotBlank()) {
                val reset = java.time.Instant.now().plusSeconds(2_700).toString()
                group.put("usage", json("windows" to JSONArray(listOf(json("label" to "5 h", "used_percent" to 43.0, "resets_at" to reset)))))
                group.put("limit", json("scope" to "models", "models" to json(model to reset)))
                vm.storeData("picker:models", live)
            }
        }
        capture(++index, "Model picker")
        compose.runOnIdle { vm.closeCatalog() }
        // 236: the templates strip above the schedules.
        screen("Schedules", { vm.ui.value.tab == "Tasks" }) { tab("Tasks") }
    }

    @Test(timeout = 300_000) fun theKeyPageBlocksCaptureUntilItCloses() {
        compose.activity.runOnUiThread {
            compose.activity.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = false) {
                        Surface(color = MaterialTheme.colorScheme.background) {
                            Column {
                                val page = voiceKeyPage(
                                    profile = "default", provider = "gemini", onKeySaved = {}, onVerified = {}, onContinueAnyway = {},
                                    onBack = {}, onSkip = null,
                                )
                                page.content(this)
                                page.actions(this)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("voice-key-test").assertExists()
        val window = requireNotNull(compose.activity.window)
        assertTrue("The key page must set FLAG_SECURE while it is open",
            window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        // FLAG_SECURE reaches WindowManager on the next traversal, after the local flag is set.
        automation.waitForIdle(300, 3_000)
        Thread.sleep(500)
        // A real capture through the framework's own screen grab: the secure content is not in it.
        val captured = runCatching { automation.takeScreenshot() }.getOrNull()
        assertTrue("A screenshot of the key page must not show the page: got ${captured?.let { "${it.width}x${it.height}" } ?: "nothing"}",
            captured == null || isBlank(captured))
        captured?.recycle()
        // And the page clears its own flag when it is gone, so the app can be captured again.
        compose.activity.runOnUiThread { compose.activity.setContent { Surface {} } }
        compose.waitForIdle()
        assertEquals("A page that is gone leaves no screenshot block behind", 0,
            window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE)
        automation.waitForIdle(300, 3_000)
        Thread.sleep(500)
        val reopened = runCatching { automation.takeScreenshot() }.getOrNull()
        assertTrue("Once the key page closes, screenshots show the page again: got ${reopened?.let { "${it.width}x${it.height}" } ?: "nothing"}",
            reopened != null && !isBlank(reopened))
        reopened?.recycle()
    }

    /** Every sampled pixel of the page area is black: what the compositor hands over for secure content. */
    private fun isBlank(image: Bitmap): Boolean {
        val left = image.width / 4
        val right = image.width - left
        val top = image.height / 4
        val bottom = image.height - top
        var step = (image.width / 24).coerceAtLeast(1)
        for (x in left until right step step) {
            for (y in top until bottom step step) {
                val pixel = image.getPixel(x, y)
                val brightest = maxOf((pixel shr 16) and 0xFF, (pixel shr 8) and 0xFF, pixel and 0xFF)
                if (brightest > 8) return false
            }
        }
        return true
    }

}
