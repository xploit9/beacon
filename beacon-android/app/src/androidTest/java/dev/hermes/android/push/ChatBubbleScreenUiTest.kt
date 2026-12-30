package dev.hermes.android.push

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.hermes.android.BeaconTheme
import dev.hermes.android.Message
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatBubbleScreenUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun state(vararg texts: String) = BubbleState(
        loading = false,
        chat = BubbleChat(
            "session_1", "Synthetic chat",
            texts.mapIndexed { index, text -> Message("m$index", if (index == 0) "assistant" else "user", text, sessionId = "session_1") },
            "source_1", "event_1",
        ),
        session = "session_1",
    )

    @Test fun aLockedBubbleShowsOnlyTheAppsUnlockStepAndNoMessages() {
        compose.setContent {
            BeaconTheme(dark = true) {
                ChatBubbleScreen(state("Synthetic secret reply"), sending = false, status = "", onSend = { _, _ -> }, onOpen = {}, locked = true, onUnlock = {})
            }
        }
        compose.onNodeWithTag("beacon-locked").assertExists()
        compose.onNodeWithText("Unlock").assertExists()
        compose.onNodeWithText("Synthetic secret reply").assertDoesNotExist()
        compose.onNodeWithText("Synthetic chat").assertDoesNotExist()
        compose.onNodeWithTag("bubble-draft").assertDoesNotExist()
    }

    @Test fun aReplyIsRenderedWithTheAppsMarkdown() {
        compose.setContent {
            BeaconTheme(dark = true) {
                ChatBubbleScreen(state("**Done.** Here is the plan."), sending = false, status = "", onSend = { _, _ -> }, onOpen = {})
            }
        }
        compose.onNodeWithText("Done. Here is the plan.").assertExists()
        compose.onNodeWithText("**Done.** Here is the plan.").assertDoesNotExist()
    }

    @Test fun theTypedDraftSurvivesStateRestoration() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            BeaconTheme(dark = true) {
                ChatBubbleScreen(state("Synthetic answer"), sending = false, status = "", onSend = { _, _ -> }, onOpen = {})
            }
        }
        compose.onNodeWithTag("bubble-draft").performTextInput("Half-typed reply")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("bubble-draft").assertTextContains("Half-typed reply")
    }

    @Test fun anUnavailableChatOffersOneWayToOpenBeacon() {
        var opened = 0
        compose.setContent {
            BeaconTheme(dark = true) {
                ChatBubbleScreen(state().copy(chat = null), sending = false, status = "", onSend = { _, _ -> }, onOpen = { opened++ })
            }
        }
        compose.onAllNodesWithText("Open Beacon").assertCountEquals(1)
        compose.onNodeWithText("Open Beacon").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    /** A bubble shows its newest row: what was sent from it, and Hermes' answer, come in at the end the reader stands at. */
    @Test fun whatIsSentAndAnsweredComesIntoView() {
        val old = state(*Array(30) { "Synthetic row $it" })
        var shown by mutableStateOf(old)
        compose.setContent { BeaconTheme(dark = true) { ChatBubbleScreen(shown, sending = false, status = "", onSend = { _, _ -> }, onOpen = {}) } }
        fun add(id: String, author: String, text: String) = compose.runOnIdle {
            shown = shown.copy(chat = shown.chat!!.copy(messages = shown.chat!!.messages + Message(id, author, text, sessionId = "session_1")))
        }
        compose.onNodeWithText("Synthetic row 29").assertIsDisplayed()
        add("local:1", "user", "Sent from the bubble"); compose.onNodeWithText("Sent from the bubble").assertIsDisplayed()
        add("m31", "assistant", "Synthetic answer"); compose.onNodeWithText("Synthetic answer").assertIsDisplayed()
        // Someone reading further up is left there by an answer, and is taken down by their own words.
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(20)
        add("m32", "assistant", "A later answer"); compose.onNodeWithText("Synthetic row 11").assertIsDisplayed()
        add("local:2", "user", "Sent again"); compose.onNodeWithText("Sent again").assertIsDisplayed()
    }

    @Test fun openBeaconFromTheBubbleHandsOverTheTypedWords() {
        var handed = ""
        compose.setContent {
            BeaconTheme(dark = true) {
                ChatBubbleScreen(state("Synthetic answer"), sending = false, status = "", onSend = { _, _ -> }, onOpen = { handed = it })
            }
        }
        compose.onNodeWithTag("bubble-draft").performTextInput("Half-typed reply")
        compose.onNodeWithText("Open Beacon").performClick()
        compose.runOnIdle { assertEquals("Half-typed reply", handed) }
    }

    @Test fun theDraftSurvivesALockAndUnlockCycle() {
        var locked by mutableStateOf(false)
        compose.setContent {
            BeaconTheme(dark = true) {
                ChatBubbleScreen(state("Synthetic answer"), sending = false, status = "", onSend = { _, _ -> }, onOpen = {}, locked = locked, onUnlock = {})
            }
        }
        compose.onNodeWithTag("bubble-draft").performTextInput("Half-typed reply")
        compose.runOnIdle { locked = true }
        compose.onNodeWithTag("beacon-locked").assertExists()
        compose.onNodeWithTag("bubble-draft").assertDoesNotExist()
        compose.onNodeWithText("Synthetic answer").assertDoesNotExist()
        compose.runOnIdle { locked = false }
        compose.onNodeWithTag("bubble-draft").assertTextContains("Half-typed reply")
    }
}
