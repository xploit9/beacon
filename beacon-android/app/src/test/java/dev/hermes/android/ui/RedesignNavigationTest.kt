package dev.hermes.android.ui

import org.junit.Assert.*
import org.junit.Test

class RedesignNavigationTest {
    @Test fun everyTileAndCompatibilityAliasHasAnHonestNativeDestination() {
        assertEquals(listOf("Vault", "Schedules", "Bots", "Kanban", "Settings"), navigationTiles)
        assertEquals(listOf("Vault", "Schedules", "Bots", "Kanban", "Settings"), NavigationStrings)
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
        assertEquals(NavigationRoute("Beacon"), navigationRoute("Beacon"))
        assertEquals(NavigationRoute("Chat"), navigationRoute("Chat"))
    }

    @Test fun projectSessionsRejectForeignHiddenAndUnlistedSessions() {
        assertTrue(nativeProjectSessionAllowed("stored:1", "personal", "personal", setOf("stored:1"), false))
        assertTrue(nativeProjectSessionAllowed("stored:1", "", "personal", setOf("stored:1"), false))
        assertFalse(nativeProjectSessionAllowed("stored:1", "other", "personal", setOf("stored:1"), false))
        assertFalse(nativeProjectSessionAllowed("foreign", "personal", "personal", setOf("stored:1"), false))
        assertFalse(nativeProjectSessionAllowed("stored:1", "personal", "personal", setOf("stored:1"), true))
        assertFalse(nativeProjectSessionAllowed("", "personal", "personal", setOf(""), false))
    }

    @Test fun projectDrillInRejectsMismatchedOrMissingProjectIdentity() {
        assertTrue(nativeProjectDetailCurrent("project-a", "project-a"))
        assertFalse(nativeProjectDetailCurrent("project-a", "project-b"))
        assertFalse(nativeProjectDetailCurrent("", ""))
    }

    @Test(expected = IllegalStateException::class) fun unknownDestinationsCannotSilentlyOpenSettings() { navigationRoute("Unsupported") }
}
