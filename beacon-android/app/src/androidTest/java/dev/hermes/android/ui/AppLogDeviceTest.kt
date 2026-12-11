package dev.hermes.android.ui

import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.data.AppLog
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativePairing
import dev.hermes.android.voice.DemoCallSignIn
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Lane applog, against the isolated demo Hermes: a real java.io crash row, a request failure and the Settings "Send now"
 * marker all reach the demo Hermes' agent.log under beacon.phone (the failure also in errors.log). The host reads those files.
 */
class AppLogDeviceTest {
    private lateinit var app: BeaconApplication
    private lateinit var client: BeaconClient
    private lateinit var logFile: File
    private lateinit var crashFile: File
    private val signIn = DemoCallSignIn("beaconAppLog")

    @get:org.junit.Rule(order = 0)
    val demoSession = signIn

    @Before fun prepareLog() = kotlinx.coroutines.runBlocking {
        assumeTrue("Opt-in: device-test.py --isolated --arg beaconAppLog=1", InstrumentationRegistry.getArguments().getString("beaconAppLog") == "1")
        app = ApplicationProvider.getApplicationContext()
        val origin = signIn.origin
        check(origin.isNotBlank() && signIn.staged)
        client = BeaconClient(app.auth.read(origin), app.auth, persistContext = false)
        if (NativePairing.deviceId(app, client.scope) == null) {
            // The shared demo keeps every isolated run's linked phone; its 32-phone cap is real. Retire only this emulator's own
            // phones that have not been seen for a week (synthetic demo data), so this run links one phone.
            val stale = android.os.Build.MODEL
            NativePairing.devices(client).filter { it.name == stale }
                .filter { (it.lastSeen.toDoubleOrNull() ?: 0.0) < (System.currentTimeMillis() / 1000.0 - 7 * 24 * 3_600) }
                .forEach { NativePairing.remove(client, it.id) }
            checkNotNull(NativePairing.link(app, client, explicit = true)) { "the phone did not link to the demo Hermes" }
        }
        logFile = File(app.noBackupFilesDir, "app-log-device-test.json")
        crashFile = File(app.noBackupFilesDir, "app-log-device-test-crash.txt")
        runCatching { logFile.delete() }
        runCatching { crashFile.delete() }
        AppLog.resetForTest()
        AppLog.open(logFile, crashFile)
        AppLog.enabled = true
    }

    @After fun clean() {
        AppLog.resetForTest()
        runCatching { client.closeNative() }
        runCatching { logFile.delete() }
        runCatching { crashFile.delete() }
    }

    @Test(timeout = 120_000) fun aCrashRowAndASendNowMarkerBothReachTheDemoHermes() = kotlinx.coroutines.runBlocking {
        val error = java.io.IOException("synthetic crash message").apply {
            stackTrace = arrayOf(StackTraceElement("dev.hermes.android.data.AppLog", "open", "AppLog.kt", 37))
        }
        AppLog.crash(error)
        assertTrue("the crash file is written at the crash", crashFile.isFile)
        AppLog.resetForTest()
        AppLog.open(logFile, crashFile)
        AppLog.enabled = true
        AppLog.recover()
        val crash = AppLog.snapshot().single()
        assertEquals("crash", crash.event)
        assertTrue(crash.detail, crash.detail.contains("java.io.IOException"))
        assertTrue(crash.detail, crash.detail.contains("AppLog.kt"))
        assertFalse("the crash message is never kept", crash.detail.contains("synthetic crash message"))

        val crashBatch = AppLog.snapshot()
        assertEquals(AppLog.SendResult.Accepted, client.sendAppLog(crashBatch))
        AppLog.accepted(crashBatch, System.currentTimeMillis())

        AppLog.requestFailed("GET", "/api/sessions/0123456789abcdef0123456789abcdef", SocketTimeoutException("synthetic"), 30_012)
        var markerAt = 0L
        var sent: List<AppLog.Row> = emptyList()
        AppLog.sendWithResult { rows ->
            sent = rows
            client.sendAppLog(rows)
        }
        val done = CountDownLatch(1)
        var ok = false
        AppLog.sendNow { accepted ->
            ok = accepted
            done.countDown()
        }
        assertTrue("Send now answered", done.await(60, TimeUnit.SECONDS))
        assertTrue("the demo Hermes accepted the marker batch", ok)
        val marker = sent.lastOrNull { it.event == "send_now" }
        assertNotNull("the marker is in the sent batch", marker)
        markerAt = marker!!.at
        assertEquals("an accepted batch leaves nothing behind", 0, AppLog.waiting())
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("applog_marker", AppLog.timeOfDay(markerAt))
            putLong("applog_marker_ms", markerAt)
            putInt("applog_rows", sent.size)
        })
    }
}
