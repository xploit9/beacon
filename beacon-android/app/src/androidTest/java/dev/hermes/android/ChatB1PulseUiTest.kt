package dev.hermes.android

import dev.hermes.android.ui.rememberNativeMotionEnabled
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.json.JSONObject
import dev.hermes.android.ui.LocalBeaconSettings
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.runtime.CompositionLocalProvider
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.ui.ChatLatestButton
import dev.hermes.android.ui.NativeLocalization
import org.junit.Rule
import org.junit.Test

/** Row 42: the pulse is attached only while a reply streams and motion is on. Pixel movement is timeboxed as a Nice gap. */
class ChatB1PulseUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun pulseMovesWhileStreamingAndStaysFixedWithMotionOff() {
        var streaming by mutableStateOf(true)
        var motion by mutableStateOf(true)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Box(Modifier.fillMaxSize()) {
                        ChatLatestButton(
                            streaming = streaming,
                            liveText = { "Synthetic line one\nSynthetic line two" },
                            liveSealed = { emptyList() },
                            liveBelow = { true },
                            waiting = false,
                            needsYou = false,
                            motion = motion,
                            bottom = 0.dp,
                            onClick = {},
                        )
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertCountEquals(1)
        compose.runOnUiThread { motion = false }
        compose.waitForIdle()
        compose.onAllNodesWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertCountEquals(0)
        compose.runOnUiThread { motion = true; streaming = false }
        compose.waitForIdle()
        compose.onAllNodesWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertCountEquals(0)
    }

    /** 320: Calm motion left the button pulsing for as long as the reply streamed. */
    @Test fun calmMotionPulsesOnceAndThenHoldsStill() {
        var calm by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalBeaconSettings provides JSONObject().put("animate_background", !calm)) {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        Box(Modifier.fillMaxSize()) {
                            ChatLatestButton(streaming = true, liveText = { "Synthetic line one" }, liveSealed = { emptyList() }, liveBelow = { true }, waiting = false, needsYou = false, motion = true,
                                bottom = 0.dp, onClick = {})
                        }
                    }
                }
            }
        }
        fun widths() = (0 until 8).map {
            compose.mainClock.advanceTimeBy(350)
            compose.onNodeWithTag("scroll-to-latest").fetchSemanticsNode().boundsInRoot.width
        }.distinct()
        compose.mainClock.advanceTimeBy(5_000)
        val held = widths()
        assertEquals("Calm holds still after its one cycle: $held", 1, held.size)
        compose.runOnUiThread { calm = false }
        compose.mainClock.advanceTimeBy(100)
        assertTrue("full motion keeps pulsing", widths().size > 1)
    }

    /** 320, Still: with Android's animations off nothing moves. The motion flag is the chat's own, as ChatScreen passes it. */
    @Test fun withAndroidAnimationsOffTheButtonDoesNotMove() = withAnimationsOff {
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Box(Modifier.fillMaxSize()) {
                        ChatLatestButton(streaming = true, liveText = { "Synthetic line one" }, liveSealed = { emptyList() }, liveBelow = { true }, waiting = false, needsYou = false,
                            motion = rememberNativeMotionEnabled(), bottom = 0.dp, onClick = {})
                    }
                }
            }
        }
        compose.mainClock.advanceTimeBy(100)
        compose.onAllNodesWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertCountEquals(0)
        val widths = (0 until 8).map {
            compose.mainClock.advanceTimeBy(350)
            compose.onNodeWithTag("scroll-to-latest").fetchSemanticsNode().boundsInRoot.width
        }.distinct()
        assertEquals("$widths", 1, widths.size)
    }
}
