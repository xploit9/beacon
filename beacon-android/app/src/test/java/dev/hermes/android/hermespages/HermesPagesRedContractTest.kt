package dev.hermes.android.hermespages

import dev.hermes.android.ui.profileSettingRoute
import dev.hermes.android.ui.profileSettingSearchEntries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Base-contract checks for the page settings leaf. */
class HermesPagesRedContractTest {
    private fun app(): File =
        requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })

    private fun source(path: String): String = File(app(), "src/main/java/dev/hermes/android/$path").readText()

    @Test fun row461MemoryPageHasTheMemoryAndSkillSwitches() {
        val settings = source("ui/NativeHermesPageSettings.kt")
        assertTrue(settings.contains("memory.memory_enabled"))
        assertTrue(settings.contains("memory.write_approval"))
        assertTrue(settings.contains("skills.write_approval"))
    }

    @Test fun row465FileBackupsPageHasTheCheckpointSwitch() {
        assertTrue(source("ui/NativeHermesPageSettings.kt").contains("checkpoints.enabled"))
        assertTrue(source("ui/NativeServerSettings.kt").contains("pageSettings"))
    }

    @Test fun row468SearchUsesTheDirectPhoneTimeZoneRoute() {
        val entry = profileSettingSearchEntries().single { it.row == 468 }
        assertEquals(profileSettingRoute("phone-time-zone"), entry.route)
    }

    @Test fun directSearchRoutesRenderTheirPageInsteadOfTheProfileSettingsSheet() {
        val source = source("ui/NativePhonePreferences.kt")
        assertTrue(source.contains("NativeProfileSettingPage") || source.contains("nativeHermesSettingPage"))
    }
}
