package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.*
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.ui.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * migrate-129 Part 4 (Root, item 2): Hermes' gateway is down while its dashboard answers (a restart, an update, the move). The first chat's
 * relay ticket gets the plugin's 503 "Canonical gateway unavailable", so an empty page says "Couldn't open the chat." with Retry.
 * Seen live on 30 Nov: once the gateway was back the page stayed on that line until Retry was tapped. It must recover by itself, Retry kept.
 */
class FirstChatGatewayBackDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    @Test(timeout = 150_000) fun theFirstChatOpensByItselfWhenTheGatewayIsBack() {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture().apply { currentRefreshToken = "first-chat-refresh"; gatewayDown = true }
        val scope = fixture.scope
        val auth = AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
            bearer = NativeBearerRecord("first-chat-access", "first-chat-refresh", 2_000_000_000L, scope.origin, scope.owner, scope.profile, scope.nativeProvider, issuedAt = 200))
        val prior = runBlocking { app.preferences.data.first() }
        val kinds = listOf("selected-session", "conversation-index", "beacon-session", "beacon-opening", "new-chat-shell", "new-chat-attempt", "initial-draft")
        fun clean() = runBlocking { kinds.forEach { app.cache.delete(scope, it) } }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        val looks = CoroutineScope(Dispatchers.Main.immediate)
        val bars = mutableListOf<String>()
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" }; app.auth.persist(auth) }
            clean()
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.waitUntil(10_000) { !vm.ui.value.restoringSession }
            compose.runOnIdle {
                vm.profileSwitchClientFactoryForTest = { next -> fixture.freshClientFor(next, app.auth) }
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(setupWizard = false, setupComplete = true, tab = "Chat")
            }
            compose.setContent {
                val settings by vm.data.collectAsState()
                val prefs by vm.preferences.collectAsState()
                CompositionLocalProvider(LocalBeaconSettings provides (settings["profile-settings"] ?: JSONObject()), LocalAssistantName provides prefs.assistantName) {
                    NativeLocalization("en") { BeaconTheme(dark = true) { NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } } }
                }
            }
            compose.runOnIdle { vm.foreground(true); vm.connect(scope.origin) }
            // With the gateway down the first chat cannot open: the page says so and offers Retry.
            compose.waitUntil(40_000) { vm.ui.value.authenticated && vm.ui.value.newChatError.isNotBlank() && !vm.ui.value.newChatOpening }
            assertEquals("Couldn't open the chat.", vm.ui.value.newChatError)
            assertTrue("Nothing opened while the gateway was down", vm.chat.value.sessionId.isBlank())
            compose.runOnIdle { looks.launch { vm.chat.collect { if (it.sessionId.isNotBlank() && !chatTranscriptShown(it)) bars += it.toString() } } }
            // The gateway comes back; nobody taps Retry.
            fixture.gatewayDown = false
            val back = android.os.SystemClock.elapsedRealtime()
            val deadline = back + 20_000
            while (android.os.SystemClock.elapsedRealtime() < deadline && (vm.chat.value.sessionId.isBlank() || vm.ui.value.newChatError.isNotBlank())) {
                compose.waitForIdle(); android.os.SystemClock.sleep(200)
            }
            val waited = android.os.SystemClock.elapsedRealtime() - back
            println("FIRST_CHAT_GATEWAY_BACK opened=${vm.chat.value.sessionId.isNotBlank()} after=${waited}ms error='${vm.ui.value.newChatError}'")
            assertTrue("The first chat stays on '${vm.ui.value.newChatError}' ${waited}ms after the gateway came back", vm.chat.value.sessionId.isNotBlank() && vm.ui.value.newChatError.isBlank())
            compose.waitUntil(10_000) { vm.chat.value.projectionReady }
            compose.runOnIdle { assertEquals("The empty page turned into loading bars", emptyList<String>(), bars) }
        } finally {
            looks.cancel()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.preferences.updateData { prior }; app.auth.remove(scope.origin) }
            clean()
        }
    }
}
