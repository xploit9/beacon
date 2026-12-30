package dev.hermes.android.uiux.drawer

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.preferences
import dev.hermes.android.core.json
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.ProfileSwitcherMenu
import dev.hermes.android.ui.profileDisplayName
import dev.hermes.android.ui.UpdateReadyChip
import dev.hermes.android.ui.testWindowInfo
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The drawer's new parts on their own: state is passed in and nothing here talks to Hermes or changes a setting. */
class DrawerUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theUpdateChipIsOneLabelledRowThatOpensTheUpdate() {
        var opened = 0
        compose.setContent { MaterialTheme { Box(Modifier.width(320.dp)) { UpdateReadyChip({ opened++ }) } } }
        compose.onNodeWithTag("navigation-update-ready").assertHasClickAction().assertTextContains("Update ready").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, opened)
    }

    private val catalog = json("profiles" to JSONArray().put(json("name" to "default", "display_name" to "Personal")).put(json("name" to "coder", "display_name" to "Code profile")))

    @Test fun theProfileMenuChecksTheCurrentProfileAndEndsWithManageProfiles() {
        val chosen = mutableListOf<String>()
        var managed = 0
        val rows = catalog.getJSONArray("profiles").let { list -> (0 until list.length()).map { list.getJSONObject(it) } }
        compose.setContent {
            MaterialTheme { Box(Modifier.width(320.dp)) { ProfileSwitcherMenu(true, 320.dp, catalog, rows, "default", {}, { chosen += it }, {}, { managed++ }, { profileDisplayName(it, rows) }) } }
        }
        compose.onNodeWithTag("navigation-profile-option:default").assertIsSelected().assertTextContains("Personal").assertHeightIsAtLeast(56.dp)
        compose.onNodeWithTag("navigation-profile-option:coder").assertIsNotSelected().assertTextContains("Code profile").performClick()
        assertEquals(listOf("coder"), chosen)
        compose.onNodeWithTag("navigation-profile-manage").assertTextContains("Manage profiles").assertHeightIsAtLeast(56.dp).performClick()
        assertEquals(1, managed)
        // The menu is as wide as the pill it hangs from, not the 280dp of a plain menu item.
        compose.onNodeWithTag("navigation-profile-menu").assertWidthIsEqualTo(320.dp)
    }

    /** Row 116: Manage profiles stands under the list, so a list of another length than the waiting rows moves it. */
    @Test fun manageProfilesStandsStillWhenTheListArrives() {
        val state = mutableStateOf<JSONObject?>(null)
        compose.setContent {
            BeaconTheme { Box(Modifier.width(320.dp)) { ProfileSwitcherMenu(true, 320.dp, state.value, emptyList(), "p1", {}, {}, {}, {}, { it }) } }
        }
        fun manage() = with(compose.density) { compose.onNodeWithTag("navigation-profile-manage").fetchSemanticsNode().positionOnScreen.y.toDp().value }
        val waiting = manage()
        val moved = listOf(1, 2, 5).associateWith { count ->
            compose.runOnIdle { state.value = json("profiles" to JSONArray((1..count).map { json("name" to "p$it") })) }
            compose.waitForIdle(); Thread.sleep(700)
            manage() - waiting
        }
        assertTrue("dp that Manage profiles moves, by the number of profiles: $moved", moved.values.all { kotlin.math.abs(it) < .5f })
    }

    @Test fun aProfileListThatIsLoadingOrFailedShowsOneRowAndStillOffersManage() {
        val state = mutableStateOf<org.json.JSONObject?>(null)
        var retried = 0
        compose.setContent {
            MaterialTheme { Box(Modifier.width(320.dp)) { ProfileSwitcherMenu(true, 320.dp, state.value, emptyList(), "default", {}, {}, { retried++ }, {}, { it }) } }
        }
        compose.onNodeWithTag("navigation-profile-loading").assertExists()
        compose.onNodeWithTag("navigation-profile-manage").assertExists()
        compose.runOnIdle { state.value = json("_error" to "offline") }
        compose.onNodeWithTag("navigation-profile-retry").assertTextContains("Retry profiles").performClick()
        assertEquals(1, retried)
        // Row 295: a list that was read before stays; a failed refresh never takes its place.
        compose.runOnIdle { state.value = JSONObject(catalog.toString()).put("_error", "offline") }
        compose.onNodeWithTag("navigation-profile-option:coder").assertExists()
        compose.onNodeWithTag("navigation-profile-retry").assertDoesNotExist()
    }

    @Test fun tappingSettingsClosesTheDrawerAndASwipeCloseStillMirrorsTheViewModel() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("drawer-close-regression", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(
                setupWizard = false, setupComplete = true, initialChatReady = true,
                tab = "Chat", showSessions = false, restoringSession = false, launchRestore = false,
            )
        }
        openDrawerFrame(vm, width = UNFOLDED)

        compose.onNodeWithTag("navigation-settings").performClick()
        compose.waitUntil(5_000) { vm.ui.value.tab == "More" }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        assertFalse("Tapping Settings must leave the drawer closed", vm.ui.value.showSessions)
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
        assertEquals("More", vm.ui.value.tab)

        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.waitUntil(5_000) { vm.ui.value.showSessions }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        compose.onNodeWithTag("navigation-menu").performTouchInput { swipeLeft() }
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
        assertFalse("A swipe close must still mirror toggleSessions(false)", vm.ui.value.showSessions)
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
    }
    /** Wide enough for the drawer: a folded phone has the list as a page (row 147). */
    private val UNFOLDED = 640f

    /** The drawer open on the chat tab, as the app has it after a first run, with [sessions] already in its history. */
    private fun openDrawerFrame(vm: BeaconViewModel, sessions: List<JSONObject> = emptyList(), width: Float = 360f) {
        if (sessions.isNotEmpty()) compose.runOnIdle { vm.appFlow.value = vm.appFlow.value.copy(sessions = sessions) }
        compose.setContent {
            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width, 740f)) {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        Box(Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).requiredSize(width.dp, 740.dp)) { BeaconRoot(vm) }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("navigation-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.waitUntil(5_000) { vm.ui.value.showSessions }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
    }

    /**
     * Row 479: a row with nothing to scroll must let the drawer have the sideways swipe. One short recent search fits in the 360 dp drawer, so its
     * chip has nothing to scroll and the swipe belongs to the drawer.
     */
    @Test fun aLeftSwipeOnChipRowsThatFitStillClosesTheDrawer() = withClientlessVm(compose) { vm ->
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val key = stringPreferencesKey("history_recent_searches")
        val prior = runBlocking { app.preferences.data.first() }[key]
        try {
            runBlocking { app.preferences.edit { it[key] = "budget" } }
            compose.runOnIdle {
                vm.openSyntheticChat("chip-swipe-fit", scoped = true)
                vm.recordRecentSearch("budget")
                vm.appFlow.value = vm.appFlow.value.copy(
                    setupWizard = false, setupComplete = true, initialChatReady = true,
                    tab = "Chat", showSessions = false, restoringSession = false, launchRestore = false,
                )
            }
            openDrawerFrame(vm, width = UNFOLDED)
            compose.onNodeWithTag("history-recent-search:budget").assertIsDisplayed()
            compose.onNodeWithTag("history-recent-search:budget")
                .performTouchInput { swipe(Offset(right - 2f, centerY), Offset(left + 2f, centerY), 80) }
            val closed = runCatching { compose.waitUntil(5_000) { !vm.ui.value.showSessions } }.isSuccess
            assertTrue("a left swipe on a chip row that all fits must close the drawer", closed)
        } finally {
            runBlocking { app.preferences.edit { if (prior == null) it.remove(key) else it[key] = prior } }
        }
    }

    /** Row 479, the other half: chips that can scroll keep the swipe, so the row scrolls and the drawer stays open. */
    @Test fun aLeftSwipeOnAFolderRowThatOverflowsStillScrollsTheChips() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("chip-swipe-overflow", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(
                setupWizard = false, setupComplete = true, initialChatReady = true,
                tab = "Chat", showSessions = false, restoringSession = false, launchRestore = false,
            )
        }
        openDrawerFrame(vm, sessions = listOf(json("id" to "chat-a", "profile" to "default", "title" to "One"),
            json("id" to "chat-b", "profile" to "coder", "title" to "Two")))
        compose.onNodeWithTag("history-folder:profile:coder").assertExists()
        val before = compose.onNodeWithTag("history-folder:threads").getUnclippedBoundsInRoot().left
        compose.onNodeWithTag("history-folder:all").performTouchInput { swipeLeft() }
        compose.mainClock.advanceTimeBy(1_000)
        compose.waitForIdle()
        val after = compose.onNodeWithTag("history-folder:threads").getUnclippedBoundsInRoot().left
        assertTrue("chips that overflow still scroll ($before to $after)", after <= before - 16.dp)
        assertTrue("a row that can scroll keeps the swipe, so the drawer stays open", vm.ui.value.showSessions)
    }
}
