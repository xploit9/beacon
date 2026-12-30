package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.TailscaleHint
import dev.hermes.android.ui.ConnectionDoctorPage
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * 158, audit round 2: the doctor asks Hermes first, so a connected phone reads three passing stages and never a VPN complaint.
 * The connected red is built only from page tags and texts, so it runs against the saved old APK without a missing symbol.
 */
class ConnectionDoctorUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    /** A sign-in record that survives the doctor's own check: its origin, owner and a bearer on the same provider. */
    private fun signedAuth(scope: Scope, profile: String = scope.profile) = AuthContext(scope.origin, emptyList(), scope.owner, profile,
        backend = "hermes-dashboard", nativeProvider = scope.nativeProvider,
        bearer = NativeBearerRecord("doctor-access", "doctor-refresh", 2_000_000_000_000L, scope.origin, scope.owner, profile,
            scope.nativeProvider, issuedAt = 200))

    /** Builds the Connection doctor page on [fixture] and puts the phone back afterwards. */
    private fun withDoctor(
        fixture: NativeExperienceFixture,
        signedIn: Boolean = true,
        connected: Boolean = true,
        hasClient: Boolean = true,
        profile: String = fixture.scope.profile,
        owner: String? = null,
        block: (BeaconViewModel) -> Unit,
    ) {
        val scope = fixture.scope
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        val auth = signedAuth(scope, profile)
        var vm: BeaconViewModel? = null
        var installed: BeaconClient? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                if (signedIn) app.auth.persist(auth) else app.auth.remove(scope.origin)
            }
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            val active = checkNotNull(vm)
            // The view model restores itself first; the page then reads the state this test puts on the phone.
            compose.waitUntil(20_000) { !active.ui.value.restoringSession }
            compose.runOnIdle {
                field(active, "originGeneration", 100)
                installed = if (hasClient) {
                    if (profile == scope.profile) fixture.client else fixture.freshClientFor(auth, null)
                } else null
                field(active, "client", installed)
                if (!hasClient) field(active, "connectionDoctorClientFactoryForTest", { origin: String ->
                    fixture.freshClientFor(AuthContext(origin, emptyList()), null)
                })
                flow<AppState>(active, "_ui").value = AppState(origin = scope.origin, owner = owner ?: scope.owner, profile = profile,
                    authenticated = signedIn, connected = connected, restoringSession = false)
            }
            fixture.requests.clear()
            compose.setContent {
                NativeLocalization("en") { BeaconTheme { ConnectionDoctorPage(active) } }
            }
            block(active)
        } finally {
            compose.runOnUiThread {
                val created = vm
                if (created != null) {
                    if (!hasClient) runCatching { field(created, "connectionDoctorClientFactoryForTest", null) }
                    store.clear()
                }
            }
            if (installed != null && installed !== fixture.client) runCatching { installed?.closeNative() }
            runCatching { fixture.client.closeNative() }
            runBlocking { app.auth.remove(scope.origin); app.preferences.updateData { prior } }
        }
    }

    /** The stages are drawn: the three this page has, or, on the saved old APK, the six it had. */
    private fun waitForStages() = compose.waitUntil(30_000) {
        listOf("connection-doctor-connection", "connection-doctor-online").any {
            compose.onAllNodesWithTag(it, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun texts(text: String) = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().size

    private fun stageTags() = listOf("connection-doctor-connection", "connection-doctor-hermes", "connection-doctor-signin")

    private fun restarts(fixture: NativeExperienceFixture) = fixture.requests.filter {
        it.string("path") == "/api/gateway/restart" && it.string("method") == "POST"
    }

    private fun healthy() = json("gateway_running" to true, "gateway_state" to "running")

    /** The red: a phone the app is connected from may never be told it has no VPN, and every stage must say what it checked. */
    @Test fun aConnectedPhoneNeverReadsNoVpnAndPassesEveryStage() {
        val fixture = NativeExperienceFixture()
        fixture.statusResponse = healthy()
        withDoctor(fixture) { vm ->
            assertTrue("the fixture's own connection is up first", vm.ui.value.connected)
            waitForStages()
            assertEquals("a connected phone is never told it has no VPN", 0, texts("No VPN on the active network"))
            assertTrue("the page asked Hermes itself", fixture.requests.any { it.string("path") == "/api/status" })
            stageTags().forEach { assertEquals(it, 1, compose.onAllNodesWithTag(it, useUnmergedTree = true).fetchSemanticsNodes().size) }
            assertEquals(1, texts("Connected"))
            assertEquals(1, texts("Running"))
            assertEquals(1, texts("Sign-in is valid"))
            assertEquals("nothing failed, so nothing to fix", 3, texts("Passed"))
            assertEquals(0, compose.onAllNodesWithTag("connection-doctor-fix").fetchSemanticsNodes().size)
        }
    }

    /** Root's rule: Reconnect is offered only while the app is not connected; a connected one rechecks instead. */
    @Test fun aConnectedPhoneRechecksInsteadOfReconnecting() {
        val fixture = NativeExperienceFixture()
        fixture.statusFailure = 503
        withDoctor(fixture) { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Hermes is reconnecting. Try again in a moment.") == 1 }
            compose.onNodeWithText("Check now").assertIsDisplayed()
            assertEquals("a connected app is never told to reconnect", 0, texts("Reconnect"))
            val before = fixture.requests.count { it.string("path") == "/api/status" }
            fixture.statusFailure = null
            fixture.statusResponse = healthy()
            compose.onNodeWithTag("connection-doctor-fix").performClick()
            compose.waitUntil(30_000) { texts("Running") == 1 }
            assertTrue("the button asks Hermes again", fixture.requests.count { it.string("path") == "/api/status" } > before)
            assertEquals("the recheck settles on all green", 3, texts("Passed"))
        }
    }

    /** Must 2 and 3: a named profile checks and restarts Hermes' own gateway without naming a profile. */
    @Test fun aStoppedGatewayRestartsWithoutNamingAProfileAndComesBack() {
        val fixture = NativeExperienceFixture()
        fixture.statusResponse = json("gateway_running" to false)
        fixture.holdNextGatewayRestart = true
        withDoctor(fixture, profile = "work") { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Hermes isn't running on your computer") == 1 }
            compose.onNodeWithText("Restart Hermes").assertIsDisplayed()
            compose.onNodeWithTag("connection-doctor-fix").performClick()
            assertTrue(fixture.gatewayRestartCaptured.await(20, java.util.concurrent.TimeUnit.SECONDS))
            compose.waitUntil(20_000) { texts("Restarting…") == 1 }
            compose.onNodeWithTag("connection-doctor-fix").assertIsNotEnabled()
            fixture.statusResponse = healthy()
            fixture.releaseGatewayRestart.countDown()
            compose.waitUntil(30_000) { texts("Running") == 1 }
            val sent = restarts(fixture)
            assertEquals("one restart, not a queue of them", 1, sent.size)
            assertFalse("the doctor restarts the gateway it checked: no profile", sent.single().string("query").contains("profile="))
            val statuses = fixture.requests.filter { it.string("path") == "/api/status" }
            assertTrue("the doctor asked Hermes status", statuses.isNotEmpty())
            assertFalse("the doctor checks the default gateway: no profile", statuses.any { it.string("query").contains("profile=") })
            assertEquals("a passed Hermes check clears the restart notice", 0, compose.onAllNodesWithTag("connection-doctor-notice").fetchSemanticsNodes().size)
            assertEquals("the page follows the restart", 0, compose.onAllNodesWithTag("connection-doctor-fix").fetchSemanticsNodes().size)
        }
    }

    /** 509: a plugin that can tell when the new gateway answers does the restart, so an earlier one never reads "Already running". */
    @Test fun aStoppedGatewayRestartsThroughThePluginThatCanTell() {
        val fixture = NativeExperienceFixture()
        fixture.restartConfirms = true
        fixture.statusResponse = json("gateway_running" to false)
        withDoctor(fixture) { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Hermes isn't running on your computer") == 1 }
            compose.onNodeWithTag("connection-doctor-fix").performClick()
            compose.waitUntil(20_000) { fixture.requests.any { it.string("path") == "/api/plugins/beacon/admin/plugin/restart" } }
            fixture.statusResponse = healthy()
            compose.waitUntil(30_000) { texts("Running") == 1 }
            assertEquals("the plugin's route, not Hermes'", 0, restarts(fixture).size)
            assertEquals(0, compose.onAllNodesWithTag("connection-doctor-fix").fetchSemanticsNodes().size)
        }
    }

    /** 509: a scheduled job holds the plugin's restart; the line says what a restart does, and the same button goes past it. */
    @Test fun aRestartAScheduledJobHoldsSaysSoAndGoesPast() {
        val fixture = NativeExperienceFixture()
        fixture.restartConfirms = true
        fixture.restartHeldOnce = true
        fixture.statusResponse = json("gateway_running" to false)
        fun asks() = fixture.requests.filter { it.string("path") == "/api/plugins/beacon/admin/plugin/restart" }
        withDoctor(fixture) { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Hermes isn't running on your computer") == 1 }
            compose.onNodeWithTag("connection-doctor-fix").performClick()
            compose.waitUntil(30_000) { texts("Hermes is busy. Restarting stops what it's doing.") == 1 }
            compose.waitUntil(10_000) { texts("Restart") == 1 }
            compose.onNodeWithTag("connection-doctor-fix").performClick()
            compose.waitUntil(20_000) { asks().size == 2 }
            fixture.statusResponse = healthy()
            compose.waitUntil(30_000) { texts("Running") == 1 }
            assertEquals(0, restarts(fixture).size)
        }
    }

    /** The page can be minutes old: a gateway that came back is never restarted, because that would cut the replies it is writing. */
    @Test fun aGatewayThatCameBackSinceTheCheckIsNotRestarted() {
        val fixture = NativeExperienceFixture()
        fixture.statusResponse = json("gateway_running" to false)
        withDoctor(fixture) { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Hermes isn't running on your computer") == 1 }
            compose.onNodeWithText("Restart Hermes").assertIsDisplayed()
            fixture.statusResponse = healthy()
            compose.onNodeWithTag("connection-doctor-fix").performClick()
            compose.waitUntil(30_000) { texts("Running") == 1 || restarts(fixture).isNotEmpty() }
            assertEquals("RESTARTED_A_RUNNING_HERMES", 0, restarts(fixture).size)
            assertEquals(3, texts("Passed"))
        }
    }

    /** Hermes gets back by itself while the page is open: nobody has to ask again. */
    @Test fun theRedGoesByItselfOnceHermesIsReachableAgain() {
        val fixture = NativeExperienceFixture()
        fixture.statusUnknownHost = true
        try {
            withDoctor(fixture) { vm ->
                waitForStages()
                compose.waitUntil(30_000) { texts("Check now") == 1 }
                assertTrue("the failed check says Hermes is out of reach", vm.ui.value.origin in HermesReach.origins.value)
                fixture.statusUnknownHost = false
                fixture.statusResponse = healthy()
                HermesReach.answered(vm.ui.value.origin)
                val end = android.os.SystemClock.elapsedRealtime() + 15_000
                while (texts("Passed") < 3 && android.os.SystemClock.elapsedRealtime() < end) { compose.waitForIdle(); Thread.sleep(100) }
                assertEquals("STAYS_RED", 3, texts("Passed"))
            }
        } finally { HermesReach.answered(fixture.scope.origin) }
    }

    /** Must 1 and 2: with no live client, Hermes is still asked, and a 502 is never blamed on Tailscale. */
    @Test fun aGatewayThatIsNotThereIsSaidInPlainWords() {
        val fixture = NativeExperienceFixture()
        fixture.statusFailure = 502
        withDoctor(fixture, connected = false, hasClient = false) { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Hermes isn't running on your computer") == 1 }
            compose.onNodeWithText("Reconnect").assertIsDisplayed()
            assertEquals("a stopped gateway with no client does not offer a restart", 0, texts("Restart Hermes"))
        }
    }

    /** Must 1 and 3: without a live client or sign-in, the stopped gateway still offers Sign in first. */
    @Test fun aSignedOutPhoneWithAStoppedGatewayIsOfferedSignIn() {
        val fixture = NativeExperienceFixture()
        fixture.statusResponse = json("gateway_running" to false)
        withDoctor(fixture, signedIn = false, connected = false, hasClient = false, owner = "") { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Hermes isn't running on your computer") == 1 }
            compose.onNodeWithText("Sign in").assertIsDisplayed()
            assertEquals("a restart would start nothing without a sign-in", 0, texts("Restart Hermes"))
        }
    }

    @Test fun aSignedOutPhoneWithARunningGatewayIsOfferedSignIn() {
        val fixture = NativeExperienceFixture()
        fixture.statusResponse = healthy()
        withDoctor(fixture, signedIn = false, connected = false, hasClient = false, owner = "") { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Sign-in is missing") == 1 }
            compose.onNodeWithText("Sign in").assertIsDisplayed()
            assertEquals("Hermes itself answered", 1, texts("Running"))
        }
    }

    /** Should 11: every stage passes and the app is still not connected, so Reconnect is the one thing left. */
    @Test fun everyStagePassingButTheAppNotConnectedOffersReconnect() {
        val fixture = NativeExperienceFixture()
        fixture.statusResponse = healthy()
        withDoctor(fixture, connected = false, hasClient = false) { _ ->
            waitForStages()
            compose.waitUntil(30_000) { texts("Sign-in is valid") == 1 }
            compose.onNodeWithText("Reconnect").assertIsDisplayed()
            assertEquals(3, texts("Passed"))
        }
    }

    /** Must 4: coming back to Beacon does not cancel a Tailscale restart or show that Tailscale is off. */
    @Test fun aTailscaleRestartSurvivesReturningAndNeverSaysTailscaleIsOff() {
        val origin = "https://synthetic-owner.tail1a2b.ts.net"
        val fixture = NativeExperienceFixture(origin = origin)
        fixture.statusUnknownHost = true
        val previousStuck = TailscaleHint.stuck
        val previousLaunch = TailscaleHint.launch
        val previousRestart = TailscaleHint.restart
        try {
            TailscaleHint.stuck = { _, _ -> true }
            TailscaleHint.launch = { null }
            TailscaleHint.restart = { true }
            withDoctor(fixture, connected = false) { _ ->
                waitForStages()
                compose.waitUntil(30_000) { texts("Your computer may be asleep, or Tailscale is stuck.") == 1 }
                compose.onNodeWithText("Restart Tailscale").assertIsDisplayed()
                compose.onNodeWithText("Check that the Hermes computer is on.").assertIsDisplayed()
                compose.onNodeWithTag("connection-doctor-fix").performClick()
                TailscaleHint.stuck = { _, _ -> false }
                compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                // Longer than the first look after the restart: a tunnel that needs more time is not called off.
                android.os.SystemClock.sleep(5_000)
                assertEquals("returning to Beacon does not interrupt the Tailscale wait", 0, texts("Tailscale is off"))
                assertEquals("still waiting for the tunnel", 1, texts("Restarting…"))
                fixture.statusUnknownHost = false
                fixture.statusResponse = healthy()
                compose.waitUntil(30_000) { texts("Running") == 1 }
                assertEquals(3, texts("Passed"))
                assertEquals(0, texts("Tailscale is off"))
            }
        } finally {
            fixture.statusUnknownHost = false
            TailscaleHint.stuck = previousStuck
            TailscaleHint.launch = previousLaunch
            TailscaleHint.restart = previousRestart
        }
    }
}
