package dev.hermes.android.uiux.gaps

import dev.hermes.android.data.ReachNetwork
import dev.hermes.android.ui.OfflineBannerCause
import dev.hermes.android.ui.offlineBannerCause
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 54: the banner names a known cause before falling back to the old lines. */
class OfflineBannerCauseTest {
    private fun cause(
        origin: String = "https://hermes.example.com",
        network: ReachNetwork = ReachNetwork(),
        loading: Boolean = false,
        connected: Boolean = false,
        cantReach: Boolean = true,
        coldStall: Boolean = false,
        nearby: String? = null,
        stuck: Boolean = false,
        refused: Boolean = false,
    ) = offlineBannerCause(origin, network, loading, connected, cantReach, coldStall, nearby, stuck, refused)

    /** One fault, one bar: a signed-out phone with no network has one thing to do about it. */
    @Test fun signedOutGoesBeforeEveryReachFault() {
        val airplane = ReachNetwork("none", vpn = false, internetValidated = false)
        fun signedOut(loading: Boolean, refused: Boolean) = offlineBannerCause("https://beacon.example.ts.net", airplane, loading, false, true, true,
            "nearby", true, refused, signedOut = true)
        assertEquals(OfflineBannerCause.SignedOut, signedOut(loading = false, refused = true))
        assertEquals(OfflineBannerCause.SignedOut, signedOut(loading = true, refused = false))
    }

    @Test fun tailnetWithoutVpnNamesTailscaleAndAirplaneModeNamesNoInternet() {
        val wifi = ReachNetwork("wifi", vpn = false, internetValidated = true)
        val airplane = ReachNetwork("none", vpn = false, internetValidated = false)
        assertEquals(OfflineBannerCause.TailscaleOff, cause("https://beacon.example.ts.net", wifi))
        assertEquals(OfflineBannerCause.TailscaleOff, cause("https://[fd7a:115c:a1e0::1]", wifi))
        assertEquals(OfflineBannerCause.CannotReach, cause("https://[fd7a:115c:a1e1::1]", wifi))
        assertEquals(OfflineBannerCause.NoInternet, cause("https://beacon.example.ts.net", airplane))
    }

    @Test fun noValidatedNetworkNamesNoInternetForANonTailnetHost() {
        assertEquals(OfflineBannerCause.NoInternet, cause(network = ReachNetwork("none", false, false)))
    }

    /** A home without internet, a hotel page: a network is up, Android has not confirmed it. */
    @Test fun anUnconfirmedNetworkStillNamesTailscaleAndAHomeHermes() {
        val unconfirmed = ReachNetwork("none", unconfirmed = true)
        assertEquals(OfflineBannerCause.TailscaleOff, cause("https://beacon.example.ts.net", unconfirmed))
        assertEquals(OfflineBannerCause.CannotReach, cause("http://192.168.1.20:8787", unconfirmed))
        assertEquals(OfflineBannerCause.NoInternet, cause("https://beacon.example.com", unconfirmed))
        assertEquals(OfflineBannerCause.NoInternet, cause("http://192.168.1.20:8787", ReachNetwork()))
    }

    @Test fun existingReconnectNearbyStuckAndReachCasesKeepTheirOrder() {
        val stuck = cause(
            origin = "https://beacon.example.ts.net",
            network = ReachNetwork("wifi", vpn = true, internetValidated = true),
            connected = true,
            stuck = true,
        )
        assertEquals(OfflineBannerCause.TailscaleStuck, stuck)
        assertEquals(OfflineBannerCause.Reconnecting, cause(loading = true, connected = true, cantReach = false))
        assertEquals(OfflineBannerCause.Nearby, cause(network = ReachNetwork("wifi", false, true), nearby = "Synthetic nearby"))
        assertEquals(OfflineBannerCause.CannotReach, cause(network = ReachNetwork("wifi", true, true), coldStall = true))
        assertEquals(OfflineBannerCause.SavedOffline, cause(network = ReachNetwork("wifi", false, true), cantReach = false))
    }

    @Test fun aRefusedTailnetIsNamedBeforeTailscaleOrPoorInternet() {
        val vpnWifi = ReachNetwork("wifi", vpn = true, internetValidated = true)
        assertEquals(OfflineBannerCause.RefusedTailnet, cause("https://beacon.example.ts.net", vpnWifi, stuck = true, refused = true))
        assertEquals(OfflineBannerCause.RefusedTailnet, cause("https://beacon.example.ts.net", ReachNetwork("none", false, false), refused = true))
        assertEquals(OfflineBannerCause.Nearby, cause("https://beacon.example.ts.net", vpnWifi, nearby = "Synthetic nearby", refused = true))
    }

    @Test fun aStuckTailnetKeepsTheStuckLineEvenWithoutAVpnInTheSyntheticSeam() {
        // Head's reach test replaces TailscaleHint.stuck on an emulator that has no VPN.
        assertEquals(
            OfflineBannerCause.TailscaleStuck,
            cause("https://beacon.example.ts.net", ReachNetwork("wifi", vpn = false, internetValidated = true), stuck = true),
        )
    }

    @Test fun everyNewBannerLineHasAnEntryInEveryLanguage() {
        val newLines = listOf("Tailscale is off", "No internet · showing saved chats")
        val missing = GapsAssets.languages.filter { it != "en" }.flatMap { language ->
            newLines.filter { GapsAssets.translated(language, it).isBlank() }.map { "$language: $it" }
        }
        assertTrue("Without a translation:\n" + missing.joinToString("\n"), missing.isEmpty())
    }
}
