package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.ui.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * reconnect (Beacon 1.2.10, owner 11 Dec): after each 12-hour sign-in refresh the owner's Hermes refused the replaced token from many parts of the app,
 * and Bot Mode's on every poll for an hour, until the app was restarted. Here Keep Connected's own client meets the expiry first and refreshes (as in the
 * owner's log), with a chat open and Bot Mode read; the app then goes to the background and comes back, as during a phone call in another app. The chat,
 * a send over the live connection and Bot Mode keep working, and no part of the app sends the token Hermes replaced. The fixture answers with Hermes'
 * own 401 body. Synthetic data only.
 */
class SignInRefreshDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    /** Signed in to the fixture through the real `connect()` with a saved bearer, chat-a open, the app in front. */
    private fun withOpenChat(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1") { "Explicit synthetic probe flag required" }
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture()
        val scope = fixture.scope
        val auth = AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
            bearer = NativeBearerRecord("synthetic-access", "synthetic-refresh", 2_000_000_000L, scope.origin, scope.owner, scope.profile, scope.nativeProvider, issuedAt = 200))
        val prior = runBlocking { app.preferences.data.first() }
        val kinds = listOf("selected-session", "conversation-index", "beacon-session", "beacon-opening", "new-chat-shell", "new-chat-attempt", "initial-draft")
        fun clean() = runBlocking {
            kinds.forEach { app.cache.delete(scope, it) }
            listOf("chat-a", "chat-b").forEach { id -> listOf("pending", "draft", "session", "running-turn", "live-turn", "alerts").forEach { app.cache.delete(scope.session(id), it) } }
        }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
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
            compose.runOnIdle { vm.connect(scope.origin) }
            compose.waitUntil(30_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.loading }
            compose.runOnIdle { vm.foreground(true); vm.selectSession("chat-a") }
            compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.preferences.updateData { prior }; app.auth.remove(scope.origin) }
            clean()
        }
    }

    /** One Bot Mode read by hand, answered without an error. */
    private fun readBotMode(vm: BeaconViewModel, fixture: NativeExperienceFixture, label: String) {
        val reads = fixture.bearersSent.count { it.first == "/api/plugins/beacon/mobile/bot-mode" }
        compose.runOnIdle { vm.botMode.refresh() }
        compose.waitUntil(15_000) { fixture.bearersSent.count { it.first == "/api/plugins/beacon/mobile/bot-mode" } > reads && !vm.botMode.state.value.loading }
        compose.waitForIdle()
        assertEquals("$label: Bot Mode answered", "", vm.botMode.state.value.error)
        assertTrue("$label: Bot Mode shows its list", vm.botMode.state.value.loaded)
    }

    @Test(timeout = 180_000) fun aSignInRefreshByAnotherClientIsInvisibleAndTheReplacedTokenIsNeverSentAgain() = withOpenChat { vm, fixture ->
        val origin = fixture.scope.origin
        // Bot Mode's reader is a copy of the screen's client, kept for as long as that client.
        readBotMode(vm, fixture, "before the refresh")
        fixture.refuseReplacedTokens = true
        fixture.expireAccessToken()
        val keep = fixture.freshClientFor(app.auth.read(origin), app.auth)
        try { runBlocking(Dispatchers.IO) { keep.nativeRequest("/api/sessions/chat-a") } } finally { keep.closeNative() }
        assertEquals("Keep Connected's client saved the refreshed token", "synthetic-access-1", app.auth.read(origin).bearer?.accessToken)
        val refreshed = fixture.bearersSent.size
        // Away and back, as during a phone call in another app.
        compose.runOnIdle { vm.foreground(false) }
        android.os.SystemClock.sleep(1_000)
        compose.runOnIdle { vm.foreground(true) }
        readBotMode(vm, fixture, "after the return")
        readBotMode(vm, fixture, "the next poll")
        val submits = fixture.requests.count { it.string("method") == "prompt.submit" }
        compose.runOnIdle { vm.composer(TextFieldValue("Synthetic message after the refresh")); vm.send() }
        compose.waitUntil(20_000) { fixture.requests.count { it.string("method") == "prompt.submit" } > submits }
        // The chat list reads again on the screen's own client.
        lateinit var list: kotlinx.coroutines.Job
        compose.runOnIdle { list = vm.refreshSessions() }
        compose.waitUntil(15_000) { list.isCompleted }
        compose.waitForIdle()
        val stale = fixture.bearersSent.drop(refreshed).filter { it.second in fixture.replacedAccessTokens }.map { it.first }
        println("RECONNECT_TOKENS after_refresh=${fixture.bearersSent.drop(refreshed).map { it.first + "=" + it.second }} stale=$stale")
        assertEquals("No part of the app sends the token Hermes replaced", emptyList<String>(), stale)
        assertTrue("Still connected", vm.ui.value.authenticated && vm.ui.value.connected)
        assertEquals("No error on screen", "", vm.ui.value.error)
        assertEquals("One refresh for the whole sign-in", 1, fixture.refreshTokensUsed.size)
    }
}
