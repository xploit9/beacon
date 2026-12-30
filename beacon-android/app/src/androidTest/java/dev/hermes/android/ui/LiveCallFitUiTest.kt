package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.CallTranscript
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The live call window fits the phone it runs on: one fixed layout with no scroll of its own, the controls whole at the bottom,
 * the tool window and the presence never over them. Only the caption card and the notice blocks scroll, and only inside themselves.
 * Synthetic call state only; no call, sensor or provider is touched.
 */
@RunWith(AndroidJUnit4::class)
class LiveCallFitUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private data class Screen(val name: String, val width: Int, val height: Int, val fontScale: Float = 1f, val bottomBar: Int = 0, val rtl: Boolean = false,
        /** The window the pane stands in, when the chat, the bar or the keyboard take a part of it. */
        val window: Pair<Int, Int> = width to height, val halfFolded: Boolean = false)

    private var screen by mutableStateOf(Screen("start", 360, 640))
    private var call by mutableStateOf(busyCall())
    private var darkTheme by mutableStateOf(true)
    private var name by mutableStateOf("Beacon")
    private var mutes = 0
    private var ends = 0
    private val actions = CallUiActions(mute = { mutes++ }, camera = {}, flip = {}, allowBubble = {}, end = { ends++ }, route = {})

    /**
     * A call with everything on it: the tool window (its approval outcome, a context notice and the save state are on the state too,
     * to show the call screen draws no line for them), two caption lines.
     */
    private fun busyCall() = CallState(
        active = true, state = "speaking", callId = "fit-busy",
        toolReceipts = listOf(requireNotNull(CallToolReceipt.from(JSONObject()
            .put("request_id", "request-1").put("tool_name", "mcp__gmail__search_messages")
            .put("status", "running").put("approved_by", "chat_yolo")))),
        transcripts = listOf(
            CallTranscript("fit-busy:user:1", "user", "Could you check my inbox and tell me what needs a reply today, and also move my three o'clock to the afternoon?"),
            CallTranscript("fit-busy:assistant:1", "assistant", "Yes. Two messages need a reply and the three o'clock can move to the afternoon. I will check the calendar first, then tell you what I found in each place."),
        ),
        transcriptStatus = "unavailable",
    )

    private fun quietCall() = CallState(active = true, state = "listening", callId = "fit-quiet")

    private fun show(language: String = "en") = compose.setContent {
        val density = LocalDensity.current
        CompositionLocalProvider(
            LocalDensity provides Density(density.density, screen.fontScale),
            androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(screen.window.first.toFloat(), screen.window.second.toFloat()),
            LocalTabletopPosture provides screen.halfFolded,
            LocalLayoutDirection provides if (screen.rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
        ) {
            NativeLocalization(language) { BeaconTheme(dark = darkTheme) { CompositionLocalProvider(LocalAssistantName provides name) {
                // requiredSize: the shape is tested whatever the size of the device window is.
                Box(Modifier.requiredSize(screen.width.dp, screen.height.dp).testTag("fit-screen")) {
                    // The device window's own bars are not part of the simulated screen: the app's Scaffold consumes them before the call
                    // window, so they are consumed here too, and a simulated bottom bar is the only inset.
                    Box(Modifier.fillMaxSize().consumeWindowInsets(WindowInsets.safeDrawing).padding(bottom = screen.bottomBar.dp)) {
                        LiveCallSurface(call, actions, false, Modifier.fillMaxSize(), onConversation = {}) { Box(it) }
                    }
                }
            } } }
        }
    }

    private fun move(next: Screen, state: CallState = call) {
        compose.runOnIdle { screen = next; call = state }
        compose.waitForIdle()
    }

    /** Bounds relative to the test screen, so the check does not depend on where the device window puts it. */
    private fun bounds(tag: String): DpRect {
        val origin = compose.onNodeWithTag("fit-screen").getUnclippedBoundsInRoot()
        val b = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()
        return DpRect(b.left - origin.left, b.top - origin.top, b.right - origin.left, b.bottom - origin.top)
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** A caption clears its own semantics so TalkBack does not read it twice, so its tag lives only in the unmerged tree. */
    private fun captionBounds(tag: String): DpRect {
        val origin = compose.onNodeWithTag("fit-screen").getUnclippedBoundsInRoot()
        val b = compose.onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot()
        return DpRect(b.left - origin.left, b.top - origin.top, b.right - origin.left, b.bottom - origin.top)
    }

    private fun presenceTag() = if (exists("beacon-call-hero")) "beacon-call-hero" else "beacon-voice-presence"

    private fun overlaps(a: DpRect, b: DpRect) =
        a.left.value < b.right.value - .5f && b.left.value < a.right.value - .5f && a.top.value < b.bottom.value - .5f && b.top.value < a.bottom.value - .5f

    private fun assertInside(label: String, tag: String, s: Screen) {
        val b = bounds(tag)
        val bottom = (s.height - s.bottomBar).toFloat()
        assertTrue("$label: $tag is inside the ${s.width} x $bottom dp window: $b",
            b.left.value >= -.6f && b.top.value >= -.6f && b.right.value <= s.width + .6f && b.bottom.value <= bottom + .6f)
    }

    private val scrolls = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)

    private fun assertFits(s: Screen, busy: Boolean) {
        val label = "${s.name} ${s.width}x${s.height}${if (s.fontScale != 1f) " @${s.fontScale}x" else ""}${if (s.rtl) " rtl" else ""}${if (busy) " with tool window" else ""}"
        val presence = presenceTag()
        // The window itself has no vertical scroll: the surface is not scrollable and neither the presence nor the controls sit in a scrolling container.
        compose.onNodeWithTag("beacon-live-call-surface").assert(SemanticsMatcher.keyNotDefined(SemanticsActions.ScrollBy))
            .assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.VerticalScrollAxisRange))
        for (tag in listOf(presence, "beacon-call-dock", "beacon-hang-up", "beacon-mute", "beacon-speaker", "beacon-camera", "beacon-share-screen", "beacon-call-status", "beacon-view-conversation"))
            compose.onNodeWithTag(tag).assert(hasAnyAncestor(scrolls).not())
        // Everything the call shows is whole inside the window, the controls above the bottom bar.
        val shown = mutableListOf(presence, "beacon-call-controls", "beacon-call-dock", "beacon-hang-up", "beacon-mute", "beacon-speaker", "beacon-camera", "beacon-share-screen",
            "beacon-call-status", "beacon-call-timer", "beacon-view-conversation")
        if (busy) shown += listOf("beacon-call-tool-chip", "beacon-live-captions")
        for (tag in shown) assertInside(label, tag, s)
        // Presence, tool window, captions and controls never overlap each other or the header.
        val parts = shown.filter { it in setOf(presence, "beacon-call-tool-chip", "beacon-live-captions", "beacon-call-controls", "beacon-call-status") }
        for (i in parts.indices) for (j in i + 1 until parts.size)
            assertTrue("$label: ${parts[i]} and ${parts[j]} do not overlap: ${bounds(parts[i])} vs ${bounds(parts[j])}", !overlaps(bounds(parts[i]), bounds(parts[j])))
        // The presence is still a presence, not a sliver.
        val hero = bounds(presence)
        assertTrue("$label: the presence keeps some size: $hero", hero.bottom.value - hero.top.value >= 56f && hero.right.value - hero.left.value >= 56f)
        // In portrait the controls sit at the bottom edge.
        if (s.width < s.height) assertTrue("$label: the controls are pinned to the bottom: ${bounds("beacon-call-controls")}",
            (s.height - s.bottomBar) - bounds("beacon-call-controls").bottom.value <= 8.5f)
    }

    private val phones = listOf(
        Screen("small phone", 360, 560),
        Screen("small phone", 360, 640),
        Screen("small phone, large text", 360, 640, fontScale = 1.3f),
        Screen("normal phone", 411, 891),
        Screen("normal phone, large text", 411, 891, fontScale = 1.3f),
        Screen("normal phone with a navigation bar", 411, 891, bottomBar = 48),
        Screen("unfolded", 840, 900),
        Screen("unfolded, large text", 840, 900, fontScale = 1.3f),
        Screen("landscape phone", 800, 360),
        Screen("landscape phone, large text", 915, 412, fontScale = 1.3f),
        Screen("landscape unfolded", 1100, 820),
        Screen("unfolded upright", 740, 900),
        Screen("unfolded sideways", 900, 650),
    )

    @Test fun theCallWindowFitsEveryPhoneWithTheToolWindowShown() {
        show()
        for (s in phones) { move(s, busyCall()); assertFits(s, busy = true) }
    }

    @Test fun aQuietCallFitsEveryPhoneToo() {
        show()
        for (s in phones) { move(s, quietCall()); assertFits(s.copy(name = "${s.name}, quiet"), busy = false) }
    }

    @Test fun theCallWindowFitsInArabicRightToLeft() {
        // Read the catalog first, so the first frame is already Arabic and nothing moves while the checks run.
        (compose.activity.applicationContext as BeaconApplication).readTranslations("ar")
        show("ar")
        for (s in listOf(Screen("small phone", 360, 640), Screen("small phone, large text", 360, 640, fontScale = 1.3f), Screen("normal phone", 411, 891), Screen("phone, double text", 411, 891, fontScale = 2f), Screen("landscape phone", 800, 360)).map { it.copy(rtl = true) }) {
            move(s, busyCall()); assertFits(s, busy = true)
        }
    }

    @Test fun aShortScreenGetsOneRowOfControlsAndATallOneKeepsTwo() {
        show()
        move(Screen("short", 360, 560), busyCall())
        val row = listOf("beacon-camera", "beacon-share-screen", "beacon-mute", "beacon-speaker", "beacon-hang-up").map { bounds(it) }
        assertTrue("one row: ${row.map { it.top }}", row.all { kotlin.math.abs(it.top.value - row.first().top.value) <= 14f })
        assertTrue("the circles stand apart: $row", row.zipWithNext().all { (a, b) -> b.left.value - a.right.value >= 7.5f })
        move(Screen("tall", 411, 891), busyCall())
        assertTrue("two rows: Camera and Share sit above Mute", bounds("beacon-share-screen").bottom.value <= bounds("beacon-mute").top.value)
    }

    /** The two buttons a call cannot do without: whole inside the pane, at least 48 dp, and a touch on each arrives. */
    private fun assertMuteAndEnd(s: Screen, state: String) {
        val label = "${s.name}, $state"
        for (tag in listOf("beacon-mute", "beacon-hang-up")) {
            assertTrue("$label: $tag is drawn", exists(tag))
            assertInside(label, tag, s)
            val b = bounds(tag)
            assertTrue("$label: $tag is at least 48 dp: $b", b.right.value - b.left.value >= 47.5f && b.bottom.value - b.top.value >= 47.5f)
        }
        // A pane wider than this phone hangs over its edge: only its bounds are checked.
        val root = compose.onNodeWithTag("fit-screen").getUnclippedBoundsInRoot()
        if (root.left.value < -.6f || root.top.value < -.6f) return
        val before = mutes to ends
        compose.onNodeWithTag("beacon-mute").performClick(); compose.onNodeWithTag("beacon-hang-up").performClick()
        compose.runOnIdle { assertEquals("$label: a touch on Mute and on End call arrives", before.first + 1 to before.second + 1, mutes to ends) }
    }

    /** Row 492: with the keyboard open beside the chat the owner's call pane is 404 x 206 dp, and neither Mute nor End call was in it. */
    @Test fun muteAndEndCallStayInEveryPaneWhateverStandsBesideThem() {
        show()
        val unfolded = 724 to 784
        val sideways = 800 to 360
        val panes = listOf(
            Screen("unfolded, keyboard open", 404, 206, window = unfolded),
            Screen("unfolded, keyboard closed", 404, 560, window = unfolded),
            Screen("sideways beside the chat", 479, 230, window = sideways),
            Screen("sideways", 640, 330, window = 640 to 360),
            Screen("small split screen", 411, 300),
            Screen("smallest split screen", 360, 220),
            Screen("half-folded", 404, 560, window = unfolded, halfFolded = true),
            Screen("half-folded, keyboard open", 404, 206, window = unfolded, halfFolded = true),
            Screen("upright", 411, 800),
            Screen("almost no height", 404, 72, window = unfolded),
        )
        val states = mapOf("listening" to quietCall(), "connecting" to quietCall().copy(state = "connecting"), "on hold" to quietCall().copy(held = true), "with a tool card" to busyCall())
        for (longName in listOf(false, true)) {
            compose.runOnIdle { name = if (longName) "The assistant of the whole Example household" else "Beacon" }
            for (pane in panes) for (scale in listOf(1f, 2f)) for ((state, now) in states) {
                val s = pane.copy(name = "${pane.name} ${pane.width}x${pane.height} @${scale}x${if (longName) ", long name" else ""}", fontScale = scale)
                move(s, now)
                assertMuteAndEnd(s, state)
            }
        }
    }

    /** The keyboard rises and sinks through every height in between: the two buttons are whole at each of them and stay at the pane's lower edge. */
    @Test fun muteAndEndCallStayWholeWhileTheKeyboardMoves() {
        show()
        for (height in (560 downTo 72 step 8) + (72..560 step 8)) {
            val s = Screen("keyboard on its way", 404, height, window = 724 to 784)
            move(s, busyCall())
            for (tag in listOf("beacon-mute", "beacon-hang-up")) assertInside("at $height dp", tag, s)
            val end = bounds("beacon-hang-up")
            assertTrue("at $height dp End call stays at the lower edge: $end", height - end.bottom.value <= 64f)
        }
    }

    @Test fun scrollingTheCallNeverMovesThePresenceOrTheControls() {
        val s = Screen("small phone", 360, 560)
        show()
        move(s, busyCall())
        val before = listOf(presenceTag(), "beacon-call-dock", "beacon-hang-up", "beacon-call-tool-chip").map { it to bounds(it) }
        // A swipe on the presence, on the caption card and on the controls moves nothing: the window is not a scroll container.
        for (tag in listOf(presenceTag(), "beacon-live-captions", "beacon-call-dock")) {
            compose.onNodeWithTag(tag).performTouchInput { swipeUp() }
            compose.waitForIdle()
            for ((name, was) in before) assertEquals("$name stays put after a swipe on $tag", was, bounds(name))
        }
    }

    @Test fun onlyTheCaptionCardMayScrollAndOnlyWhenItsTextOverflows() {
        show()
        // A short exchange needs no scroll: the card is exactly as tall as its text and the range is empty.
        val short = quietCall().copy(transcripts = listOf(CallTranscript("fit-quiet:user:1", "user", "Hi"), CallTranscript("fit-quiet:assistant:1", "assistant", "Hello")))
        move(Screen("normal phone", 411, 891), short)
        val range = scrollRanges(compose.onNodeWithTag("beacon-live-captions").fetchSemanticsNode())
        assertTrue("the caption card scrolls inside itself", range.isNotEmpty())
        assertTrue("a short exchange fits without scrolling: ${range.map { it.maxValue() }}", range.all { it.maxValue() <= 0f })
    }

    @Test fun fiveCirclesNeedAnEightDpGapInAShortDock() {
        var width by mutableStateOf(303.dp)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            Box(Modifier.requiredSize(width, 210.dp)) { LiveCallDock(quietCall(), actions, false, Modifier.fillMaxSize(), compact = true) }
        } } }
        fun top(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot().top.value
        assertTrue("at 303 dp the camera keeps its own row", kotlin.math.abs(top("beacon-camera") - top("beacon-mute")) > 20f)
        compose.runOnIdle { width = 305.dp }
        assertTrue("at 305 dp all five share one row", kotlin.math.abs(top("beacon-camera") - top("beacon-mute")) < 9f)
    }

    @Test fun theCallScreenCarriesNoExplanatoryLines() {
        show()
        move(Screen("normal phone", 411, 891), busyCall())
        // Not the server's context notice, not the save state of the transcript, not the tool's approval caption.
        for (tag in listOf("beacon-context-notice", "beacon-tool-approval-caption")) compose.onAllNodesWithTag(tag).assertCountEquals(0)
        for (text in listOf("Earlier parts of this conversation were shortened to keep the call going.", "Some of this call wasn't saved to the chat",
            "Saving to the chat", "Saved to the chat", "Approvals skipped in this chat"))
            compose.onAllNodesWithText(text).assertCountEquals(0)
        // The tool and the controls are still there.
        compose.onNodeWithTag("beacon-call-tool-chip").assertExists()
        compose.onNodeWithTag("beacon-hang-up").assertExists()
    }

    @Test fun theToolIsNamedInOnePlaceAndTheHeaderSaysOnlyTheState() {
        show()
        move(Screen("normal phone", 411, 891), busyCall())
        compose.onNodeWithTag("beacon-call-status").assertTextEquals("Speaking")
        compose.onNodeWithTag("beacon-call-tool-status").assertTextEquals("Search messages · Gmail")
        compose.onAllNodesWithText("Search messages · Gmail").assertCountEquals(1)
        compose.onAllNodesWithText("Checking Gmail…").assertCountEquals(0)
    }

    /** The speaker has no output to choose from in a bare call, so it is disabled; it must still be seen on the always-dark call surface in either theme. */
    @Test fun theDisabledSpeakerIsVisibleInTheLightThemeAsInTheDarkOne() {
        show()
        for (dark in listOf(false, true)) {
            compose.runOnIdle { darkTheme = dark }
            move(Screen("normal phone", 411, 891), quietCall())
            compose.onNodeWithTag("beacon-speaker").assertIsNotEnabled()
            val pixels = compose.onNodeWithTag("beacon-speaker").captureToImage().toPixelMap()
            var brightest = 0f
            for (x in 0 until pixels.width) for (y in 0 until pixels.height) brightest = maxOf(brightest, pixels[x, y].luminance())
            assertTrue("the speaker's glyph is light enough to see (dark theme: $dark, brightest pixel $brightest)", brightest > .35f)
            // And the fill is the call surface's own dark control colour, not the theme's near-white disabled fill.
            val corner = pixels[pixels.width / 2, 2]
            assertTrue("the speaker's fill is dark (dark theme: $dark, luminance ${corner.luminance()})", corner.luminance() < .2f)
        }
    }

    /**
     * R2-F26: at Arabic 2x on the unfolded and the phone widths, each control's caption keeps a visible gap from the next caption, so "الكاميرا"
     * and "مشاركة" no longer run together as one word, and every caption stays inside the dock.
     */
    @Test fun arabicCaptionsAtTwiceTheTextStayUnderTheirOwnControl() {
        (compose.activity.applicationContext as BeaconApplication).readTranslations("ar")
        show("ar")
        val pairs = listOf("beacon-camera-caption" to "beacon-share-screen-caption", "beacon-mute-caption" to "beacon-speaker-caption")
        for (s in listOf(Screen("unfolded", 840, 900, fontScale = 2f), Screen("unfolded square", 900, 900, fontScale = 2f),
            Screen("unfolded short", 900, 560, fontScale = 2f), Screen("phone", 411, 891, fontScale = 2f),
            Screen("small phone", 360, 640, fontScale = 2f)).map { it.copy(rtl = true) }) {
            move(s, quietCall())
            val dock = bounds("beacon-call-dock")
            val drawn = pairs.flatMap { listOf(it.first, it.second) }.filter { compose.onAllNodesWithTag(it, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            // One row of circles goes without words when one of them would break.
            if (drawn.isEmpty() && !exists("beacon-call-share-group")) continue
            assertEquals("${s.name}: every caption is drawn", 4, drawn.size)
            for (tag in drawn) {
                val b = captionBounds(tag)
                assertTrue("${s.name}: $tag stays inside the dock: $b vs $dock", b.left.value >= dock.left.value - .6f && b.right.value <= dock.right.value + .6f)
            }
            for ((a, b) in pairs) {
                val left = captionBounds(a); val right = captionBounds(b)
                val gap = if (left.left.value < right.left.value) right.left.value - left.right.value else left.left.value - right.right.value
                assertTrue("${s.name}: $a and $b keep a gap of at least 2 dp, not $gap ($left vs $right)", gap >= 2f)
            }
        }
    }

    private fun scrollRanges(node: SemanticsNode): List<ScrollAxisRange> =
        (if (SemanticsProperties.VerticalScrollAxisRange in node.config) listOf(node.config[SemanticsProperties.VerticalScrollAxisRange]) else emptyList()) +
            node.children.flatMap { scrollRanges(it) }
}
