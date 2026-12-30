package dev.hermes.android.uiux.assistantvoice

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.PairedDevice
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.VoicePreferences
import dev.hermes.android.ui.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Lane assistant-voice (uiux-20261031): Devices rows, the key page and Voice & calls, without a server. Keys used here are fixtures and are restored. */
class AssistantVoiceSettingsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    private fun show(content: @Composable () -> Unit) = compose.setContent {
        NativeLocalization("en") { BeaconTheme(dark = true) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) { content() }
        } }
    }

    @Composable private fun page(page: SetupPage) = Column(verticalArrangement = Arrangement.spacedBy(24.dp)) { page.content(this); page.actions(this) }

    @Test fun otherPhonesCollapseToThreeAndEachHasALabelledRemoveTarget() {
        val removed = mutableListOf<String>()
        val others = (1..6).map { PairedDevice("other-$it", "Phone $it", "2026-10-2${it}T09:00:00Z") }
        show { DevicesList(listOf(PairedDevice("this-1", "Pixel 9", "2026-10-30T10:00:00Z")) + others, thisDeviceId = "this-1") { removed += it.id } }
        compose.onNodeWithText("This phone").assertIsDisplayed()
        compose.onNodeWithText("Linked").assertIsDisplayed()
        compose.onNodeWithText("Other phones").assertIsDisplayed()
        // Six other phones: three show, then "Show all (6)".
        compose.onNodeWithTag("settings-device-other-3").assertExists()
        compose.onAllNodesWithTag("settings-device-other-4").assertCountEquals(0)
        compose.onAllNodesWithText("Seen ", substring = true).assertCountEquals(3)
        compose.onNodeWithTag("settings-device-remove-other-1").assertContentDescriptionEquals("Remove Phone 1").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        compose.onNodeWithTag("devices-show-all").assertTextEquals("Show all (6)").performScrollTo().performClick()
        compose.onNodeWithTag("settings-device-other-6").performScrollTo().assertIsDisplayed()
        compose.onAllNodesWithTag("devices-show-all").assertCountEquals(0)
        compose.onNodeWithTag("settings-device-remove-other-6").performClick()
        assertEquals(listOf("other-6"), removed)
        compose.onAllNodesWithTag("settings-device-remove-this-1").assertCountEquals(0)
    }

    @Test fun aLoneLinkedPhoneSaysThereAreNoOthers() {
        show { DevicesList(listOf(PairedDevice("this-1", "Pixel 9", "2026-10-30T10:00:00Z")), thisDeviceId = "this-1") {} }
        compose.onNodeWithText("No other phones").assertIsDisplayed()
        compose.onAllNodesWithText("Other phones").assertCountEquals(0)
    }

    @Test fun anUnlinkedPhoneIsOfferedToBeAdded() {
        var added = false
        show { DevicesList(emptyList(), thisDeviceId = null, onAddThisPhone = { added = true }) {} }
        compose.onNodeWithTag("devices-link-this-phone").assertTextContains("Add this phone").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(true, added)
    }

    /** Every key store built a cipher of its own, which asked the keystore for the key again. */
    @Test fun aSavedKeyIsSealedByTheAppsOneCipher() {
        val store = VoiceKeyStore(app)
        val previousKey = store.key("gemini")
        val me = Thread.currentThread()
        var sealed = 0
        app.cipher.beforeEncryptForTest = { if (Thread.currentThread() === me) sealed++ }
        try {
            store.saveKey("gemini", "fixture-key-AB12")
            assertEquals("the key went through another cipher", 1, sealed)
        } finally {
            app.cipher.beforeEncryptForTest = null
            if (previousKey == null) store.removeKey("gemini") else store.saveKey("gemini", previousKey)
        }
    }

    @Test fun theKeyPageShowsTheSavedKeyAPrivacyLineAndRemovesOnlyAfterConfirming() {
        val store = VoiceKeyStore(app)
        val provider = store.settings("default").provider
        val previousKey = store.key(provider)
        val short = voiceProviderInfo(provider).short
        var removed = false
        try {
            store.saveKey(provider, "fixture-key-AB12")
            show { page(voiceKeyPage("default", provider, onKeySaved = {}, onVerified = {}, onContinueAnyway = {}, onBack = {}, removable = true, onRemoved = { removed = true })) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("••••AB12").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("••••AB12").assertIsDisplayed()
            compose.onNodeWithText("Your provider hears you and speaks the replies").assertDoesNotExist()
            compose.onNodeWithTag("voice-key-get").assertHasClickAction()
            compose.onNodeWithTag("voice-key-test").assertIsEnabled()
            compose.onNodeWithTag("voice-key-remove").performScrollTo().performClick()
            compose.onNodeWithText("Remove the $short key from this phone?").assertIsDisplayed()
            compose.onNodeWithText("Cancel").performClick()
            assertEquals("fixture-key-AB12", store.key(provider))
            compose.onNodeWithTag("voice-key-remove").performScrollTo().performClick()
            compose.onNodeWithTag("voice-key-remove-confirm").performClick()
            compose.waitUntil(5_000) { removed }
            assertNull(store.key(provider))
        } finally {
            previousKey?.let { store.saveKey(provider, it) } ?: store.removeKey(provider)
        }
    }

    /** Row 122: a preview is heard in the app's language, so the voice is judged in the language it will speak. */
    @Test fun aVoicePreviewSpeaksTheAppsLanguage() {
        val store = VoiceKeyStore(app)
        val previousSelection = store.settings("default")
        val previousKey = store.key("gemini")
        val previousLoader = VoiceCatalogCache.loader
        val asked = CopyOnWriteArrayList<JSONObject>()
        val client = BeaconClient(AuthContext("https://preview-fixture.invalid", emptyList(), "owner", "default", backend = "hermes-dashboard"), null,
            persistContext = false, configureHttp = { http ->
                http.addInterceptor { chain ->
                    val request = chain.request()
                    if (request.url.encodedPath.endsWith("/voice-preview")) asked += JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                    val response = if (request.url.encodedPath.endsWith("/voice-catalog"))
                        """{"models":{"models":[{"name":"models/gemini-4-live","supportedGenerationMethods":["bidiGenerateContent"]}]},"voices":{"voices":[{"id":"Puck"}]}}""" else "{}"
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                        .body(response.toResponseBody("application/json".toMediaType())).build()
                }
            })
        val voices = PluginVoice { client }
        val previewLabel = app.readTranslations("ar").getString("preview voice")
        try {
            VoiceCatalogCache.loader = { _, _ -> VoiceCatalog() }
            store.removeKey("gemini")
            store.setSelection("default", store.settings("default", "gemini"))
            compose.setContent { NativeLocalization("ar") { BeaconTheme(dark = true) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
                    page(voiceChoicesPage("default", settingsMode = true, keyFromHermes = { true }, pluginVoice = voices))
                }
            } } }
            compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("voice-preview-Puck") and hasContentDescription("$previewLabel, Puck")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("voice-preview-Puck").performScrollTo().performClick()
            compose.waitUntil(5_000) { asked.isNotEmpty() }
            assertEquals("Puck", asked.single().getString("voice"))
            assertEquals("مرحبًا، هكذا يبدو صوتي.", asked.single().getString("text"))
            assertEquals("ar", asked.single().getString("language"))
        } finally {
            VoiceCatalogCache.loader = previousLoader
            VoiceCatalogCache.clear("gemini")
            previousKey?.let { store.saveKey("gemini", it) }
            store.setSelection("default", previousSelection)
            client.closeNative()
        }
    }

    @Test fun fullVoicesOpensFromDiskInArabicAndSwitchesPreviewAtLargeText() {
        val store = VoiceKeyStore(app)
        val previousKey = store.key("gemini")
        val waiting = CountDownLatch(1)
        val asked = CopyOnWriteArrayList<JSONObject>()
        val client = BeaconClient(AuthContext("https://preview-fixture.invalid", emptyList(), "owner", "full-voices", backend = "hermes-dashboard"), null,
            persistContext = false, configureHttp = { http -> http.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath.endsWith("/voice-preview")) {
                    asked += JSONObject(Buffer().also { request.body!!.writeTo(it) }.readUtf8())
                }
                waiting.await(20, TimeUnit.SECONDS)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(503).message("fixture")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            } })
        val plugin = PluginVoice { client }
        val identity = requireNotNull(plugin.catalogIdentity())
        val cache = File(app.filesDir, "voice-catalogues/${voiceCatalogIdentity(identity + ":gemini")}.json")
        val locale = app.readTranslations("ar")
        val stop = locale.getString("stop preview")
        val play = locale.getString("preview voice")
        try {
            store.removeKey("gemini")
            writeFullVoices(cache, listOf(CatalogVoice("fixture-first", "Zuri", "ar-EG"), CatalogVoice("fixture-second", "Nour", "ar-EG")) +
                List(40) { index -> CatalogVoice("fixture-$index", "Voice $index", "en-US") })
            compose.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 2f)) {
                    NativeLocalization("ar") { BeaconTheme(dark = false) {
                        FullVoicePage("gemini", identity, emptyList(), "fixture-first", emptySet(), false, plugin, { _, _ -> }, {})
                    } }
                }
            }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("all-voice-fixture-first").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("all-voice-fixture-first").assertIsDisplayed().assertIsSelected()
            compose.onNodeWithTag("all-voices-list").performScrollToKey("voice:fixture-39")
            compose.onNodeWithTag("all-voice-fixture-39").assertIsDisplayed()
            compose.onNodeWithTag("all-voices-list").performScrollToKey("voice:fixture-first")
            compose.onNodeWithTag("voice-preview-fixture-first").assertContentDescriptionEquals("$play, Zuri").performClick()
            compose.waitUntil(5_000) { asked.size == 1 }
            compose.onNodeWithTag("voice-preview-fixture-first").assertContentDescriptionEquals("$stop, Zuri")
            compose.onNodeWithTag("voice-preview-fixture-second").performClick().assertContentDescriptionEquals("$stop, Nour")
            compose.onNodeWithTag("voice-preview-fixture-first").assertContentDescriptionEquals("$play, Zuri")
            compose.waitUntil(5_000) { asked.size == 2 }
            assertEquals(listOf("ar", "ar"), asked.map { it.getString("language") })
            compose.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.onNodeWithTag("voice-preview-fixture-second").assertContentDescriptionEquals("$play, Nour")
        } finally {
            waiting.countDown()
            cache.delete()
            previousKey?.let { store.saveKey("gemini", it) } ?: store.removeKey("gemini")
            client.closeNative()
        }
    }

    @Test fun theSavedVoicesStandInThePagesFirstFrame() {
        val voices = List(8) { index -> CatalogVoice("fixture-$index", "Voice $index", "en-US", description = "A calm voice for stories and long walks, number $index.") }
        compose.mainClock.autoAdvance = false
        compose.setContent {
            BeaconTheme(dark = false) {
                FullVoicePage("gemini", "first-frame-${System.nanoTime()}", emptyList(), "fixture-1", emptySet(), false, null, { _, _ -> }, {},
                    saved = listOf(VoiceGroup("en-US", "English (United States)", voices)))
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("all-voice-fixture-1").assertIsSelected().assertTextContains("A calm voice for stories and long walks, number 1.")
        compose.onNodeWithTag("voices-language-en-US").assertExists()
    }

    @Test fun emptyFullCatalogueRetriesAndShowsALateSmallListWhileItWaits() {
        val store = VoiceKeyStore(app)
        val key = store.key("gemini")
        val pending = CountDownLatch(1)
        val reads = AtomicInteger()
        var small by mutableStateOf(emptyList<CatalogVoice>())
        val auth = AuthContext("https://retry-voices-fixture.invalid", emptyList(), "owner", "retry-${System.nanoTime()}", backend = "hermes-dashboard")
        val client = BeaconClient(auth, null, persistContext = false, configureHttp = { http -> http.addInterceptor { chain ->
            val retry = reads.incrementAndGet() > 1
            if (retry) pending.await(20, TimeUnit.SECONDS)
            val response = if (retry) """{"voices":{"voices":[{"id":"full-voice","display_name":"Full voice"}]}}""" else "{}"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (retry) 200 else 503).message("fixture")
                .body(response.toResponseBody("application/json".toMediaType())).build()
        } })
        val plugin = PluginVoice { client }
        val identity = requireNotNull(plugin.catalogIdentity())
        val cache = File(app.filesDir, "voice-catalogues/${voiceCatalogIdentity(identity + ":gemini")}.json")
        try {
            store.removeKey("gemini")
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = false) {
                FullVoicePage("gemini", identity, small, "seed", emptySet(), false, plugin, { _, _ -> }, {})
            } } }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("all-voices-retry").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("all-voices-retry").performClick()
            compose.waitUntil(5_000) { reads.get() >= 2 }
            compose.runOnIdle { small = listOf(CatalogVoice("seed", "Small voice")) }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("all-voice-seed").fetchSemanticsNodes().isNotEmpty() }
            pending.countDown()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("all-voice-full-voice").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("all-voice-seed").assertDoesNotExist()
            assertEquals(2, reads.get())
        } finally {
            pending.countDown()
            cache.delete()
            key?.let { store.saveKey("gemini", it) } ?: store.removeKey("gemini")
            client.closeNative()
        }
    }

    @Test fun failedFullCatalogueKeepsTheSmallRowsAndShowsRetryBelowNoMatches() {
        val store = VoiceKeyStore(app)
        val key = store.key("gemini")
        val status = AtomicInteger(503)
        val reads = AtomicInteger()
        val opened = mutableStateOf(true)
        val client = BeaconClient(AuthContext("https://small-retry-fixture.invalid", emptyList(), "owner", "small-${System.nanoTime()}", backend = "hermes-dashboard"), null,
            persistContext = false, configureHttp = { http -> http.addInterceptor { chain ->
                reads.incrementAndGet()
                val code = status.get()
                val response = if (code == 200) """{"models":{},"voices":{"voices":[{"id":"full-voice","display_name":"Full voice"}]}}""" else "{}"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("fixture")
                    .body(response.toResponseBody("application/json".toMediaType())).build()
            } })
        val plugin = PluginVoice { client }
        val identity = requireNotNull(plugin.catalogIdentity())
        val cache = File(app.filesDir, "voice-catalogues/${voiceCatalogIdentity(identity + ":gemini")}.json")
        val small = listOf(CatalogVoice("seed", "Small voice"))
        try {
            store.removeKey("gemini")
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = false) {
                if (opened.value) FullVoicePage("gemini", identity, small, "seed", emptySet(), false, plugin, { _, _ -> }, {})
            } } }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("all-voice-seed").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("all-voices-retry").fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithTag("all-voice-seed").assertIsDisplayed()
            compose.onNodeWithTag("all-voice-seed").performClick()
            compose.onNodeWithTag("all-voices-search").performTextReplacement("missing")
            compose.waitUntil(5_000) { compose.onAllNodesWithText("No matches").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Couldn't load voices").assertExists()
            compose.onNodeWithTag("all-voices-retry").assertExists()
            compose.runOnIdle { opened.value = false }
            compose.waitForIdle()
            compose.runOnIdle { opened.value = true }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("all-voices-retry").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("Reopening inside a minute does not read again", 1, reads.get())
            status.set(200)
            compose.onNodeWithTag("all-voices-retry").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("all-voice-full-voice").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("all-voice-seed").assertCountEquals(0)
            compose.onAllNodesWithTag("all-voices-retry").assertCountEquals(0)
            assertEquals("The explicit Retry does read", 2, reads.get())
        } finally {
            cache.delete()
            key?.let { store.saveKey("gemini", it) } ?: store.removeKey("gemini")
            client.closeNative()
        }
    }

    @Test fun fullVoicePageMarksOnlyTheExactOfferedVoiceAndSavesTheTappedId() {
        val picked = CopyOnWriteArrayList<String>()
        val identity = "case-${System.nanoTime()}"
        val cache = File(app.filesDir, "voice-catalogues/${voiceCatalogIdentity(identity + ":gemini")}.json")
        try {
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = false) {
                FullVoicePage("gemini", identity, listOf(CatalogVoice("puck", "Lower puck"), CatalogVoice("Puck", "Upper Puck")),
                    "Puck", emptySet(), true, null, { id, _ -> picked += id }, {})
            } } }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("all-voice-Puck").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("all-voice-Puck").assertIsSelected()
            compose.onNodeWithTag("all-voice-puck").assertIsNotSelected().performClick()
            assertEquals(listOf("puck"), picked)
        } finally { cache.delete() }
    }

    @Test fun removedSavedModelStaysSelectedWhileTheNoteSaysCallsUseNewest() {
        val store = VoiceKeyStore(app)
        val previousSelection = store.settings("default")
        val previousKey = store.key("gemini")
        val previousLoader = VoiceCatalogCache.loader
        val removed = "models/gemini-3.8-live"
        try {
            store.saveKey("gemini", "fixture-gemini-key")
            store.setSelection("default", VoicePreferences("gemini", removed, "Puck"))
            VoiceCatalogCache.clear("gemini")
            VoiceCatalogCache.loader = { _, _ -> VoiceCatalog(models = listOf("models/gemini-4-live"), voices = listOf("Puck")) }
            show { page(voiceChoicesPage("default", settingsMode = true)) }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("voice-option-model-$removed").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("voice-option-model-$removed").performScrollTo().assertIsSelected().assertIsNotEnabled()
                .assertTextContains("No longer offered. Calls use the newest model.")
        } finally {
            VoiceCatalogCache.loader = previousLoader
            VoiceCatalogCache.clear("gemini")
            previousKey?.let { store.saveKey("gemini", it) } ?: store.removeKey("gemini")
            store.setSelection("default", previousSelection)
        }
    }

    @Test fun voiceAndCallsLeadsWithTheProviderAndShowsChoicesAsCards() {
        val store = VoiceKeyStore(app)
        val previousSelection = store.settings("default")
        val previousKey = store.key("gemini")
        val previousLoader = VoiceCatalogCache.loader
        try {
            VoiceCatalogCache.loader = { _, _ -> VoiceCatalog(models = listOf("models/gemini-4-live"), voices = listOf("Puck", "Charon", "Kore", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr")) }
            store.saveKey("gemini", "fixture-gemini-key")
            store.setSelection("default", store.settings("default", "gemini"))
            show { page(voiceChoicesPage("default", settingsMode = true)) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Key on this phone").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("voice-hero-title").assertTextEquals("Gemini Live")
            // The hero names the source the next call uses: the phone's saved key here.
            compose.onNodeWithText("Key from Hermes").assertDoesNotExist()
            compose.onNodeWithTag("voice-provider-change").assertHasClickAction().assertTextContains("Provider").assertTextContains("Gemini Live")
            compose.onAllNodesWithTag("voice-add-key").assertCountEquals(0)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("voice-all-voices").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("voice-all-voices").performScrollTo().assertTextContains("All voices")
            compose.onNodeWithTag("voice-option-personality-balanced").performScrollTo().assertTextContains("Everyday")
            compose.onNodeWithTag("voice-option-personality-concise").assertTextContains("Short answers")
            compose.onNodeWithTag("voice-option-personality-warm").assertTextContains("Friendly")
            // The chosen Live model speaks the replies itself: no separate speech model is shown.
            compose.onAllNodesWithText("The selected Live model listens", substring = true).assertCountEquals(0)
            compose.onAllNodesWithText("Provider for one-tap calls", substring = true).assertCountEquals(0)
        } finally {
            VoiceCatalogCache.loader = previousLoader
            VoiceCatalogCache.clear("gemini")
            previousKey?.let { store.saveKey("gemini", it) } ?: store.removeKey("gemini")
            store.setSelection("default", previousSelection)
        }
    }

    /** A working key stands aside for the typed one only until the provider has judged it: leaving during the check puts it back. */
    @Test fun leavingTheKeyPageDuringTheCheckKeepsTheWorkingKey() {
        val store = VoiceKeyStore(app)
        val previousKey = store.key("gemini")
        // The check's own connection, sent to a port on this phone that takes it and never answers: nothing leaves the phone.
        val silent = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val taken = CompletableFuture<Socket>()
        thread { runCatching { taken.complete(silent.accept()) } }
        val proxies = ProxySelector.getDefault()
        var shown by mutableStateOf(true)
        try {
            ProxySelector.setDefault(object : ProxySelector() {
                override fun select(uri: URI): List<Proxy> =
                    if (uri.host == "generativelanguage.googleapis.com") listOf(Proxy(Proxy.Type.HTTP, silent.localSocketAddress)) else proxies.select(uri)
                override fun connectFailed(uri: URI, address: SocketAddress, error: IOException) = Unit
            })
            store.saveKey("gemini", "fixture-key-AB12")
            show { if (shown) page(voiceKeyPage("default", "gemini", onKeySaved = {}, onVerified = {}, onContinueAnyway = {}, onBack = {})) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("••••AB12").fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(hasSetTextAction()).performTextInput("wrong-key")
            compose.onNodeWithTag("voice-key-test").performScrollTo().performClick()
            compose.waitUntil(5_000) { taken.isDone }
            assertEquals("the check runs on the typed key", "wrong-key", store.key("gemini"))
            compose.runOnIdle { shown = false }
            compose.waitForIdle()
            assertEquals("fixture-key-AB12", store.key("gemini"))
        } finally {
            ProxySelector.setDefault(proxies)
            silent.close()
            if (taken.isDone) taken.get().close()
            previousKey?.let { store.saveKey("gemini", it) } ?: store.removeKey("gemini")
        }
    }
}
