package dev.hermes.android

import android.app.Notification
import android.app.NotificationManager
import android.os.SystemClock
import dev.hermes.android.push.KeepConnectedService
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 473: the real service in the background against the in-process Hermes. Both tests fail on the app before 473
 * (`device-test.py --app-apk`, commit 79be39fe6) on what the owner sees, not on a missing class. Nothing here turns the screen on,
 * opens an activity or touches the network: each of those cuts the wait short by itself.
 */
class KeepConnectedHoldDeviceTest {
    /** NOTIFICATION_ID of the Keep connected service notice. */
    private val noticeId = 4082
    private val noticesPath = "/api/plugins/beacon/mobile/notifications/events"

    /** M2: five slow answers, then one connection that never opened: that one waits a second, not the five minutes the others earned. */
    @Test fun oneMissedConnectionAfterSlowAnswersIsBackWithinHalfAMinute() = withService { f ->
        val began = SystemClock.elapsedRealtime()
        f.native.pluginStatus = 503
        KeepConnectedService.setEnabled(f.app, f.oldAuth, true)
        // Tries at 0, 1, 3, 7 and 15 s; the sixth comes at about 31 s.
        fun slowAnswers() = f.native.rejectedRequests.count { it.optString("path") == noticesPath }
        await(f, "the fifth 503", 40_000) { slowAnswers() >= 5 && SystemClock.elapsedRealtime() - began > 14_000 }
        println("KEEP473_A slowAnswers=${slowAnswers()} afterMs=${SystemClock.elapsedRealtime() - began}")
        f.native.refuseConnection = true
        // One refused try makes two requests: the client repeats it once.
        await(f, "one refused try", 40_000) { f.native.refusedNotices.get() >= 2 }
        f.native.refuseConnection = false
        f.native.pluginStatus = null
        val released = SystemClock.elapsedRealtime()
        await(f, "the phone is back on its own", 30_000) { noticeText(f).contains("Connected") }
        println("KEEP473_A refusedAfterMs=${released - began} recoveredAfterMs=${SystemClock.elapsedRealtime() - released}")
    }

    /** M1 and the owner's screen: the phone slept an hour inside a held request, Beacon is opened, and the notice reads "Lost the connection". */
    @Test fun anUnlockAfterALongSleepAsksAgainAndTheNoticeSaysConnected() = withService { f ->
        KeepConnectedService.setEnabled(f.app, f.oldAuth, true)
        await(f, "connected first", 20_000) { noticeText(f).contains("Connected") }
        f.native.holdNoticesAnswers = true
        await(f, "a held request", 20_000) { f.native.noticesHeld.get() > 0 }
        val service = checkNotNull(f.active())
        val progress = field(service, "tryProgress")
        @Suppress("UNCHECKED_CAST") val startedAt = field(progress, "startedAt") as MutableMap<String, Long>
        assertTrue("a request is open: ${trail(f)}", startedAt.isNotEmpty())
        startedAt.keys.toList().forEach { key ->
            // Without the write mark the old app's own 60 s watchdog would hide the fault.
            progress.javaClass.getDeclaredMethod("requestStarted", String::class.java).apply { isAccessible = true }.invoke(progress, key)
            startedAt.computeIfPresent(key) { _, at -> at - 3_600_000 }
        }
        val held = f.native.noticesHeld.get()
        KeepConnectedService.forgetHeard()
        KeepConnectedService.startIfEnabled(f.app)
        await(f, "the notice reads as on the owner's phone", 10_000) { noticeText(f).contains("Lost the connection to Hermes") }

        // The unlock.
        service.javaClass.getDeclaredMethod("retryIfReconnecting").apply { isAccessible = true }.invoke(service)
        await(f, "the unlock asks Hermes again", 10_000) { f.native.noticesHeld.get() > held }
        f.native.holdNoticesAnswers = false
        val released = SystemClock.elapsedRealtime()
        await(f, "the notice says Connected again", 20_000) { noticeText(f).contains("Connected") }
        println("KEEP473_B noticeAfterMs=${SystemClock.elapsedRealtime() - released}")
    }

    private fun withService(test: (KeepConnectedUiTest.LifecycleFixture) -> Unit) = KeepConnectedUiTest.LifecycleFixture().use { f ->
        try {
            test(f)
        } finally {
            f.native.holdNoticesAnswers = false
            KeepConnectedService.setEnabled(f.app, f.oldAuth, false)
        }
    }

    private fun noticeText(f: KeepConnectedUiTest.LifecycleFixture): String = f.real.getSystemService(NotificationManager::class.java)
        .activeNotifications.firstOrNull { it.id == noticeId }?.notification?.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()

    private fun trail(f: KeepConnectedUiTest.LifecycleFixture) = "notice='${noticeText(f)}' status=${KeepConnectedService.status(f.app)} " +
        "refused=${f.native.refusedNotices.get()} held=${f.native.noticesHeld.get()} loop=${f.pollAlive()}"

    private fun await(f: KeepConnectedUiTest.LifecycleFixture, label: String, boundMillis: Long, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + boundMillis
        while (!condition()) {
            if (SystemClock.elapsedRealtime() >= end) throw AssertionError("$label within ${boundMillis / 1000} s: ${trail(f)}")
            Thread.sleep(20)
        }
    }

    private fun field(owner: Any, name: String): Any = owner.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(owner)!!
}
