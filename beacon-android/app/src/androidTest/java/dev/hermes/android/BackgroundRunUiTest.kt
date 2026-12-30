package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.core.json
import dev.hermes.android.ui.BackgroundRunMenu
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class BackgroundRunUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun longPressOffersBackgroundWithoutSending() {
        var sends = 0
        var backgrounds = 0
        compose.setContent { BackgroundRunMenu(enabled = true, onSend = { sends++ }, onBackground = { backgrounds++ }) }
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.onNodeWithText("Run in background", ignoreCase = true).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(0, sends); assertEquals(1, backgrounds) }
    }

    @Test fun tapSendsAndDisabledLongPressDoesNotOpenMenu() {
        var sends = 0
        val available = mutableStateOf(true)
        compose.setContent { BackgroundRunMenu(enabled = available.value, onSend = { sends++ }, onBackground = {}) }
        compose.onNodeWithTag("message-send").performClick()
        compose.onNodeWithText("Run in background", ignoreCase = true).assertDoesNotExist()
        compose.runOnIdle { available.value = false }
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.onNodeWithText("Run in background", ignoreCase = true).assertDoesNotExist()
        compose.runOnIdle { assertEquals(1, sends) }
    }

    @Test fun noMenuWithoutRunningTurnOrDraft() {
        val running = mutableStateOf(false)
        val draft = mutableStateOf(true)
        compose.setContent { BackgroundRunMenu(enabled = running.value && draft.value, onSend = {}, onBackground = {}) }
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.onNodeWithText("Run in background", ignoreCase = true).assertDoesNotExist()
        compose.runOnIdle { running.value = true; draft.value = false }
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.onNodeWithText("Run in background", ignoreCase = true).assertDoesNotExist()
    }

    /** Findings 38/39: the real composer gates the menu on a running turn, a plain draft, and a button that is not grey. */
    @Test fun theComposerOffersBackgroundRunOnlyForAPlainDraftDuringARunningTurn() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("chat-background", "Synthetic background chat", raw = json("session_id" to "chat-background"), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(projectionReady = true, streamId = "runtime-stream-1")
        }
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } } }
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.composer(TextFieldValue("/compact")) }
        compose.waitForIdle()
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.onAllNodesWithText("Run in background", ignoreCase = true).assertCountEquals(0)
        compose.runOnIdle { vm.composer(TextFieldValue("Summarise my inbox")) }
        compose.waitForIdle()
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Run in background", ignoreCase = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Run in background", ignoreCase = true).assertIsDisplayed()
    }
}
