package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.ReachNetwork
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/** Settings-trust batch 6: setup rows 73, 75, 86, 87 and 88. No real audio, clipboard content or network is used. */
class SettingsTrustBatch6SetupTest {
    @Test fun closingSetupCancelsItsBrowserSignIn() {
        val model = java.io.File("src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
        val close = model.substringAfter("fun cancelSetupWizard()").substringBefore("fun finishSetupWizard")
        assertTrue("Back must cancel the setup-owned sign-in job", "cancelSetupSignIn()" in close)
        val signIn = model.substringAfter("fun signIn(context: Context)").substringBefore("private suspend fun restoreCachedOwner")
        assertTrue("a cancelled exchange cannot start a connection",
            signIn.indexOf("ensureActive()") in 0 until signIn.indexOf("connectSetup(signedIn)"))
    }

    private class FakeMicSource(private val accepts: Boolean = true) : SetupMicSource {
        var starts = 0
        var stops = 0
        var listener: ((Float) -> Unit)? = null
        override fun start(onLevel: (Float) -> Unit): Boolean {
            starts++
            if (!accepts) return false
            listener = onLevel
            return true
        }
        override fun stop() {
            stops++
            listener = null
        }
        fun emit(level: Float) { listener?.invoke(level) }
    }

    @Test fun microphoneSensorNeedsPermissionAndFollowsFakeLevels() {
        var granted = false
        val source = FakeMicSource()
        val sensor = MicSetupSensor({ granted }, source)
        assertFalse(sensor.setActive(true))
        assertFalse(sensor.running)
        assertEquals(0f, sensor.level, 0f)
        assertEquals(0, source.starts)

        granted = true
        assertTrue(sensor.setActive(true))
        assertTrue(sensor.running)
        assertEquals(1, source.starts)
        source.emit(.75f)
        assertEquals(.75f, sensor.level, .0001f)
        source.emit(2f)
        assertEquals(1f, sensor.level, 0f)

        granted = false
        assertFalse(sensor.setActive(true))
        assertFalse(sensor.running)
        assertEquals(0f, sensor.level, 0f)
        assertTrue(source.stops >= 1)
    }

    @Test fun micLevelInputAndDustResponseStayBounded() {
        val quiet = setupMicLevelFromRms(.0001f)
        val loud = setupMicLevelFromRms(.2f)
        assertTrue(quiet in 0f..1f && loud in 0f..1f)
        assertTrue(loud > quiet)
        assertEquals(0f, setupMicLevelFromRms(Float.NaN), 0f)
        assertTrue(setupMicDustScale(0f, .2f) < setupMicDustScale(1f, .2f))
        assertEquals(1f, setupMicDustScale(9f, 9f), 0f)
    }

    @Test fun permissionGrantsStayOnPreviewForVoiceAndNotificationTest() {
        assertTrue(setupPermissionGrantStays("permission-microphone"))
        assertTrue(setupPermissionGrantStays("permission-notifications"))
        assertFalse(setupPermissionGrantStays("permission-full-screen"))
        assertTrue(setupNotificationTestOffered("permission-notifications", allowed = true))
        assertFalse(setupNotificationTestOffered("permission-notifications", allowed = false))
        assertFalse(setupNotificationTestOffered("permission-microphone", allowed = true))
    }

    @Test fun clipboardTextIsOfferedForPaste() {
        assertTrue(clipboardOffersPaste(listOf("text/plain")))
        assertTrue(clipboardOffersPaste(listOf("text/plain", "text/html")))
        assertFalse(clipboardOffersPaste(listOf("image/png")))
        assertFalse(clipboardOffersPaste(emptyList()))
    }

    @Test fun probeFailuresNameTailscaleOrOfflineWithRetry() {
        val tailnet = "https://computer.example.ts.net"
        val online = ReachNetwork("wifi", vpn = false, internetValidated = true)
        val airplane = ReachNetwork("none", vpn = false, internetValidated = false)
        val vpn = online.copy(vpn = true)
        assertEquals("Tailscale is off", setupProbeFailureMessage(IOException("timeout"), tailnet, online))
        assertEquals("You're offline", setupProbeFailureMessage(IOException("timeout"), tailnet, airplane))
        assertEquals("You're offline", setupProbeFailureMessage(ConnectException("offline"), tailnet, airplane))
        assertEquals("Your computer may be asleep, or Tailscale is stuck.", setupProbeFailureMessage(IOException("timeout"), tailnet, vpn))
        // A network Android has not confirmed is not "offline": the home without internet, the hotel page.
        assertEquals("Tailscale is off", setupProbeFailureMessage(IOException("timeout"), tailnet, ReachNetwork("none", unconfirmed = true)))
        assertEquals("You're offline", setupProbeFailureMessage(ConnectException("offline"), "https://hermes.example", ReachNetwork("none", internetValidated = false)))
        assertEquals("Can't reach Hermes. Check your network or VPN, then Retry.",
            setupProbeFailureMessage(IOException("timeout"), "https://hermes.example", online))
        assertEquals("Can't connect securely. Check the address and the server's certificate.",
            setupProbeFailureMessage(SSLException("fixture"), tailnet, online))
        assertEquals("This address doesn't look like a Hermes server. Check the address, then Retry.",
            setupProbeFailureMessage(ApiFailure(404, "not found"), tailnet, online))
        assertNotNull(setupProbeFailureMessage(IOException("timeout"), tailnet, online))
        // 219: a stopped Hermes is named, whether the tailnet address answered 502 for it or the connection was refused.
        val stopped = "Hermes isn't running on your computer"
        assertEquals(stopped, setupProbeFailureMessage(ApiFailure(502, "bad gateway"), tailnet, online))
        assertEquals(stopped, setupProbeFailureMessage(IOException("connect failed", ConnectException("ECONNREFUSED (Connection refused)")), tailnet, vpn))
        // 267 M6: a `*.ts.net` name the phone cannot resolve off the tailnet is the sign-in's failure too, and it says what to turn on.
        assertEquals("Tailscale is off",
            setupProbeFailureMessage(UnknownHostException("Turn on Tailscale to reach computer.example.ts.net"), tailnet, online))
    }
}
