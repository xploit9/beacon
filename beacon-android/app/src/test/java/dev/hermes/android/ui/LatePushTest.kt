package dev.hermes.android.ui

import android.app.usage.UsageStatsManager
import com.google.firebase.messaging.RemoteMessage
import dev.hermes.android.data.WarmConditions
import dev.hermes.android.push.STOP_REMEMBERED_MILLIS
import dev.hermes.android.push.heldBackShown
import dev.hermes.android.push.keepConnectedPausedDue
import dev.hermes.android.push.pushRanLate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 224: Android's own reason for a late push. FCM hands the phone the priority a message was sent with and the one it arrived with, so a
 * high-priority notice that arrives normal was held back by the phone's standby state, which the app cannot see anywhere else. Counted
 * where the message arrives and shown in Notifications beside the background restriction and battery readings.
 */
class LatePushTest {
    @Test fun aPushSentHighAndDeliveredNormalIsTheOneAndroidHeldBack() {
        assertTrue(pushRanLate(RemoteMessage.PRIORITY_HIGH, RemoteMessage.PRIORITY_NORMAL))
        assertFalse("a push that kept its priority was not held", pushRanLate(RemoteMessage.PRIORITY_HIGH, RemoteMessage.PRIORITY_HIGH))
        assertFalse("a quiet push is sent normal", pushRanLate(RemoteMessage.PRIORITY_NORMAL, RemoteMessage.PRIORITY_NORMAL))
        assertFalse("Android never raises a priority", pushRanLate(RemoteMessage.PRIORITY_NORMAL, RemoteMessage.PRIORITY_HIGH))
    }

    @Test fun theCountReadsAsLateAlertsInNotifications() {
        assertEquals("Late alerts: 2", missedAlertsText(2, "Late alerts"))
        assertEquals("Late alerts", missedAlertsText(0, "Late alerts"))
    }

    // --- Why: what Android itself says while the page is open ---

    private fun hold(bucket: Int = UsageStatsManager.STANDBY_BUCKET_ACTIVE, network: WarmConditions = WarmConditions(), serviceRunning: Boolean = false, signedOut: Boolean = false) =
        androidHold(bucket, network, serviceRunning, signedOut)

    @Test fun eachReasonAloneGivesTheVerdictAndThePageThatEndsIt() {
        assertEquals(AndroidHold.AppInfo, hold(bucket = UsageStatsManager.STANDBY_BUCKET_RESTRICTED))
        assertEquals(AndroidHold.DataSaver, hold(network = WarmConditions(metered = true, dataSaver = true)))
    }

    @Test fun dataSaverHoldsNothingBackOnWifiWhileKeepConnectedRunsOrWhileItIsSignedOut() {
        assertNull("Data Saver leaves Wi-Fi alone", hold(network = WarmConditions(dataSaver = true)))
        assertNull("a running foreground service is let through", hold(network = WarmConditions(metered = true, dataSaver = true), serviceRunning = true))
        assertNull("a signed-out Keep connected stops by itself", hold(network = WarmConditions(metered = true, dataSaver = true), signedOut = true))
        assertNull("a metered network alone", hold(network = WarmConditions(metered = true)))
    }

    @Test fun nothingHeldBackGivesNoVerdict() {
        listOf(UsageStatsManager.STANDBY_BUCKET_ACTIVE, UsageStatsManager.STANDBY_BUCKET_WORKING_SET, UsageStatsManager.STANDBY_BUCKET_FREQUENT,
            // Opening Beacon leaves this bucket, so the page never reads it.
            UsageStatsManager.STANDBY_BUCKET_RARE, 0).forEach { assertNull("bucket $it", hold(bucket = it)) }
    }

    // --- A paused try: whose doing it was, and how long its time is said ---

    private fun due(waiting: Long?, held: Boolean = true, elapsed: Long = 600_000, failed: Boolean = false, now: Long = 1_000_000, lost: Boolean = false) =
        keepConnectedPausedDue(waiting, held, elapsed, 30_000, failed, now, lost)

    @Test fun aPausedHeldTryGivesTheTimeItsAnswerWasDueAndALaterFailureTakesItBack() {
        assertEquals("when it was due, not when the phone woke", 430_000L, due(null))
        assertEquals("a try that answers in its time keeps it", 430_000L, due(430_000, held = false, elapsed = 100))
        assertNull("a computer asleep or a dead tunnel is not Android's doing", due(430_000, held = false, elapsed = 100, failed = true))
        assertNull("only the held request counts", due(null, held = false))
        assertNull("a request open when the network under the VPN went gives no time", due(null, lost = true))
        assertEquals("of two pauses the first stays", 430_000L, due(430_000, now = 5_000_000))
        assertEquals("a paused try that failed keeps it for the next one to say", 430_000L, due(430_000, failed = true))
    }

    @Test fun theTimeIsSaidForTwelveHours() {
        val at = 1_000_000L
        assertEquals(at, heldBackShown(at, at + STOP_REMEMBERED_MILLIS))
        assertEquals(0L, heldBackShown(at, at + STOP_REMEMBERED_MILLIS + 1))
        assertEquals("a time still to come", 0L, heldBackShown(at, at - 1))
    }
}
