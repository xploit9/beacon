package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import dev.hermes.android.BeaconTheme
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.PhoneApprovalText
import org.junit.Rule
import org.junit.Test

/** Row 91: the phone request cards draw the quiet accent tint for a change action and no tint for a read action. */
class PhoneApprovalRiskTintUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun dialog(tool: String) = compose.setContent {
        BeaconTheme(dark = true) {
            PhoneApprovalCard(headline = "Synthetic phone request", expired = false, locked = false, busy = false,
                onAllow = {}, onDeny = {}, onClose = {}, tool = tool)
        }
    }

    @Test fun theDialogTintsAChange() {
        dialog("phone_calendar_create")
        compose.onNodeWithTag("phone-request-tint").assertExists()
    }

    @Test fun theDialogStaysNeutralForARead() {
        dialog("phone_calendar_list")
        compose.onNodeWithTag("phone-request-tint").assertDoesNotExist()
    }

    @Test fun theDialogStaysNeutralForAnUnknownTool() {
        dialog("phone_not_a_tool")
        compose.onNodeWithTag("phone-request-tint").assertDoesNotExist()
    }

    private fun countdown(tool: String) {
        val approval = CallToolApproval("tint-test", "proposal", tool, "{}",
            phone = PhoneApprovalText("Call Mona Test", "+15550001", countdown = 3))
        compose.setContent {
            BeaconTheme(dark = true) {
                PhoneCountdownDetails(approval, approval.phone!!, CountdownRun(3, 0, 3, {}, {}, {}))
            }
        }
    }

    @Test fun theCountdownCardTintsACall() {
        countdown("phone_call")
        compose.onNodeWithTag("phone-countdown-tint").assertIsDisplayed()
    }

    @Test fun theCountdownCardStaysNeutralForARead() {
        countdown("phone_calendar_list")
        compose.onNodeWithTag("phone-countdown-tint").assertDoesNotExist()
    }
}
