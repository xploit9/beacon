package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.hermes.android.BeaconTheme
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolReceipt
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CallCanvasUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val receipts = listOf(
        CallToolReceipt("r1", "mcp__gmail__search_messages", "completed", hasResult = true, resultText = "Two messages need a reply."),
        CallToolReceipt("r2", "web_search", "completed", hasResult = true, resultText = "Forecast is clear."),
        CallToolReceipt("r3", "mcp__calendar__create_event", "running"),
        CallToolReceipt("r4", "mcp__notes__list", "completed", hasResult = true, resultText = ""),
    )

    @Test fun completedToolResultsAppearAsTappableCanvasCards() {
        var opened = 0
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.requiredSize(360.dp, 520.dp)) {
                    CallCanvas(CallState(active = true, state = "speaking", toolReceipts = receipts), motionEnabled = false,
                        modifier = Modifier.fillMaxSize(), onOpen = { opened++ })
                }
            } }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("beacon-call-canvas-card:r1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("beacon-call-canvas-card:r1")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
            .assertHasClickAction()
            .assertTextContains("Search messages · Gmail")
        compose.onNodeWithText("mcp__gmail__search_messages").assertDoesNotExist()
        compose.onNodeWithText("Two messages need a reply.").assertExists()
        compose.onNodeWithTag("beacon-call-canvas-card:r4").assertExists()
        compose.onNodeWithText("Done").assertExists()
        compose.onNodeWithTag("beacon-call-canvas-card:r1").performClick()
        assertEquals(1, opened)
    }

    @Test fun finishedCardsTranslateKnownToolsAndKeepOtherNames() {
        val other = CallToolReceipt("unknown", "synthetic_lookup", "completed", hasResult = true)
        val file = CallToolReceipt("file", "write_file", "completed", hasResult = true)
        compose.setContent {
            NativeLocalization("ar") { BeaconTheme(dark = true) {
                Box(Modifier.requiredSize(360.dp, 380.dp)) {
                    CallCanvas(CallState(toolReceipts = listOf(receipts[1], other, file)), motionEnabled = false, onOpen = {})
                }
            } }
        }
        compose.onNodeWithText("بحث الويب").assertExists()
        compose.onNodeWithText("Synthetic lookup").assertExists()
        compose.onNodeWithText("كتابة ملف").assertExists()
    }

    @Test fun onlyFinishedResultsBecomeCanvasCards() {
        assertEquals(listOf("r4", "r2", "r1"), callCanvasReceipts(receipts).map { it.requestId })
        assertEquals(emptyList<String>(), callCanvasReceipts(listOf(CallToolReceipt("r3", "web_search", "running"))).map { it.requestId })
    }

    @Test fun aCanvasTapAtTwoPaneWidthRoutesTheOpenWithoutTogglingConversation() {
        var opened = 0
        var conversations = 0
        val actions = CallUiActions(mute = {}, camera = {}, flip = {}, allowBubble = {}, end = {}, route = {})
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(1f, 1f)) {
                NativeLocalization("en") { BeaconTheme(dark = true) {
                    Box(Modifier.requiredSize(784.dp, 724.dp)) {
                        LiveCallSurface(
                            CallState(active = true, state = "speaking", callId = "wide-call", toolReceipts = receipts),
                            actions, motionEnabled = false, modifier = Modifier.fillMaxSize(),
                            onConversation = { conversations++ },
                            onOpenResult = { opened++ },
                        ) { }
                    }
                } }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("beacon-call-canvas-card:r1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("beacon-call-canvas-card:r1").performClick()
        assertEquals(1, opened)
        assertEquals("a two-pane tap leaves the unread/history toggle alone", 0, conversations)
    }
}
