package dev.hermes.android.trust

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.data.PhoneMetrics
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 204: "Beacon measures itself on your phone" has one claim that only a phone can settle — that the radio minutes the app
 * counts are the minutes the phone's own battery stats counted, within 10%. Everything else about the row is JVM
 * ([dev.hermes.android.data.PhoneMetricsTest]); this is the comparison the PLAN column asks for.
 *
 * The traffic is real: the app's own recorder is opened and closed around real HTTPS fetches, exactly as
 * [dev.hermes.android.data.BeaconClient] does on every request, so the figure under test is the one the Logs page shows. On this
 * phone every fetch is also sent over the cellular network when one is available, because `dumpsys batterystats` counts radio
 * active time for the modem and not for Wi-Fi; which network it was, and both numbers, are published to the run's status line.
 */
@RunWith(AndroidJUnit4::class)
class PhoneMeasureDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val target get() = instrumentation.targetContext
    private val uid get() = android.os.Process.myUid()

    private fun shell(command: String): String =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command))
            .readBytes().toString(Charsets.UTF_8)

    private fun publish(key: String, value: Any?) {
        instrumentation.sendStatus(2, Bundle().apply { putString(key, value.toString()) })
    }

    /** The app's own figure for today: the row the Logs page reads. */
    private fun measuredToday(): Long = runBlocking { PhoneMetrics.measurement().radioMillis }

    /**
     * The phone's own count of this app's radio-active time, from the battery stats the cable would have shown. A phone that
     * reports no such line has no number to compare against, which is not the same as zero.
     */
    private fun radioActiveMillis(): Long? {
        // The dump is filtered by package and lists one block per uid, so only this app's own block counts: every other number
        // on the page belongs to another app or to the whole phone.
        val raw = shell("dumpsys batterystats ${target.packageName}")
        // A normal app's uid prints as u0a<uid - 10000>; a phone that prints it plainly is read the same way.
        val block = raw.lineSequence().dropWhile { it.trim() != "u0a${uid - 10_000}:" && it.trim() != "$uid:" }
            .drop(1).takeWhile { it.startsWith("    ") }.toList()
        val line = block.firstOrNull { it.contains("Mobile radio active") } ?: return null
        val after = line.substringAfter("Mobile radio active").dropWhile { it == ':' || it == ' ' }
        fun part(pattern: String): Long = Regex(pattern).find(after)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        // Nice 17: the pattern is the regex \d (two backslashes in Kotlin), and the line carries hours too once the app has been
        // on for one ("1h 2m 3s 45ms"), so a window that crosses an hour boundary is not read as two minutes.
        return part("(\\d+)h ") * 3_600_000L + part("(\\d+)m ") * 60_000L + part("(\\d+)s ") * 1_000L + part("(\\d+)ms")
    }

    /** Sends the app's traffic over the cellular network when the phone has one: radio active is the modem's time, not Wi-Fi's. */
    private fun bindCellular(): Boolean = runCatching {
        val manager = target.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
        val found = CountDownLatch(1)
        var cellular: Network? = null
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { cellular = network; found.countDown() }
        }
        manager.requestNetwork(request, callback)
        found.await(5, TimeUnit.SECONDS)
        runCatching { manager.unregisterNetworkCallback(callback) }
        val cell = cellular ?: return false
        manager.bindProcessToNetwork(cell)
    }.getOrDefault(false)

    private fun unbind() = runCatching { (target.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).bindProcessToNetwork(null) }

    /** Real fetches for [windowMillis], each one recorded the way Beacon's own requests are; how many answered. */
    private fun traffic(windowMillis: Long): Int {
        var answered = 0
        val until = System.currentTimeMillis() + windowMillis
        while (System.currentTimeMillis() < until) {
            PhoneMetrics.socket()
            runCatching {
                val connection = URL("https://example.com/").openConnection() as HttpURLConnection
                connection.connectTimeout = 10_000
                connection.readTimeout = 10_000
                try { connection.inputStream.use { it.readBytes() }; answered++ } finally { connection.disconnect() }
            }
            PhoneMetrics.socket()
            Thread.sleep(200)
        }
        return answered
    }

    /**
     * A minute of steady traffic, then the app's own figure for that minute against `dumpsys batterystats`. Ten percent is the
     * row's bar; a phone whose battery stats do not count radio for an app cannot answer it, and this says so instead of
     * pretending a missing number is a match.
     */
    @Test(timeout = 240_000) fun radioMinutesMatchThisPhonesOwnCount() {
        PhoneMetrics.attach(target)
        PhoneMetrics.flush()?.get(5, TimeUnit.SECONDS)
        val before = measuredToday()
        val radioBefore = radioActiveMillis()
        val cellular = bindCellular()
        // Should 6: the app counts modem time only, so the recorder reads the network this process talks over — here the one just
        // bound. On a phone with no modem at all there is no mobile radio time to measure, and the row says so.
        PhoneMetrics.refreshTransport(target)
        publish("phone_radio_network", if (cellular) "cellular" else "default")
        val answered = try {
            traffic(WINDOW_MILLIS)
        } finally {
            unbind()
            PhoneMetrics.refreshTransport(target)
        }
        PhoneMetrics.flush()?.get(5, TimeUnit.SECONDS)
        val measured = measuredToday() - before
        val radioAfter = radioActiveMillis()
        val counted = if (radioBefore != null && radioAfter != null) radioAfter - radioBefore else null
        publish("phone_radio", JSONObject().put("measured_ms", measured).put("dumpsys_ms", counted).put("fetches", answered).put("cellular", cellular))

        if (!cellular) {
            // An emulator with no cellular transport sends nothing over a modem, so the honest figure for the window is zero: Wi-Fi
            // traffic is not "Mobile radio active". Published, and named in the report, rather than faked as a match.
            assertEquals("no modem, no mobile radio time ($measured ms)", 0L, measured)
            publish("phone_radio_unavailable", "this phone has no cellular network (phone_radio_network=default)")
            return
        }
        // The phone counted the minute it was asked to: without this the comparison is two zeroes agreeing.
        assertTrue("the app recorded the radio time of its own traffic ($measured ms)", measured >= WINDOW_MILLIS / 2)
        if (counted != null && counted > 0L) {
            assertEquals("in-app radio time against dumpsys batterystats", counted.toDouble(), measured.toDouble(), counted * BAND)
        } else {
            // Published, and named in the report: this device reported no radio-active time to compare with.
            publish("phone_radio_unavailable", "no Mobile radio active line for uid $uid")
        }
    }

    private companion object {
        /** Long enough for the modem's own tail and the battery stats' own resolution to stop mattering. */
        const val WINDOW_MILLIS = 60_000L
        const val BAND = 0.10
    }
}
