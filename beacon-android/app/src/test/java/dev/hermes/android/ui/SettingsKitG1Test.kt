package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Release 1.2.11, settings group G1: rows 34, 82 and 143. */
class SettingsKitG1Test {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "the app module is above this test" }
    private fun source(name: String) = File(module, "src/main/java/dev/hermes/android/ui/$name").readText().replace("\r\n", "\n")

    @Test fun noSettingsSwitchWearsMaterialsFadedDisabledLook() {
        val plain = Regex("""(?<![A-Za-z])Switch\(""")
        for (name in listOf("BeaconSettings.kt", "EmailRuleSheet.kt", "Components.kt")) assertFalse(name, plain.containsMatchIn(source(name)))
        assertFalse("the skill row keeps no copy of the colours", source("NativeSkillsScreen.kt").contains("disabledSwitchColors"))
        assertEquals("only BeaconSwitch itself draws Material's switch", 1, plain.findAll(source("SettingsKit.kt")).count())
    }

    @Test fun theProfileListSaysTheModelInWords() {
        val rows = listOf(json("name" to "writer", "model" to "anthropic/claude-opus-5-5"), json("name" to "quiet"))
        assertEquals("Claude Opus 5.5", profileFacts(rows, "writer").model)
        assertEquals("", profileFacts(rows, "quiet").model)
    }

    @Test fun aSavedItemsLastUseIsSaidToBeThisPhones() {
        assertTrue(source("NativeVault.kt").contains("uiText(\"Last used on this phone\")"))
    }
}
