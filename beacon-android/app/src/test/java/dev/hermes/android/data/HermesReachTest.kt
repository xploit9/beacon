package dev.hermes.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Owner, 4 Nov 2026: Tailscale dropped and the app never said Hermes was out of reach. */
class HermesReachTest {
    private val origin = "https://reach-fixture.example.test"

    @Test fun aPendingStatusFailureCannotUndoANewerAnswer() = runBlocking {
        val origin = "https://stale-probe.example.test"
        val started = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        val probe = checkNotNull(HermesReach.suspect(origin) { started.complete(Unit); fail.await(); false })
        try {
            withTimeout(3_000) {
                started.await()
                HermesReach.answered(origin)
                fail.complete(Unit)
                probe.join()
            }
            assertFalse("a newer answer settled reach while the probe was pending", origin in HermesReach.origins.value)
        } finally { probe.cancel(); HermesReach.answered(origin) }
    }

    @Test fun aRequestThatCannotConnectMarksHermesUnreachableUntilItAnswers() {
        HermesReach.failed(origin, java.net.ConnectException("Failed to connect"))
        assertTrue(origin in HermesReach.origins.value)
        HermesReach.answered(origin)
        assertFalse(origin in HermesReach.origins.value)
    }

    @Test fun aFailureAfterTheRequestLeftThePhoneIsNotUnreachable() {
        // A reply that timed out or a Hermes error says Hermes is there; only a connection that never opened counts.
        HermesReach.failed(origin, java.net.SocketTimeoutException("timeout"))
        HermesReach.failed(origin, ApiFailure(500, "Hermes failed"))
        assertFalse(origin in HermesReach.origins.value)
        HermesReach.failed(origin, java.io.IOException("Native connection interrupted", java.net.NoRouteToHostException("No route to host")))
        assertTrue(origin in HermesReach.origins.value)
        HermesReach.answered(origin)
    }

    /** A client for [origin] whose requests all go to [server] (the auth origin keys HermesReach, the server answers). */
    private fun clientFor(origin: String, server: MockWebServer) = BeaconClient(AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
        builder.addInterceptor { chain ->
            val original = chain.request()
            chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()).build())
        }
    }

    /**
     * tailnet-129 (owner, 1 Dec 2026): when the phone's Tailscale freezes, Hermes answers nothing at all, while the phone's internet still works. The
     * next request is enough for the app to say Hermes can't be reached, within about 5 s of it (not after a 15 s connect or a 60 s read timeout).
     */
    @Test(timeout = 30_000) fun aSilentHermesIsOutOfReachWithinAboutFiveSecondsOfTheNextRequest() = runBlocking {
        val silent = "https://silent-hermes.example.test"
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
            start()
        }
        val client = clientFor(silent, server)
        val started = System.nanoTime()
        val request = launch(Dispatchers.IO) { runCatching { client.get("/api/session", mapOf("session_id" to "synthetic-chat")) } }
        try {
            val marked = withTimeoutOrNull(9_000) { HermesReach.origins.first { silent in it } } != null
            val tookMs = (System.nanoTime() - started) / 1_000_000
            println("SILENT_HERMES marked=$marked took_ms=$tookMs")
            assertTrue("a silent Hermes is out of reach within about 5 s (took $tookMs ms)", marked && tookMs <= 7_000)
        } finally { request.cancel(); client.closeNative(); server.shutdown(); HermesReach.answered(silent) }
    }

    /** tailnet-129: a request Hermes is slow to answer (a long tool) says nothing about the link while Hermes still answers its status at once. */
    @Test(timeout = 30_000) fun aSlowAnswerFromAHermesThatStillAnswersIsNeverOutOfReach() = runBlocking {
        val slow = "https://slow-hermes.example.test"
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    if (request.requestUrl!!.encodedPath == "/api/status") MockResponse().setBody("{\"overall\":\"ok\"}")
                    else MockResponse().setBody("{}").setHeadersDelay(8, TimeUnit.SECONDS)
            }
            start()
        }
        val client = clientFor(slow, server)
        val request = launch(Dispatchers.IO) { runCatching { client.get("/api/session", mapOf("session_id" to "synthetic-chat")) } }
        try {
            delay(7_000)
            assertFalse("Hermes answers, only slowly: it is reachable", slow in HermesReach.origins.value)
        } finally { request.cancel(); client.closeNative(); server.shutdown(); HermesReach.answered(slow) }
    }
}
