package dev.hermes.android.ui

import android.graphics.Rect
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.window.layout.FoldingFeature
import dev.hermes.android.BeaconTheme
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.CallTranscript
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TabletopCallLayoutTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private class Fold(override val bounds: Rect, override val state: FoldingFeature.State,
                       override val orientation: FoldingFeature.Orientation) : FoldingFeature {
        override val isSeparating get() = state == FoldingFeature.State.HALF_OPENED
        override val occlusionType get() = FoldingFeature.OcclusionType.NONE
    }

    @Test fun onlyAHorizontalSeparatingHalfOpenFoldIsTabletop() {
        val bounds = Rect(0, 300, 800, 308)
        assertTrue(isTabletopPosture(listOf(Fold(bounds, FoldingFeature.State.HALF_OPENED, FoldingFeature.Orientation.HORIZONTAL))))
        assertFalse(isTabletopPosture(listOf(Fold(bounds, FoldingFeature.State.FLAT, FoldingFeature.Orientation.HORIZONTAL))))
        assertFalse(isTabletopPosture(listOf(Fold(bounds, FoldingFeature.State.HALF_OPENED, FoldingFeature.Orientation.VERTICAL))))
        assertFalse(isTabletopPosture(emptyList()))
    }

    @Test fun tabletopKeepsRealCallCaptionsAndCompactControlsInsideTheLowerHalfAtTheOwnerFoldSize() {
        val call = CallState(
            active = true, state = "speaking", callId = "tabletop-call",
            transcripts = listOf(
                CallTranscript("tabletop-call:user:1", "user", "First synthetic transcript line."),
                CallTranscript("tabletop-call:assistant:1", "assistant", "Second synthetic transcript line."),
                CallTranscript("tabletop-call:user:2", "user", "Third synthetic transcript line."),
                CallTranscript("tabletop-call:assistant:2", "assistant", "Fourth synthetic transcript line with enough words to wrap."),
            ),
            toolReceipts = listOf(CallToolReceipt("tool-1", "mcp__gmail__search_messages", "running")),
            error = "Synthetic notice above the captions.",
        )
        val actions = CallUiActions(mute = {}, camera = {}, flip = {}, allowBubble = {}, end = {}, route = {})
        compose.setContent {
            NativeLocalization("en") { MotionTierProvider(false) { BeaconTheme(dark = true) {
                Box(Modifier.requiredSize(784.dp, 724.dp).testTag("tabletop-root")) {
                    TabletopCallLayout(
                        modifier = Modifier.fillMaxSize().padding(horizontal = 32.dp, vertical = 8.dp),
                        header = { Box(Modifier.fillMaxWidth().height(40.dp).testTag("tt-header")) },
                        presence = { Box(Modifier.fillMaxSize().testTag("tt-dust")) { VoicePresence(call, Modifier.fillMaxSize(), motionEnabled = false) } },
                        notices = { CallNotices(call, motionEnabled = false, onOpenTool = {}) },
                        captions = { LiveCallCaptions(call, compact = false) },
                        controls = { LiveCallDock(call, actions, motionEnabled = false, modifier = Modifier.fillMaxWidth(), compact = true) },
                    )
                }
            } } }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("tt-dust").fetchSemanticsNodes().isNotEmpty() }
        val root = compose.onNodeWithTag("tabletop-root").getUnclippedBoundsInRoot()
        fun bounds(tag: String): DpRect {
            val b = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            return DpRect(b.left - root.left, b.top - root.top, b.right - root.left, b.bottom - root.top)
        }
        val dust = bounds("tt-dust")
        val controls = bounds("beacon-call-dock")
        val captions = bounds("beacon-live-captions")
        val lowerTop = 8f + (724f - 16f) / 2f
        assertTrue("dust stays in the top half: $dust", dust.bottom.value <= lowerTop + .5f)
        compose.onNodeWithTag("beacon-call-tool-chip").assertExists()
        assertTrue("captions start in the lower half: $captions", captions.top.value >= lowerTop - .5f)
        assertTrue("captions stay above the real compact dock: $captions vs $controls", captions.bottom.value <= controls.top.value + .5f)
        assertTrue("the real dock stays whole and on screen: $controls", controls.top.value >= lowerTop - .5f && controls.bottom.value <= 716.5f)
    }
}
