package dev.hermes.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.agentphone.phoneSecure
import dev.hermes.android.agentphone.phoneSecurePolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 315, owner 14 Dec 2026: screenshots work while the phone shows. This proves the decision on a real window: a dialog drawn
 * with the phone's policy is captured when the call is not sharing the screen, and comes back blank while it is (the phone
 * would otherwise be streamed to the call's model). The payment-approval and password dialogs keep their own flag.
 */
@RunWith(AndroidJUnit4::class)
class PhoneCapturePolicyTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val marker = Color.rgb(250, 40, 200)

    private fun screenshot(): Bitmap {
        compose.waitForIdle()
        Thread.sleep(400)
        return InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
    }

    private fun centreShows(frame: Bitmap): Boolean = frame.getPixel(frame.width / 2, frame.height / 3) == marker

    private fun phoneDialog(sharing: Boolean) {
        compose.setContent {
            Dialog(onDismissRequest = {}, properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = phoneSecurePolicy(sharing))) {
                Box(Modifier.fillMaxSize().background(ComposeColor(marker)))
            }
        }
    }

    @Test fun theDecisionIsTheCallsScreenShareAlone() {
        assertEquals(false, phoneSecure(false))
        assertEquals(true, phoneSecure(true))
        assertEquals(androidx.compose.ui.window.SecureFlagPolicy.SecureOff, phoneSecurePolicy(false))
        assertEquals(androidx.compose.ui.window.SecureFlagPolicy.SecureOn, phoneSecurePolicy(true))
    }

    @Test fun aPhoneViewThatIsNotSharingTheScreenCanBeCaptured() {
        phoneDialog(sharing = false)
        assertTrue("the phone's own window was blank in the screenshot", centreShows(screenshot()))
    }

    @Test fun aPhoneViewIsBlockedWhileTheCallSharesTheScreen() {
        phoneDialog(sharing = true)
        assertFalse("a secure window reached the screenshot", centreShows(screenshot()))
    }
}
