package dev.hermes.android.ui

import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.migratedTab
import dev.hermes.android.migratedTasksTab
import dev.hermes.android.data.BotModeBot
import dev.hermes.android.data.NativeBotModeController
import dev.hermes.android.data.NativeBotModeState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 476: one five-tile drawer, shared Tasks tabs, and compatibility routes for pages that left the drawer. */
class Drawer476Test {
    private val normal = listOf("Vault", "Schedules", "Bots", "Kanban", "Settings")
    private val bot = listOf("Vault", "Schedules", "Bots", "Memory", "Settings")

    @Test fun theNormalDrawerHasExactlyFiveOrderedTilesAndLabels() {
        assertEquals(normal, navigationTiles)
        assertEquals(normal, NavigationStrings)
    }

    @Test fun botModeSwapsOnlyKanbanForMemoryAndKeepsFiveTiles() {
        assertEquals(normal, navigationTilesFor(false))
        assertEquals(bot, navigationTilesFor(true))
        assertEquals(bot, BotModeNavigationStrings)
        assertEquals(normal.size, navigationTilesFor(true).size)
    }

    @Test fun everyTileAndCompatibilityAliasHasAnHonestRoute() {
        assertEquals(NavigationRoute("More", "Vault"), navigationRoute("Vault"))
        assertEquals(NavigationRoute("Tasks", tasksTab = "Schedules"), navigationRoute("Schedules"))
        assertEquals(NavigationRoute("Tasks", tasksTab = "Schedules"), navigationRoute("Cron"))
        assertEquals(NavigationRoute("More", "Bots"), navigationRoute("Bots"))
        assertEquals(NavigationRoute("Tasks", tasksTab = "Board"), navigationRoute("Kanban"))
        assertEquals(NavigationRoute("More"), navigationRoute("Settings"))
        assertEquals(NavigationRoute("More", "Skills"), navigationRoute("Skills"))
        assertEquals(NavigationRoute("More", "Memory"), navigationRoute("Memory"))
        assertEquals(NavigationRoute("Spaces"), navigationRoute("Files"))
        assertEquals(NavigationRoute("Projects"), navigationRoute("Projects"))
    }

    @Test fun tabsAndTilesStaySelectedOnlyForThePageTheyName() {
        assertTrue(navigationSelected("Tasks", "", "Schedules", "Schedules"))
        assertFalse(navigationSelected("Tasks", "", "Board", "Schedules"))
        assertTrue(navigationSelected("Tasks", "", "Board", "Kanban"))
        assertFalse(navigationSelected("Tasks", "", "Schedules", "Kanban"))
        assertTrue(navigationSelected("More", "Vault", "Board", "Vault"))
        assertFalse(navigationSelected("More", "Settings", "Board", "Vault"))
        assertTrue(navigationSelected("More", "Bots", "Schedules", "Bots"))
        assertTrue(navigationSelected("More", "Memory", "Schedules", "Memory"))
    }

    @Test fun theTasksPageKeepsBothTabsAndOpensOnSchedulesByDefault() {
        assertEquals(listOf("Board", "Schedules"), TasksTabs)
        assertEquals("Schedules", DefaultTasksTab)
    }

    @Test fun legacyBotModeReturnRestoresKanbanAndCronToTasksTabs() {
        assertEquals("Tasks", migratedTab("Kanban"))
        assertEquals("Tasks", migratedTab("Cron"))
        assertEquals("Beacon", migratedTab("Xara"))
        assertEquals("Board", migratedTasksTab("Kanban"))
        assertEquals("Schedules", migratedTasksTab("Cron"))
        assertEquals("Schedules", migratedTasksTab("Tasks"))
        assertEquals("Board", migratedTasksTab("Tasks", "Board"))
        assertEquals("Schedules", migratedTasksTab("Kanban", "Schedules"))
    }

    @Test fun tasksNavigationRespectsSwitchingAndClosesBotChat() {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val vm = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, BeaconViewModel::class.java) as BeaconViewModel
        val saved = SavedStateHandle()
        val botMode = NativeBotModeController(CoroutineScope(Dispatchers.Unconfined), saved, { _, _ -> }) { null }
        fun setVm(name: String, value: Any) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
        val seed = AppState(tab = "Tasks", tasksTab = "Board", botModeEnabled = true, botModeSwitching = true)
        val state = MutableStateFlow(seed)
        listOf("clientDrawn", "sourceScopeDrawn", "cachedOwnerDrawn", "newChatDrawn", "settingsLookedFor\$delegate").forEach { setVm(it, mutableStateOf(Any())) }
        setVm("_ui", state)
        setVm("_boardReturn", MutableStateFlow(null))
        setVm("_voiceHandoff", MutableStateFlow(null))
        setVm("saved", saved)
        setVm("botMode", botMode)
        vm.retainPinnedSidebar = { false }
        listOf("Schedules", "Kanban", "Cron").forEach { vm.navigate(it); assertEquals(seed, state.value) }
        vm.tab("Kanban")
        assertEquals(seed, state.value)

        val bot = BotModeBot("fixture", "Fixture", "")
        val botState = NativeBotModeState(activeBot = bot, openingBot = bot, sessionId = "fixture-session", loading = true, sending = true)
        @Suppress("UNCHECKED_CAST")
        val mutable = NativeBotModeController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(botMode) as MutableStateFlow<NativeBotModeState>
        val job = Job()
        NativeBotModeController::class.java.getDeclaredField("job").apply { isAccessible = true }.set(botMode, job)
        mutable.value = botState
        state.value = seed.copy(botModeSwitching = false)
        vm.navigate("Schedules")
        assertEquals("Tasks", state.value.tab)
        assertEquals("Schedules", state.value.tasksTab)
        assertTrue(job.isCancelled)
        assertNull(botMode.state.value.activeBot)
        assertNull(botMode.state.value.openingBot)
        assertEquals("", botMode.state.value.sessionId)
        assertFalse(botMode.state.value.loading)
        assertFalse(botMode.state.value.sending)
        vm.navigate("Kanban")
        assertEquals("Board", state.value.tasksTab)
        vm.navigate("Tasks")
        assertEquals(DefaultTasksTab, state.value.tasksTab)
    }

}
