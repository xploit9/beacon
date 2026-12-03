package dev.hermes.android.voice

import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.*
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * The real HTTP stack distinguishes an unanswered grant, a connection failure and a refusal from Hermes.
 */
class CallStartReachTest {
    private val server = MockWebServer()
    private val clients = mutableListOf<BeaconClient>()
    @After fun close() { clients.forEach { it.closeNative() }; runCatching { server.shutdown() } }

    /** A client whose Hermes is [server] (or [port], for a port nobody listens on). */
    private fun client(port: Int = -1): BeaconClient =
        BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val original = chain.request()
                val base = if (port > 0) okhttp3.HttpUrl.Builder().scheme("http").host("127.0.0.1").port(port).build() else server.url("/")
                chain.proceed(original.newBuilder().url(base.newBuilder().encodedPath(original.url.encodedPath).encodedQuery(original.url.encodedQuery).build()).build())
            }
        }.also { clients += it }

    private suspend fun grant(client: BeaconClient, reported: MutableList<Throwable>): JSONObject =
        reachCallGrant({ reported += it }) { written ->
            client.nativeRequest("/api/plugins/beacon/mobile/calls", "POST", JSONObject().put("profile", "default"), onBodyWritten = written)
        }

    @Test(timeout = 25_000) fun anUnansweredGrantReportsNoAnswerAtTheBudget() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.start()
        val reported = CopyOnWriteArrayList<Throwable>()
        val budget = callStartReachMs(callbackAnswer = false)
        val started = System.nanoTime()
        val error = runCatching { grant(client(), reported) }.exceptionOrNull()
        val elapsed = (System.nanoTime() - started) / 1_000_000
        assertTrue("$error", error is HermesUnreachable)
        assertTrue("The grant ends at its own budget: $elapsed ms", elapsed in budget..budget + 900)
        assertEquals(CALL_HERMES_NO_ANSWER, grantFailureText(error!!))
        assertEquals(listOf(error), reported.toList())
        assertEquals("timeout", diagnosticErrorCode(error)); assertEquals("socket_timeout", voiceTransportCause(error))
        assertNotNull("The grant was sent", server.takeRequest(1, TimeUnit.SECONDS))
    }

    @Test(timeout = 20_000) fun aConnectionThatNeverOpensSaysSoAtOnce() = runBlocking {
        val closed = java.net.ServerSocket(0).use { it.localPort }
        val reported = CopyOnWriteArrayList<Throwable>()
        val started = System.nanoTime()
        val error = runCatching { grant(client(closed), reported) }.exceptionOrNull()
        val elapsed = (System.nanoTime() - started) / 1_000_000
        assertNotNull(error); assertFalse(error is HermesUnreachable)
        assertTrue("A refused connection does not wait for the budget: $elapsed ms", elapsed < GRANT_REACH_MS)
        assertEquals(APP_CONNECTION_ERROR, grantFailureText(error!!))
        assertEquals(listOf(error), reported.toList())
        assertEquals("connect", voiceTransportCause(generateSequence(error) { it.cause }.first { it is java.net.ConnectException }))
    }

    @Test(timeout = 20_000) fun aSlowButAnsweringGrantIsNotCutShort() = runBlocking {
        server.enqueue(MockResponse().setHeadersDelay(4_500, TimeUnit.MILLISECONDS).setBody("""{"call_id":"call-synthetic","conversation_id":"stored-synthetic"}"""))
        server.start()
        val reported = CopyOnWriteArrayList<Throwable>()
        assertEquals("call-synthetic", grant(client(), reported).getString("call_id"))
        assertTrue(reported.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aGrantStuckBeforeWritingKeepsTheShortReachDeadline() = runTest {
        val reported = mutableListOf<Throwable>()
        val error = runCatching { reachCallGrant({ reported += it }) { awaitCancellation() } }.exceptionOrNull()!!
        assertEquals(GRANT_REACH_MS, currentTime)
        assertEquals(APP_CONNECTION_ERROR, grantFailureText(error))
        assertEquals(listOf(error), reported)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aSentGrantHasTimeToAnswerBeyondThePreviousDemoLimit() = runTest {
        val reply = reachCallGrant({ fail("A sent grant can still answer") }) { written ->
            written()
            delay(13_000)
            JSONObject().put("call_id", "call-synthetic")
        }
        assertEquals("call-synthetic", reply.getString("call_id"))
        assertEquals(13_000L, currentTime)
    }

    @Test fun watchedCallRetainsOnlyItsOwnDeferredFailureForRetry() {
        val failed = CallState(startedAt = 17L, failureReason = CALL_HERMES_NO_ANSWER)
        assertEquals(CALL_HERMES_NO_ANSWER, failed.watchedCallFailure(17L))
        assertEquals(CALL_SIGN_IN_AND_MIC, failed.copy(failureReason = "", error = CALL_SIGN_IN_AND_MIC).watchedCallFailure(17L))
        assertEquals("", failed.watchedCallFailure(16L))
        assertEquals("", failed.copy(active = true).watchedCallFailure(17L))
    }

    @Test(timeout = 20_000) fun aCallbackAnswerSlowerThanTheReachProbeIsWaitedFor() = runBlocking {
        server.enqueue(MockResponse().setHeadersDelay(3_500, TimeUnit.MILLISECONDS).setBody("""{"call_id":"call-synthetic","conversation_id":"stored-synthetic"}"""))
        server.start()
        val reported = CopyOnWriteArrayList<Throwable>()
        val answer = reachHermes(callStartReachMs(callbackAnswer = true), { reported += it }) {
            client().nativeRequest("/api/plugins/beacon/mobile/callbacks/event-synthetic/answer", "POST", JSONObject().put("provider", "gemini"))
        }
        assertEquals("call-synthetic", answer.getString("call_id"))
        assertTrue(reported.isEmpty())
        assertEquals(CALLBACK_ANSWER_REACH_MS, callStartReachMs(callbackAnswer = true))
        assertTrue(callStartReachMs(callbackAnswer = false) > GRANT_REACH_MS)
    }

    @Test(timeout = 20_000) fun hermesOwnAnswersKeepTheirOwnLines() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Not signed in"}"""))
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"detail":"Hermes is updating","error_code":"hermes_updating"}"""))
        server.start()
        val reported = CopyOnWriteArrayList<Throwable>()
        val expired = runCatching { grant(client(), reported) }.exceptionOrNull()!!
        assertEquals(CALL_SIGN_IN_EXPIRED, grantFailureText(expired))
        val busy = runCatching { grant(client(), reported) }.exceptionOrNull()!!
        assertEquals(CALL_HERMES_NO_ANSWER, grantFailureText(busy))
        assertTrue("Hermes answered: it is reachable", reported.isEmpty())
    }

    @Test fun cancellingTheStartIsNotReportedAsUnreachable() = runBlocking {
        val reported = CopyOnWriteArrayList<Throwable>()
        val job = launch { reachHermes(5_000, { reported += it }) { awaitCancellation() } }
        delay(50); job.cancelAndJoin()
        assertTrue(job.isCancelled); assertTrue(reported.isEmpty())
    }

    @Test fun theReachLineIsAFixedCallLine() {
        assertTrue("The service translates it like every other call line", APP_CONNECTION_ERROR in CallFailureStrings)
        assertEquals("hermes_unreachable", shownKey(APP_CONNECTION_ERROR))
        assertEquals(CALL_HERMES_NO_ANSWER, grantFailureText(java.net.SocketTimeoutException("timeout")))
    }
}
