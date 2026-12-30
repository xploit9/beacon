package dev.hermes.android.push

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import dev.hermes.android.ui.StrictMaker
import dev.hermes.android.ui.backgroundScreens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 140: a real background kill offers Beacon's keep-running page once, with its actual time. */
class KillDetectorTest {
    private val now = 10_000_000L
    private val stop = "Stopped by Android" to now - 60_000L

    @Test fun theFirstMagicOsStopIsTheOnlyOneThatOffersFix() {
        assertTrue(killFixDue(StrictMaker.HONOR, stop, shown = false, true, now))
        assertFalse(killFixDue(StrictMaker.HONOR, stop, shown = true, true, now))
    }

    @Test fun otherStopsOtherMakersAndInactiveKeepConnectedDoNotOfferFix() {
        assertFalse(killFixDue(StrictMaker.HONOR, "Force-stopped" to now, false, true, now))
        assertFalse(killFixDue(StrictMaker.HONOR, null, false, true, now))
        assertFalse(killFixDue(StrictMaker.SAMSUNG, stop, false, true, now))
        assertFalse(killFixDue(null, stop, false, true, now))
        assertFalse(killFixDue(StrictMaker.HONOR, stop, false, keepConnectedEnabled = false, now))
        assertFalse(killFixDue(StrictMaker.HONOR, stop.copy(second = now + 1), false, true, now))
        assertFalse(killFixDue(StrictMaker.HONOR, stop.copy(second = now - STOP_REMEMBERED_MILLIS - 1), false, true, now))
    }

    @Test fun aKillFiveMinutesBeforeTheRestartStillOffersFixAndATwoDayOldStopDoesNot() {
        assertTrue("a kill at 02:00 followed by a push at 02:05 still qualifies",
            killFixDue(StrictMaker.HONOR, "Stopped by Android" to now - 5 * 60_000L, false, true, now))
        assertTrue("twelve hours is the edge",
            killFixDue(StrictMaker.HONOR, "Stopped by Android" to now - STOP_REMEMBERED_MILLIS, false, true, now))
        assertFalse("two days ago must not read at 03:12",
            killFixDue(StrictMaker.HONOR, "Stopped by Android" to now - 2 * 24 * 3_600_000L, false, true, now))
        assertEquals("the remembered window is twelve hours", 12 * 3_600_000L, STOP_REMEMBERED_MILLIS)
    }

    @Test fun onlyBackgroundSystemStopsQualify() {
        val background = ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED
        val foreground = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
        assertEquals("Stopped by Android", backgroundStopLabel(ApplicationExitInfo.REASON_LOW_MEMORY, background))
        assertEquals("Stopped by Android", backgroundStopLabel(ApplicationExitInfo.REASON_FREEZER, background))
        assertNull("foreground exit is not a background stop", backgroundStopLabel(ApplicationExitInfo.REASON_LOW_MEMORY, foreground))
        assertNull("an update never offers Fix", backgroundStopLabel(ApplicationExitInfo.REASON_PACKAGE_UPDATED, background))
        assertEquals("Force-stopped", backgroundStopLabel(ApplicationExitInfo.REASON_USER_STOPPED, background))
    }

    @Test fun theFixLineNamesTheRealTimeAndOpensTheKeepRunningPage() {
        assertEquals("Your phone stopped Beacon at 03:12 · Fix", killFixText(KILL_FIX_NOTICE, "03:12"))
        assertFalse("no invented last night", "last night" in KILL_FIX_NOTICE)
        assertEquals("beacon://keep-running", KILL_FIX_DEEP_LINK)
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run this check from the Beacon app, Android project or repository root."
        }
        val source = File(app, "src/main/java/dev/hermes/android/push/KillDetector.kt").readText()
        assertTrue("the tap opens Beacon's own keep-running route", "Uri.parse(KILL_FIX_DEEP_LINK)" in source && "BeaconActivity::class.java" in source)
        assertFalse("no hard-coded maker screen", "backgroundScreens" in source || "setClassName" in source)
    }

    @Test fun processStartChecksTheDetectorAfterTheExitRecordLoads() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run this check from the Beacon app, Android project or repository root."
        }
        val source = File(app, "src/main/java/dev/hermes/android/BeaconApplication.kt").readText().replace("\r\n", "\n")
        val record = source.indexOf("DeliveryLog.recordProcessExit(this@BeaconApplication)")
        val detector = source.indexOf("KillDetector.showIfNeeded(this@BeaconApplication)")
        assertTrue("the exit record is loaded first", record > 0)
        assertTrue("then the detector runs", detector > record)
    }

    @Test fun fixLandsOnTheNotificationsPageThatUsesTheMakerHelperAndOlderHonorFallback() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run this check from the Beacon app, Android project or repository root."
        }
        val activity = File(app, "src/main/java/dev/hermes/android/BeaconActivity.kt").readText()
        assertTrue("the notification's keep-running link is dispatched by BeaconActivity", "host.equals(\"keep-running\", true)" in activity)
        assertTrue("it lands on the Notifications & Keep connected page", "pendingSettingsPage = \"Notifications\"" in activity && "model.more(page)" in activity)
        val notifications = File(app, "src/main/java/dev/hermes/android/ui/NotificationSettings.kt").readText()
        assertTrue("that page uses the shared maker helper", "BackgroundStep.AutoLaunch -> if (!openMakerBackgroundSettings(context))" in notifications)
        assertTrue("older Honor phones keep Huawei's fallback screens", backgroundScreens(StrictMaker.HONOR).containsAll(backgroundScreens(StrictMaker.HUAWEI)))
    }
}
