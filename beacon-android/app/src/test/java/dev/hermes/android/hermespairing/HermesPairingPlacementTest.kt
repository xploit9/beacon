package dev.hermes.android.hermespairing

import dev.hermes.android.ui.profileSettingSearchEntries
import dev.hermes.android.ui.settingsHubSections
import dev.hermes.android.ui.settingsRoute
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class HermesPairingPlacementTest {
    @Test fun chatLivesOnlyUnderThisPhoneAndKeepsTheChatRoute() {
        assertTrue("Chat belongs in This phone", "Chat" in settingsHubSections.getValue("This phone"))
        assertEquals(1, settingsHubSections.values.flatten().count { it == "Chat" })
        assertEquals("Settings", settingsRoute("Chat"))
    }

    @Test fun followupSearchRowsOpenTheirOwningPages() {
        val rows = profileSettingSearchEntries().filter { it.row in setOf(464, 469) }
        assertEquals(464, rows.first { it.label == "Show thinking" }.row)
        assertEquals("Settings", rows.first { it.row == 464 }.route)
        assertEquals("Pairing", rows.first { it.row == 469 }.route)
    }

    @Test fun thePairingSearchRouteHasItsOwnPageBranch() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File)
            .firstOrNull { File(it, "src/main/java/dev/hermes/android/ui/MoreScreen.kt").isFile })
        val source = File(app, "src/main/java/dev/hermes/android/ui/MoreScreen.kt").readText()
        assertTrue("Pairing must open its own page, not a generic fallback",
            source.contains("page == \"Pairing\" -> HermesPairingScreen(vm)"))
    }
}
