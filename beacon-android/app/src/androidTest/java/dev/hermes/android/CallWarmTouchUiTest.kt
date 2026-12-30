package dev.hermes.android

import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeWindowLayout
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.voice.PrefetchedContext
import dev.hermes.android.voice.VoicePrewarm
import dev.hermes.android.voice.warmIdleLimitMs
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.WebSocket
import okio.ByteString
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** 195 on the real chat: a warm-up that rested after two renewals nobody touched is wanted again as soon as a finger scrolls the chat. */
class CallWarmTouchUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Test fun aFingerOnTheChatWakesARestedWarmUp() {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val priorPreferences = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture()
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        var made: BeaconViewModel? = null
        var sockets = 0
        val provider = WebSocket.Factory { request, _ ->
            sockets++
            object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(text: String) = true
                override fun send(bytes: ByteString) = true
                override fun close(code: Int, reason: String?) = true
                override fun cancel() {}
            }
        }
        var now = 0L
        // The app's own engine first: it registers itself when it is made, and would take this test's place afterwards.
        val own = app.calls.prewarm
        val prewarm = warmEngine(app, clock = { now })
        val context = json("profile" to scope.profile, "selected_session_id" to scope.session, "zone" to "UTC")
        fun look() {
            prewarm.prepare(scope, VoiceSessionCredentials("gemini", "fixture-provider-key"), PrefetchedContext(scope, "", context, SystemClock.elapsedRealtime()), provider)
        }
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            compose.runOnUiThread { made = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            val vm = checkNotNull(made)
            fun field(name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
            compose.runOnIdle {
                field("originGeneration", 100); field("client", fixture.client); field("sourceScope", scope)
                vm.appFlow.value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id") }
                vm.chatFlow.value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
            }
            compose.setContent { NativeLocalization("en") { BeaconTheme { NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } } } }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("conversation-transcript").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.runOnUiThread { VoicePrewarm.hint(true, "row-195"); VoicePrewarm.engine = prewarm }
            // Its own first look finds no account for this engine and drops nothing; only then is a session prepared.
            compose.waitUntil(10_000) { prewarm.status != "idle" }
            Thread.sleep(300)
            look()
            repeat(3) { now += warmIdleLimitMs("gemini"); look() }
            look()
            assertEquals("two renewals nobody touched, then it rests", 3, sockets)
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown() }
            compose.waitForIdle()
            look()
            assertEquals("a finger on the chat warms it again", 4, sockets)
        } finally {
            compose.runOnUiThread {
                VoicePrewarm.engine = own; VoicePrewarm.hint(false, "row-195")
                made?.client?.closeNative(); store.clear(); fixture.client.closeNative()
            }
            prewarm.forget()
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { priorPreferences } }
        }
    }
}
