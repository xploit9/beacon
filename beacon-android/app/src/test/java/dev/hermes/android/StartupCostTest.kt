package dev.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * 199 and 203: what a start costs and when Android is told it is done. The translations are split at build time so a start parses one
 * language and not sixteen, the cache sweeps run at most once a day, and "fully drawn" is reported once, after the open chat's
 * transcript has rows.
 */
class StartupCostTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "build.gradle.kts").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private val gradle = File(app, "build.gradle.kts").readText()
    private val application = File(app, "src/main/java/dev/hermes/android/BeaconApplication.kt").readText()
    private val preferences = File(app, "src/main/java/dev/hermes/android/ui/NativePreferences.kt").readText()

    // 199: the build writes one translation file per language.
    @Test fun theBuildWritesOneTranslationFilePerLanguage() {
        assertTrue("the split task runs for every build", gradle.contains("tasks.register<SplitLocaleAssets>(\"splitLocaleAssets\")"))
        assertTrue("its output is a packaged asset directory", gradle.contains("variant.sources.assets?.addGeneratedSourceDirectory"))
        // The 5.4 MB master stays the source every translator and every check reads; it is not shipped.
        assertTrue("the master is not an asset of the APK", gradle.contains("ignoreAssetsPattern = \"native-locales.json\""))
        assertTrue("one file is written for each language", gradle.contains("all.forEach { (language, strings) ->"))
    }

    // 199: a start reads the phone's own language and no other.
    @Test fun aStartReadsOnlyThePhonesLanguage() {
        assertTrue("each language is read from its own file", application.contains("assets.open(\"native-locales/\$wanted.json\")"))
        assertTrue("English reads nothing", application.contains("if (wanted == \"en\") org.json.JSONObject()"))
        assertFalse("the master is never opened by the app", application.contains("assets.open(\"native-locales.json\")"))
        // The screen asks for the language it draws in, and a language change starts from empty rather than the old words.
        assertTrue("the screen asks for its own language", preferences.contains("app.readTranslations(language)"))
        assertTrue("a new language starts empty", preferences.contains("value = app.cachedTranslations(language)"))
    }

    // 199: a Beacon set to a language of its own warms that language, not the phone's, so no cold start paints English first.
    @Test fun theStartWarmsTheLanguageBeaconDrawsIn() {
        assertTrue("the start uses the overlay's app-aware locale", application.contains("nativeLanguageFor(dev.hermes.android.assist.overlayLocale(this@BeaconApplication))"))
    }

    // V-I: the first screen waits for no file, scheduler or sealed row it does not need.
    @Test fun aStartLeavesItsUpkeepToTheBackground() {
        val start = application.substringAfter("override fun onCreate() {")
        val main = start.substringBefore("startup.launch {")
        val background = start.substringAfter("startup.launch {").substringBefore("if (BuildConfig.FIREBASE_APP_ID")
        listOf("stalls.replayPurges()", "updates.schedule()", "shortcuts.publishSaved(").forEach {
            assertFalse("$it holds the first screen", main.contains(it))
            assertTrue("$it still runs at every start", background.contains(it))
        }
        assertTrue("the icon's menu comes after what brings calls and notices back", background.indexOf("shortcuts.publishSaved(") > background.indexOf("KeepConnectedService.startIfEnabled("))
        assertTrue("and does not wait for the daily sweep", background.indexOf("shortcuts.publishSaved(") < background.indexOf("if (housekeepingDue("))
    }

    @Test fun housekeepingRunsAtMostOnceADay() {
        val now = 1_000_000_000_000L
        assertTrue("a phone that has never swept does", dev.hermes.android.housekeepingDue(0, now))
        assertFalse("a start just after one does not", dev.hermes.android.housekeepingDue(now - 60_000, now))
        assertFalse("nor does one an hour before the day", dev.hermes.android.housekeepingDue(now - 23 * 3_600_000L, now))
        assertTrue("a day later does", dev.hermes.android.housekeepingDue(now - 24 * 3_600_000L, now))
        assertTrue("a clock that moved backwards sweeps rather than skip for longer than a day", dev.hermes.android.housekeepingDue(now + 60_000, now))
        // Every cache walk of a start sits behind that one answer.
        assertTrue("the sweeps are gated", application.contains("if (housekeepingDue(housekeeping.getLong(HOUSEKEEPING_LAST_RUN, 0), System.currentTimeMillis()))"))
        listOf("removeLegacyIncidentJournal", "ChatAttachmentStore.sweep", "cache.trim()", "sweepTemporaryCache").forEach {
            assertTrue("$it runs only when due", application.indexOf(it) > application.indexOf("if (housekeepingDue("))
        }
        // The picked-file sweep no longer starts its own thread on every process start.
        assertFalse("no sweep runs outside the day", application.contains("Thread { runCatching { dev.hermes.android.data.ChatAttachmentStore.sweep() } }.start()"))
    }

    // 203: the activity reports fully drawn once, when an authenticated transcript or the home list has rows.
    @Test fun fullyDrawnIsReportedOnceAfterTheTranscriptShows() {
        val activity = File(app, "src/main/java/dev/hermes/android/BeaconActivity.kt").readText()
        assertTrue(activity.contains("ui.authenticated && (chat.messages.isNotEmpty() || ui.sessions.isNotEmpty() && ui.showSessions &&"))
        assertTrue(activity.contains("this@BeaconActivity.reportFullyDrawn()"))
    }

    // 203: the numbers come from a benchmark module, and its startup metric carries the full-display figure.
    @Test fun theBenchmarkModuleMeasuresStartsAndScrolling() {
        assertTrue("the module is part of the build", File(app, "../settings.gradle.kts").readText().contains("include(\":benchmark\")"))
        val benchmark = File(app, "../benchmark/src/main/java/dev/hermes/android/benchmark/StartupBenchmark.kt").readText()
        listOf("StartupMode.COLD", "StartupMode.WARM", "StartupMode.HOT", "StartupTimingMetric()", "FrameTimingMetric()").forEach {
            assertTrue(it, benchmark.contains(it))
        }
        assertTrue("the profile numbers are per release", File(app, "../benchmark/build.gradle.kts").readText().contains("benchmark-macro-junit4"))
        assertTrue("the target is profileable for shell metrics", File(app, "src/benchmark/AndroidManifest.xml").readText().contains("profileable android:shell=\"true\""))
    }

    // 201: hidden, the app drops decoded pictures; deeper pressure drops the rest.
    @Test fun aHiddenAppDropsItsDecodedPicturesAndOtherProfilesScreens() {
        assertTrue("the app listens to Android's memory advice", application.contains("class BeaconApplication : Application(), android.content.ComponentCallbacks2"))
        assertTrue("hidden is the level it acts on", application.contains("TRIM_MEMORY_UI_HIDDEN"))
        assertTrue("decoded pictures go when hidden", application.contains("dev.hermes.android.ui.MediaCache.clearPictures()"))
        assertTrue("under pressure the full media cache goes", application.contains("dev.hermes.android.ui.MediaCache.clear()"))
        assertTrue("so do the screens of profiles this run left", application.contains("dropKeptProfileScreens?.invoke()"))
        assertTrue("under pressure the row cache shrinks too", application.contains("shrinkRowCache?.invoke()"))
        val viewModel = File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
        assertTrue("the open screen keeps no pictures itself", viewModel.contains("app.dropKeptProfileScreens = dropScreensWhenHidden"))
        assertTrue("a cleared screen lets go of both hooks", viewModel.contains("if (app.dropKeptProfileScreens === dropScreensWhenHidden) app.dropKeptProfileScreens = null"))
        // 201: no test asserts a REASON_MEMORY_LIMITER line, because no installed platform has that constant: android-36 and
        // android-37.0 both lack it, so mapping it would mean inventing a number. Recorded in the report instead.
    }
}
