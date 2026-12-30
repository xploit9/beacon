package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.hermes.android.AppState
import dev.hermes.android.BeaconTheme
import dev.hermes.android.ChatState
import dev.hermes.android.LearningNote
import dev.hermes.android.Message
import dev.hermes.android.NativePhoneSettings
import dev.hermes.android.core.json
import dev.hermes.android.data.NativeSkill
import dev.hermes.android.data.NativeSkillUsage
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.time.Instant
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatB7UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Suppress("UNCHECKED_CAST")
    private fun seedSkills(vm: dev.hermes.android.BeaconViewModel, skills: List<NativeSkill>) {
        val field = NativePhoneSettings::class.java.getDeclaredField("_skills").apply { isAccessible = true }
        (field.get(vm.phoneSettings) as MutableStateFlow<NativeSkillsState>).value = NativeSkillsState(skills = skills)
    }

    private fun setStarterPage(vm: dev.hermes.android.BeaconViewModel, fontScale: Float) {
        val nowSeconds = Instant.now().epochSecond.toDouble()
        seedSkills(vm, (0..7).map { index ->
            NativeSkill("learned-$index", "Learned $index", "ops", enabled = true, provenance = "agent",
                usage = NativeSkillUsage(uses = 2, lastPatchedAt = Instant.now().minusSeconds(60).toString(), createdBy = "agent"))
        })
        vm.storeData("slash:catalog", json("commands" to JSONArray().apply {
            listOf("/plan", "/review", "/refine").forEach { name -> put(json("name" to name, "description" to name, "runs" to true)) }
        }))
        vm.stateFlowNamed<AppState>("_ui").value = AppState(
            origin = "https://chat-b7.synthetic.example", authenticated = true, owner = "synthetic-owner", profile = "default",
            chatProfile = "default", tab = "Chat", sessions = listOf(json("session_id" to "recent-chat", "title" to "Synthetic planning",
                "profile" to "default", "last_active" to nowSeconds, "message_count" to 2)),
        )
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) { Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize()) {
                    Column(Modifier.requiredSize(411.dp, 914.dp)) {
                        Box(Modifier.fillMaxWidth().height(300.dp).clipToBounds()) {
                            FittedStarterPage(
                                maxHeight = 300.dp,
                                header = { Spacer(Modifier.height(180.dp)) },
                                starters = { ChatStarterChips(vm, Modifier.padding(horizontal = 20.dp, vertical = 8.dp)) },
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                        Row(Modifier.fillMaxWidth().height(48.dp).testTag("private-chat-row")) { Text("Private chat") }
                    }
                } } }
            } }
        }
        compose.waitForIdle()
    }

    private fun assertStarterRowsStayWhole(fontScale: Float) = withClientlessVm(compose) { vm ->
        setStarterPage(vm, fontScale)
        val chips = compose.onAllNodes(SemanticsMatcher("is a starter chip") { node ->
            node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("starter-chip:") == true
        }, useUnmergedTree = true).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }
        val privateTop = compose.onNodeWithTag("private-chat-row").fetchSemanticsNode().boundsInRoot.top
        assertTrue("at least one row fits at text size $fontScale", chips.isNotEmpty())
        assertTrue("rows that do not fit are absent at text size $fontScale", chips.size < 9)
        for (chip in chips) {
            assertTrue("a chip starts within the page at text size $fontScale", chip.boundsInRoot.top >= 0f)
            assertTrue("a chip is whole above Private chat at text size $fontScale", chip.boundsInRoot.bottom <= privateTop + 0.5f)
        }
    }

    @Test fun starterChipRowsStayWholeAbovePrivateChatAt411x914() = assertStarterRowsStayWhole(1f)

    @Test fun starterChipRowsStayWholeAtTwiceTextSize() = assertStarterRowsStayWhole(2f)

    @Test fun starterChipsInsertIntoTheComposerWithoutSending() {
        withClientlessVm(compose) { vm ->
            val nowSeconds = Instant.now().epochSecond.toDouble()
            val skill = NativeSkill(
                "triage-inbox", "Synthetic skill", "ops", enabled = true, provenance = "agent",
                usage = NativeSkillUsage(uses = 2, lastPatchedAt = Instant.now().minusSeconds(60).toString(), createdBy = "agent"),
            )
            seedSkills(vm, listOf(skill))
            vm.storeData("slash:catalog", json("commands" to JSONArray().put(json("name" to "/plan", "description" to "Plan", "runs" to true))))
            vm.stateFlowNamed<AppState>("_ui").value = AppState(
                origin = "https://chat-b7.synthetic.example", authenticated = true, owner = "synthetic-owner", profile = "default",
                chatProfile = "default", tab = "Chat", sessions = listOf(json("session_id" to "recent-chat", "title" to "Synthetic planning", "profile" to "default", "last_active" to nowSeconds, "message_count" to 2)),
            )
            vm.stateFlowNamed<TextFieldValue>("_composer").value = TextFieldValue("Draft stays", TextRange(11))
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) { ChatStarterChips(vm) }
                } }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("starter-chip:learned-skill:triage-inbox").assertIsDisplayed().assertTextEquals("Triage Inbox")
                .assertContentDescriptionEquals("Learned by Hermes")
            compose.onNodeWithTag("starter-chip:command:plan").assertIsDisplayed()
            compose.onAllNodesWithContentDescription("Learned by Hermes").assertCountEquals(1)
            compose.onNodeWithTag("starter-chip:last-chat:recent-chat").assertIsDisplayed().assertTextEquals("Synthetic planning")
            compose.onNodeWithTag("starter-chip:learned-skill:triage-inbox").performClick()
            compose.waitForIdle()
            assertEquals(TextFieldValue("/triage-inbox Draft stays", TextRange(25)), vm.composer.value)
            compose.onNodeWithTag("starter-chip:last-chat:recent-chat").performClick()
            compose.waitForIdle()
            assertEquals("the last chat opens; its chip writes nothing", "/triage-inbox Draft stays", vm.composer.value.text)
            assertTrue("a starter only fills the composer", vm.chat.value.messages.isEmpty())
        }
    }

    @Test fun theDustFlightRunsForNineHundredMillisecondsOnlyAtFullMotion() {
        compose.mainClock.autoAdvance = false
        val host = LearnedDustFlightHost().apply {
            headerBounds = Rect(12f, 12f, 60f, 60f)
            drawerBounds = Rect(12f, 64f, 300f, 136f)
            showDrawer = false
        }
        fun flight() = LearnedFlight("learned:full", Rect(40f, 320f, 360f, 440f), host.headerBounds!!)
        host.flight.value = flight()
        var tier by mutableStateOf(MotionTier.Calm)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Surface(Modifier.fillMaxSize()) { LearnedDustFlightLayer(host, tier, Modifier.fillMaxSize()) }
            } }
        }
        compose.mainClock.advanceTimeByFrame()
        assertEquals("Calm stays static", 0, compose.onAllNodesWithTag("learned-flight").fetchSemanticsNodes().size)
        compose.runOnIdle { tier = MotionTier.Still }
        compose.mainClock.advanceTimeByFrame()
        assertEquals("Still stays static", 0, compose.onAllNodesWithTag("learned-flight").fetchSemanticsNodes().size)
        compose.runOnIdle { tier = MotionTier.Full }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("learned-flight").assertExists()
        compose.mainClock.advanceTimeBy(LEARNED_FLIGHT_MILLIS + 32L)
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertTrue("the flight clears at 0.9 s", host.flight.value == null) }
        compose.runOnIdle { host.flight.value = LearnedFlight("learned:second", Rect(40f, 320f, 360f, 440f), host.headerBounds!!) }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("learned-flight").assertExists()
        compose.runOnIdle { tier = MotionTier.Calm }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnIdle { assertTrue("changing to Calm drops the unfinished flight", host.flight.value == null) }
    }

    @Test fun voiceMicUsesTheLatestTouchCallbackAndDisabledSemantics() {
        var step by mutableIntStateOf(0)
        var clicks by mutableIntStateOf(0)
        var enabled by mutableStateOf(true)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Surface(Modifier.fillMaxSize()) {
                    val currentStep = step
                    VoiceNoteMicButton(
                        enabled = enabled, recording = false, transcribing = false,
                        onClick = { clicks += currentStep + 1; step++ }, onHoldStart = { false }, onHoldDrag = { _, _ -> },
                        onHoldEnd = {}, onHoldCancel = {}, modifier = Modifier.testTag("b7-voice-mic"),
                    )
                }
            } }
        }
        compose.assertReadingStops("Composer microphone")
        compose.onNodeWithTag("b7-voice-mic").assertContentDescriptionEquals("Dictate message · Record voice note")
        compose.onNodeWithTag("b7-voice-mic").performTouchInput { click() }
        compose.waitForIdle()
        compose.onNodeWithTag("b7-voice-mic").performTouchInput { click() }
        compose.waitForIdle()
        assertEquals("the gesture uses the latest click lambda", 3, clicks)
        compose.runOnIdle { enabled = false }
        compose.waitForIdle()
        compose.onNodeWithTag("b7-voice-mic").assertIsNotEnabled()
        compose.onNodeWithTag("b7-voice-mic").performTouchInput { click() }
        compose.waitForIdle()
        assertEquals("a disabled mic cannot start dictation", 3, clicks)
    }

    @Test fun aHoldThatIsTakenAwayIsNoRelease() {
        var ended = 0
        var cancelled = 0
        var enabled by mutableStateOf(true)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Surface(Modifier.fillMaxSize()) {
                    VoiceNoteMicButton(
                        enabled = enabled, recording = false, transcribing = false, onClick = {}, onHoldStart = { true }, onHoldDrag = { _, _ -> },
                        onHoldEnd = { ended++ }, onHoldCancel = { cancelled++ }, modifier = Modifier.testTag("b7-voice-mic"),
                    )
                }
            } }
        }
        val mic = compose.onNodeWithTag("b7-voice-mic")
        fun hold() { mic.performTouchInput { down(center) }; compose.mainClock.advanceTimeBy(1_500); compose.waitForIdle() }
        hold(); mic.performTouchInput { up() }; compose.waitForIdle()
        assertEquals("he let go", 1 to 0, ended to cancelled)
        hold(); mic.performTouchInput { cancel() }; compose.waitForIdle()
        assertEquals("Android took the touch", 1 to 1, ended to cancelled)
        hold(); compose.runOnIdle { enabled = false }; compose.waitForIdle()
        assertEquals("the button turned off under his finger", 1 to 2, ended to cancelled)
        mic.performTouchInput { up() }
    }

    @Test fun theLivingMarkStaysStillIdleAndShowsDustForWorkAndCall() {
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Surface(Modifier.fillMaxSize()) {
                    androidx.compose.foundation.layout.Row {
                        BeaconPresenceMark("Beacon", BeaconPresence.Idle, size = 48.dp, description = "Beacon")
                        BeaconPresenceMark("Beacon", BeaconPresence.Thinking, size = 48.dp, description = "Beacon")
                        BeaconPresenceMark("Beacon", BeaconPresence.OnCall, size = 48.dp, description = "Beacon")
                    }
                }
            } }
        }
        compose.waitForIdle()
        assertEquals("idle has no dust; thinking and call do", 2, compose.onAllNodesWithTag("beacon-dust-core").fetchSemanticsNodes().size)
        assertEquals("thinking and call keep their presence rings", 2, compose.onAllNodesWithTag("presence-ring").fetchSemanticsNodes().size)
    }

    @Test fun learnedCardIsNotBuiltAgainAsItMoves() {
        withClientlessVm(compose) { vm ->
            var reads = 0
            val note = LearningNote("a1", "Skill 'a' created", 1_700_000_000_000L, "skill", json("name" to "a", "action" to "create"))
            val notes = object : AbstractList<LearningNote>() {
                override val size = 1
                override fun get(index: Int) = note.also { reads++ }
            }
            var down by mutableIntStateOf(0)
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = true) {
                    androidx.compose.foundation.layout.Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(0, down) }) { LearnedCard(notes, vm, null, live = false) }
                } }
            }
            compose.onNodeWithTag("learned-card:a1").assertIsDisplayed()
            compose.waitForIdle()
            val before = reads
            repeat(10) { step ->
                compose.runOnIdle { down = (step + 1) * 12 }
                compose.waitForIdle()
            }
            assertEquals("reads of the notes over ten scrolled frames", before, reads)
        }
    }

    @Test fun learnedCardStartsCollapsedAndGroupsUpdatesIntoCards() {
        withClientlessVm(compose) { vm ->
            val base = 1_700_000_000_000L
            fun note(id: String, name: String, action: String, offset: Long) =
                LearningNote(id, "Skill '$name' $action", base + offset, "skill", json("name" to name, "action" to action))
            val notes = listOf(
                note("a1", "a", "create", 1), note("b1", "b", "patch", 2), note("a2", "a", "patch", 3),
                note("c1", "c", "patch", 4), note("d1", "d", "patch", 5), note("a3", "a", "patch", 6),
            )
            compose.setContent {
                NativeLocalization("en") { BeaconTheme(dark = true) { LearnedCard(notes, vm, null, live = false) } }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("learned-card:a1").assertIsDisplayed()
            compose.onNodeWithTag("learned-more").assertIsDisplayed()
            compose.onNodeWithTag("learned-row:d1", useUnmergedTree = true).assertDoesNotExist()
            compose.onNodeWithTag("event-face:a1", useUnmergedTree = true).assertTextEquals("New skill · a")
            compose.onNodeWithTag("event-card:a1").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("updated 2 times", substring = false, useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("learned-more").performClick()
            compose.waitForIdle()
            compose.onNodeWithTag("learned-row:d1", useUnmergedTree = true).assertExists()
        }
    }
}
