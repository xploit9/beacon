package dev.hermes.android.uiux.gaps

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.AppState
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.core.json
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.LocalBeaconSettings
import dev.hermes.android.ui.NativeLocalization
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Lane V2A item 1: while Beacon's conversation opens, the Beacon tab shows the chat skeleton with the composer in place (idle, nothing of the
 * chat that was open before), not a text page. An error or a stalled open keeps its own page with Retry. The ViewModel has no client, so
 * Beacon's conversation is never ready here.
 */
class BeaconOpeningUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(vm: BeaconViewModel, opening: Boolean, error: String = "") {
        compose.runOnIdle {
            // A different chat is still loaded, read-only, with a reply streaming: none of that may reach the composer.
            vm.chatFlow.value = ChatState(sessionId = "other-chat", title = "Other chat", raw = json("read_only" to true), streamId = "run-1")
            vm.appFlow.value = AppState(origin = "https://hermes.example.com", authenticated = true, tab = "Beacon", connected = true, restoringSession = false,
                beaconOpening = opening, beaconError = error, bootstrap = json("optional_features" to json("plugin" to "available")))
        }
        compose.setContent {
            NativeLocalization("en") { BeaconTheme {
                CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) { ChatScreen(vm, beacon = true) }
            } }
        }
        compose.waitForIdle()
    }

    /** A call from another tab looked only every 100 ms whether the chat was there. */
    @Test fun aCallStartSeesAChangeOfTheChatAtOnce() = withClientlessVm(compose) { vm ->
        val wait = BeaconViewModel::class.java.declaredMethods.single { it.name == "beaconChatOpened" }.apply { isAccessible = true }
        val late = (1..5).minOf {
            compose.runOnIdle { vm.appFlow.value = AppState(origin = GapsOwner.origin, authenticated = true, tab = "Beacon", restoringSession = false) }
            var looks = 0
            var changedAt = 0L
            // Asked once a look: the third one leaves the tab, so the wait ends at the next.
            val stop: () -> Boolean = {
                if (++looks == 3) { changedAt = System.nanoTime(); vm.appFlow.value = vm.appFlow.value.copy(tab = "Chats") }
                false
            }
            runBlocking(Dispatchers.Main) { suspendCoroutineUninterceptedOrReturn<Any?> { wait.invoke(vm, GapsOwner, stop, it) } }
            (System.nanoTime() - changedAt) / 1_000_000
        }
        assertTrue("the wait ended $late ms after the change", late < 60)
    }

    @Test fun whileTheConversationOpensTheChatShowsItsSkeletonAndAnIdleComposer() = withClientlessVm(compose) { vm ->
        show(vm, opening = true)
        compose.onNodeWithTag("chat-skeleton").assertIsDisplayed()
        compose.onNodeWithText("Your chats and drafts are saved.").assertDoesNotExist()
        compose.onNodeWithText("Opening Beacon…").assertDoesNotExist()
        compose.onNodeWithTag("message-input").assertIsDisplayed().assertIsNotEnabled()
        compose.onNodeWithText("Message Beacon").assertExists()
        compose.onNodeWithText("Branch this chat to reply").assertDoesNotExist()
        compose.onNodeWithTag("composer-attach").assertIsNotEnabled()
        compose.onNodeWithTag("composer-dictate").assertIsNotEnabled()
        compose.onNodeWithTag("composer-model-effort").assertIsNotEnabled()
    }

    /**
     * UX-121 P3-10 (CHATFIX-121 follow-up 1): the account's Beacon chat is already on screen from the cache (its handle, its messages) and an open of it
     * runs again (a language change, a return to the app). Its own restored composer stays editable; the skeleton is for nothing to show.
     */
    @Test fun aReopenKeepsTheSavedBeaconChatAndItsComposerEditable() = withClientlessVm(compose) { vm ->
        fun set(name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
        val owner = dev.hermes.android.core.Scope("https://hermes.example.com", "synthetic-owner", vm.preferences.value.assistantProfile)
        compose.runOnIdle {
            set("cachedOwnerScope", owner)
            set("sourceScope", owner.session("beacon-chat"))
            (BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as androidx.lifecycle.SavedStateHandle)["beacon:${owner.key}"] = "beacon-chat"
            vm.chatFlow.value = ChatState(sessionId = "beacon-chat", title = "Beacon", projectionReady = true, raw = json("session_id" to "beacon-chat"),
                messages = listOf(dev.hermes.android.Message.from(json("role" to "assistant", "content" to "Synthetic saved reply", "row_id" to 1), 0, "beacon-chat")))
            vm.appFlow.value = AppState(origin = owner.origin, owner = owner.owner, profile = owner.profile, authenticated = true, tab = "Beacon", connected = true,
                restoringSession = false, beaconOpening = true, bootstrap = json("optional_features" to json("plugin" to "available")))
        }
        compose.setContent {
            NativeLocalization("en") { BeaconTheme {
                CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) { ChatScreen(vm, beacon = true) }
            } }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("chat-skeleton").assertDoesNotExist()
        compose.onNodeWithText("Synthetic saved reply", substring = true).assertExists()
        compose.onNodeWithText("Opening Beacon…").assertDoesNotExist()
        compose.onNodeWithTag("message-input").assertIsDisplayed().assertIsEnabled().performTextInput("Synthetic cached draft")
        compose.onNodeWithTag("message-send").assertIsEnabled()
    }

    @Test fun anErrorKeepsItsOwnPageWithRetryAndNoComposer() = withClientlessVm(compose) { vm ->
        show(vm, opening = false, error = "Synthetic failure")
        compose.onNodeWithTag("chat-skeleton").assertDoesNotExist()
        compose.onNodeWithText("Can't open Beacon").assertIsDisplayed()
        compose.onNodeWithText("Synthetic failure").assertIsDisplayed()
        compose.onNodeWithText("Retry").assertIsDisplayed()
        compose.onNodeWithTag("message-input").assertDoesNotExist()
    }

    @Test fun anOpenThatIsNotRunningGetsItsRetryPageImmediately() = withClientlessVm(compose) { vm ->
        compose.mainClock.autoAdvance = false
        try {
            show(vm, opening = false)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("Retry").assertIsDisplayed()
        } finally { compose.mainClock.autoAdvance = true }
        compose.onNodeWithTag("chat-skeleton").assertDoesNotExist()
        compose.onNodeWithText("Opening Beacon…").assertIsDisplayed()
        compose.onNodeWithText("Your chats and drafts are saved.").assertDoesNotExist()
        compose.onNodeWithText("Retry").assertIsDisplayed()
    }
}
