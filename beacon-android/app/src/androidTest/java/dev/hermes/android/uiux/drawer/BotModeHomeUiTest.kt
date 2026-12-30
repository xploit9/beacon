package dev.hermes.android.uiux.drawer

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.data.BotModeBot
import dev.hermes.android.data.BotModePreview
import dev.hermes.android.data.BotModeSpace
import dev.hermes.android.data.NativeBotModeController
import dev.hermes.android.data.NativeBotModeState
import dev.hermes.android.preferences
import dev.hermes.android.ui.NativeBotModeScreen
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.time.OffsetDateTime

/**
 * The Bot Mode home screen on its own: the shared bottom-end create button, the bots with a real status, suggested roles, the next
 * scheduled runs and the shared spaces. The roster and the schedules are set directly, so nothing here talks to Hermes. A large screen draws
 * wider than the device window, so those checks read measured bounds, not what is on screen.
 */
class BotModeHomeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val twoBots = listOf(BotModeBot("default", "Default", "Your main assistant"), BotModeBot("coder", "Coder", "Reviews code"))
    private val oneSpace = listOf(BotModeSpace("room-1", "Review room", listOf("default", "coder"), updatedAt = 1_700_000_000L, last = BotModePreview("coder", "Looks good to me")))

    private fun at(minutes: Long): String = OffsetDateTime.now().plusMinutes(minutes).plusSeconds(30).toString()
    private fun job(id: String, name: String, next: String?, vararg extra: Pair<String, Any?>) =
        json("id" to id, "name" to name, "enabled" to true, "state" to "scheduled", "next_run_at" to next, "prompt" to "Do it", *extra)
    private fun crons(vararg jobs: JSONObject) = json("jobs" to JSONArray(jobs.toList()))

    /** Three real upcoming runs (one for the coder), and every kind the screen must leave out. */
    private val schedules = crons(
        job("plan", "Weekly plan", at(60L * 24 * 9)),
        job("news", "Morning news", at(30)),
        job("review", "Code review", at(60L * 24 * 2), "profile" to "coder"),
        job("later", "Much later", at(60L * 24 * 20)),
        job("paused", "Paused one", at(10), "state" to "paused"),
        job("off", "Switched off", at(10), "enabled" to false),
        job("done", "Finished one", at(10), "state" to "completed"),
        job("callback", "Beacon callback " + "0123456789abcdef".repeat(4), at(10), "script" to "beacon-callback-" + "0123456789abcdef".repeat(4) + ".py"),
        job("never", "No next time", null),
        // The plugin's own jobs, the soonest of all so that listing them would push a real run out: found by their script and marker, not by name.
        job("checkup", "Daily check-in", at(5), "script" to "/home/maya/.hermes/scripts/beacon-checkups.py"),
        job("watch", "Plan the week", at(6), "prompt" to "<!-- BEACON_PROACTIVE_JOB:watch_email --> Look through the connected sources."),
    )
    private val shownRuns = listOf("news", "review", "plan")
    private val leftOut = listOf("later", "paused", "off", "done", "callback", "never", "checkup", "watch")

    @Suppress("UNCHECKED_CAST")
    private fun ui(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as MutableStateFlow<AppState>

    @Suppress("UNCHECKED_CAST")
    private fun data(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("_data").apply { isAccessible = true }.get(vm) as MutableStateFlow<Map<String, JSONObject>>

    @Suppress("UNCHECKED_CAST")
    private fun roster(vm: BeaconViewModel) = NativeBotModeController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(vm.botMode) as MutableStateFlow<NativeBotModeState>

    private fun withHome(
        state: NativeBotModeState = NativeBotModeState(bots = twoBots, spaces = oneSpace), crons: JSONObject? = schedules,
        language: String = "en", rtl: Boolean = false, fontScale: Float = 1f, width: Int = 360, height: Int = 720, block: (BeaconViewModel) -> Unit,
    ) {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val savedPreferences = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            runBlocking {
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = ""
                    it[booleanPreferencesKey("setup_complete")] = true
                    it[booleanPreferencesKey("setup_active")] = false
                }
            }
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                ui(vm).value = AppState(origin = "", tab = "More", morePage = "Bots", connected = false, initialChatReady = true, restoringSession = false, setupComplete = true, botModeEnabled = true)
            }
            compose.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale),
                    androidx.compose.ui.platform.LocalWindowInfo provides dev.hermes.android.ui.testWindowInfo(width.toFloat(), height.toFloat()),
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    NativeLocalization(language) { BeaconTheme { Box(Modifier.requiredSize(width.dp, height.dp).testTag("home-frame")) { NativeBotModeScreen(vm) } } }
                }
            }
            // The screen reads the roster once when it opens (and, with no Hermes behind it, clears it); the roster is set after that.
            compose.waitForIdle()
            compose.runOnIdle {
                // An injected list stands for one Hermes answered, as the controller marks it.
                roster(vm).value = state.copy(loaded = true)
                if (crons != null) data(vm).value = data(vm).value + ("crons" to crons)
            }
            compose.waitForIdle()
            block(vm)
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking { app.preferences.updateData { savedPreferences } }
        }
    }

    /**
     * Bounds relative to the simulated screen, not to the device window: a screen wider or taller than the window is centred in it, so its
     * root coordinates can be negative and a mirrored position would not add up.
     */
    private fun SemanticsNodeInteraction.inFrame(): DpRect {
        val origin = compose.onNodeWithTag("home-frame").getUnclippedBoundsInRoot()
        val b = getUnclippedBoundsInRoot()
        return DpRect(b.left - origin.left, b.top - origin.top, b.right - origin.left, b.bottom - origin.top)
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag).inFrame()

    private fun assertSingleUnclippedLine(text: String) {
        val nodes = compose.onAllNodesWithText(text, useUnmergedTree = true)
        val count = nodes.fetchSemanticsNodes().size
        assertTrue("Expected a label $text", count > 0)
        for (index in 0 until count) {
            val layouts = mutableListOf<TextLayoutResult>()
            nodes[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals("Expected one layout for $text #$index", 1, layouts.size)
            assertEquals("$text #$index wraps", 1, layouts.single().lineCount)
            assertTrue("$text #$index is ellipsized", !layouts.single().isLineEllipsized(0))
        }
    }

    @Test fun theSharedCreateSitsAtTheBottomEndAndOffersNewBotOrNewSpace() = withHome { _ ->
        compose.onNodeWithText("Bot Mode").assertIsDisplayed()
        compose.onNodeWithTag("bot-mode-home-refresh").assertIsDisplayed().assertIsEnabled().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
        val create = compose.onNodeWithTag("bot-mode-create").assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp).assertContentDescriptionContains("Create").inFrame()
        // One create button at the bottom-end of the screen, clear of the header and of the first row.
        assertTrue("Create sits at the bottom-end ($create)", create.right.value >= 360f - 24f && create.bottom.value >= 720f - 24f)
        assertTrue("Create stays inside the screen ($create)", create.left >= 0.dp && create.top >= 0.dp && create.right <= 360.dp && create.bottom <= 720.dp)
        assertTrue("The list begins under the header", bounds("bot-mode-home-refresh").bottom <= bounds("teammate-row:default").top)
        compose.onNodeWithTag("bot-mode-create").performClick()
        compose.onNodeWithTag("bot-mode-new-bot").assertIsDisplayed().assertIsEnabled().assertTextContains("New bot")
        compose.onNodeWithTag("bot-mode-new-chat").assertIsDisplayed().assertIsEnabled().assertTextContains("New space")
    }

    @Test fun theHeaderAndTheSectionsCarryNoSecondNewBotOrNewSpace() = withHome(NativeBotModeState(bots = twoBots)) { _ ->
        // One shared create control; the two actions live in its menu, never on top of the content.
        compose.onAllNodesWithTag("bot-mode-create").assertCountEquals(1)
        compose.onAllNodesWithTag("bot-mode-new-bot").assertCountEquals(0)
        compose.onAllNodesWithTag("bot-mode-new-chat").assertCountEquals(0)
        compose.onAllNodesWithText("New bot").assertCountEquals(0)
        compose.onAllNodesWithText("New space").assertCountEquals(0)
        compose.onNodeWithText("Bots").assertIsDisplayed()
        compose.onNodeWithTag("bot-mode-home-list").performScrollToNode(hasText("No shared spaces yet"))
        compose.onNodeWithText("Shared spaces").assertIsDisplayed()
        compose.onNodeWithText("No shared spaces yet").assertIsDisplayed()
        compose.onAllNodesWithTag("bot-mode-create").assertCountEquals(1)
        // The two creates exist once, in the shared create button's menu.
        compose.onNodeWithTag("bot-mode-create").performClick()
        compose.onAllNodesWithTag("bot-mode-new-bot").assertCountEquals(1)
        compose.onAllNodesWithTag("bot-mode-new-chat").assertCountEquals(1)
        compose.onAllNodesWithText("New bot").assertCountEquals(1)
        compose.onAllNodesWithText("New space").assertCountEquals(1)
        compose.onNodeWithTag("bot-mode-new-bot").performClick()
        compose.onNodeWithTag("new-profile-name").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
    }

    @Test fun newBotOpensTheNewBotFormAndNewSpaceOpensTheSpaceSheet() = withHome { _ ->
        compose.onNodeWithTag("bot-mode-create").performClick()
        compose.onNodeWithTag("bot-mode-new-bot").performClick()
        compose.onNodeWithTag("new-profile-name").assertIsDisplayed()
        // Create waits for a name: nobody asked for a bot called after an example.
        compose.onNodeWithTag("new-profile-create").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onAllNodesWithTag("new-profile-name").assertCountEquals(0)
        compose.onNodeWithTag("bot-mode-create").performClick()
        compose.onNodeWithTag("bot-mode-new-chat").performClick()
        compose.onNodeWithTag("new-chat-sheet").assertIsDisplayed()
        compose.onNodeWithTag("new-chat-bot:coder").assertIsDisplayed()
    }

    @Test fun botRowsShowTheirRoleARealStatusAndAQuickGroupAction() = withHome { vm ->
        compose.onNodeWithTag("teammate-row:coder").assertTextContains("Coder").assertTextContains("Reviews code").assertContentDescriptionContains("In 1 space")
        compose.onNodeWithTag("teammate-row:default").assertTextContains("Your main assistant").assertContentDescriptionContains("In 1 space")
        // The recent-spaces list is cut: a count would be too low, so none is shown.
        compose.runOnIdle { roster(vm).value = roster(vm).value.copy(moreSpaces = true) }
        compose.onAllNodesWithContentDescription("In 1 space", substring = true).assertCountEquals(0)
        compose.runOnIdle { roster(vm).value = roster(vm).value.copy(moreSpaces = false) }
        compose.onNodeWithTag("teammate-space:coder").assertIsDisplayed().assertIsEnabled().assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
            .assertContentDescriptionContains("Start a group with Coder")
        compose.onNodeWithTag("teammate-space:coder").performClick()
        compose.onNodeWithTag("new-chat-sheet").assertIsDisplayed()
        assertEquals(setOf("coder"), roster(vm).value.selectedBots)
    }

    @Test fun aSuggestedRoleOpensNewBotFilledIn() = withHome { _ ->
        compose.onNodeWithTag("bot-mode-home-list").performScrollToNode(hasTestTag("bot-mode-suggested-roles"))
        compose.onNodeWithText("Suggested roles").assertIsDisplayed()
        // Each role is a chip, a full-size target; its role line is on the form it opens.
        compose.onNodeWithTag("bot-mode-suggested-role:planner").assertTextContains("Planner").assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("bot-mode-suggested-role:researcher").assertTextContains("Researcher").performClick()
        // The name is the profile id; the role is the line the bot's row will show. Create is open: the name is valid and free.
        compose.onNodeWithTag("new-profile-name").assertTextContains("researcher")
        compose.onNodeWithTag("new-profile-role").assertTextContains("Finds sources and sums them up.")
        compose.onNodeWithTag("new-profile-create").assertIsEnabled()
    }

    @Test fun suggestedRolesAreCompactChipsSoUpNextAndTheSharedSpacesStayInView() = withHome(height = 800) { _ ->
        // Four rows of a bot's height used to take a third of the screen; chips share a row or two.
        val roles = bounds("bot-mode-suggested-roles")
        assertTrue("The suggested roles are compact (${roles.height})", roles.height.value <= 160f)
        listOf("researcher", "planner", "writer", "inbox-helper").forEach { compose.onNodeWithTag("bot-mode-suggested-role:$it").assertIsDisplayed() }
        // On an ordinary phone the next runs and the first shared space are on the first screen.
        compose.onNodeWithTag("bot-mode-up-next").assertIsDisplayed()
        compose.onNodeWithText("Shared spaces").assertIsDisplayed()
        compose.onNodeWithTag("space-row:room-1").assertIsDisplayed()
    }

    @Test fun suggestedRolesGoOnceTheTeamHasFourBots() {
        val four = listOf("default", "coder", "ops", "docs").map { BotModeBot(it, it.replaceFirstChar(Char::uppercase), "") }
        withHome(NativeBotModeState(bots = four)) { _ -> compose.onAllNodesWithTag("bot-mode-suggested-roles").assertCountEquals(0) }
    }

    @Test fun aRoleThatIsAlreadyABotIsNotSuggestedAgain() = withHome(NativeBotModeState(bots = twoBots + BotModeBot("researcher", "Researcher", "Finds sources"))) { _ ->
        compose.onNodeWithTag("bot-mode-home-list").performScrollToNode(hasTestTag("bot-mode-suggested-roles"))
        compose.onAllNodesWithTag("bot-mode-suggested-role:researcher").assertCountEquals(0)
        compose.onNodeWithTag("bot-mode-suggested-role:planner").assertIsDisplayed()
    }

    @Test fun withoutAnyBotYetTheScreenStillOffersWhereToStart() = withHome(NativeBotModeState(), crons = null) { _ ->
        // Nothing read and nothing loading: the create button stays, the empty state says so, and the suggested roles give the screen a start.
        compose.onNodeWithTag("bot-mode-create").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText("No bots yet").assertIsDisplayed()
        compose.onNodeWithTag("bot-mode-empty-ghost", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("bot-mode-home-list").performScrollToNode(hasTestTag("bot-mode-suggested-roles"))
        compose.onNodeWithTag("bot-mode-suggested-role:researcher").assertIsDisplayed()
    }

    @Test fun upNextListsOnlyTheRealScheduledRunsSoonestFirstWithTheirBot() = withHome(height = 2000) { _ ->
        compose.onNodeWithText("Up next").assertExists()
        // Three runs, none of the paused, switched off, finished, callback, timeless or too-distant jobs.
        shownRuns.forEach { compose.onAllNodesWithTag("up-next:$it").assertCountEquals(1) }
        leftOut.forEach { compose.onAllNodesWithTag("up-next:$it").assertCountEquals(0) }
        compose.onAllNodesWithText("Paused one").assertCountEquals(0)
        compose.onAllNodesWithText("Finished one").assertCountEquals(0)
        compose.onAllNodesWithText("Much later").assertCountEquals(0)
        compose.onAllNodesWithText("Beacon callback", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Daily check-in").assertCountEquals(0)
        compose.onAllNodesWithText("Plan the week").assertCountEquals(0)
        // Soonest first: the job name, the bot it belongs to (the coder's own, else the profile the list was read for) and the time in the phone's clock.
        compose.onNodeWithTag("up-next:news").assertTextContains("Morning news").assertTextContains("Default").assertTextContains("min", substring = true)
        compose.onNodeWithTag("up-next:review").assertTextContains("Code review").assertTextContains("Coder")
        compose.onNodeWithTag("up-next:plan").assertTextContains("Weekly plan").assertTextContains("Default")
        val tops = shownRuns.map { bounds("up-next:$it").top.value }
        assertEquals(tops.sorted(), tops)
        assertTrue("Up next sits between the team and the shared spaces", bounds("teammate-row:coder").bottom <= bounds("bot-mode-up-next").top && bounds("bot-mode-up-next").bottom <= bounds("space-row:room-1").top)
        shownRuns.forEach { compose.onNodeWithTag("up-next:$it").assertHeightIsAtLeast(48.dp) }
    }

    /** The single time travels with the bot's name, leaving the title the available row width. */
    @Test fun aLongScheduleNameKeepsTheWidthAndOneTime() = withHome(
        crons = crons(job("long", "Review the quarterly planning documents with the whole team", at(30))),
    ) { _ ->
        fun part(text: String) = compose.onNode(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("up-next:long")), useUnmergedTree = true).inFrame()
        val row = bounds("up-next:long")
        val title = part("Review the quarterly")
        val bot = part("Default")
        val time = part("min")
        // Row 365: the clock time stands in front, once.
        val clock = part(":")
        assertTrue("The clock is in front of the title ($clock, $title)", clock.right <= title.left)
        compose.onNodeWithTag("up-next:long-status", useUnmergedTree = true).assertExists()
        assertTrue("The title has the whole width ($title, $row)", title.right >= row.right - 13.dp)
        // The bot's name and the title are one column after the spine and the avatar, so they share an edge.
        assertEquals("The bot name sits under the title", title.left.value, bot.left.value, 1f)
        // The words that say how far off the run is share the bot's line, clear of the clock column, so nothing is cut.
        assertTrue("The time is inside the row ($time, $row)", time.left >= row.left && time.right <= row.right)
        assertTrue("The time shares the bot's line ($bot, $time)", time.top < bot.bottom && bot.top < time.bottom)
    }

    @Test fun aTapOnAnUpNextRowOpensSchedules() = withHome { vm ->
        shownRuns.forEach { compose.onNodeWithTag("up-next:$it").assertHasClickAction() }
        assertEquals("More", ui(vm).value.tab)
        compose.onNodeWithTag("up-next:news").performClick()
        compose.waitUntil(5_000) { ui(vm).value.tab == "Tasks" }
        assertEquals("Tasks", ui(vm).value.tab)
    }

    @Test fun aGroupRowsNamesLineUpWithTheBotRowsAndMoreThanTwoBotsShowAPlusCount() = withHome(
        NativeBotModeState(bots = twoBots + BotModeBot("ops", "Ops", ""), spaces = oneSpace + BotModeSpace("room-2", "All hands", listOf("default", "coder", "ops"), updatedAt = 1_700_000_100L)),
        // Tall enough that the list composes the shared spaces under the bots, the starters and Up next.
        height = 2000,
    ) { _ ->
        fun name(row: String, text: String) = compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag(row)), useUnmergedTree = true).inFrame()
        val bot = name("teammate-row:default", "Default")
        val twoBotSpace = name("space-row:room-1", "Review room")
        val threeBotSpace = name("space-row:room-2", "All hands")
        assertEquals("A group row's name starts where a bot row's does", bot.left.value, twoBotSpace.left.value, 1f)
        assertEquals(bot.left.value, threeBotSpace.left.value, 1f)
        // Three bots do not run into the name: the first avatar and "+2" fill the same two places two avatars do.
        compose.onAllNodesWithText("+2", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun upNextIsHiddenWithNothingScheduledOrNoSchedulesToRead() = withHome(crons = null) { vm ->
        val unavailable = json("jobs" to JSONArray(), "cron_unavailable" to true)
        val failed = json("jobs" to JSONArray(listOf(job("news", "Morning news", at(30)))), "_error" to "offline")
        val onlyLeftOut = crons(job("paused", "Paused one", at(10), "state" to "paused"), job("never", "No next time", null))
        // Schedules not loaded yet, then each way of having none to show: no section, no heading, and the rest of the screen as it was.
        fun assertHidden(why: String) {
            compose.onAllNodesWithTag("bot-mode-up-next").assertCountEquals(0)
            compose.onAllNodesWithText("Up next").assertCountEquals(0)
            compose.onAllNodesWithTag("teammate-row:default").assertCountEquals(1)
            assertTrue("The spaces are shown for $why", compose.onAllNodesWithTag("space-row:room-1").fetchSemanticsNodes().isNotEmpty())
        }
        assertHidden("schedules not loaded")
        for ((why, schedule) in listOf("an empty list" to crons(), "schedules unavailable" to unavailable, "nothing upcoming" to onlyLeftOut)) {
            compose.runOnIdle { data(vm).value = data(vm).value + ("crons" to schedule) }
            assertHidden(why)
        }
        // Row 370: a read that failed keeps the runs saved before it.
        compose.runOnIdle { data(vm).value = data(vm).value + ("crons" to failed) }
        compose.onNodeWithTag("bot-mode-home-list").performScrollToNode(hasTestTag("bot-mode-up-next"))
        compose.onNodeWithTag("up-next:news").assertTextContains("Morning news")
        // And it appears as soon as a real run is loaded, and goes again when the list empties.
        compose.runOnIdle { data(vm).value = data(vm).value + ("crons" to schedules) }
        compose.onNodeWithTag("bot-mode-home-list").performScrollToNode(hasTestTag("bot-mode-up-next"))
        compose.onNodeWithTag("up-next:news").assertTextContains("Morning news")
        compose.runOnIdle { data(vm).value = data(vm).value + ("crons" to crons()) }
        assertHidden("the list emptied")
    }

    @Test fun atLargeTextTheCreateButtonAndEveryLabelStayOnOneLine() = withHome(fontScale = 1.3f, height = 2400) { _ ->
        val create = compose.onNodeWithTag("bot-mode-create").assertExists().assertIsEnabled().assertHeightIsAtLeast(48.dp).assertContentDescriptionContains("Create").inFrame()
        assertTrue("Create sits at the bottom-end ($create)", create.right.value >= 360f - 24f && create.bottom.value >= 2400f - 24f)
        assertTrue("Create stays inside the screen ($create)", create.left >= 0.dp && create.top >= 0.dp && create.right <= 360.dp && create.bottom <= 2400.dp)
        listOf("Researcher", "Planner", "Writer", "Inbox helper", "Morning news").forEach(::assertSingleUnclippedLine)
        listOf("default", "coder").forEach { compose.onNodeWithTag("teammate-space:$it").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp) }
        shownRuns.forEach { compose.onNodeWithTag("up-next:$it").assertHeightIsAtLeast(48.dp) }
        // Nothing runs under a neighbour: the sections follow each other.
        val rows = listOf("teammate-row:default", "teammate-row:coder", "bot-mode-suggested-roles", "bot-mode-up-next", "space-row:room-1").map { bounds(it) }
        rows.zipWithNext().forEach { (above, below) -> assertTrue("Rows overlap ($above, $below)", above.bottom <= below.top + 0.5.dp) }
    }

    @Test fun arabicPutsTheNamesOnTheStartSideAndTimeOnTheSameLine() = withHome(
        NativeBotModeState(bots = listOf(BotModeBot("default", "\u0627\u0644\u0627\u0641\u062a\u0631\u0627\u0636\u064a", "")), spaces = oneSpace),
        crons = crons(job("news", "\u0627\u0644\u0623\u062e\u0628\u0627\u0631 \u0627\u0644\u0635\u0628\u0627\u062d\u064a\u0629", at(30))),
        language = "ar", rtl = true, height = 2000,
    ) { _ ->
        compose.waitUntil(5_000) { compose.onAllNodesWithText("\u0627\u0644\u062a\u0627\u0644\u064a").fetchSemanticsNodes().isNotEmpty() }
        fun part(text: String) = compose.onNode(hasText(text, substring = true) and hasAnyAncestor(hasTestTag("up-next:news")), useUnmergedTree = true).inFrame()
        val row = bounds("up-next:news")
        val title = part("\u0627\u0644\u0623\u062e\u0628\u0627\u0631")
        val bot = part("\u0627\u0644\u0627\u0641\u062a\u0631\u0627\u0636\u064a")
        // "In" rather than the count: the run is about 30 minutes away and the count moves while the test runs.
        val time = part("بعد")
        // Both names begin at the same edge of their column in right-to-left layout.
        assertEquals("The names start at the same edge ($title, $bot)", title.right.value, bot.right.value, 1f)
        assertTrue("The names are inside the row ($title, $row)", title.right <= row.right)
        // The words that say how far off the run is share the bot's line, clear of the clock column.
        assertTrue("The time shares the bot's line ($bot, $time)", time.top < bot.bottom && bot.top < time.bottom)
    }

    @Test fun arabicRunsRightToLeftWithOneCreateAtTheBottomEndAndLocalisedActions() = withHome(language = "ar", rtl = true, height = 2000) { _ ->
        compose.waitUntil(5_000) { compose.onAllNodesWithContentDescription("إنشاء").fetchSemanticsNodes().isNotEmpty() }
        val create = compose.onNodeWithTag("bot-mode-create").assertContentDescriptionContains("إنشاء").inFrame()
        // The start is the right and the end is the left: in RTL the bottom-end sits at the bottom-left.
        assertTrue("Create sits at the bottom-left ($create)", create.left.value <= 24f)
        assertTrue("Create sits at the bottom ($create)", create.bottom.value >= 2000f - 24f)
        assertTrue("Create stays inside the screen ($create)", create.left >= 0.dp && create.top >= 0.dp && create.right <= 360.dp && create.bottom <= 2000.dp)
        compose.onNodeWithTag("bot-mode-create").performClick()
        compose.onNodeWithTag("bot-mode-new-bot").assertTextContains("روبوت جديد")
        compose.onNodeWithTag("bot-mode-new-chat").assertTextContains("مساحة جديدة")
        // The end is the left: the quick action sits left of the row, whose avatar is at its right.
        val row = bounds("teammate-row:default")
        val quick = bounds("teammate-space:default")
        assertTrue("The quick action is at the left end ($quick, $row)", quick.right <= row.left + 0.5.dp)
        compose.onNodeWithText("التالي").assertExists()
        compose.onNodeWithTag("up-next:news").assertTextContains("Morning news")
    }

    @Test fun aWideScreenSetsTheTeamBesideWhatItDoesWithOneBottomEndCreate() = withHome(width = 1000, height = 720) { _ ->
        val team = bounds("bot-mode-home-team")
        val activity = bounds("bot-mode-home-activity")
        val create = bounds("bot-mode-create")
        assertTrue("The team is the left list ($team, $activity)", team.right <= activity.left + 0.5.dp)
        assertEquals(team.width.value, activity.width.value, 1f)
        assertTrue("Create sits at the bottom-end of the wide screen ($create)", create.right.value >= 1000f - 24f && create.bottom.value >= 720f - 24f)
        assertTrue("Create stays inside the wide screen ($create)", create.left >= 0.dp && create.top >= 0.dp && create.right <= 1000.dp && create.bottom <= 720.dp)
        // Bots and suggested roles on the left; the next runs and the shared spaces on the right.
        assertTrue("A bot is in the left list", bounds("teammate-row:default").right <= activity.left + 0.5.dp)
        assertTrue("Up next is in the right list", bounds("up-next:news").left >= activity.left - 0.5.dp)
        assertTrue("A space is in the right list", bounds("space-row:room-1").left >= activity.left - 0.5.dp)
        assertTrue("The bot action stays inside its column", bounds("teammate-space:default").right <= team.right + 0.5.dp)
        assertTrue("The columns have a gutter", activity.left >= team.right + 15.dp)
        compose.onAllNodesWithTag("bot-mode-home-list").assertCountEquals(0)
    }

    @Test fun aVeryWideScreenKeepsTheRowsAtAReadableWidth() = withHome(width = 1600, height = 720) { _ ->
        val team = bounds("bot-mode-home-team")
        val activity = bounds("bot-mode-home-activity")
        assertTrue("A list is not stretched across the screen ($team, $activity)", team.width.value <= 561f && activity.width.value <= 561f)
        // The two lists are centred as one block.
        assertEquals(team.left.value, 1600f - activity.right.value, 1f)
        assertTrue("The team stays left of the rest", team.right <= activity.left + 0.5.dp)
    }

    @Test fun aNarrowScreenKeepsOneColumn() = withHome(width = 600, height = 2400) { _ ->
        val team = bounds("teammate-row:default")
        val space = bounds("space-row:room-1")
        assertEquals(team.left.value, space.left.value, 0.5f)
        assertTrue("The spaces follow the team ($team, $space)", team.bottom <= space.top)
        compose.onAllNodesWithTag("bot-mode-home-team").assertCountEquals(0)
    }

    @Test fun largeTextOnABigScreenKeepsTwoColumns() = withHome(width = 1000, height = 2400, fontScale = 1.3f) { _ ->
        val team = bounds("bot-mode-home-team")
        val activity = bounds("bot-mode-home-activity")
        assertTrue("The team is left of activity ($team, $activity)", team.right <= activity.left + 0.5.dp)
        val create = bounds("bot-mode-create")
        assertTrue("Create sits at the bottom-end at large text ($create)", create.right.value >= 1000f - 24f && create.bottom.value >= 2400f - 24f)
        assertTrue("Create stays inside the big screen ($create)", create.left >= 0.dp && create.top >= 0.dp && create.right <= 1000.dp && create.bottom <= 2400.dp)
    }

    private fun captureOwnerHome(width: Int, height: Int, fontScale: Float) = withHome(width = width, height = height, fontScale = fontScale) { _ ->
        val team = bounds("bot-mode-home-team")
        val activity = bounds("bot-mode-home-activity")
        assertTrue("The team is beside activity ($team, $activity)", team.right <= activity.left + 0.5.dp)
        compose.onNodeWithTag("teammate-row:default").assertExists()
        compose.onNodeWithTag("up-next:news").assertExists()
        assertTrue("The bot action stays inside its column", bounds("teammate-space:default").right <= team.right + 0.5.dp)
        assertTrue("The columns have a gutter", activity.left >= team.right + 15.dp)
        val create = bounds("bot-mode-create")
        assertTrue("Create sits at the bottom-end ($create)", create.right.value >= width - 24f && create.bottom.value >= height - 24f)
        assertTrue("Create stays inside the screen ($create)", create.left >= 0.dp && create.top >= 0.dp && create.right <= width.dp && create.bottom <= height.dp)
        listOf("Default", "Coder", "Morning news", "Code review", "Weekly plan", "Review room").forEach(::assertSingleUnclippedLine)
        val textNodes = compose.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult), useUnmergedTree = true)
        repeat(textNodes.fetchSemanticsNodes().size) { index ->
            val layouts = mutableListOf<TextLayoutResult>()
            textNodes[index].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            layouts.forEach { layout -> assertTrue("Text #$index is ellipsized", (0 until layout.lineCount).none(layout::isLineEllipsized)) }
        }
        compose.waitForIdle()
        val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val folder = requireNotNull(compose.activity.getExternalFilesDir("layout-s3-filled"))
        java.io.File(folder, "bot-mode-$width-${if (fontScale > 1f) "large" else "normal"}.png").outputStream().use {
            check(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        image.recycle()
    }

    @Test fun populatedOwnerUprightAtLargeText() = captureOwnerHome(724, 784, 1.3f)
    @Test fun populatedOwnerSidewaysAtLargeText() = captureOwnerHome(784, 724, 1.3f)
    @Test fun populatedOwnerUprightAtNormalText() = captureOwnerHome(724, 784, 1f)
    @Test fun populatedOwnerSidewaysAtNormalText() = captureOwnerHome(784, 724, 1f)
}
