package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.ui.connectionDoctorFailure
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import javax.net.ssl.SSLHandshakeException

class ConnectionDoctorTest {
    private fun gatewayStatus(running: Any? = null, state: Any? = null): JSONObject = JSONObject().apply {
        if (running != null) put("gateway_running", running)
        if (state != null) put("gateway_state", state)
    }

    private val tailnet = "https://synthetic-owner.tail1a2b.ts.net"
    private val homeWifi = ReachNetwork(network = "wifi", vpn = false, internetValidated = true)
    private val tailnetUp = ReachNetwork(network = "wifi", vpn = true, internetValidated = true)
    private val offline = ReachNetwork(network = "none", vpn = false, internetValidated = false)

    private fun reports(
        status: JSONObject? = json("gateway_running" to true, "gateway_state" to "running"),
        error: Throwable? = null,
        network: ReachNetwork = homeWifi,
        origin: String = "https://hermes.synthetic.example",
        signIn: suspend () -> Boolean = { true },
        connected: Boolean = true,
        canRestart: Boolean = true,
        asks: MutableList<Int> = mutableListOf(),
    ) = runBlocking {
        runConnectionDoctor(
            ask = { asks += 1; ConnectionDoctorAnswer(status, error) },
            classify = { connectionDoctorFailure(it, origin, network, connected) },
            signIn = signIn,
            connected = { connected },
            canRestart = canRestart,
        )
    }

    @Test fun threeStagesPassInOrderFromOneAnswerAndNoFix() {
        val asks = mutableListOf<Int>()
        val report = reports(asks = asks)
        assertEquals("a healthy doctor asks Hermes once", 1, asks.size)
        assertEquals(ConnectionDoctorStages, report.results.map { it.stage })
        assertEquals(listOf("Connected", "Running", "Sign-in is valid"), report.results.map { it.line })
        assertTrue(report.results.all { it.status == ConnectionDoctorStatus.Passed })
        assertNull(report.fix)
        assertEquals(listOf("Connection", "Hermes", "Sign-in"), ConnectionDoctorStages.map { it.label })
    }

    @Test fun aRequestThatDidNotAnswerSkipsTheLaterStagesAndOffersOnlyTheBannerFixes() {
        val signIns = MutableList(1) { 0 }
        val report = reports(status = null, error = java.net.UnknownHostException("host"), signIn = { signIns[0] += 1; true }, connected = false)
        assertEquals(ConnectionDoctorStatus.Failed, report.results.first().status)
        assertEquals(ConnectionDoctorResult(ConnectionDoctorStage.Connection, ConnectionDoctorStatus.Failed,
            "Can't reach Hermes · check your connection"), report.results.first())
        assertTrue(report.results.drop(1).all { it.status == ConnectionDoctorStatus.Skipped && it.line == "Earlier check failed" })
        assertEquals(ConnectionDoctorFix.Reconnect, report.fix)
        assertEquals("a failed connection is not a sign-in problem", 0, signIns[0])
    }

