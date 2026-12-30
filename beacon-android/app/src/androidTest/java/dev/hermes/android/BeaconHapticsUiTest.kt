package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.ui.BeaconChatMomentHaptics
import dev.hermes.android.ui.LabeledToggle
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.PhoneApprovalCard
import dev.hermes.android.ui.SettingsSwitchRow
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.json.JSONObject

class BeaconHapticsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class RecordingHaptic : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { types += hapticFeedbackType }
    }

    @Test fun switchesBuzzForTheirNewState() {
        val haptic = RecordingHaptic()
        var row by mutableStateOf(false)
        var toggle by mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = false) {
                CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                    Column {
                        SettingsSwitchRow("Synthetic switch", row, { row = it }, testTag = "b3-switch")
                        LabeledToggle("Synthetic toggle", toggle, { toggle = it })
                    }
                }
            } }
        }
        compose.onNodeWithTag("b3-switch").performClick()
        compose.onNodeWithText("Synthetic toggle").performClick()
        compose.onNodeWithTag("b3-switch").performClick()
        compose.runOnIdle {
            assertEquals(true, toggle)
            assertEquals(listOf(HapticFeedbackType.ToggleOn, HapticFeedbackType.ToggleOn, HapticFeedbackType.ToggleOff), haptic.types)
        }
    }

    @Test fun allowAndDenyBuzzOnTheirDecision() {
        val haptic = RecordingHaptic()
        var allows = 0
        var denies = 0
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = false) {
                CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                    PhoneApprovalCard("Read the synthetic calendar", expired = false, locked = false, busy = false,
                        onAllow = { allows++ }, onDeny = { denies++ }, onClose = {})
                }
            } }
        }
        compose.onNodeWithTag("phone-request-allow").assertIsDisplayed().performClick()
        compose.onNodeWithTag("phone-request-deny").assertIsDisplayed().performClick()
        compose.runOnIdle {
            assertEquals(1, allows)
            assertEquals(1, denies)
            assertEquals(listOf(HapticFeedbackType.Confirm, HapticFeedbackType.Reject), haptic.types)
        }
    }

    @Test fun touchFeedbackOffSilencesTapsAndAppMoments() {
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String): String = automation.executeShellCommand(command).use {
            java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
        }
        val original = shell("settings get system haptic_feedback_enabled").let { if (it == "0" || it == "1") it else "1" }
        try {
            shell("settings put system haptic_feedback_enabled 1")
            val haptic = RecordingHaptic()
            val chat = MutableStateFlow(ChatState(sessionId = "s1"))
            var phase by mutableStateOf(0)
            var switch by mutableStateOf(false)
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = false) {
                    CompositionLocalProvider(LocalHapticFeedback provides haptic) {
                        key(phase) {
                            Column {
                                SettingsSwitchRow("Touch feedback switch", switch, { switch = it }, testTag = "touch-switch")
                                BeaconChatMomentHaptics(chat, "s1")
                            }
                        }
                    }
                } }
            }
            // Positive control: with touch feedback on, a tap and a needs-you arrival both reach the haptic sink.
            compose.onNodeWithTag("touch-switch").performClick()
            compose.runOnIdle { assertEquals(listOf(HapticFeedbackType.ToggleOn), haptic.types) }
            chat.value = ChatState(sessionId = "s1", approval = JSONObject().put("approval_id", "a1"))
            compose.waitUntil(5_000) { haptic.types.size == 2 }
            assertEquals(listOf(HapticFeedbackType.ToggleOn, HapticFeedbackType.GestureThresholdActivate), haptic.types)
            // With Android's touch feedback off, a fresh screen stays silent for both a tap and a new app moment.
            shell("settings put system haptic_feedback_enabled 0")
            assertEquals("0", shell("settings get system haptic_feedback_enabled"))
            compose.runOnIdle { phase++ }
            compose.waitForIdle()
            compose.onNodeWithTag("touch-switch").performClick()
            compose.waitForIdle()
            Thread.sleep(1_700)
            chat.value = ChatState(sessionId = "s1", approval = JSONObject().put("approval_id", "a2"))
            compose.waitForIdle()
            Thread.sleep(300)
            compose.waitForIdle()
            assertEquals("touch feedback off silences taps and app moments", 2, haptic.types.size)
        } finally {
            shell("settings put system haptic_feedback_enabled $original")
        }
    }
}
