package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedGlyphTest {
    private val destinations = listOf("Vault", "Schedules", "Bots", "Kanban", "Settings", "Memory")

    private fun modal(page: String, open: Boolean = false, botMode: Boolean = false, motion: Boolean = true) = SharedGlyphState(
        pageDestination = page,
        showNavigation = open,
        botMode = botMode,
        motionEnabled = motion,
    )

    @Test fun everyDrawerDestinationHasOneStableKeyAndUnknownNamesHaveNone() {
        val keys = destinations.map(::sharedGlyphKey)
        assertEquals(destinations.map { "shared-glyph:$it" }, keys)
        assertEquals(destinations.size, keys.distinct().size)
        assertNull(sharedGlyphKey("Skills"))
        assertNull(sharedGlyphKey("Chat"))
        assertNull(sharedGlyphKey(""))
        assertNull(sharedGlyphKey(null))
    }

    @Test fun theSharedPageDestinationNamesOnlyTileDestinations() {
        assertEquals("Kanban", sharedGlyphPageDestination("Tasks", "", "Board"))
        assertEquals("Schedules", sharedGlyphPageDestination("Tasks", "", "Schedules"))
        assertEquals("Settings", sharedGlyphPageDestination("More", "", "Schedules"))
        assertEquals("Vault", sharedGlyphPageDestination("More", "Vault", "Schedules"))
        assertEquals("Bots", sharedGlyphPageDestination("More", "Bots", "Schedules"))
        assertEquals("Memory", sharedGlyphPageDestination("More", "Memory", "Schedules"))
        assertNull(sharedGlyphPageDestination("More", "Settings", "Schedules"))
        assertNull(sharedGlyphPageDestination("More", "Skills", "Schedules"))
        assertNull(sharedGlyphPageDestination("Chat", "Vault", "Schedules"))
        assertNull(sharedGlyphPageDestination("Spaces", "Vault", "Schedules"))
    }

    @Test fun theModalDrawerHandsOwnershipFromTileToHeaderAndBackWithoutADoubleClaim() {
        val openDrawer = modal("Chat", open = true)
        assertTrue(sharedGlyphVisible(openDrawer, "Vault", SharedGlyphEnd.Tile, persistent = false))
        assertFalse(sharedGlyphVisible(openDrawer, "Vault", SharedGlyphEnd.Header, persistent = false))

        val destination = modal("Vault")
        assertFalse(sharedGlyphVisible(destination, "Vault", SharedGlyphEnd.Tile, persistent = false))
        assertTrue(sharedGlyphVisible(destination, "Vault", SharedGlyphEnd.Header, persistent = false))

        // Back to the hub, then opening the drawer returns the Vault glyph to its tile.
        val back = modal("Settings", open = true)
        assertTrue(sharedGlyphVisible(back, "Vault", SharedGlyphEnd.Tile, persistent = false))
        assertFalse(sharedGlyphVisible(back, "Vault", SharedGlyphEnd.Header, persistent = false))

        // The drawer covers its own page, so opening it returns ownership to the tile without a second owner.
        val samePage = modal("Vault", open = true)
        assertTrue(sharedGlyphVisible(samePage, "Vault", SharedGlyphEnd.Tile, persistent = false))
        assertFalse(sharedGlyphVisible(samePage, "Vault", SharedGlyphEnd.Header, persistent = false))

        listOf(openDrawer, destination, back, samePage).forEach { state ->
            assertFalse(state.toString(), destinations.any { destinationName ->
                sharedGlyphVisible(state, destinationName, SharedGlyphEnd.Tile, false) &&
                    sharedGlyphVisible(state, destinationName, SharedGlyphEnd.Header, false)
            })
        }
    }

    @Test fun aPersistentSidebarNeverCreatesTwoVisibleOwners() {
        listOf(modal("Chat", open = true), modal("Vault", open = true), modal("Vault"), modal("Settings")).forEach { state ->
            destinations.forEach { destination ->
                assertFalse(state.toString(), sharedGlyphVisible(state, destination, SharedGlyphEnd.Tile, persistent = true))
                assertFalse(state.toString(), sharedGlyphVisible(state, destination, SharedGlyphEnd.Header, persistent = true))
            }
        }
    }

    @Test fun stillAttachesNoSharedGlyphOwner() {
        listOf(modal("Chat", open = true, motion = false), modal("Vault", motion = false)).forEach { state ->
            destinations.forEach { destination ->
                assertFalse(state.toString(), sharedGlyphVisible(state, destination, SharedGlyphEnd.Tile, persistent = false))
                assertFalse(state.toString(), sharedGlyphVisible(state, destination, SharedGlyphEnd.Header, persistent = false))
            }
        }
    }

    @Test fun botModeMovesTheSlotFromKanbanToMemory() {
        listOf(false, true).forEach { botMode ->
            destinations.forEach { destination ->
                assertEquals(destination, destination in navigationTilesFor(botMode), sharedGlyphAvailable(modal("Chat", botMode = botMode), destination))
            }
        }
        assertFalse(sharedGlyphAvailable(modal("Tasks", botMode = true), "Kanban"))
        assertTrue(sharedGlyphAvailable(modal("Tasks", botMode = true), "Memory"))
        assertFalse(sharedGlyphAvailable(modal("Memory"), "Memory"))

        val closed = modal("Memory", botMode = true)
        assertTrue(sharedGlyphVisible(closed, "Memory", SharedGlyphEnd.Header, persistent = false))
        assertFalse(sharedGlyphVisible(closed, "Kanban", SharedGlyphEnd.Header, persistent = false))

        val open = modal("Bots", open = true, botMode = true)
        assertTrue(sharedGlyphVisible(open, "Memory", SharedGlyphEnd.Tile, persistent = false))
        assertFalse(sharedGlyphVisible(open, "Kanban", SharedGlyphEnd.Tile, persistent = false))
    }
}
