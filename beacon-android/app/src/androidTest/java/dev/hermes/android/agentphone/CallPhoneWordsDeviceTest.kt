package dev.hermes.android.agentphone

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.awaitCancellation
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The words he types in the call's phone view. No call service runs, so nothing is sent, and the phone itself never answers. */
class CallPhoneWordsDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var call by mutableStateOf(CallState(active = true, state = "listening", callId = "first-call", clientRequestId = "first-request"))
    private var open by mutableStateOf(true)

    private fun screen() = compose.activityRule.scenario.onActivity { activity ->
        val app = activity.application as BeaconApplication
        activity.setContent { BeaconTheme(dark = true) { if (open) CallPhoneView({ awaitCancellation() }, call, app.calls, onDismiss = { open = false }) } }
    }
    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** The field of the phone view, opened by his tap when it is not there already. */
    private fun field() = run {
        compose.waitUntil(15_000) { shown("call-phone-panel") }
        if (!shown("call-phone-message")) compose.onNodeWithTag("call-phone-ask").performClick()
        compose.waitUntil(5_000) { shown("call-phone-message") }
        compose.onNodeWithTag("call-phone-message")
    }
    private fun reopen() {
        compose.runOnIdle { open = false }
        compose.waitUntil(5_000) { !shown("call-phone-panel") }
        compose.runOnIdle { open = true }
    }
    private fun written() = compose.onAllNodes(hasTestTag("call-phone-message") and hasSetTextAction() and hasText("Open the clock")).fetchSemanticsNodes().size

    @Test(timeout = 120_000) fun typedWordsStayWithTheirCall() {
        screen()
        field().performTextInput("Open the clock")
        field().assertTextContains("Open the clock")
        reopen()
        field()
        assertEquals("his words stand when he opens the phone again", 1, written())
        compose.activityRule.scenario.recreate()
        screen()
        field()
        assertEquals("and after the screen was rebuilt", 1, written())
        compose.runOnIdle { call = CallState(active = true, state = "listening", callId = "second-call", clientRequestId = "second-request") }
        reopen()
        field()
        assertEquals("another call does not show them", 0, written())
        compose.runOnIdle { call = call.copy(callId = "first-call", clientRequestId = "first-request") }
        reopen()
        field().performTextClearance()
        reopen()
        field()
        assertEquals("words he removed do not come back", 0, written())
    }
}
