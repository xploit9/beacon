package dev.hermes.android.updates

import dev.hermes.android.core.Scope
import dev.hermes.android.data.ApiFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PluginFeatureGatesTest {
    private val account = Scope("https://example.com", "owner", "main", nativeProvider = "portal")

    private fun observation(versions: PluginVersions?) = PluginVersionObservation(account, versions = versions)

    @Test fun hostTerminalNeedsTheRelayVersion() {
        assertEquals("host-terminal", HostTerminalFeature.key)
        assertEquals("Terminal", HostTerminalFeature.label)
        assertEquals("1.2.11", HostTerminalFeature.minimumVersion)
        assertTrue(pluginFeatureGate(HostTerminalFeature, account, observation(PluginVersions("1.2.10", "1.2.10"))).blocked)
        assertFalse(pluginFeatureGate(HostTerminalFeature, account, observation(PluginVersions("1.2.11", "1.2.11"))).blocked)
        assertFalse(pluginFeatureGate(HostTerminalFeature, account, observation(PluginVersions("1.2.12", "1.2.11"))).blocked)
    }

    @Test fun everyReportedRuntimeMustBeAtTheMinimum() {
        assertTrue(pluginFeatureGate(HostTerminalFeature, account, observation(PluginVersions("1.2.11", "1.2.11", "1.2.10"))).blocked)
        assertTrue(pluginFeatureGate(HostTerminalFeature, account, observation(PluginVersions("1.2.10", "1.2.11", "1.2.11"))).blocked)
        assertTrue(pluginFeatureGate(HostTerminalFeature, account, observation(PluginVersions("1.2.11", "1.2.10", "1.2.11"))).blocked)
    }

    @Test fun noReadingOrAServerErrorLeavesTerminalOpen() {
        assertFalse(pluginFeatureGate(HostTerminalFeature, account, null).blocked)
        assertFalse(pluginFeatureGate(HostTerminalFeature, null, observation(PluginVersions("1.2.11", "1.2.11"))).blocked)
        for (status in listOf(401, 500, 503))
            assertFalse(pluginFeatureGate(HostTerminalFeature, account, pluginVersionObservation(account, Result.failure(ApiFailure(status, "no")), null)).blocked)
        assertFalse(pluginFeatureGate(HostTerminalFeature, account, pluginVersionObservation(account, Result.failure(IOException("offline")), null)).blocked)
    }

    @Test fun a404OrABlankAnswerBlocks() {
        val healthy = PluginVersionObservation(account, PluginVersions("1.2.11", "1.2.11"))
        val notFound = pluginVersionObservation(account, Result.failure(ApiFailure(404, "missing")), healthy)
        assertTrue(notFound.old)
        assertTrue(pluginFeatureGate(HostTerminalFeature, account, notFound).blocked)

        val blank = pluginVersionObservation(account, Result.failure(BlankPluginVersion()), healthy)
        assertTrue(blank.old)
        assertTrue(pluginFeatureGate(HostTerminalFeature, account, blank).blocked)
    }

    @Test fun aMalformedVersionIsNoProof() {
        assertFalse(pluginFeatureGate(HostTerminalFeature, account, observation(PluginVersions("1.2.11-preview", "1.2.11"))).blocked)
        assertFalse(pluginFeatureGate(HostTerminalFeature, account, observation(PluginVersions("not-a-version", "1.2.11"))).blocked)
    }

    @Test fun theObservationIsAccountScopedAndProfileIndependent() {
        val work = account.copy(profile = "work", session = "chat")
        val personal = account.copy(profile = "personal")
        val versions = PluginVersions("1.2.11", "1.2.11")
        assertFalse(pluginFeatureGate(HostTerminalFeature, personal, observation(versions)).blocked)
        assertFalse(pluginFeatureGate(HostTerminalFeature, work, observation(versions)).blocked)
        // Another Hermes' answer never decides this one, in either direction.
        val old = PluginVersionObservation(account, old = true)
        assertFalse(pluginFeatureGate(HostTerminalFeature, account.copy(origin = "https://other.example"), old).blocked)
        assertFalse(pluginFeatureGate(HostTerminalFeature, account.copy(owner = "other"), old).blocked)
        assertFalse(pluginFeatureGate(HostTerminalFeature, account.copy(nativeProvider = "other"), old).blocked)
    }

    @Test fun aServerErrorKeepsTheLastReading() {
        val blocked = PluginVersionObservation(account, PluginVersions("1.2.10", "1.2.10"))
        val afterOffline = pluginVersionObservation(account, Result.failure(IOException("offline")), blocked)
        assertEquals(blocked, afterOffline)
        assertTrue(pluginFeatureGate(HostTerminalFeature, account, afterOffline).blocked)

        val otherAccount = PluginVersionObservation(account.copy(owner = "other"), old = true)
        val fresh = pluginVersionObservation(account, Result.failure(IOException("offline")), otherAccount)
        assertEquals(PluginVersionObservation(account), fresh)
        assertFalse(pluginFeatureGate(HostTerminalFeature, account, fresh).blocked)
    }
}
