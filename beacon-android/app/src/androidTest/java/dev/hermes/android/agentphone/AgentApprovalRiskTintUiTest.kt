package dev.hermes.android.agentphone

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.hermes.android.BeaconTheme
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.NativeLocalization
import org.junit.Rule
import org.junit.Test

/** Row 91: the agent phone's card draws the quiet accent tint for a change action and no tint for a read or a notice. */
class AgentApprovalRiskTintUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val far = Long.MAX_VALUE / 2
    private fun id(n: Int) = n.toString(16).padStart(32, '0')

    private fun card(record: AgentApproval) = compose.setContent {
        CompositionLocalProvider(LocalAssistantName provides "Maya") {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                AgentApprovalCard(ApprovalCardUi(record), onAnswer = { _, _ -> }, onClose = {})
            } }
        }
    }

    @Test fun aSendChangeWearsTheTint() {
        card(AgentApproval(id(1), ApprovalKind.Action, far, ApprovalRisk.Send, app = "Messages", label = "Send"))
        compose.onNodeWithTag("agent-approval-tint").assertIsDisplayed()
    }

    @Test fun aSaveChangeWearsTheTint() {
        card(AgentApproval(id(4), ApprovalKind.Save, far, label = "Amazon", identifier = "k@example.com"))
        compose.onNodeWithTag("agent-approval-tint").assertIsDisplayed()
    }

    @Test fun aCodeStaysNeutral() {
        card(AgentApproval(id(2), ApprovalKind.Code, far, app = "Amazon", label = "Amazon", line = "Enter the code for Amazon."))
        compose.onNodeWithTag("agent-approval-tint").assertDoesNotExist()
    }

    @Test fun anOtherActionStaysNeutral() {
        card(AgentApproval(id(3), ApprovalKind.Action, far, ApprovalRisk.Other, app = "Maps", label = "Directions"))
        compose.onNodeWithTag("agent-approval-tint").assertDoesNotExist()
    }
}
