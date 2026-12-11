package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.hermes.android.ui.PhoneApprovalCard
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Perf-e: the phone approval card shows the answer at the tap and cannot take a second one. */
class PerfPhoneApprovalUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun allowShowsChosenAtTheTapAndDenyCannotSendASecondAnswer() {
        var allows = 0
        var denies = 0
        var busy by mutableStateOf(false)
        compose.setContent {
            BeaconTheme(dark = true) {
                PhoneApprovalCard(
                    headline = "Synthetic phone request", expired = false, locked = false, busy = busy,
                    onAllow = { allows++; busy = true }, onDeny = { denies++; busy = true },
                    onClose = {}, onLater = {},
                )
            }
        }
        compose.onNodeWithTag("phone-request-allow").performClick()
        assertEquals(1, allows)
        compose.onNodeWithTag("phone-request-choice").assertExists()
        compose.onNodeWithTag("phone-request-choice").assertTextEquals("Allowing…")
        compose.onNodeWithTag("phone-request-allow").assertIsNotEnabled()
        compose.onNodeWithTag("phone-request-deny").assertIsNotEnabled()
        assertEquals(0, denies)
    }

    @Test fun anAnswerThatDidNotGoComesBackAnswerable() {
        var busy by mutableStateOf(false)
        var retry by mutableStateOf(false)
        var allows = 0
        compose.setContent {
            BeaconTheme(dark = true) {
                PhoneApprovalCard(
                    headline = "Synthetic phone request", expired = false, locked = false, busy = busy, retry = retry,
                    onAllow = { allows++; busy = true }, onDeny = { busy = true },
                    onClose = {}, onLater = {},
                )
            }
        }
        compose.onNodeWithTag("phone-request-allow").performClick()
        assertEquals(1, allows)
        compose.onNodeWithTag("phone-request-choice").assertTextEquals("Allowing…")
        compose.runOnIdle { busy = false; retry = true }
        compose.onNodeWithTag("phone-request-choice").assertDoesNotExist()
        compose.onNodeWithTag("phone-request-allow").assertIsEnabled()
        compose.onNodeWithTag("phone-request-deny").assertIsEnabled()
        compose.onNodeWithText("Allow once").assertExists()
    }
}
