package dev.hermes.android.ux2glyph

import androidx.compose.ui.unit.dp
import dev.hermes.android.ui.BeaconMotionMode
import dev.hermes.android.ui.ChoiceStyle
import dev.hermes.android.ui.SettingsStatus
import dev.hermes.android.ui.nativeMotionAllowed
import dev.hermes.android.ui.resolveChoiceStyle
import dev.hermes.android.ui.settingsGlyphMoves
import dev.hermes.android.ui.settingsSegmentsFit
import dev.hermes.android.ui.settingsStatusMotion
import dev.hermes.android.ui.settingsThemeLabels
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * UI/UX round 2, lane ux2-glyph: one working glyph (the gold dust core), "System" as the theme's third word, and the missing-plugin
 * card said in the owner's terms. Source structure is read from the files, the catalog from native-locales.json.
 */
class Ux2GlyphTest {
    // Gradle runs unit tests from the app module; the other roots cover the Android project and the repository.
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private val catalog by lazy { JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8)) }
    private fun source(path: String) = File(app, "src/main/java/dev/hermes/android/$path").readText(Charsets.UTF_8)
    private fun languages() = catalog.keys().asSequence().filter { it != "en" }.toList()
    private fun normalized(value: String) = value.lowercase().replace("…", "...").replace(Regex("\\s+"), " ").trim()

    // ---- N-6: one working glyph

    /** The retired mode's name, split so this file never contains it. */
    private val retiredMode = "BeaconMotionMode." + "Sweep"

    @Test fun noSourceFileUsesTheSweepMode() {
        val files = listOf("main", "test", "androidTest").flatMap { set -> File(app, "src/$set").walkTopDown().filter { it.extension == "kt" }.toList() }
        assertTrue("Found only ${files.size} sources, so the scan is broken.", files.size > 300)
        val using = files.filter { retiredMode in it.readText(Charsets.UTF_8) }.map { it.name }
        assertTrue("These files still use the ring-and-hand Sweep glyph: $using", using.isEmpty())
        // The mode is gone from its declaration too, so nothing can draw it again.
        val declaration = Regex("""enum class BeaconMotionMode \{([^}]*)}""").find(source("ui/Components.kt"))
        assertEquals(listOf("Pulse", "Ripple"), declaration?.groupValues?.get(1)?.split(",")?.map { it.trim() })
        assertEquals(setOf("Pulse", "Ripple"), BeaconMotionMode.entries.map { it.name }.toSet())
    }

    @Test fun everyWorkingPlaceDrawsTheDustCoreAtItsOldSize() {
        val places = mapOf(
            "BeaconActivity.kt" to "if (trying) BeaconDustCore(18.dp)",
            "ui/BeaconPresenceCard.kt" to "BeaconDustCore(size, halo)",
            "ui/SettingsKit.kt" to "BeaconDustCore(size, color = ink)",
            "updates/UpdateScreen.kt" to "StepState.Active -> BeaconDustCore(24.dp, color = gold)",
        )
        places.forEach { (file, call) -> assertTrue("$file draws the dust core as `$call`", call in source(file)) }
        // Idea 322: these three turned where nothing was working, so they hold a still mark instead - and the loaded sheet
        // that drew a core in its first skeleton row is the kit's one skeleton now (idea 332).
        val stills = mapOf(
            "ui/Components.kt" to "BeaconDustMark(if (compact) 64.dp else 108.dp)",
            "ui/NativeProjects.kt" to "BeaconDustMark(56.dp)",
        )
        stills.forEach { (file, call) -> assertTrue("$file holds the dust still as `$call`", call in source(file)) }
        assertTrue("the reasoning sheet is the kit's skeleton", "BeaconSkeletonRows(ReasoningSkeletonRows" in source("ui/NativeCatalog.kt"))
    }

    @Test fun theStepperKeepsNoDustOfItsOwn() {
        val stepper = source("updates/UpdateScreen.kt")
        assertFalse("The stepper's own copy of the core is gone", "specks" in stepper)
        assertFalse(Regex("""StepGlyph\([^)]*clock""").containsMatchIn(stepper))
    }

    @Test fun workingIsTheCoreAndTheOtherStatesKeepTheirSignals() {
        assertNull("Working is the gold dust core, not a signal mode", settingsStatusMotion(SettingsStatus.Working))
        assertEquals(BeaconMotionMode.Pulse, settingsStatusMotion(SettingsStatus.Attention))
        assertEquals(BeaconMotionMode.Ripple, settingsStatusMotion(SettingsStatus.Ok))
        // Working still moves where it did before.
        assertTrue(settingsGlyphMoves(SettingsStatus.Working, signal = false, motion = true))
    }

    @Test fun reducedMotionHoldsTheCoreStill() {
        // The core reads its clock from the same place as the rest of Beacon's dust, and that clock stops at zero without motion.
        val core = source("ui/DustCore.kt")
        assertTrue("rememberBeaconClock(rememberNativeMotionEnabled())" in core)
        assertTrue("if (!motion) { clock.floatValue = 0f; return@LaunchedEffect }" in source("ui/BeaconSignal.kt"))
        assertFalse("Animations off means no motion", nativeMotionAllowed(systemAnimationsEnabled = false, lifecycleStarted = true))
        assertTrue(nativeMotionAllowed(systemAnimationsEnabled = true, lifecycleStarted = true))
        // A pose at time zero is a still gold dust core (disc, ring, specks, centre), never a ring with a hand drawn as a line.
        assertFalse("drawLine" in core)
        // With animations off, a Settings status shows its still icon instead of any moving glyph.
        SettingsStatus.entries.forEach { assertFalse("$it", settingsGlyphMoves(it, signal = true, motion = false)) }
    }

    // ---- N-7: the theme says "System" and never cuts a word

    private val systemWord = mapOf(
        "it" to "Sistema", "ja" to "システム", "ru" to "Система", "es" to "Sistema", "de" to "System", "zh" to "系统", "zh-Hant" to "系統", "pt" to "Sistema",
        "ko" to "시스템", "fr" to "Système", "cs" to "Systém", "tr" to "Sistem", "pl" to "System", "vi" to "Hệ thống", "ar" to "النظام",
    )

    @Test fun theThemeOptionIsSystem() {
        assertEquals(mapOf("system" to "System", "dark" to "Dark", "light" to "Light"), settingsThemeLabels)
        assertFalse("Follow device" in settingsThemeLabels.values)
    }

    @Test fun systemIsAndroidsOwnWordInAllSixteenLanguages() {
        assertEquals(16, catalog.length())
        assertEquals(languages().toSet(), systemWord.keys)
        systemWord.forEach { (language, word) -> assertEquals(language, word, catalog.getJSONObject(language).optString("system")) }
    }

    @Test fun everySystemWordFitsASegment() {
        // 14 characters is the longest label a segment takes, so no language sends the theme row to a menu for length alone.
        systemWord.forEach { (language, word) -> assertTrue("$language $word", word.length <= 14) }
        assertEquals(ChoiceStyle.Segmented, resolveChoiceStyle(ChoiceStyle.Auto, listOf("System", "Dark", "Light"), 1f))
        assertEquals(ChoiceStyle.Menu, resolveChoiceStyle(ChoiceStyle.Auto, listOf("System", "Dark", "Light"), 1.3f))
    }

    @Test fun theAppearanceRowFallsBackToTheMenuWhenSegmentsDoNotFit() {
        // A 411 dp phone: 32 dp of padding on each side leaves three segments room for an 8-character word; a 280 dp one does not.
        assertTrue(settingsSegmentsFit(widestLabel = 60.dp, count = 3, available = 411.dp - 32.dp - 32.dp))
        assertFalse(settingsSegmentsFit(widestLabel = 60.dp, count = 3, available = 280.dp - 32.dp - 32.dp))
        val row = source("ui/MoreScreen.kt").lines().first { "choiceTags(\"Theme\", themes)" in it }
        assertTrue("The theme row measures its segments", "fitSegments = true" in row)
    }

    // ---- UX-10: the missing-plugin card and its dialog

    private val newKeys = mapOf(
        "beacon is ready on hermes." to "Beacon is ready on Hermes.",
        "update beacon on hermes" to "Update Beacon on Hermes",
        "add beacon to hermes" to "Add Beacon to Hermes",
        "finish setting up beacon on hermes, then retry." to "Finish setting up Beacon on Hermes, then retry.",
        "adds beacon's calls and phone tools to hermes." to "Adds Beacon's calls and phone tools to Hermes.",
        "install beacon" to "Install Beacon",
    )

    @Test fun theCardAndTheSetupPageSayBeaconPluginInTheOwnersTerms() {
        val card = source("ui/Components.kt")
        // 433: the confirm dialog is gone (the install runs at the tap), and the one sentence it carried is the setup page's own detail.
        for (text in listOf("Beacon is ready on Hermes.", "Update Beacon on Hermes", "Add Beacon to Hermes"))
            assertTrue("Components.kt says \"$text\"", "uiText(\"$text\")" in card)
        // The button picks its word by state (update / the wizard's brief page / a fresh install): it keeps "Install Beacon".
        assertTrue("the install button still says \"Install Beacon\"", "\"Install Beacon\"" in card)
        assertTrue("ui/SetupPluginStep.kt says \"Adds Beacon's calls and phone tools to Hermes.\"",
            "uiText(\"Adds Beacon's calls and phone tools to Hermes.\")" in source("ui/SetupPluginStep.kt"))
        for (old in listOf("Beacon is ready on your Hermes.", "Update Beacon on your Hermes", "Add Beacon to your Hermes", "Hermes will download Beacon", "The Beacon plugin is ready.", "Hermes downloads the Beacon plugin"))
            assertFalse("Components.kt no longer says \"$old\"", old in card)
        val settings = source("ui/BeaconSettings.kt")
        assertTrue("uiText(\"Finish setting up Beacon on Hermes, then retry.\")" in settings)
        for (old in listOf("Finish setting up Beacon on your Hermes dashboard", "Update Beacon on your Hermes", "Finish setting up the Beacon plugin", "Update the Beacon plugin")) assertFalse(old, old in settings)
    }

    @Test fun noBeaconCopyNamesAnAddress() {
        // Every file that says the install in the owner's words: none of it names a repository, a host or the author.
        val named = listOf("ui/Components.kt", "ui/SetupPluginStep.kt", "ui/BeaconSettings.kt").flatMap { path ->
            Regex("""uiText\("([^"]*)"\)""").findAll(source(path)).map { it.groupValues[1] }.filter { "Beacon" in it }.toList()
        }
        assertTrue("Beacon's copy is still read here", named.isNotEmpty())
        named.forEach { text -> assertFalse(text, "github.com" in text || "http" in text || "xploit9" in text) }
        // The button keeps its short word.
        assertTrue("the install button still says \"Install Beacon\"", "\"Install Beacon\"" in source("ui/Components.kt"))
    }

    @Test fun theCopyIsShort() {
        newKeys.values.forEach { text -> assertTrue("\"$text\" is one short line", text.length <= 70 && '\n' !in text) }
    }

    @Test fun theCopyIsTranslatedInEveryLanguage() {
        languages().forEach { language ->
            val strings = catalog.getJSONObject(language)
            newKeys.forEach { (key, english) ->
                assertTrue("$language has no \"$key\"", strings.has(key))
                val value = strings.getString(key)
                assertTrue("$language \"$key\" is empty", value.isNotBlank())
                assertTrue("$language keeps \"$english\" in English", normalized(value) != normalized(english))
            }
        }
        val english = catalog.getJSONObject("en")
        listOf("beacon is ready on hermes.", "finish setting up beacon on hermes, then retry.").forEach { key -> assertEquals(newKeys.getValue(key), english.getString(key)) }
    }

    @Test fun arabicReadsNaturallyAndKeepsTheLatinNames() {
        val ar = catalog.getJSONObject("ar")
        assertEquals("ملحق Beacon جاهز.", ar.getString("the beacon plugin is ready."))
        assertEquals("أكمل إعداد ملحق Beacon ثم أعد المحاولة.", ar.getString("finish setting up the beacon plugin, then retry."))
        assertEquals("النظام", ar.getString("system"))
        languages().forEach { language ->
            val value = catalog.getJSONObject(language).getString("the beacon plugin is ready.")
            assertTrue("$language keeps the name Beacon", "Beacon" in value)
        }
    }

    @Test fun theRetiredSentencesAreShownNowhere() {
        // The old sentences may stay in the catalog, but no screen passes them to uiText any more.
        val shown = listOf("Beacon is ready on your Hermes.", "Finish setting up Beacon on your Hermes dashboard, then retry.")
        val code = File(app, "src/main/java").walkTopDown().filter { it.extension == "kt" }.map { it.readText(Charsets.UTF_8) }.toList()
        shown.forEach { text -> assertTrue("\"$text\" is still shown", code.none { "uiText(\"$text\")" in it }) }
    }
}
