package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.*
import dev.hermes.android.data.AgentPhoneApi
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.ClientAgentPhoneEndpoint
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
 * migrate-129 Part 3: the owner's Hermes moves from the standalone dashboard to the gateway's Webapp at the same address, and the Webapp refuses the
 * sign-in the old dashboard gave (Hermes' native refresh: "renews only refresh tokens this listener gave"). Seen live on 30 Nov: the agent-phone
 * prefetch met the refusal first and its client retired the saved sign-in; the open chat then failed every poll as a dropped connection, a new message
 * stayed "Not sent", and the app never asked to sign in (11 minutes). The fixture answers with the Webapp's own 401 bodies. Synthetic data only.
 */
class SignInRetiredDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    /** How many fixture requests came before the move, so a failure names the requests that met the refusal. */
    private var afterMove = 0

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    /** Signed in to the fixture through the real `connect()` with a saved bearer, chat-a open, the app in front (so the chat poll runs). */
    private fun withOpenChat(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture().apply { currentRefreshToken = "moved-refresh" }
        val scope = fixture.scope
        val auth = AuthContext(scope.origin, emptyList(), scope.owner, scope.profile, backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
            bearer = NativeBearerRecord("moved-access", "moved-refresh", 2_000_000_000L, scope.origin, scope.owner, scope.profile, scope.nativeProvider, issuedAt = 200))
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
            // In front before the move: the chat poll runs only in front, and turning to the front later runs the start-up check instead.
            compose.runOnIdle { vm.foreground(true); vm.selectSession("chat-a") }
            compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            // As live: the app sat on the open chat for minutes before the move, so only its steady reads (the 5 s chat poll) meet the refusal, not start-up loads.
            var seen = fixture.requests.size; var quietSince = android.os.SystemClock.elapsedRealtime(); val settleBy = quietSince + 40_000
            while (android.os.SystemClock.elapsedRealtime() < settleBy) {
                android.os.SystemClock.sleep(250)
                val now = fixture.requests.size
                if (fixture.requests.drop(seen).any { it.string("path") != "/api/sessions/chat-a" }) quietSince = android.os.SystemClock.elapsedRealtime()
                seen = now
                if (android.os.SystemClock.elapsedRealtime() - quietSince >= 6_000) break
            }
            assertNotNull("Signed in with the saved bearer", app.auth.read(scope.origin).bearer)
            afterMove = fixture.requests.size
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.preferences.updateData { prior }; app.auth.remove(scope.origin) }
            clean()
        }
    }

    /** Waits for the sign-in step the setup shows; the failure names what the screen still says. */
    private fun awaitSignInPrompt(vm: BeaconViewModel, fixture: NativeExperienceFixture, from: Long, withinMs: Long, label: String) {
        val deadline = from + withinMs
        while (android.os.SystemClock.elapsedRealtime() < deadline) {
            compose.waitForIdle()
            if (vm.ui.value.setupWizard && !vm.ui.value.authenticated) break
            android.os.SystemClock.sleep(100)
        }
        val ui = vm.ui.value
        val waited = android.os.SystemClock.elapsedRealtime() - from
        println("SIGNIN_RETIRED $label prompt=${ui.setupWizard && !ui.authenticated} after=${waited}ms status='${vm.chat.value.status}' error='${ui.error}' " +
            "requestsAfterMove=${fixture.requests.drop(afterMove).map { it.string("path") }}")
        assertTrue("$label: no sign-in prompt within ${withinMs}ms (authenticated=${ui.authenticated} wizard=${ui.setupWizard} status='${vm.chat.value.status}' error='${ui.error}' " +
            "requests after the move=${fixture.requests.drop(afterMove).map { it.string("path") }})",
            ui.setupWizard && !ui.authenticated)
        compose.onNodeWithTag("setup-signin", useUnmergedTree = true).assertIsDisplayed()
    }

    /** As seen live: the agent-phone page read (BeaconViewModel.prefetchAgentPhone, on a detached copy of the app's client) meets the refusal first. */
    @Test(timeout = 120_000) fun theAgentPhoneReadMeetingTheMovedHermesFirstAsksToSignInOnTheOpenChat() = withOpenChat { vm, fixture ->
        val origin = fixture.scope.origin
        fixture.webappRefusesSignIn = true
        val moved = android.os.SystemClock.elapsedRealtime()
        val prefetch = requireNotNull(vm.client).detached()
        try { runBlocking(Dispatchers.IO) { agentPhonePageRead(AgentPhoneApi(ClientAgentPhoneEndpoint(prefetch))) } } finally { prefetch.closeNative() }
        assertNull("The refused refresh retired the saved sign-in", app.auth.read(origin).bearer)
        println("SIGNIN_RETIRED agent-phone-first retired after=${android.os.SystemClock.elapsedRealtime() - moved}ms")
        awaitSignInPrompt(vm, fixture, android.os.SystemClock.elapsedRealtime(), 3_000, "agent-phone-first")
    }

    /** The open chat's own poll meets the refusal first (no other read in between). */
    @Test(timeout = 120_000) fun theChatPollMeetingTheMovedHermesFirstAsksToSignIn() = withOpenChat { vm, fixture ->
        fixture.webappRefusesSignIn = true
        // The poll runs every 5 s (STREAM_QUIET_CHECK_MS): its first refused tick asks Hermes to refresh, Hermes refuses, the sign-in is retired, and the
        // prompt comes then, not a tick later.
        val deadline = android.os.SystemClock.elapsedRealtime() + 12_000
        while (fixture.requests.drop(afterMove).none { it.string("path") == "/auth/native/refresh" } && android.os.SystemClock.elapsedRealtime() < deadline) android.os.SystemClock.sleep(50)
        assertTrue("The chat poll met the refusal", fixture.requests.drop(afterMove).any { it.string("path") == "/auth/native/refresh" })
        awaitSignInPrompt(vm, fixture, android.os.SystemClock.elapsedRealtime(), 3_000, "chat-poll-first")
        assertNull("The refused refresh retired the saved sign-in", app.auth.read(fixture.scope.origin).bearer)
    }
}
