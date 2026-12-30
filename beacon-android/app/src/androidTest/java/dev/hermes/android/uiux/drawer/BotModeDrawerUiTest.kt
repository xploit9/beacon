package dev.hermes.android.uiux.drawer

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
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
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.data.BotModeBot
import dev.hermes.android.data.BotModeMember
import dev.hermes.android.data.BotModePreview
import dev.hermes.android.data.BotModeSpace
import dev.hermes.android.data.NativeBotModeController
import dev.hermes.android.data.NativeBotModeState
import dev.hermes.android.preferences
import dev.hermes.android.ui.NativeBotModeSidebar
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.SidebarNavigation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * The Bot Mode drawer on its own: New bot and New space at the top, five tiles in one row (Kanban swaps for Memory), and the bots with a real status.
 * Suggested roles live on Bot Mode home (BotModeHomeUiTest), not in this drawer. The roster is set directly, so nothing here talks to Hermes.
 * Leaving by the switch is in NativeExperienceUiTest, where a Hermes fixture answers the toggle.
 */
class BotModeDrawerUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val tiles = listOf("vault", "schedules", "bots", "memory", "settings")
    private val twoBots = listOf(BotModeBot("default", "Default", "Your main assistant"), BotModeBot("coder", "Coder", "Reviews code"))
    private val oneSpace = listOf(BotModeSpace("room-1", "Review room", listOf("default", "coder"), updatedAt = 1_700_000_000L, last = BotModePreview("coder", "Looks good to me")))

    @Suppress("UNCHECKED_CAST")
    private fun ui(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(vm) as MutableStateFlow<AppState>

    @Suppress("UNCHECKED_CAST")
    private fun roster(vm: BeaconViewModel) = NativeBotModeController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(vm.botMode) as MutableStateFlow<NativeBotModeState>

    @Suppress("UNCHECKED_CAST")
    private fun chat(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("_chat").apply { isAccessible = true }.get(vm) as MutableStateFlow<ChatState>

    /** The header's mark node: the still mark tags itself dust-mark inside the header, while the turning core does not. */
    private fun headerIsStill(): Boolean =
        compose.onAllNodes(hasTestTag("dust-mark") and hasAnyAncestor(hasTestTag("bot-mode-header")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun withDrawer(
        state: NativeBotModeState = NativeBotModeState(bots = twoBots, spaces = oneSpace),
        language: String = "en", rtl: Boolean = false, fontScale: Float = 1f, width: Int = 340, block: (BeaconViewModel) -> Unit,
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
                ui(vm).value = AppState(origin = "", tab = "More", morePage = "Bots", tasksTab = "Schedules", connected = false, initialChatReady = true, restoringSession = false, setupComplete = true, botModeEnabled = true)
            }
            compose.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(
                    LocalDensity provides Density(density.density, fontScale),
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    NativeLocalization(language) { BeaconTheme {
                        Box(Modifier.requiredSize(width.dp, 720.dp)) { NativeBotModeSidebar(vm, Modifier.fillMaxSize(), beforeRoster = { SidebarNavigation(vm) }) }
                    } }
                }
            }
            // The sidebar reads the roster once when it opens (and, with no Hermes behind it, clears it); the roster is set after that.
            compose.waitForIdle()
            // An injected list stands for one Hermes answered, as the controller marks it.
            compose.runOnIdle { roster(vm).value = state.copy(loaded = true) }
            compose.waitForIdle()
            block(vm)
        } finally {
            compose.runOnUiThread { store.clear() }
            runBlocking { app.preferences.updateData { savedPreferences } }
        }
    }

    private fun bounds(tag: String) = compose.onNodeWithTag(tag).getUnclippedBoundsInRoot()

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

    @Test fun newBotAndNewSpaceLeadTheDrawerAndTheFiveTilesStay() = withDrawer(width = 360) { _ ->
        val newBot = compose.onNodeWithTag("bot-mode-sidebar-new-bot").assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp).assertTextContains("New bot").getUnclippedBoundsInRoot()
        val newSpace = compose.onNodeWithTag("bot-mode-sidebar-new-chat").assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp).assertTextContains("New space").getUnclippedBoundsInRoot()
        // Side by side where the words fit, as New chat and New thread stand; New bot first, one size; both above the first bot.
        assertTrue("New space is beside New bot ($newBot, $newSpace)", newBot.right <= newSpace.left)
        assertEquals(newBot.top.value, newSpace.top.value, 0.5f)
        assertEquals(newBot.width.value, newSpace.width.value, 1f)
        assertTrue("The buttons sit above the bots", newSpace.bottom <= bounds("bot-row-default").top)
        // The same tiles as the normal drawer, under the buttons.
        tiles.forEach { compose.onNodeWithTag("navigation-$it").assertExists() }
        compose.onNodeWithTag("navigation-vault").assertIsEnabled().assertTextContains("Vault").assertHeightIsAtLeast(48.dp)
        // Bot Mode keeps five slots: Memory takes Kanban's, and Schedules stays shared with Tasks.
        compose.onNodeWithTag("navigation-schedules").assertTextContains("Schedules")
        compose.onNodeWithTag("navigation-bots").assertTextContains("Bots")
        compose.onNodeWithTag("navigation-memory").assertIsEnabled().assertTextContains("Memory").assertHeightIsAtLeast(48.dp)
        compose.onAllNodesWithTag("navigation-kanban").assertCountEquals(0)
        compose.onAllNodesWithTag("navigation-more").assertCountEquals(0)
        assertTrue("The tiles sit under the buttons", bounds("navigation-vault").top >= newSpace.bottom)
        // One layout in both modes: a profile does not switch here, so the Bot Mode header takes the pill's place, and New bot and New space take the chat buttons' place.
        compose.onAllNodesWithTag("navigation-profile").assertCountEquals(0)
        compose.onNodeWithTag("bot-mode-header").assertIsDisplayed().assertTextContains("Bot Mode").assertHasNoClickAction()
        assertTrue("The header is above the buttons", bounds("drawer-header-slot").bottom <= newBot.top)
        listOf("navigation-new-chat", "navigation-new-thread").forEach { compose.onAllNodesWithTag(it).assertCountEquals(0) }
        compose.onNodeWithTag("navigation-bots").assertIsSelected().assertHeightIsAtLeast(48.dp)
    }

    @Test fun theRosterHeadersNoLongerCarryNewBotOrNewSpace() = withDrawer { _ ->
        compose.onAllNodesWithTag("bot-mode-sidebar-new-bot").assertCountEquals(1)
        compose.onAllNodesWithTag("bot-mode-sidebar-new-chat").assertCountEquals(1)
        compose.onAllNodesWithText("New bot").assertCountEquals(1)
        compose.onAllNodesWithText("New space").assertCountEquals(1)
        // "Bots" is the tile and the roster's own heading.
        compose.onAllNodesWithText("Bots").assertCountEquals(2)
        compose.onNodeWithText("Shared spaces").assertIsDisplayed()
    }

    @Test fun newBotOpensTheNewBotFormAndNewSpaceOpensTheSpaceSheet() = withDrawer { _ ->
        compose.onNodeWithTag("bot-mode-sidebar-new-bot").performClick()
        compose.onNodeWithTag("new-profile-name").assertIsDisplayed()
        compose.onNodeWithTag("new-profile-create").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").performClick()
        compose.onAllNodesWithTag("new-profile-name").assertCountEquals(0)
        compose.onNodeWithTag("bot-mode-sidebar-new-chat").performClick()
        compose.onNodeWithTag("new-chat-sheet").assertIsDisplayed()
        compose.onNodeWithTag("new-chat-bot:coder").assertIsDisplayed()
    }

    @Test fun botRowsShowTheirRoleAndARealStatus() = withDrawer(
        NativeBotModeState(bots = twoBots, spaces = oneSpace, roster = listOf(BotModeMember("m-coder", "coder", "coder")), typing = listOf("m-coder")),
    ) { vm ->
        // Row 370: the coder is typing in the open space (a live ring named for TalkBack), and both bots count the one space they share.
        compose.onNodeWithTag("bot-row-coder").assertTextContains("Reviews code").assertContentDescriptionContains("Typing…")
        compose.onNodeWithTag("bot-row-default").assertTextContains("Your main assistant").assertContentDescriptionContains("In 1 space")
        compose.runOnIdle { roster(vm).value = roster(vm).value.copy(typing = emptyList()) }
        compose.onNodeWithTag("bot-row-coder").assertContentDescriptionContains("In 1 space")
        compose.onAllNodesWithContentDescription("Typing…", substring = true).assertCountEquals(0)
        // The recent-spaces list is cut: a count would be too low, so none is shown.
        compose.runOnIdle { roster(vm).value = roster(vm).value.copy(moreSpaces = true) }
        compose.onNodeWithTag("bot-row-default").assertTextContains("Your main assistant")
        compose.onAllNodesWithContentDescription("In 1 space", substring = true).assertCountEquals(0)
    }

    @Test fun aSpaceRowShowsItsNameMembersAndNewestLine() = withDrawer { _ ->
        compose.onNodeWithTag("bot-space-room-1").assertTextContains("Review room").assertTextContains("coder: Looks good to me")
        compose.onNodeWithTag("bot-space-room-1").assertHeightIsAtLeast(48.dp)
        // The row merges its children for TalkBack; the avatars are inside it.
        compose.onAllNodesWithTag("group-avatars", useUnmergedTree = true).assertCountEquals(1)
    }

    @Test fun theDrawerHasNoSuggestedRolesAndNoRecentSpacesLine() = withDrawer { _ ->
        // Row 40: suggested roles belong on Bot Mode home (BotModeHomeUiTest covers them there),
        // not in the drawer. The drawer has no "Recent spaces" line either.
        compose.onAllNodesWithTag("bot-mode-suggested-roles").assertCountEquals(0)
        compose.onAllNodesWithText("Suggested roles").assertCountEquals(0)
        listOf("researcher", "planner", "writer", "inbox-helper").forEach {
            compose.onAllNodesWithTag("bot-mode-suggested-role:$it").assertCountEquals(0)
        }
        compose.onAllNodesWithText("Recent spaces").assertCountEquals(0)
        // The per-bot role line under each bot's name stays.
        compose.onNodeWithTag("bot-row-default").assertTextContains("Your main assistant")
        compose.onNodeWithTag("bot-row-coder").assertTextContains("Reviews code")
    }

    @Test fun theHeaderIsBeaconsMarkAndTheWordsBotModeAndIsATitleNotAButton() = withDrawer { _ ->
        val header = compose.onNodeWithTag("bot-mode-header").assertIsDisplayed().assertHasNoClickAction().assertHeightIsAtLeast(56.dp)
        header.assertTextContains("Bot Mode")
        // Beacon's dust mark stands beside the words; the bots' own avatars are in the list below, not in the header, and nothing here switches a profile.
        compose.onNodeWithTag("bot-mode-header-mark", useUnmergedTree = true).assertExists()
        compose.onAllNodes(hasTestTag("group-avatars") and hasAnyAncestor(hasTestTag("bot-mode-header")), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithTag("navigation-profile-menu").assertCountEquals(0)
    }

    @Test fun anEmptyRosterKeepsTheSameHeader() = withDrawer(NativeBotModeState()) { _ ->
        compose.onNodeWithTag("bot-mode-header").assertIsDisplayed().assertTextContains("Bot Mode")
        compose.onNodeWithTag("bot-mode-header-mark", useUnmergedTree = true).assertExists()
    }

    /** 322: the header's core means a bot is replying now, in the open shared space or the open Bot Chat, and holds still otherwise. */
    @Test fun theHeaderCoreTurnsOnlyWhileABotReplies() = withDrawer { vm ->
        compose.waitForIdle()
        assertTrue("Bot Mode's home drawer shows the still mark", headerIsStill())
        // The bots are discussing in the open shared space: the core turns; when they stop, the still mark returns.
        compose.runOnIdle { roster(vm).value = roster(vm).value.copy(selectedSpace = "room-1", working = true) }
        compose.waitUntil(5_000) { !headerIsStill() }
        compose.runOnIdle { roster(vm).value = roster(vm).value.copy(working = false) }
        compose.waitUntil(5_000) { headerIsStill() }
        // A Bot Chat's open reply stream turns the core, but only for that chat's own session.
        compose.runOnIdle {
            roster(vm).value = roster(vm).value.copy(selectedSpace = "", activeBot = BotModeBot("coder", "Coder", "Reviews code"), sessionId = "bot-chat")
            chat(vm).value = ChatState(sessionId = "another-chat", streamId = "stream-other")
        }
        compose.waitUntil(5_000) { vm.openSessionId.value == "another-chat" && vm.openChatStreaming.value }
        compose.waitForIdle()
        assertTrue("another chat's reply leaves the Bot Mode header still", headerIsStill())
        compose.runOnIdle { chat(vm).value = ChatState(sessionId = "bot-chat", streamId = "stream-bot") }
        compose.waitUntil(5_000) { vm.openSessionId.value == "bot-chat" && !headerIsStill() }
        compose.runOnIdle { chat(vm).value = ChatState(sessionId = "bot-chat", title = "Bot Chat") }
        compose.waitUntil(5_000) { !vm.openChatStreaming.value && headerIsStill() }
    }

    @Test fun theMemoryTileOpensMemoryAndSchedulesOpensTheSchedulesTab() = withDrawer { vm ->
        compose.onNodeWithTag("navigation-memory").performClick()
        compose.waitUntil(5_000) { vm.ui.value.tab == "More" && vm.ui.value.morePage == "Memory" }
        compose.onNodeWithTag("navigation-schedules").performClick()
        compose.waitUntil(5_000) { vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Schedules" }
    }

    @Test fun theControlsAreOffWhileBotModeSwitches() = withDrawer { vm ->
        compose.runOnIdle { ui(vm).value = ui(vm).value.copy(botModeSwitching = true) }
        compose.onNodeWithTag("bot-mode-sidebar-new-bot").assertIsNotEnabled()
        compose.onNodeWithTag("bot-mode-sidebar-new-chat").assertIsNotEnabled()
    }

    @Test fun atLargeTextTheButtonsStackFullWidthWithoutOverlapAndLabelsStayOnOneLine() = withDrawer(fontScale = 2f) { _ ->
        val newBot = compose.onNodeWithTag("bot-mode-sidebar-new-bot").assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        val newSpace = compose.onNodeWithTag("bot-mode-sidebar-new-chat").assertIsDisplayed().assertHeightIsAtLeast(48.dp).getUnclippedBoundsInRoot()
        assertTrue("New space is under New bot ($newBot, $newSpace)", newBot.bottom <= newSpace.top)
        assertEquals(newBot.left.value, newSpace.left.value, 0.5f)
        assertEquals(newBot.width.value, newSpace.width.value, 0.5f)
        // At large text all five tiles stay in one equal row: no More and no second row.
        tiles.forEach { compose.onNodeWithTag("navigation-$it").assertExists() }
        compose.onAllNodesWithTag("navigation-more").assertCountEquals(0)
        compose.onAllNodesWithTag("navigation-skills").assertCountEquals(0)
        compose.onAllNodesWithTag("navigation-kanban").assertCountEquals(0)
        assertTrue("The tiles are under New space", newSpace.bottom <= bounds("navigation-vault").top)
        listOf("New bot", "New space").forEach(::assertSingleUnclippedLine)
    }

    @Test fun arabicRunsRightToLeftWithNewBotFirstAtTheStart() = withDrawer(language = "ar", rtl = true) { _ ->
        compose.waitUntil(5_000) { compose.onAllNodesWithText("روبوت جديد").fetchSemanticsNodes().isNotEmpty() }
        val newBot = compose.onNodeWithTag("bot-mode-sidebar-new-bot").assertTextContains("روبوت جديد").getUnclippedBoundsInRoot()
        val newSpace = compose.onNodeWithTag("bot-mode-sidebar-new-chat").assertTextContains("مساحة جديدة").getUnclippedBoundsInRoot()
        // The words fit side by side, so New bot stands at the start: on the right.
        assertTrue("New bot starts the row ($newBot, $newSpace)", newBot.left >= newSpace.right)
        assertEquals(newBot.top.value, newSpace.top.value, 0.5f)
        assertEquals(newBot.width.value, newSpace.width.value, 1f)
        compose.onNodeWithTag("navigation-bots").assertIsSelected().assertHeightIsAtLeast(48.dp)
    }
}
