package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import dev.hermes.android.AppState
import dev.hermes.android.BeaconTheme
import dev.hermes.android.ChatState
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import dev.hermes.android.voice.CallState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.json.JSONObject

class RefreshRateChatUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @Test fun idleEmptyChatVotes60AndRestoresOnStopChangeAndDispose() = withClientlessVm(compose) { vm ->
        val activity = compose.activity
        val original = activity.window.attributes
        val originalRate = original.preferredRefreshRate
        val originalMode = original.preferredDisplayModeId
        var show by mutableStateOf(true)
        compose.runOnUiThread {
            val attrs = activity.window.attributes
            attrs.preferredRefreshRate = 0f
            attrs.preferredDisplayModeId = 0
            activity.window.attributes = attrs
        }
        try {
            compose.runOnIdle {
                vm.appFlow.value = AppState(
                    origin = "https://synthetic.example.com",
                    owner = "synthetic-owner",
                    profile = vm.preferences.value.assistantProfile,
                    authenticated = true,
                    connected = false,
                    loading = false,
                    restoringSession = false,
                    tab = "Chat",
                    initialChatReady = true,
                    showSessions = false,
                )
                vm.chatFlow.value = ChatState()
            }
            compose.setContent {
                if (show) {
                    NativeLocalization("en") {
                        BeaconTheme(dark = true) {
                            Surface(Modifier.fillMaxSize()) { ChatScreen(vm) }
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.waitUntil(10_000) { activity.window.attributes.preferredRefreshRate in 50f..60.5f }
            val chosen = activity.window.attributes.preferredRefreshRate
            assertTrue("idle empty chat caps at 60 Hz, got " + chosen, chosen <= 60.5f)

            compose.runOnIdle { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "run-1") }
            compose.waitUntil(5_000) { activity.window.attributes.preferredRefreshRate == 0f }
            compose.runOnIdle { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "") }
            compose.waitUntil(10_000) { activity.window.attributes.preferredRefreshRate in 50f..60.5f }

            compose.runOnIdle { vm.chatFlow.value = ChatState(sessionId = "synthetic-loading", projectionReady = false) }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithTag("chat-skeleton").fetchSemanticsNodes().isNotEmpty() &&
                    activity.window.attributes.preferredRefreshRate == 0f
            }
            compose.runOnIdle {
                vm.chatFlow.value = ChatState(
                    sessionId = "synthetic-saved-empty",
                    raw = JSONObject().put("message_count", 2),
                    projectionReady = true,
                )
            }
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Nothing to show here yet").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("chat-sphere-empty").fetchSemanticsNodes().isEmpty() &&
                    activity.window.attributes.preferredRefreshRate == 0f
            }
            compose.runOnIdle {
                vm.openSyntheticChat("synthetic-failed-call", scoped = true)
                vm.chatFlow.value = vm.chatFlow.value.copy(projectionReady = true)
                vm.app.calls.update {
                    it.copy(
                        active = false,
                        state = "ending",
                        callId = "synthetic-failed-call-id",
                        conversationScope = vm.authenticatedScope(),
                        failureReason = "Synthetic call failure",
                    )
                }
            }
            compose.waitUntil(10_000) {
                compose.onAllNodesWithTag("beacon-call-failure-panel").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("chat-sphere-empty").fetchSemanticsNodes().isEmpty() &&
                    activity.window.attributes.preferredRefreshRate == 0f
            }
            compose.runOnIdle { vm.app.calls.update { CallState() } }
            compose.runOnIdle { vm.chatFlow.value = ChatState() }
            compose.waitUntil(10_000) { activity.window.attributes.preferredRefreshRate in 50f..60.5f }

            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.waitUntil(5_000) { activity.window.attributes.preferredRefreshRate == 0f }
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitUntil(10_000) { activity.window.attributes.preferredRefreshRate in 50f..60.5f }
            compose.runOnIdle { show = false }
            compose.waitUntil(5_000) { activity.window.attributes.preferredRefreshRate == 0f }
        } finally {
            runCatching { compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED) }
            compose.runOnUiThread {
                val restored = activity.window.attributes
                restored.preferredRefreshRate = originalRate
                restored.preferredDisplayModeId = originalMode
                activity.window.attributes = restored
            }
        }
    }
}
