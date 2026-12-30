package dev.hermes.android.ui

import dev.hermes.android.data.AppLog
import dev.hermes.android.data.CHECKPOINT_PRUNE_ACTION
import dev.hermes.android.data.NativeHermesSettingsState
import dev.hermes.android.data.NativeServerActionRun
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/** The Settings and work pages audit of 24 Dec 2026. */
class PagesAuditShouldsTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main").isDirectory })
    private fun source(name: String) = File(app, "src/main/java/dev/hermes/android/ui/$name").readText()

    /** Digits the phone's region would write in Arabic-Indic. */
    private fun <T> inEgypt(block: () -> T): T {
        val before = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("ar-EG-u-nu-arab"))
        return try { block() } finally { Locale.setDefault(before) }
    }

    @Test fun aCommandThatHermesBlocksAtOnceReadsNotAllowed() {
        assertEquals("Not allowed", ProfileHermesFieldChoiceLabels["deny"])
        assertEquals("Not allowed", profileHermesSpec("schedule-approval")!!.choiceLabels["deny"])
    }

    @Test fun aFirstReadThatTimedOutShowsRetryNotThePlaceholder() {
        assertTrue(hermesSettingsReadFailed(NativeHermesSettingsState(errorDetail = "timed out")))
        assertFalse(hermesSettingsReadFailed(NativeHermesSettingsState()))
        assertFalse(hermesSettingsReadFailed(NativeHermesSettingsState(errorDetail = "refused", errorKey = "timezone")))
    }

    @Test fun theVaultForgetsItsRunningFlagsWithTheScreenOff() {
        val resets = source("NativeVault.kt").lines().filter { "finally {" in it && ("state.loading = false" in it || "state.busy = false" in it) }
        assertEquals(2, resets.size)
        assertFalse(resets.any { "current()" in it })
    }

    @Test fun timesSentToHermesKeepWesternDigits() = inEgypt {
        assertEquals("22:05", proactiveTimeValue(22, 5))
        assertEquals("07:00", proactiveTimeValue(7, 0))
        assertTrue(AppLog.timeOfDay(0).matches(Regex("[0-9]{2}:[0-9]{2}")))
    }

    @Test fun anUpdateStepIsNamedInTheOwnersLanguage() {
        assertTrue("SettingsValueRow(uiText(updateStepWord(step.name))" in source("NativeServerSettings.kt"))
    }

    @Test fun anotherProfilesSkillsAndMemoryGoThroughItsOwnClient() {
        val page = source("NativePhonePreferences.kt").substringBefore("fun NativeServerPage")
        assertFalse("the signed-in client refuses another profile", "vm.load(" in page || "vm.action(" in page || "vm.client?.let" in page)
        assertTrue("vm.loadSettingsProfile(pendingKey" in page && "vm.profileSettingsClient(profile)" in page)
    }

    @Test fun aKeyNotYetJudgedGoesBackWhenTheVoicePageIsLeft() {
        val page = source("VoiceSetupPages.kt")
        assertTrue("replaced?.let { runCatching { store.saveKey(provider, it) } }" in page.substringAfter("onDispose {").substringAfter("onDispose {"))
        assertTrue(page.indexOf("if (entered.isNotEmpty()) replaced = previous") < page.indexOf("store.saveKey(provider, entered)"))
    }

    @Test fun checkInCallsOutliveTheirPageAndStalePhonesAreAskedAbout() {
        val page = source("BeaconSettings.kt")
        assertTrue("vm.viewModelScope.launch" in page.substringAfter("fun changeCheckups").substringBefore("updateCheckups(source"))
        assertTrue("onRemoveStale = { pendingRemoveStale = true }" in page)
    }

    @Test fun aPruneThatHermesAbortedIsSaidInOneSentence() {
        val output = listOf("Delete these orphan projects? [y/N] Aborted.")
        assertTrue(pruneAborted(NativeServerActionRun(name = CHECKPOINT_PRUNE_ACTION, exitCode = 1, lines = output)))
        assertFalse(pruneAborted(NativeServerActionRun(name = CHECKPOINT_PRUNE_ACTION, exitCode = 0, lines = listOf("Freed 2 MB"))))
        assertFalse(pruneAborted(NativeServerActionRun(name = "doctor", lines = output)))
        assertTrue("onClick = { confirmPrune = true }" in source("NativeServerActions.kt"))
    }

    @Test fun bothModelPickersBuildAProvidersRowsACardAtATime() {
        val pickers = source("NativeCatalog.kt")
        assertTrue("section.models.chunked(ModelsPerCard)" in pickers)
        assertFalse("section.models.forEachIndexed" in pickers)
    }

    @Test fun theSpeechModelAndTheTidyUpGapAreNamedForWhatTheyHold() {
        assertEquals("Model", ProfileHermesSubfieldLabels["stt.local.model"])
        assertEquals("Hours between runs", ProfileHermesSubfieldLabels["curator.interval_hours"])
    }

    @Test fun aDeleteNamesWhatGoes() {
        assertTrue("explanation = scheduleTitle(job" in source("TasksScreen.kt"))
        assertTrue("note = node.label" in source("NativeLearningGraphUi.kt"))
    }

    @Test fun aWaitWithNoListedWorkDoesNotEndOnFor() {
        val page = source("NativeServerSettings.kt")
        assertTrue("if (work.isBlank()) \"\"" in page && "onOpenWork != null && it.waiting" in page)
    }

    @Test fun anEmptySearchTranslatesNothing() {
        assertTrue("if (query.isBlank()) emptyList() else shownSettingsEntries(" in source("MoreScreen.kt"))
    }
}
