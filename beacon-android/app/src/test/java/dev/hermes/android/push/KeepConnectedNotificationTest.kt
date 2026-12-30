package dev.hermes.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class KeepConnectedNotificationTest {
    private val root = listOf(File("src/main/java/dev/hermes/android"), File("app/src/main/java/dev/hermes/android"),
        File("beacon-android/app/src/main/java/dev/hermes/android")).first { it.isDirectory }
    private fun source(path: String) = File(root, path).readText().replace("\r\n", "\n")

    @Test fun theNoticeIsBeaconsStatusLineAndCarriesTheHeardTime() {
        val connected = keepConnectedNoticePlan(KeepConnectedService.STATUS_CONNECTED, "", online = true, heardAt = 1234)
        assertEquals("Connected", connected.body)
        assertFalse(connected.progress)
        assertEquals(listOf(KeepConnectedNoticeAction.Stop, KeepConnectedNoticeAction.Talk), connected.actions)
        assertEquals(1234L, connected.whenMillis)
        assertTrue(source("push/KeepConnectedService.kt").contains(".setContentTitle(serviceText(context, \"Beacon\"))"))
    }

    @Test fun reconnectingShowsProgressAndUnreachableAddsTailscaleBesideStop() {
        val unreachable = keepConnectedNoticePlan(KeepConnectedService.STATUS_RECONNECTING, "Could not reach Hermes", true, 99, offerTailscale = true)
        assertEquals("Can't reach Hermes. Retrying…", unreachable.body)
        assertTrue(unreachable.progress)
        // 411: Open Tailscale joins Stop and Talk; the owner can always stop Keep connected from the shade.
        assertEquals(listOf(KeepConnectedNoticeAction.OpenTailscale, KeepConnectedNoticeAction.Stop, KeepConnectedNoticeAction.Talk), unreachable.actions)
        assertEquals(99, unreachable.whenMillis)
        val withoutTailscale = keepConnectedNoticePlan(KeepConnectedService.STATUS_RECONNECTING, "Could not reach Hermes", true, 99)
        assertEquals(listOf(KeepConnectedNoticeAction.Stop, KeepConnectedNoticeAction.Talk), withoutTailscale.actions)

        val dropped = keepConnectedNoticePlan(KeepConnectedService.STATUS_RECONNECTING, "", true, 0, offerTailscale = true)
        assertTrue(dropped.progress)
        assertEquals(listOf(KeepConnectedNoticeAction.Stop, KeepConnectedNoticeAction.Talk), dropped.actions)
        assertEquals(0L, dropped.whenMillis)
        assertEquals(77L, keepConnectedNoticePlan(KeepConnectedService.STATUS_STARTING, "", true, 77).whenMillis)
        val builder = source("push/KeepConnectedService.kt")
        assertTrue(builder.contains("keepConnectedNoticePlan("))
        assertTrue(builder.contains("plan.progress"))
        assertTrue(builder.contains("plan.whenMillis"))
        assertTrue(builder.contains("tailnetOrigin(origin)"))
        assertTrue(builder.contains("tailscalePending(context)"))
    }

    @Test fun statusAndNoticeUpdatesShareOneLockSoAnOlderSpinnerCannotBePostedLast() {
        val service = source("push/KeepConnectedService.kt")
        assertTrue(service.contains("private val noticeLock = Any()"))
        val update = service.substringAfter("private fun updateNotification() {").substringBefore("\n    }")
        assertTrue(update.contains("synchronized(noticeLock) {"))
        assertTrue(update.contains("notify(NOTIFICATION_ID, connectionNotification(this))"))
        val status = service.substringAfter("private fun setStatus(context: Context, status: String, reason: String = \"\") {")
            .substringBefore("activeInstance?.updateNotification()")
        val lock = status.indexOf("synchronized(noticeLock)")
        assertTrue(lock >= 0 && lock < status.indexOf("prefs.edit()"))
    }

    @Test fun theConnectedChannelFollowsTheAppLanguageEvenWhenItAlreadyExists() {
        val service = source("push/KeepConnectedService.kt")
        assertFalse("the existing channel is never renamed after a language change",
            service.contains("if (manager.getNotificationChannel(CHANNEL_ID) == null)"))
        assertTrue("the connected channel name is still fixed English",
            service.contains("NotificationChannel(CHANNEL_ID, serviceText(context, \"Keep connected\")"))
        assertTrue("the connected channel description is still fixed English",
            service.contains("description = serviceText(context, \"Keeps you reachable for incoming calls.\")"))
    }
}