    /** Must 1: a drain is Hermes still answering, and interrupting it would cut the replies it is waiting for. */
    @Test fun drainingIsHealthyAndOnlyARealStopOffersTheRestart() {
        assertEquals(ConnectionGatewayOutcome.Running, connectionGatewayOutcome(gatewayStatus(running = true, state = "draining")))
        assertEquals(ConnectionGatewayOutcome.Running, connectionGatewayOutcome(gatewayStatus(state = "draining")))
        assertEquals(ConnectionGatewayOutcome.Running, connectionGatewayOutcome(gatewayStatus(running = true)))
        assertEquals(ConnectionGatewayOutcome.Running, connectionGatewayOutcome(gatewayStatus(running = true, state = "degraded")))
        assertEquals(ConnectionGatewayOutcome.Running, connectionGatewayOutcome(gatewayStatus(state = "running")))
        for (state in listOf("starting", "stopping")) {
            assertEquals(state, ConnectionGatewayOutcome.Restarting, connectionGatewayOutcome(gatewayStatus(running = true, state = state)))
            assertEquals(state, ConnectionGatewayOutcome.Restarting, connectionGatewayOutcome(gatewayStatus(state = state)))
        }
        for (state in listOf("stopped", "failed", "startup_failed")) {
            assertEquals(state, ConnectionGatewayOutcome.Stopped, connectionGatewayOutcome(gatewayStatus(running = true, state = state)))
            assertEquals(state, ConnectionGatewayOutcome.Stopped, connectionGatewayOutcome(gatewayStatus(state = state)))
        }
        assertEquals(ConnectionGatewayOutcome.Stopped, connectionGatewayOutcome(gatewayStatus(running = false, state = "draining")))
        assertEquals(ConnectionGatewayOutcome.Unknown, connectionGatewayOutcome(gatewayStatus()))
        assertEquals(ConnectionGatewayOutcome.Unknown, connectionGatewayOutcome(gatewayStatus(running = "true")))
        assertEquals(ConnectionGatewayOutcome.Unknown, connectionGatewayOutcome(gatewayStatus(state = "idle")))
        assertEquals(ConnectionGatewayOutcome.Unknown, connectionGatewayOutcome(gatewayStatus(running = true, state = 7)))

        val draining = reports(status = gatewayStatus(running = true, state = "draining"))
        assertTrue("a draining gateway passes every stage", draining.results.all { it.status == ConnectionDoctorStatus.Passed })
        assertNull(draining.fix)

        val restarting = reports(status = gatewayStatus(running = true, state = "starting"))
        assertEquals("Hermes is restarting. Try again in a moment.", restarting.results.first { it.stage == ConnectionDoctorStage.Hermes }.line)
        assertEquals("a connected app rechecks instead of reconnecting", ConnectionDoctorFix.CheckNow, restarting.fix)
        assertEquals("a disconnected app is offered Reconnect", ConnectionDoctorFix.Reconnect,
            reports(status = gatewayStatus(running = true, state = "starting"), connected = false).fix)
        assertEquals(ConnectionDoctorStatus.Skipped, restarting.results.last().status)

        val unknown = reports(status = JSONObject())
        assertEquals("Hermes is reconnecting. Try again in a moment.", unknown.results.first { it.stage == ConnectionDoctorStage.Hermes }.line)
        assertEquals(ConnectionDoctorFix.CheckNow, unknown.fix)
        assertEquals(ConnectionDoctorFix.Reconnect, reports(status = JSONObject(), connected = false).fix)
    }

    /** Must 3: a stopped gateway is restarted only for someone who can sign in first. */
    @Test fun aStoppedGatewayOffersTheRestartOnlyToASignedInOwner() {
        val signedIn = MutableList(1) { 0 }
        val report = reports(status = json("gateway_running" to false), signIn = { signedIn[0] += 1; true })
        assertEquals(1, signedIn[0])
        assertEquals("Hermes isn't running on your computer", report.results.first { it.stage == ConnectionDoctorStage.Hermes }.line)
        assertEquals(ConnectionDoctorFix.RestartGateway, report.fix)
        assertEquals("Restart Hermes", report.fix?.label)

        val signedOut = reports(status = json("gateway_running" to false), signIn = { false })
        assertEquals("the gateway line stays", "Hermes isn't running on your computer", signedOut.results.first { it.stage == ConnectionDoctorStage.Hermes }.line)
        assertEquals(ConnectionDoctorFix.SignIn, signedOut.fix)
        assertEquals("Sign in", signedOut.fix?.label)

        val signedInWithoutClient = reports(status = json("gateway_running" to false), canRestart = false, connected = false)
        assertEquals("a client is needed to restart Hermes", ConnectionDoctorFix.Reconnect, signedInWithoutClient.fix)
        val signedOutWithoutClient = reports(status = json("gateway_running" to false), signIn = { false }, canRestart = false, connected = false)
        assertEquals("sign-in is offered before a restart", ConnectionDoctorFix.SignIn, signedOutWithoutClient.fix)
    }

    @Test fun aMissingSignInIsItsOwnRowAndOneFix() {
        val report = reports(signIn = { false })
        assertEquals("Sign-in is missing", report.results.last().line)
        assertEquals(ConnectionDoctorFix.SignIn, report.fix)
        assertEquals(1, report.results.count { it.status == ConnectionDoctorStatus.Failed })
    }

