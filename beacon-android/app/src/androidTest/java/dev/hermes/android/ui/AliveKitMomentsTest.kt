package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.HourglassTop
import androidx.compose.material3.Icon
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.LearningNote
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlinx.coroutines.runBlocking

/**
 * The kit's behaviour on a device (round 3, ideas 317-332): what a row does when it is opened, which rows a stack shows while it is
 * folded, that Failed offers exactly one fix, that Done settles, and that an empty page offers its one action. The drawings
 * themselves are captured by AliveKitShotsTest.
 */
class AliveKitMomentsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun screen(content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                NativeLocalization("en") {
                    androidx.compose.material3.Surface(Modifier.fillMaxSize()) { content() }
                }
            }
        }
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private val waiting = BeaconEvent(
        id = "wait-1", kind = BeaconEventKind.Waiting, detail = "Memory tidy-up", state = BeaconEventState.NeedsYou,
        preview = "Removes two entries the watch added last week.",
        actions = listOf(BeaconEventAction("Apply", {}, testTag = "apply"), BeaconEventAction("Discard", {}, testTag = "discard")),
    )

    /** 317: a row keeps Hermes' own sentence as its description, and a card opens on a tap to show it. */
    @Test
    fun anEventCardOpensOnItsOwnAndShowsWhatHermesSaid() = withClientlessVm(compose) { _ ->
        val spoken = "A background review staged the memory batch for your approval."
        screen {
            BeaconEventCard(waiting.copy(spoken = spoken))
        }
        awaitTag("event-card:wait-1")
        assertTrue("a closed card hides its preview", compose.onAllNodesWithTag("event-preview:wait-1", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("event-card:wait-1").performClick()
        // The card is one clickable node, so its own parts are read from the unmerged tree.
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("event-preview:wait-1", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // Hermes' sentence is inside the opened card, so nothing it said is lost by the two-word face.
        assertTrue(compose.onAllNodesWithText(spoken).fetchSemanticsNodes().isNotEmpty())
    }

    /** 429: the real learned row keeps its short face and opens to Hermes' sentence first, with TalkBack keeping every part. */
    @Test
    fun learnedCardFaceAndExpandedDescriptionKeepHermesFirst() = withClientlessVm(compose) { vm ->
        val base = 1_700_000_000_000L
        val spoken = "Skill 'Daily brief' created."
        val notes = listOf(
            LearningNote("skill-429", spoken, base + 1, "skill", json("action" to "create", "name" to "Daily brief")),
            LearningNote("skill-429-2", "Skill 'Daily brief' patched.", base + 2, "skill",
                json("action" to "patch", "name" to "Daily brief", "old" to "Run at seven", "new" to "Run at eight")),
            LearningNote("skill-429-3", "Skill 'Daily brief' patched again.", base + 3, "skill",
                json("action" to "patch", "name" to "Daily brief", "old" to "Run at eight", "new" to "Run at nine")),
        )
        val waitingSentence = "Memory tidy-up is waiting."
        val waiting = LearningNote("wait-429", waitingSentence, base + 4, "memory",
            json("action" to "staged", "pending_id" to "mem-1", "description" to "Remove 2 old entries"))
        var showSkill by mutableStateOf(true)
        screen {
            if (showSkill) LearnedCard(notes, vm, null, live = false, maxWidth = 560.dp)
            else LearnedCard(listOf(waiting), vm, null, live = false, maxWidth = 560.dp)
        }
        awaitTag("learned-card:skill-429")
        compose.onNodeWithTag("event-face:skill-429", useUnmergedTree = true).assertTextEquals("New skill · Daily brief")
        assertTrue("a closed learned row hides the expanded preview", compose.onAllNodesWithTag("event-preview:skill-429", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("event-card:skill-429").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("event-preview:skill-429", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("event-preview:skill-429", useUnmergedTree = true).onChildren().onFirst().assertTextEquals(spoken)
        val description = compose.onNodeWithTag("event-card:skill-429").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("\n").orEmpty()
        assertTrue("Hermes' sentence leads the TalkBack description", description.startsWith(spoken))
        assertTrue("the face is not dropped", description.contains("New skill · Daily brief"))
        assertTrue("the update preview is not dropped", description.contains("updated 2 times"))

        compose.runOnIdle { showSkill = false }
        awaitTag("learned-card:wait-429")
        compose.onNodeWithTag("event-face:wait-429", useUnmergedTree = true).assertTextEquals("Memory tidy-up")
        compose.onNodeWithTag("event-preview:wait-429", useUnmergedTree = true).onChildren().onFirst().assertTextEquals(waitingSentence)
        compose.onNodeWithTag("learned-apply:wait-429").assertIsDisplayed()
        compose.onNodeWithTag("learned-discard:wait-429").assertIsDisplayed()
        val waitingDescription = compose.onNodeWithTag("event-card:wait-429").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString("\n").orEmpty()
        assertTrue("the waiting sentence leads TalkBack", waitingDescription.startsWith(waitingSentence))
        assertTrue("the waiting face is kept", waitingDescription.contains("Memory tidy-up"))
        assertTrue("the waiting preview is kept", waitingDescription.contains("Remove 2 old entries"))
    }

    /** 322: the still mark is a drawing with no clock in it, so it stands still in every tier and while idle. */
    @Test
    fun theStillMarkIsAStaticDrawing() = withClientlessVm(compose) { _ ->
        screen {
            androidx.compose.foundation.layout.Column {
                BeaconDustMark(48.dp)
                BeaconDustMarkIdle(48.dp)
            }
        }
        awaitTag("dust-mark")
        assertEquals("both still marks are drawn", 2, compose.onAllNodesWithTag("dust-mark").fetchSemanticsNodes().size)
        compose.mainClock.autoAdvance = false
        compose.mainClock.advanceTimeBy(2_000)
        assertEquals("time changes nothing about them", 2, compose.onAllNodesWithTag("dust-mark").fetchSemanticsNodes().size)
        assertFalse(compose.activity.isFinishing)
    }

    /** 322: the Bot Mode header draws the still mark with no bot replying, and swaps to the turning core only while one works. */
    @Test
    fun theBotModeHeaderDrawsTheStillMarkWhenNoBotReplies() = withClientlessVm(compose) { _ ->
        val working = mutableStateOf(false)
        screen { BotModeHeader(working = working.value) }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("bot-mode-header-mark", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals("the resting header draws the still mark", 1, compose.onAllNodesWithTag("dust-mark", useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.runOnIdle { working.value = true }
        compose.waitForIdle()
        assertEquals("a working header draws the turning core", 0, compose.onAllNodesWithTag("dust-mark", useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.onNodeWithTag("bot-mode-header-mark", useUnmergedTree = true).assertExists()
        compose.runOnIdle { working.value = false }
        compose.waitForIdle()
        assertEquals("when the work ends the still mark returns", 1, compose.onAllNodesWithTag("dust-mark", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** 322: the empty Projects page is not busy, so its picture is the still mark. */
    @Test
    fun emptyProjectsDrawTheStillMark() = withClientlessVm(compose) { vm ->
        vm.openSyntheticChat("chat-1", scoped = true)
        vm.storeData("native-projects", json("projects" to JSONArray()))
        vm.appFlow.value = vm.appFlow.value.copy(
            setupWizard = false, setupComplete = true, tab = "Projects", showSessions = false,
        )
        screen { NativeProjectsScreen(vm) }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("projects-screen").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(20_000) { compose.onAllNodesWithText("Your projects").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the empty Projects page draws the still mark", 1, compose.onAllNodesWithTag("dust-mark", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** 322: the missing-plugin picture is decoration, so its dust holds still. */
    @Test
    fun theMissingPluginPictureDrawsTheStillMark() = withClientlessVm(compose) { _ ->
        screen { MissingBeaconPluginState() }
        awaitTag("missing-plugin-illustration")
        assertEquals("the missing-plugin picture draws the still mark", 1, compose.onAllNodesWithTag("dust-mark", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    @androidx.compose.runtime.Composable
    private fun RowMomentProbe(outcome: ToolOutcome) {
        ToolStatusMoment(outcome, "probe") { shown ->
            Icon(
                when (shown) {
                    ToolOutcome.Running -> Icons.Rounded.HourglassTop
                    ToolOutcome.Failed -> Icons.Rounded.Close
                    else -> Icons.Rounded.Check
                },
                shown.name,
                Modifier.size(16.dp).testTag("tool-glyph:${shown.name}"),
            )
        }
    }

    /** 327: Done swaps the old glyph for the new one and plays one ripple, then settles to the check. */
    @Test
    fun doneRowSwapsItsGlyphPlaysOneRippleThenSettles() {
        val outcome = mutableStateOf(ToolOutcome.Running)
        compose.mainClock.autoAdvance = false
        screen { RowMomentProbe(outcome.value) }
        compose.mainClock.advanceTimeBy(64)
        assertEquals("the row starts on its running glyph", 1, compose.onAllNodesWithTag("tool-glyph:Running", useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.runOnIdle { outcome.value = ToolOutcome.Completed }
        compose.mainClock.advanceTimeBy(64)
        val old = compose.onAllNodesWithTag("tool-glyph:Running", useUnmergedTree = true).fetchSemanticsNodes()
        val next = compose.onAllNodesWithTag("tool-glyph:Completed", useUnmergedTree = true).fetchSemanticsNodes()
        assertTrue("the old and new glyphs crossfade", old.isNotEmpty() && next.isNotEmpty())
        compose.mainClock.advanceTimeBy(BeaconMotion.Standard + BeaconMotion.Moment + 200L)
        assertEquals("the old glyph is gone after the moment", 0, compose.onAllNodesWithTag("tool-glyph:Running", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals("the finished glyph is the only one left", 1, compose.onAllNodesWithTag("tool-glyph:Completed", useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.mainClock.advanceTimeBy(3_000)
        assertEquals("nothing replays after the one-shot settles", 1, compose.onAllNodesWithTag("tool-glyph:Completed", useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.mainClock.autoAdvance = true
    }

    /** 327: Failed is a two-word cause and exactly one fix, and the fix runs. */
    @Test
    fun failedShowsTwoWordCauseAndOneFix() {
        var fixed = 0
        screen { BeaconFailed("No connection", fix = "Try again", onFix = { fixed++ }) }
        awaitTag("beacon-failed")
        compose.onNodeWithText("No connection").assertIsDisplayed()
        assertEquals("there is one fix button", 1, compose.onAllNodesWithTag("beacon-failed-fix").fetchSemanticsNodes().size)
        compose.onNodeWithTag("beacon-failed-fix").performClick()
        compose.waitUntil(5_000) { fixed == 1 }
        assertEquals(1, fixed)
    }

    /** 327: Still swaps the glyph in place with no crossfade or ripple clock. */
    @Test
    fun stillSwapsTheRowGlyphWithoutTheMoment() {
        val outcome = mutableStateOf(ToolOutcome.Running)
        compose.mainClock.autoAdvance = false
        screen { MotionTierProvider(false) { RowMomentProbe(outcome.value) } }
        compose.mainClock.advanceTimeBy(32)
        compose.runOnIdle { outcome.value = ToolOutcome.Failed }
        compose.mainClock.advanceTimeBy(32)
        assertEquals("Still removes the old glyph at once", 0, compose.onAllNodesWithTag("tool-glyph:Running", useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals("Still shows only the failed glyph", 1, compose.onAllNodesWithTag("tool-glyph:Failed", useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.mainClock.advanceTimeBy(3_000)
        assertEquals("still only the failed glyph is left", 1, compose.onAllNodesWithTag("tool-glyph:Failed", useUnmergedTree = true).fetchSemanticsNodes().size)
        compose.mainClock.autoAdvance = true
    }

    /** 327: the page Done template plays its moment once, then stays settled. */
    @Test
    fun beaconDoneSettlesAfterItsRipple() {
        compose.mainClock.autoAdvance = false
        screen { BeaconDone("Installed") }
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithTag("beacon-done").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(BeaconMotion.Moment + 64L)
        compose.onNodeWithTag("beacon-done").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(3_000)
        compose.onNodeWithTag("beacon-done").assertIsDisplayed()
        compose.mainClock.autoAdvance = true
    }

    /** 329: a waiting event card wears the amber outline itself, breathes for 1.4 s, then holds and stays on screen. */
    @Test
    fun aWaitingCardBreathesTwiceThenHoldsItsHairline() {
        compose.mainClock.autoAdvance = false
        screen { BeaconEventCard(waiting) }
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithTag("event-card:wait-1").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(NeedsYouBreathMillis)
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithTag("event-card:wait-1").assertIsDisplayed()
        compose.mainClock.autoAdvance = true
    }

    /** 329: the Settings Attention hero plays its short pulse and then holds its state glyph. */
    @Test
    fun theSettingsAttentionHeroSettlesAfterItsPulse() {
        compose.mainClock.autoAdvance = false
        screen { SettingsStatusHero(SettingsStatus.Attention, "Update available", testTag = "hero-attention") }
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithTag("hero-attention-tile").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(NeedsYouBreathMillis)
        compose.mainClock.advanceTimeBy(64)
        compose.onNodeWithTag("hero-attention-tile").assertIsDisplayed()
        compose.mainClock.autoAdvance = true
    }
}
