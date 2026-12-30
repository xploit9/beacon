package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.isDisplayed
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
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.json
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * Row 202 on the phone: the chat list keeps a window of rows on each side of the screen composed, so a row just past the screen is already built and
 * measured before the person scrolls to it. A synthetic chat far longer than any screen, scrolled once into its middle, must hold rows that are not on
 * screen. Without the window only the rows beside the visible ones exist, and each one is measured for the first time as it appears.
 */
class ChatTranscriptCacheDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    @Test fun theChatListKeepsTheRowsBeyondTheScreenComposed() {
        assumeTrue("Opt-in: device-test.py --isolated --arg native_ui_probe=1",
            InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1")
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture("synthetic-transcript-window")
        val scope = fixture.scope.session("chat-a")
        val store = ViewModelStore()
        val ids = (0 until 60).map { index -> "window-$index" }
        val prior = runBlocking { app.preferences.data.first() }
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.cache.delete(scope, "session")
            }
            val vm = compose.runOnUiThread {
                ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnIdle {
                field(vm, "client", fixture.client)
                field(vm, "originGeneration", 1)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = scope.origin,
                    authenticated = true,
                    owner = scope.owner,
                    profile = scope.profile,
                    chatProfile = scope.profile,
                    tab = "Chat",
                    connected = true,
                    restoringSession = false,
                )
                val messages = ids.mapIndexed { index, id ->
                    Message(id, if (index % 2 == 0) "user" else "assistant", "Synthetic transcript row $index",
                        sessionId = scope.session, recordedAt = 1_700_000_000_000L + index * 1_000L)
                }
                val raw = fixture.snapshot(scope.session).apply {
                    put("session_id", scope.session)
                    put("profile", scope.profile)
                    put("model", "synthetic-model")
                    put("model_provider", "fixture")
                    put("messages", JSONArray(messages.map { message ->
                        json("id" to message.id, "role" to message.role, "content" to message.text,
                            "timestamp" to message.recordedAt / 1000.0, "display_kind" to message.displayKind)
                    }))
                }
                flow<ChatState>(vm, "_chat").value = ChatState(
                    sessionId = scope.session,
                    title = "Synthetic transcript window",
                    messages = messages,
                    raw = raw,
                    projectionReady = true,
                )
            }
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) { Box(Modifier.fillMaxSize()) { ChatScreen(vm) } }
                }
            }
            compose.waitUntil(20_000) { TranscriptScrollProbe.state?.layoutInfo?.visibleItemsInfo?.isNotEmpty() == true }
            compose.waitForIdle()
            fun onScreen() = ids.count { id ->
                runCatching { compose.onNodeWithTag("message-row:$id", useUnmergedTree = true).isDisplayed() }.getOrDefault(false)
            }
            fun composed() = ids.count { id ->
                compose.onAllNodesWithTag("message-row:$id", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            }
            // One scroll by hand toward the older rows: the window fills as the list scrolls, in the frames' idle time.
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown() }
            runCatching { compose.waitUntil(5_000) { composed() >= onScreen() + 4 } }
            assertTrue("rows beyond the screen are composed: ${composed()} composed, ${onScreen()} on screen",
                composed() >= onScreen() + 4)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.cache.delete(scope, "session"); app.preferences.updateData { prior } }
        }
    }
}
