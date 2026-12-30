package dev.hermes.android.voice

import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.PROFILE_PLUGIN_ENABLE_PATH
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
import java.net.ConnectException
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

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aTimedOutGrantRetriesTheSameBodyAndReturnsTheSecondReply() = runTest {
        val requestId = newCallRequestId()
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic", clientRequestId = requestId)
        val sent = mutableListOf<String>()
        val reported = mutableListOf<Throwable>()
        val tapElapsedAtEntry = 300L
        val reply = retryCallGrant(body, { tapElapsedAtEntry + currentTime }, { reported += it }, true) { original, _, written ->
            sent += original.toString()
            written()
            if (sent.size == 1) awaitCancellation()
            JSONObject().put("call_id", "call-synthetic")
        }
        assertEquals("call-synthetic", reply.getString("call_id"))
        assertEquals(listOf(body.toString(), body.toString()), sent)
        assertEquals(requestId, JSONObject(sent.last()).getString("client_request_id"))
        assertEquals(1_000L, tapElapsedAtEntry + currentTime)
        assertTrue(reported.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aGrantRefusalIsThrownUnchangedOnTheFirstAttempt() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val refusal = ApiFailure(403, "Refused", plugin = true)
        val reported = mutableListOf<Throwable>()
        var attempts = 0
        val error = runCatching {
            retryCallGrant(body, { currentTime }, { reported += it }, true) { _, _, _ -> attempts++; throw refusal }
        }.exceptionOrNull()
        assertSame(refusal, error)
        assertEquals(1, attempts)
        assertTrue(reported.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anUnansweredRetrySequenceStopsAndReportsOnce() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val starts = mutableListOf<Long>()
        val replyBudgets = mutableListOf<Long>()
        val reported = mutableListOf<Throwable>()
        val error = runCatching {
            retryCallGrant(body, { currentTime }, { reported += it }, true) { _, replyMs, written ->
                starts += currentTime
                replyBudgets += replyMs
                written()
                awaitCancellation()
            }
        }.exceptionOrNull()
        assertTrue("$error", error is HermesUnreachable)
        assertEquals(listOf(0L, 1_000L, 2_500L, 5_000L, 9_000L, 14_000L, 20_500L, 25_500L), starts)
        assertEquals(listOf(15_000L, 15_000L, 15_000L, 15_000L, 15_000L, 14_500L, 8_000L, 3_000L), replyBudgets)
        assertEquals(28_500L, currentTime)
        assertEquals(CALL_HERMES_NO_ANSWER, grantFailureText(error!!))
        assertEquals(listOf(error), reported)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aGrantThatNeverWritesIsReportedAtTheSharedDeadline() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val starts = mutableListOf<Long>()
        val reported = mutableListOf<Throwable>()
        val error = runCatching {
            retryCallGrant(body, { currentTime }, { reported += it }, true) { _, _, _ ->
                starts += currentTime
                throw ConnectException("Fixture cannot connect")
            }
        }.exceptionOrNull()
        assertTrue(error is HermesUnreachable)
        assertEquals(APP_CONNECTION_ERROR, grantFailureText(error!!))
        assertEquals(listOf(0L, 1_000L, 2_500L, 5_000L, 9_000L, 14_000L, 20_500L, 25_500L), starts)
        assertEquals(28_500L, currentTime)
        assertEquals(listOf(error), reported)
    }

    @Test fun aCallRequestIdIsLowercaseHexAndTheBodyCarriesItUnchanged() {
        val id = newCallRequestId()
        assertTrue(id.matches(Regex("[0-9a-f]{32}")))
        val first = phoneKeyCallBody("gemini", "default", "stored-synthetic", clientRequestId = id)
        val second = phoneKeyCallBody("gemini", "default", "stored-synthetic", clientRequestId = id)
        assertEquals(id, first.getString("client_request_id"))
        assertEquals(id, second.getString("client_request_id"))
        assertFalse(phoneKeyCallBody("gemini", "default", null).has("client_request_id"))
    }

    @Test fun aKeylessCallOrAnswerAsksHermesForTheTokenOnlyWhenNeeded() {
        val phoneKey = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        assertFalse("a phone-key call does not ask Hermes to mint", phoneKey.has("voice_token"))
        val id = newCallRequestId()
        val keyless = phoneKeyCallBody("gemini", "default", "stored-synthetic", clientRequestId = id, needsToken = true)
        assertTrue(keyless.getBoolean("client_key"))
        assertTrue("a keyless call asks for its token", keyless.getBoolean("voice_token"))
        assertEquals(id, keyless.getString("client_request_id"))
        val phoneAnswer = phoneKeyAnswerBody("grok")
        assertFalse(phoneAnswer.has("voice_token"))
        assertFalse(phoneAnswer.has("client_request_id"))
        val keylessAnswer = phoneKeyAnswerBody("grok", needsToken = true, clientRequestId = "fixture-request-id")
        assertTrue(keylessAnswer.getBoolean("client_key"))
        assertTrue("a keyless answer asks for its token", keylessAnswer.getBoolean("voice_token"))
        assertEquals("fixture-request-id", keylessAnswer.getString("client_request_id"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aTransientServerFailureLeavesTheOtherHedgesRunning() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        var posts = 0
        val reply = retryCallGrant(body, { currentTime }, { fail("The grant answered") }, true) { _, _, written ->
            posts++
            written()
            if (posts == 1) throw ApiFailure(503, "Unavailable", plugin = true)
            JSONObject().put("call_id", "call-synthetic")
        }
        assertEquals(2, posts)
        assertEquals(1_000L, currentTime)
        assertEquals("call-synthetic", reply.getString("call_id"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aMissingHedgeRouteEndsTheStartAndInvalidatesTheCapability() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val refusal = ApiFailure(404, "Not Found", plugin = true)
        val reported = mutableListOf<Throwable>()
        var hedged = 0
        var invalidated = 0
        val error = runCatching {
            retryCallGrant(body, { currentTime }, { reported += it }, true,
                hedgedRequest = { _, _, _ -> hedged++; throw refusal },
                onRouteMissing = { invalidated++ },
                request = { _, _, _ -> fail("The old route was not used"); JSONObject() })
        }.exceptionOrNull()
        assertSame(refusal, error)
        assertEquals(1, hedged)
        assertEquals(1, invalidated)
        assertEquals(0L, currentTime)
        assertTrue(reported.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anOlderPluginTreatsAServerFailureAsFinal() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val refusal = ApiFailure(503, "Unavailable", plugin = true)
        val reported = mutableListOf<Throwable>()
        var attempts = 0
        val error = runCatching {
            retryCallGrant(body, { currentTime }, { reported += it }, false) { _, _, _ ->
                attempts++
                throw refusal
            }
        }.exceptionOrNull()
        assertSame(refusal, error)
        assertEquals(1, attempts)
        assertTrue(reported.isEmpty())
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aSlowReplyStillSucceedsAndTheHedgeIsCancelled() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        var posts = 0
        val reply = retryCallGrant(body, { currentTime }, { fail("The grant answered") }, true) { _, _, written ->
            posts++
            written()
            delay(12_000)
            JSONObject().put("call_id", "call-synthetic")
        }
        assertEquals("call-synthetic", reply.getString("call_id"))
        assertEquals(5, posts)
        assertEquals(12_000L, currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aLostFirstReplyIsRecoveredAtTheFirstHedge() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        var posts = 0
        val reply = retryCallGrant(body, { currentTime }, { fail("The grant answered") }, true) { _, _, written ->
            posts++
            written()
            if (posts == 1) awaitCancellation()
            JSONObject().put("call_id", "call-synthetic")
        }
        assertEquals("call-synthetic", reply.getString("call_id"))
        assertEquals(2, posts)
        assertEquals(1_000L, currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aSuccessfulFirstGrantPostsAtOnce() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        var attempts = 0
        val reply = retryCallGrant(body, { currentTime }, { fail("The grant answered") }, true) { _, _, _ ->
            attempts++
            JSONObject().put("call_id", "call-synthetic")
        }
        assertEquals("call-synthetic", reply.getString("call_id"))
        assertEquals(1, attempts)
        assertEquals(0L, currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aRefusalOnTheHedgeCancelsTheSilentFirstAttempt() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val refusal = ApiFailure(403, "Refused", plugin = true)
        var posts = 0
        val error = runCatching {
            retryCallGrant(body, { currentTime }, { fail("The refusal reported") }, true) { _, _, written ->
                posts++
                written()
                if (posts == 1) awaitCancellation()
                throw refusal
            }
        }.exceptionOrNull()
        assertSame(refusal, error)
        assertEquals(2, posts)
        assertEquals(1_000L, currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anOlderPluginIsRetriedOnlyAfterTheFirstAttemptFails() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val sent = mutableListOf<Long>()
        val reply = retryCallGrant(body, { currentTime }, { fail("The grant answered") }, false) { _, _, written ->
            sent += currentTime
            written()
            if (sent.size == 1) awaitCancellation()
            JSONObject().put("call_id", "call-synthetic")
        }
        assertEquals("call-synthetic", reply.getString("call_id"))
        assertEquals(listOf(0L, 15_500L), sent)
        assertEquals(15_500L, currentTime)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anOlderPluginUnansweredSequenceStopsAtTheTotalBudget() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val starts = mutableListOf<Long>()
        val replyBudgets = mutableListOf<Long>()
        val reported = mutableListOf<Throwable>()
        val error = runCatching {
            retryCallGrant(body, { currentTime }, { reported += it }, false) { _, replyMs, written ->
                starts += currentTime
                replyBudgets += replyMs
                written()
                awaitCancellation()
            }
        }.exceptionOrNull()
        assertTrue(error is HermesUnreachable)
        assertEquals(listOf(0L, 15_500L, 20_500L, 25_500L), starts)
        assertEquals(listOf(15_000L, 3_000L, 3_000L, 3_000L), replyBudgets)
        assertEquals(28_500L, currentTime)
        assertEquals(listOf(error), reported)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anOlderPluginNeverWritesStopsAfterThreeSequentialTries() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        val starts = mutableListOf<Long>()
        val reported = mutableListOf<Throwable>()
        val error = runCatching {
            retryCallGrant(body, { currentTime }, { reported += it }, false) { _, _, _ ->
                starts += currentTime
                throw ConnectException("Fixture cannot connect")
            }
        }.exceptionOrNull()
        assertTrue(error is HermesUnreachable)
        assertEquals(listOf(0L, 15_500L, 20_500L), starts)
        assertEquals(APP_CONNECTION_ERROR, grantFailureText(error!!))
        assertEquals(listOf(error), reported)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun anOlderPluginSlowReplySucceedsOnOneAttempt() = runTest {
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic")
        var posts = 0
        val reply = retryCallGrant(body, { currentTime }, { fail("The grant answered") }, false) { _, _, written ->
            posts++
            written()
            delay(12_000)
            JSONObject().put("call_id", "call-synthetic")
        }
        assertEquals("call-synthetic", reply.getString("call_id"))
        assertEquals(1, posts)
        assertEquals(12_000L, currentTime)
    }

    @Test fun theHedgeNeedsTheProvenIdempotentCapability() {
        assertTrue(takesIdempotentGrant(JSONObject().put("call_contract", 3)
            .put("call_capabilities", JSONObject().put("idempotent_grant", true))))
        assertFalse(takesIdempotentGrant(JSONObject().put("call_contract", 3)
            .put("call_capabilities", JSONObject())))
        assertFalse(takesIdempotentGrant(JSONObject().put("call_contract", 2)
            .put("call_capabilities", JSONObject().put("idempotent_grant", true))))
    }

    @Test(timeout = 25_000) fun aRetryUsesAFreshHttpConnectionForTheSamePost() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(429))
        server.enqueue(MockResponse().setBody("""{"call_id":"call-synthetic"}"""))
        server.start()
        val frozen = client().detached().also { clients += it }
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic", clientRequestId = newCallRequestId())
        val started = System.nanoTime()
        val reply = retryCallGrant(body, { (System.nanoTime() - started) / 1_000_000 }, { fail("The retry answered") }, true, request = frozen::nativeCallGrant)
        assertEquals("call-synthetic", reply.getString("call_id"))
        assertEquals(2, server.requestCount)
        repeat(2) {
            val post = checkNotNull(server.takeRequest(1, TimeUnit.SECONDS))
            assertEquals("POST", post.method)
            assertEquals(0, post.sequenceNumber)
            assertEquals(body.toString(), post.body.readUtf8())
        }
    }

    @Test(timeout = 12_000) fun bothGrantRoutesLeaveTimeForTheProofAnswer() = runBlocking {
        repeat(2) { server.enqueue(MockResponse().setBody("""{"call_id":"call-synthetic"}""")) }
        server.start()
        val active = client()
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic", clientRequestId = newCallRequestId())
        active.nativeCallGrant(body, 3_000)
        active.nativeCallGrantHedge(body, 900)
        assertEquals("2000", server.takeRequest(1, TimeUnit.SECONDS)?.requestUrl?.queryParameter("proof_wait_ms"))
        assertEquals("0", server.takeRequest(1, TimeUnit.SECONDS)?.requestUrl?.queryParameter("proof_wait_ms"))
    }

    @Test(timeout = 12_000) fun aGrantCanStillEnableBeaconForItsProfile() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(403).setBody("""{"detail":"Plugin not authorized"}"""))
        server.enqueue(MockResponse().setBody("""{"enabled":true}"""))
        server.enqueue(MockResponse().setBody("""{"call_id":"call-synthetic"}"""))
        server.start()
        val frozen = client().detached().also { clients += it }
        val body = phoneKeyCallBody("gemini", "default", "stored-synthetic", clientRequestId = newCallRequestId())
        assertEquals("call-synthetic", frozen.nativeCallGrant(body).getString("call_id"))
        val posts = List(3) { checkNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
        assertEquals(listOf("/api/plugins/beacon/mobile/calls", PROFILE_PLUGIN_ENABLE_PATH, "/api/plugins/beacon/mobile/calls"),
            posts.map { it.requestUrl?.encodedPath })
        assertEquals(body.toString(), posts[0].body.readUtf8())
        assertEquals(body.toString(), posts[2].body.readUtf8())
        assertEquals(0, posts[0].sequenceNumber)
        assertEquals(0, posts[2].sequenceNumber)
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
