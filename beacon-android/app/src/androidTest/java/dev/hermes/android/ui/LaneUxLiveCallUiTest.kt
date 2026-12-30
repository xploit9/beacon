package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.hermes.android.BeaconTheme
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallTranscript
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Lane UX in the live call window: the newest caption is shown whole (the card scrolls, so cutting it hid words the owner could reach),
 * an older one is kept to six lines, and the notice for a screen share that is still starting says so in its own words.
 * Synthetic call state only; no call, sensor or provider is touched.
 */
@RunWith(AndroidJUnit4::class)
class LaneUxLiveCallUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val long = (1..60).joinToString(" ") { "word$it" }

    private fun layoutOf(tag: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        return layouts.single()
    }

    private fun showCaptions(call: CallState, compact: Boolean = false) = compose.setContent {
        NativeLocalization("en") { BeaconTheme(dark = true) { Box(Modifier.requiredSize(360.dp, 800.dp)) { LiveCallCaptions(call, compact = compact) } } }
    }

    private fun twoLines() = CallState(active = true, state = "speaking", callId = "caps", transcripts = listOf(
        CallTranscript("caps:user:1", "user", long),
        CallTranscript("caps:assistant:1", "assistant", long),
    ))

    @Test fun theNewestCaptionIsWholeAndAnOlderOneStopsAtSixLines() {
        showCaptions(twoLines())
        val newest = layoutOf("beacon-assistant-caption")
        assertTrue("${newest.lineCount} lines", newest.lineCount > 6)
        assertFalse((0 until newest.lineCount).any { newest.isLineEllipsized(it) })
        val older = layoutOf("beacon-user-caption")
        assertEquals(6, older.lineCount)
        assertTrue(older.isLineEllipsized(5))
    }

    @Test fun inTheCompactCardTheNewestCaptionIsStillWholeAndAnOlderOneStopsAtTwoLines() {
        showCaptions(twoLines(), compact = true)
        val newest = layoutOf("beacon-assistant-caption")
        assertTrue("${newest.lineCount} lines", newest.lineCount > 2)
        assertFalse((0 until newest.lineCount).any { newest.isLineEllipsized(it) })
        val older = layoutOf("beacon-user-caption")
        assertEquals(2, older.lineCount)
        assertTrue(older.isLineEllipsized(1))
    }

    @Test fun aUserCaptionKeepsItsNodeWhenAnOlderLineLeavesTheCompactCard() {
        fun call(lines: List<CallTranscript>) = CallState(active = true, state = "speaking", callId = "caps", transcripts = lines)
        val reply = CallTranscript("caps:assistant:1", "assistant", "First reply.", turnId = "1")
        val older = CallTranscript("caps:user:2", "user", "Older words.", turnId = "2")
        val newer = CallTranscript("caps:user:3", "user", "Newer words.", turnId = "3")
        var state by mutableStateOf(call(listOf(reply, older)))
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) { Box(Modifier.requiredSize(360.dp, 800.dp)) { LiveCallCaptions(state, compact = true) } }
            }
        }
        val before = compose.onNodeWithText("Older words.").fetchSemanticsNode()
        assertEquals(LiveRegionMode.Polite, before.config.getOrNull(SemanticsProperties.LiveRegion))
        assertNull(compose.onNodeWithText("First reply.").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion))
        state = call(listOf(reply, older, newer))
        compose.waitForIdle()
        val after = compose.onNodeWithText("Older words.").fetchSemanticsNode()
        assertEquals("the owner's caption keeps its Compose node", before.id, after.id)
        assertEquals(LiveRegionMode.Polite, after.config.getOrNull(SemanticsProperties.LiveRegion))
    }

    /** Row 284: TalkBack jumps to the captions by heading, and each line is still read by itself. */
    @Test fun theCaptionsHaveAHeadingAndKeepTheirOwnWords() {
        showCaptions(CallState(active = true, state = "speaking", callId = "caps", transcripts = listOf(
            CallTranscript("caps:assistant:1", "assistant", "First reply."), CallTranscript("caps:user:1", "user", "Older words."))))
        compose.onNodeWithText("First reply.").assertIsDisplayed()
        val heading = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasContentDescription("Captions")).fetchSemanticsNode()
        val first = compose.onNodeWithText("First reply.").fetchSemanticsNode()
        assertTrue("the heading comes before the lines", heading.boundsInRoot.top < first.boundsInRoot.top)
        assertEquals(LiveRegionMode.Polite, compose.onNodeWithText("Older words.").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion))
    }

    @Test fun aScreenShareThatIsStillStartingSaysSo() {
        val call = CallState(active = true, state = "listening", callId = "share", screenBusy = true)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.requiredSize(360.dp, 800.dp)) {
                    LiveCallSurface(call, CallUiActions(mute = {}, camera = {}, flip = {}, allowBubble = {}, end = {}, route = {}), false, Modifier, onConversation = {}) { Box(it) }
                }
            } }
        }
        compose.onNodeWithText("Starting screen share…").assertIsDisplayed()
        compose.onNodeWithText("Waiting for screen-sharing consent or first frame…").assertDoesNotExist()
    }
}
