package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.hermes.android.BeaconTheme
import dev.hermes.android.agentphone.CallPhonePanel
import dev.hermes.android.voice.CallState
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/**
 * 314, owner 14 Dec 2026: on an unfolded screen the call's name, presence and buttons sat in a column beside the phone,
 * but stuck to the top with the gap below it — a scrolling column never centres. The fold emulator is out of the pool,
 * so this lays the panel out at the unfolded size in dp and measures the two gaps.
 */
@RunWith(AndroidJUnit4::class)
class CallPhoneWideLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private var call by mutableStateOf(CallState(active = true, state = "listening", callId = "fixture"))

    private fun gaps(width: Dp, height: Dp): Pair<Dp, Dp> {
        compose.setContent {
            BeaconTheme(dark = true) {
                // The window is narrower than the unfolded screen, so the size is required, not requested: the panel is
                // laid out at exactly 840x700 dp whatever the device shows.
                CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(width.value, height.value)) {
                    Box(Modifier.requiredSize(width, height)) {
                        CallPhonePanel(call, {}, {}, {}, {}) {
                            Box(Modifier.fillMaxSize().background(Color(0xFF101114))) { Text("phone") }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val column = compose.onNodeWithTag("call-phone-column").getUnclippedBoundsInRoot()
        val name = compose.onNodeWithTag("call-phone-name").getUnclippedBoundsInRoot()
        val controls = compose.onNodeWithTag("call-phone-controls").getUnclippedBoundsInRoot()
        return (name.top - column.top) to (column.bottom - controls.bottom)
    }

    @Test fun theCallColumnIsCentredBesideThePhoneOnAnUnfoldedScreen() {
        val (top, bottom) = gaps(840.dp, 700.dp)
        assertTrue("top gap $top, bottom gap $bottom", abs((top - bottom).value) <= 8f)
    }

    /** The folded strip keeps today's shape: the controls sit in their own strip above the phone, not centred beside it. */
    @Test fun theFoldedStripStillPutsTheControlsAboveThePhone() {
        compose.setContent {
            BeaconTheme(dark = true) {
                CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(420f, 780f)) {
                    Box(Modifier.requiredSize(420.dp, 780.dp)) {
                        CallPhonePanel(call, {}, {}, {}, {}) {
                            Box(Modifier.fillMaxSize().background(Color(0xFF101114))) { Text("phone", modifier = Modifier.testTag("call-phone-phone")) }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        val controls = compose.onNodeWithTag("call-phone-controls").getUnclippedBoundsInRoot()
        val phone = compose.onNodeWithTag("call-phone-phone").getUnclippedBoundsInRoot()
        assertTrue("controls $controls above phone $phone", controls.bottom <= phone.top + 8.dp)
    }

    @Test fun callControlsStayInsideTheShortUnfoldedWindow() {
        val (top, bottom) = gaps(900.dp, 650.dp)
        assertTrue("name is above the window: $top", top >= 0.dp)
        assertTrue("call controls are below the window: $bottom", bottom >= 0.dp)
    }
}
