package dev.hermes.android.ui

import dev.hermes.android.AppState
import dev.hermes.android.applySetupProbe
import dev.hermes.android.data.HermesReach
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignInServerCardTest {

    @Test fun serverIdentityUsesTheStatusReadAndTheProfileName() {
        val card = setupServerCard("0.14.2", "Personal", connected = true)
        assertEquals("Hermes 0.14.2 · Personal", card.headline)
        assertEquals("Connected", card.status)
        assertEquals("a Hermes without a version is not called unknown", "Hermes · Personal", setupServerCard("unknown", "Personal", connected = true).headline)
        val offline = setupServerCard("", "", connected = false)
        assertEquals("Hermes", offline.headline)
        assertEquals("Offline", offline.status)
    }

    @Test fun signInCardFollowsTheLatestReachForItsOwnServer() {
        val origin = "https://setup-reach.example"
        val probed = applySetupProbe(AppState(setupOrigin = origin, setupStep = "signin"), JSONObject().put("version", "1.1.0"))
        fun line(error: String) = setupSignInError(error, setupWizardServerCard(probed, serverVersion = "", profileName = "").connected)
        HermesReach.answered(origin)
        try {
            HermesReach.failed(origin, java.net.UnknownHostException())
            assertEquals("Tailscale is off", line("Tailscale is off"))
            HermesReach.answered("https://another-setup.example")
            assertEquals("Tailscale is off", line("Tailscale is off"))
            HermesReach.answered(origin)
            assertEquals("", line("Tailscale is off"))
            assertEquals("Sign-in cancelled", line("Sign-in cancelled"))
        } finally {
            HermesReach.answered(origin)
        }
    }

    @Test fun aSecondServersCardUsesItsProbeAndItsOwnReachability() {
        val first = "https://first.example"
        val second = "https://second.example"
        val state = applySetupProbe(AppState(origin = first, setupOrigin = second, authenticated = true, connected = true),
            JSONObject().put("version", "1.1.0").put("profiles", JSONArray().put("Second")))
        val online = setupWizardServerCard(state, "2.0.0", "First", setOf(first))
        assertEquals("Hermes 1.1.0 · Second", online.headline)
        assertEquals("Connected", online.status)
        assertEquals("Offline", setupWizardServerCard(state, "2.0.0", "First", setOf(second)).status)
    }

    @Test fun afterASignOutTheCardSaysOfflineOnlyWhenTheServerDidNotAnswer() {
        val origin = "https://setup-signed-out.example"
        val signedOut = AppState(origin = origin, setupStep = "signin")
        fun status(unreachable: Set<String>) = setupWizardServerCard(signedOut, serverVersion = "", profileName = "", unreachable).status
        assertEquals("", status(emptySet()))
        assertEquals("Offline", status(setOf(origin)))
    }

    @Test fun managedSetupFinalCardFollowsTheSignedInServersReach() {
        val origin = "https://setup-final.example"
        val state = AppState(origin = origin, setupOrigin = origin, authenticated = true, connected = true)
        try {
            HermesReach.failed(origin, java.net.UnknownHostException())
            assertEquals("Offline", setupWizardServerCard(state, "1.1.0", "Work").status)
            HermesReach.answered(origin)
            assertEquals("Connected", setupWizardServerCard(state, "1.1.0", "Work").status)
        } finally { HermesReach.answered(origin) }

    }

    @Test fun theProbeStateFeedsTheSignInCardUntilLiveServerSettingsArrive() {
        val probed = applySetupProbe(AppState(setupStep = "signin"), JSONObject().put("version", "0.14.2")
            .put("profiles", JSONArray().put("Personal")))
        val signIn = setupWizardServerCard(probed, serverVersion = "", profileName = "")
        assertEquals("Hermes 0.14.2 · Personal", signIn.headline)
        assertEquals("Connected", signIn.status)
        assertTrue(signIn.connected)
        val signedIn = setupWizardServerCard(probed.copy(authenticated = true, connected = true), "0.15.0", "Work")
        assertEquals("Hermes 0.15.0 · Work", signedIn.headline)
        val warming = setupWizardServerCard(probed.copy(authenticated = true, connected = true), "", "")
        assertEquals("Hermes 0.14.2 · Personal", warming.headline)
    }

    @Test fun aSignedInOfflineStateIsNotMaskedByTheProbe() {
        val probed = applySetupProbe(AppState(setupStep = "signin"), JSONObject().put("version", "0.14.2")
            .put("profiles", JSONArray().put("Personal")))
        val offline = setupWizardServerCard(probed.copy(authenticated = true, connected = false), "0.15.0", "Work")
        assertFalse(offline.connected)
        assertEquals("Offline", offline.status)
    }
}
