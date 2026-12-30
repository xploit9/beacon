package dev.hermes.android.uiux.drawer

import dev.hermes.android.ui.BotModeNavigationStrings
import dev.hermes.android.ui.botModeCurrentBot
import dev.hermes.android.ui.navigationBotTile
import dev.hermes.android.ui.navigationRoute
import dev.hermes.android.ui.navigationTiles
import dev.hermes.android.ui.navigationTilesFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bot Mode keeps five slots and swaps Kanban for the bot's own Memory. */
class BotModeNavigationTest {
    @Test fun botModeKeepsFiveSlotsInTheSameOrderAndSwapsOnlyKanban() {
        val bot = navigationTilesFor(true)
        assertEquals(listOf("Vault", "Schedules", "Bots", "Memory", "Settings"), bot)
        assertEquals(navigationTiles, navigationTilesFor(false))
        assertEquals(navigationTiles.size, bot.size)
        navigationTiles.indices.filter { navigationTiles[it] != "Kanban" }.forEach { assertEquals(navigationTiles[it], bot[it]) }
        assertEquals("Memory", navigationBotTile("Kanban"))
        navigationTiles.filter { it != "Kanban" }.forEach { assertEquals(it, navigationBotTile(it)) }
    }

    @Test fun theTasksTilesKeepTheirTabsAndBotMemoryKeepsItsRoute() {
        assertEquals("Schedules", navigationRoute("Schedules").tasksTab)
        assertEquals("Board", navigationRoute("Kanban").tasksTab)
        assertEquals("More", navigationRoute("Memory").tab)
        assertEquals("Memory", navigationRoute("Memory").page)
        assertTrue("Kanban" !in navigationTilesFor(true) && "Memory" in navigationTilesFor(true))
    }

    @Test fun everyBotModeTileWordIsListedForTheTranslationCheck() {
        assertEquals(5, BotModeNavigationStrings.size)
        assertEquals(listOf("Vault", "Schedules", "Bots", "Memory", "Settings"), BotModeNavigationStrings)
    }

    @Test fun theMemoryTileOpensTheBotTheDrawerIsOn() {
        assertEquals("coder", botModeCurrentBot("coder", "default"))
        assertEquals("default", botModeCurrentBot(null, "default"))
        assertEquals("default", botModeCurrentBot("", "default"))
        assertEquals("", botModeCurrentBot(null, ""))
    }
}