    @Test fun aSignInProbeThatThrowsCountsAsSignedOut() {
        val report = reports(signIn = { throw IOException("record unreadable") })
        assertEquals(ConnectionDoctorFix.SignIn, report.fix)
    }

    /** Should 11: everything answered and the app is still not connected, so the app's own connect is the one thing left. */
    @Test fun everyStagePassesButTheAppIsNotConnectedOffersReconnect() {
        val report = reports(connected = false)
        assertTrue(report.results.all { it.status == ConnectionDoctorStatus.Passed })
        assertEquals(ConnectionDoctorFix.Reconnect, report.fix)
    }

    /** Must 6 and Root's rule 1: something answered, so the line says what it answered, never "no answer". */
    @Test fun aBusyOrRefusedOrUnsafeAnswerKeepsItsOwnLine() {
        assertEquals(ConnectionDoctorFailure("Hermes isn't running on your computer", ConnectionDoctorFix.Reconnect),
            connectionDoctorFailure(ApiFailure(502, "Bad Gateway"), tailnet, tailnetUp))
        assertEquals(ConnectionDoctorFailure("Hermes is reconnecting. Try again in a moment.", ConnectionDoctorFix.Reconnect),
            connectionDoctorFailure(ApiFailure(503, "Service Unavailable"), tailnet, tailnetUp))
        assertEquals(ConnectionDoctorFailure("Hermes is reconnecting. Try again in a moment.", ConnectionDoctorFix.Reconnect),
            connectionDoctorFailure(ApiFailure(504, "Gateway Timeout"), tailnet, tailnetUp))
        assertEquals(ConnectionDoctorFailure("Hermes isn't answering yet. Try again in a moment.", ConnectionDoctorFix.Reconnect),
            connectionDoctorFailure(ApiFailure(500, "Internal Server Error"), tailnet, tailnetUp))
        assertEquals(ConnectionDoctorFailure("Hermes isn't running on your computer", ConnectionDoctorFix.Reconnect),
            connectionDoctorFailure(ConnectException("Connection refused"), tailnet, tailnetUp))
        assertEquals("another ConnectException is not a refusal",
            ConnectionDoctorFailure("Your computer may be asleep, or Tailscale is stuck.", ConnectionDoctorFix.RestartTailscale),
            connectionDoctorFailure(ConnectException("Network is unreachable"), tailnet, tailnetUp))
        assertEquals(ConnectionDoctorFailure("Can't connect securely. Check the address and the server's certificate.", ConnectionDoctorFix.Reconnect),
            connectionDoctorFailure(SSLHandshakeException("bad certificate"), tailnet, tailnetUp))
        val wrapped = IOException("failed", SSLHandshakeException("bad certificate"))
        assertEquals("a wrapped certificate failure is still a certificate failure",
            "Can't connect securely. Check the address and the server's certificate.",
            connectionDoctorFailure(wrapped, tailnet, tailnetUp).line)
        for (error in listOf(ApiFailure(502, "Bad Gateway"), ApiFailure(503, "Busy"), ApiFailure(504, "Timeout"), ApiFailure(500, "Error"),
            ConnectException("Connection refused"), SSLHandshakeException("bad certificate"))) {
            assertEquals("a connected app rechecks instead of reconnecting: $error", ConnectionDoctorFix.CheckNow,
                connectionDoctorFailure(error, tailnet, tailnetUp, connected = true).fix)
        }
    }

