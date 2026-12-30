package dev.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 262, 280, 281 and 296: the three smaller platform rows. A local Hermes that times out says which permission is missing, a release
 * build refuses an owner-only address and carries no debug log, and Tailscale can be turned off and on from Beacon.
 */
class PlatformRowsTest {
    private val app = listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "build.gradle.kts").isFile }
    private val gradle = File(app, "build.gradle.kts").readText()
    private val manifest = File(app, "src/main/AndroidManifest.xml").readText()

    // 262: the permission is declared before the target is raised, and a timeout on a local address says what to allow.
    @Test fun aLocalHermesTimeoutNamesTheNearbyDevicesPermission() {
        assertTrue("the permission Android 17 asks for is declared", manifest.contains("android.permission.ACCESS_LOCAL_NETWORK"))
        assertTrue("with the reason beside it", manifest.contains("Android 17 asks before an app reaches a computer on the same Wi-Fi"))
        // A private or link-local address, or an mDNS name, is what the permission covers.
        listOf("192.168.1.10", "10.0.0.5", "172.20.10.2", "127.0.0.1", "169.254.4.4", "phone.local", "fe80::1", "fd7a:115c:a1e1::2").forEach {
            assertTrue("$it is on this network", dev.hermes.android.data.localNetworkHost(it))
        }
        // A tailnet address is a VPN route, which the permission never covers, and a public one is not local either.
        listOf("100.64.0.9", "100.101.102.103", "hermes.tailnet.ts.net", "beacon.example.com", "8.8.8.8", "").forEach {
            assertFalse("$it is not local", dev.hermes.android.data.localNetworkHost(it))
        }
        assertEquals("a timeout on a local address is not the connection",
            "Allow nearby devices to reach Hermes on this Wi-Fi.", dev.hermes.android.data.localNetworkTimeoutLine("192.168.1.10", timedOut = true, granted = false))
        assertNull("a granted permission means the timeout really is the connection",
            dev.hermes.android.data.localNetworkTimeoutLine("192.168.1.10", timedOut = true, granted = true))
        assertNull("so does a tailnet address", dev.hermes.android.data.localNetworkTimeoutLine("100.64.0.9", timedOut = true, granted = false))
        assertNull("and nothing timed out", dev.hermes.android.data.localNetworkTimeoutLine("192.168.1.10", timedOut = false, granted = false))
        // The reach banner asks the address-aware line, so a tailnet Hermes never gets a permission it cannot grant.
        val activity = File(app, "src/main/java/dev/hermes/android/BeaconActivity.kt").readText()
        assertTrue("the banner asks before blaming the network", activity.contains("dev.hermes.android.data.LocalNetworkHint.missing(reachContext)"))
        assertTrue("with the Hermes address in hand", activity.contains("android.net.Uri.parse(ui.origin).host.orEmpty()"))
        assertTrue("and says the line only when the address is on this network", activity.contains("dev.hermes.android.data.LocalNetworkHint.line("))
        assertTrue("which is what it shows", activity.contains("OfflineBannerCause.Nearby -> nearbyLine.orEmpty()"))
        assertTrue("nothing else decides it", !activity.contains("(cantReach || coldStall) && dev.hermes.android.data.LocalNetworkHint.missing(reachContext)"))
    }

    // 280: a release build refuses an address typed for one computer.
    @Test fun aReleaseBuildRefusesAnOwnerOnlyAddress() {
        assertTrue("both release types are guarded", gradle.contains("it.name == \"preReleaseBuild\" || it.name == \"preStableBuild\""))
        assertTrue("the check fails the build", gradle.contains("require(origin.isEmpty())"))
        assertTrue("because the value is owner-only", gradle.contains("native.origin is set in owner.local.properties"))
        assertTrue("the property is the one the build field reads", gradle.contains("owner.getProperty(\"native.origin\", \"\")"))
        // A debug or benchmark build may still carry it: only the two publishing types are refused.
        assertFalse("debug is not guarded", gradle.contains("it.name == \"preDebugBuild\""))
    }

    // 281: no debug, verbose or info line survives R8, and a warning names an exception class and nothing else.
    @Test fun releaseLogsCarryNoServerText() {
        val proguard = File(app, "proguard-rules.pro").readText()
        listOf("public static *** d(...)", "public static *** v(...)", "public static *** i(...)").forEach {
            assertTrue("$it is stripped in a release build", proguard.contains(it))
        }
        assertFalse("a warning is not stripped: an error still has to be reported", proguard.contains("public static *** w(...)"))
        // No Log call anywhere passes a Throwable, whose message can be Hermes' own text or a host name.
        val sources = File(app, "src/main/java/dev/hermes/android").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val leaking = sources.filter { file ->
            Regex("""android\.util\.Log\.[dviwe]\([^)]*,\s*(it|error|e|failure|throwable)\s*\)""").containsMatchIn(file.readText()) ||
                Regex("""android\.util\.Log\.[dviwe]\([^)]*\.message""").containsMatchIn(file.readText())
        }.map { it.name }
        assertEquals("these log a Throwable or a message: $leaking", emptyList<String>(), leaking)
        // The one helper every warning uses names classes down the cause chain.
        val log = File(app, "src/main/java/dev/hermes/android/data/AppLog.kt").readText()
        assertTrue("the class name is what is logged", log.contains("generateSequence(error) { it.cause }.take(4).joinToString(\" <- \") { it.javaClass.simpleName }"))
    }

    // 296: Tailscale is turned off and on through its own actions, and the reach check runs again after it.
    @Test fun tailscaleRestartSendsItsOwnTwoActionsInOrder() {
        assertEquals("com.tailscale.ipn.DISCONNECT_VPN", dev.hermes.android.data.TAILSCALE_DISCONNECT_VPN)
        assertEquals("com.tailscale.ipn.CONNECT_VPN", dev.hermes.android.data.TAILSCALE_CONNECT_VPN)
        val stall = File(app, "src/main/java/dev/hermes/android/data/HermesStall.kt").readText()
        assertTrue("off comes first", stall.indexOf("TAILSCALE_DISCONNECT_VPN, TAILSCALE_CONNECT_VPN") > 0)
        assertTrue("both are explicit: no other app can answer them", stall.contains(".setClassName(TAILSCALE_PACKAGE, TAILSCALE_AUTOMATION)"))
        assertTrue("nothing is changed but the tunnel", !stall.contains("com.tailscale.ipn.PREFS"))
        // The banner offers the restart instead of only opening Tailscale, and retries the reach check once it is up.
        val activity = File(app, "src/main/java/dev/hermes/android/BeaconActivity.kt").readText()
        assertTrue("the restart is offered", activity.contains("dev.hermes.android.data.TailscaleHint.restart(reachContext)"))
        assertTrue("the button says what it does", activity.contains("\"Restart Tailscale\""))
        assertTrue("the reach check runs again", activity.contains("vm.checkHermesReach(now = true)"))
        assertTrue("after Tailscale has had a moment", activity.contains("kotlinx.coroutines.delay(3_000)"))
        // Hermes stays tailnet-only: nothing here reaches a public address.
        assertTrue("the restart is only offered for a stuck tailnet", activity.contains("val restartTailscale = offlineCause == dev.hermes.android.ui.OfflineBannerCause.TailscaleStuck && openTailscale != null"))
    }
}
