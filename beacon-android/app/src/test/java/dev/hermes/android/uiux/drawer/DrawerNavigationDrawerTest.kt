package dev.hermes.android.uiux.drawer

import dev.hermes.android.core.Release
import dev.hermes.android.ui.NavigationStrings
import dev.hermes.android.ui.drawerUpdateReady
import dev.hermes.android.ui.navigationRoute
import dev.hermes.android.ui.navigationSelected
import dev.hermes.android.ui.navigationTiles
import dev.hermes.android.updates.AppUpdateUi
import dev.hermes.android.updates.PluginRow
import dev.hermes.android.updates.PluginStatus
import dev.hermes.android.updates.UpdatePhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DrawerNavigationDrawerTest {
    @Test fun fiveTilesUseVisibleLabelsAndKeepCompatibilityRoutes() {
        assertEquals(listOf("Vault", "Schedules", "Bots", "Kanban", "Settings"), navigationTiles)
        assertEquals(navigationTiles, NavigationStrings)
        assertEquals("Tasks", navigationRoute("Cron").tab)
        assertEquals("Schedules", navigationRoute("Cron").tasksTab)
        assertEquals("More", navigationRoute("Bots").tab)
        assertEquals("Bots", navigationRoute("Bots").page)
        assertEquals("Tasks", navigationRoute("Kanban").tab)
        assertEquals("Board", navigationRoute("Kanban").tasksTab)
    }

    @Test fun tilesReflectTheirOwnPageOrTasksTab() {
        assertTrue(navigationSelected("Tasks", "", "Schedules", "Schedules"))
        assertFalse(navigationSelected("Tasks", "", "Schedules", "Kanban"))
        assertTrue(navigationSelected("Tasks", "", "Board", "Kanban"))
        assertFalse(navigationSelected("Tasks", "", "Board", "Schedules"))
        assertTrue(navigationSelected("More", "Vault", "Schedules", "Vault"))
        assertFalse(navigationSelected("More", "Vault", "Schedules", "Settings"))
    }

    private val release = Release(132, "1.1.22", "dev.hermes.android", "https://example.com/Beacon-1.1.22.apk", "b".repeat(64), 1024, "a".repeat(64), "1.1.22")

    @Test fun updateReadyFollowsTheExistingUpdateState() {
        assertTrue(drawerUpdateReady(AppUpdateUi(phase = UpdatePhase.Available, release = release)))
        assertTrue(drawerUpdateReady(AppUpdateUi(phase = UpdatePhase.NeedsPermission, release = release)))
        assertTrue(drawerUpdateReady(AppUpdateUi(phase = UpdatePhase.Available, plugin = PluginRow(PluginStatus.Available))))
        assertTrue(drawerUpdateReady(AppUpdateUi(phase = UpdatePhase.Available, plugin = PluginRow(PluginStatus.Restart))))
        assertFalse(drawerUpdateReady(AppUpdateUi(phase = UpdatePhase.Available, plugin = PluginRow(PluginStatus.Failed))))
        assertFalse(drawerUpdateReady(AppUpdateUi(phase = UpdatePhase.Available, plugin = PluginRow(PluginStatus.Busy))))
        for (phase in listOf(UpdatePhase.Idle, UpdatePhase.Checking, UpdatePhase.Downloading, UpdatePhase.Installing, UpdatePhase.Failed)) {
            assertFalse("$phase", drawerUpdateReady(AppUpdateUi(phase = phase, release = release)))
        }
        assertFalse(drawerUpdateReady(AppUpdateUi(phase = UpdatePhase.Available, release = release, supported = false)))
    }
}