    /** Must 2, 5 and 15: the cause comes from the phone's own network, in the banner's words and with the banner's button. */
    @Test fun aFailedRequestTakesTheBannersCauseWordsAndButton() {
        assertEquals(ConnectionDoctorFailure("Tailscale is off", ConnectionDoctorFix.OpenTailscale),
            connectionDoctorFailure(java.net.UnknownHostException("host"), tailnet, homeWifi))
        assertEquals(ConnectionDoctorFailure("Your computer may be asleep, or Tailscale is stuck.", ConnectionDoctorFix.RestartTailscale),
            connectionDoctorFailure(java.net.UnknownHostException("host"), tailnet, tailnetUp))
        assertEquals(ConnectionDoctorFailure("You're offline", ConnectionDoctorFix.NetworkSettings),
            connectionDoctorFailure(IOException("no network"), "https://192.168.1.20:8787", offline))
        assertEquals("an answer that broke off is not Tailscale's fault",
            ConnectionDoctorFailure("Hermes isn't answering yet. Try again in a moment.", ConnectionDoctorFix.Reconnect),
            connectionDoctorFailure(java.net.SocketException("Connection reset"), tailnet, tailnetUp))
        assertEquals("a request that timed out may well be", ConnectionDoctorFix.RestartTailscale,
            connectionDoctorFailure(java.net.SocketTimeoutException("timeout"), tailnet, tailnetUp).fix)
        assertEquals(ConnectionDoctorFailure("Can't reach Hermes · check your connection", ConnectionDoctorFix.Reconnect),
            connectionDoctorFailure(null, "https://192.168.1.20:8787", offline.copy(internetValidated = true)))
    }

    @Test fun anAppThatConnectsDuringTheCheckIsNeverToldToReconnect() = runBlocking {
        var connected = false
        val report = runConnectionDoctor(
            ask = { connected = true; ConnectionDoctorAnswer(json("gateway_running" to true, "gateway_state" to "running")) },
            classify = { error("Hermes answered") }, signIn = { true }, connected = { connected },
        )
        assertNull(report.fix)
    }

    @Test fun theDoctorUsesTheBannersTailscaleHintSeam() {
        val previous = TailscaleHint.stuck
        try {
            TailscaleHint.stuck = { _, _ -> true }
            assertEquals(ConnectionDoctorFailure("Your computer may be asleep, or Tailscale is stuck.", ConnectionDoctorFix.RestartTailscale),
                connectionDoctorFailure(java.net.UnknownHostException("host"), "https://hermes.synthetic.example", homeWifi))
        } finally {
            TailscaleHint.stuck = previous
        }
    }

    /** Must 4: the owner reads one sentence, never the wall of profile notes Hermes prints when it refuses. */
    @Test fun aRefusedRestartReadsOneSentenceInsteadOfHermesLog() {
        assertEquals("", gatewayRestartNotice(NativeServerActionRun()))
        assertEquals("", gatewayRestartNotice(NativeServerActionRun(name = "gateway-restart", exitCode = 0)))
        assertEquals("Hermes is restarting. Try again in a moment.",
            gatewayRestartNotice(NativeServerActionRun(name = "gateway-restart", alreadyRunning = true)))
        assertEquals("Hermes couldn't do that. Try again.", gatewayRestartNotice(NativeServerActionRun(name = "gateway-restart", exitCode = 1,
            lines = listOf("=== gateway-restart started 10:01 ===", "(gateway.standalone is a temporary compatibility shim; run `hermes gateway migrate --multiplex`.)"))))
        assertEquals("Hermes couldn't do that. Try again.", gatewayRestartNotice(NativeServerActionRun(name = "gateway-restart", exitCode = 78)))
        assertEquals("Failed", gatewayRestartNotice(NativeServerActionRun(name = "gateway-restart", error = "Failed")))
    }

    @Test fun signInCheckRequiresMatchingOwnerOriginAndSavedCredential() {
        val origin = "https://sign-in.synthetic.example"
        val owner = "synthetic-owner"
        val now = 1_800_000_000_000L
        val auth = AuthContext(
            origin = origin,
            cookies = emptyList(),
            owner = owner,
            profile = "default",
            backend = "hermes-dashboard",
            bearer = NativeBearerRecord("access", "refresh", now + 60_000, origin, owner, "default", provider = "fake"),
        )
        assertTrue(connectionSignInValid(auth, origin, owner, now))
        assertFalse(connectionSignInValid(auth, origin, "someone-else", now))
        assertFalse(connectionSignInValid(auth, origin, "", now))
        assertFalse(connectionSignInValid(auth, "https://other.synthetic.example", owner, now))
        assertFalse(connectionSignInValid(AuthContext(origin, emptyList()), origin, owner, now))
    }
}
