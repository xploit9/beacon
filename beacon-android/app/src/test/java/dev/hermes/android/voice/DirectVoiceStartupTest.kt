package dev.hermes.android.voice

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.core.json
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.data.defaultVoiceModel
import dev.hermes.android.data.defaultVoiceName
import kotlinx.coroutines.*
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class DirectVoiceStartupTest {
    @Test(timeout=15000) fun phoneKeyWinsOverGrantTokenAndNeverWaitsOrOpensASecondSocket() = runBlocking {
        val admission = CompletableDeferred<JSONObject>()
        val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val fail = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored")
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events += it }, { fail.complete(it) },
            credentials = credentials(), providerSocketFactory = providerFactory(true, seenRequest = { requests += it }), admission = admission)
        try {
            voice.start()
            assertTrue("The saved phone key sets up the provider without waiting for the grant", withTimeoutOrNull(4000) {
                while (events.none { it.optString("stage") == "provider_ready" }) delay(5); true
            } == true)
            admission.complete(json("call_id" to "call-synthetic", "conversation_id" to "stored",
                "voice_token" to "fixture-ephemeral-token", "voice_token_expires_at" to System.currentTimeMillis() / 1000 + 3600))
            assertTrue("The call is listening once Hermes admits it", withTimeoutOrNull(4000) {
                while (events.none { it.optString("state") == "listening" }) delay(5); true
            } == true)
            delay(300)
            assertEquals("Only the phone-key socket opened", 1, requests.size)
            assertEquals("fixture-provider-key", requests.single().header("x-goog-api-key"))
            assertNull("A Hermes token never replaces the phone key", requests.single().header("Authorization"))
            assertFalse(fail.isCompleted)
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    @Test(timeout=15000) fun hermesOnlyExpiredTokenRefreshesAtStartAndOpensWithTheFreshToken() = runBlocking {
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val failed = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored")
        val admission = CompletableDeferred(json("call_id" to "call-synthetic", "conversation_id" to "stored",
            "voice_token" to "fixture-expired-token", "voice_token_expires_at" to 1L))
        val refreshes = AtomicInteger()
        val (factory, requests, _) = openedProvider()
        val noKey = VoiceSessionCredentials("gemini", "", defaultVoiceModel("gemini"), defaultVoiceName("gemini"), "balanced")
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events += it }, { failed.complete(it) },
            credentials = noKey, providerSocketFactory = factory, admission = admission,
            refreshGrant = {
                refreshes.incrementAndGet()
                json("call_id" to "call-synthetic", "conversation_id" to "stored",
                    "voice_token" to "fixture-fresh-token", "voice_token_expires_at" to System.currentTimeMillis() / 1000 + 3600)
            })
        try {
            voice.start()
            assertTrue("the call connects with a refreshed token", withTimeoutOrNull(6000) {
                while (events.none { it.optString("state") == "listening" }) delay(5); true
            } == true)
            assertEquals(1, refreshes.get())
            assertEquals("Token fixture-fresh-token", requests.single().header("Authorization"))
            assertNull(requests.single().header("x-goog-api-key"))
            assertFalse(failed.isCompleted)
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    @Test(timeout=15000) fun hermesOnlyCallReconnectAfterExpiryMintsAFreshTokenAndContinues() = runBlocking {
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val failed = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored")
        val admission = CompletableDeferred(json("call_id" to "call-synthetic", "conversation_id" to "stored",
            "voice_token" to "fixture-ephemeral-token", "voice_token_expires_at" to System.currentTimeMillis() / 1000 + 3600))
        val refreshes = AtomicInteger()
        val (factory, requests, opened) = openedProvider()
        val noKey = VoiceSessionCredentials("gemini", "", defaultVoiceModel("gemini"), defaultVoiceName("gemini"), "balanced")
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events += it }, { failed.complete(it) },
            credentials = noKey, providerSocketFactory = factory, admission = admission,
            refreshGrant = {
                refreshes.incrementAndGet()
                json("call_id" to "call-synthetic", "conversation_id" to "stored",
                    "voice_token" to "fixture-fresh-token", "voice_token_expires_at" to System.currentTimeMillis() / 1000 + 3600)
            })
        try {
            voice.start()
            assertTrue("the Hermes-token session connects", withTimeoutOrNull(6000) {
                while (events.none { it.optString("state") == "listening" }) delay(5); true
            } == true)
            val (socket, listener) = opened.first()
            listener.onFailure(socket, java.io.IOException("Network handover"), null)
            assertTrue("the call reconnects with a fresh token", withTimeoutOrNull(8000) { while (requests.size < 2) delay(5); true } == true)
            assertEquals(1, refreshes.get())
            assertEquals("Token fixture-ephemeral-token", requests[0].header("Authorization"))
            assertEquals("Token fixture-fresh-token", requests[1].header("Authorization"))
            assertNull(requests[1].header("x-goog-api-key"))
            assertTrue("the reconnected session is listening", withTimeoutOrNull(6000) { while (events.count { it.optString("state") == "listening" } < 2) delay(5); true } == true)
            assertFalse("the expired token never ends the call", failed.isCompleted)
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    @Test(timeout=15000) fun hermesOnlyReconnectWithNoFreshTokenEndsWithCallDropped() = runBlocking {
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val failed = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored")
        val admission = CompletableDeferred(json("call_id" to "call-synthetic", "conversation_id" to "stored",
            "voice_token" to "fixture-ephemeral-token", "voice_token_expires_at" to System.currentTimeMillis() / 1000 + 3600))
        val refreshes = AtomicInteger()
        val (factory, requests, opened) = openedProvider()
        val noKey = VoiceSessionCredentials("gemini", "", defaultVoiceModel("gemini"), defaultVoiceName("gemini"), "balanced")
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events += it }, { failed.complete(it) },
            credentials = noKey, providerSocketFactory = factory, admission = admission,
            refreshGrant = { refreshes.incrementAndGet(); json("call_id" to "call-synthetic", "conversation_id" to "stored") })
        try {
            voice.start()
            assertTrue("the Hermes-token session connects", withTimeoutOrNull(6000) {
                while (events.none { it.optString("state") == "listening" }) delay(5); true
            } == true)
            val (socket, listener) = opened.first()
            listener.onFailure(socket, java.io.IOException("Network handover"), null)
            assertEquals("a replay with no token ends in a plain drop", CALL_DROPPED, withTimeout(8000) { failed.await() })
            assertEquals(1, refreshes.get())
            assertEquals("no socket opens without a fresh token", 1, requests.size)
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    @Test fun aReconnectGrantRefusalUsesTheFreshStartWording() = runTest {
        for ((status, detail, expected) in listOf(
            Triple(401, "Unauthorized", CALL_SIGN_IN_EXPIRED),
            Triple(403, "Plugin not authorized", CALL_SIGN_IN_EXPIRED),
            Triple(409, "Call cannot be rejoined", CALL_START_FAILED),
        )) {
            val client = client("stored")
            val brief = json("profile" to "default", "selected_session_id" to "stored")
            val grant = json("call_id" to "call", "conversation_id" to "stored", "voice_token" to "fixture-token")
            val (factory, requests, opened) = openedProvider()
            val states = mutableListOf<String>()
            val failures = mutableListOf<String>()
            val voice = DirectVoice(client, "call", "stored", backgroundScope, {}, { states += it.optString("state") }, { failures += it },
                credentials = credentials().copy(apiKey = ""), admission = CompletableDeferred(grant), clock = { currentTime },
                prefetched = brief, earlyContext = CompletableDeferred(brief), greetOnConnect = false,
                providerSocketFactory = factory, refreshGrant = { throw ApiFailure(status, detail, plugin = true) })
            voice.reconnectContextForTest = { null }
            try {
                voice.start(); runCurrent()
                assertTrue("listening before the drop", "listening" in states)
                val (socket, listener) = opened.single()
                listener.onFailure(socket, java.net.SocketException("Synthetic network lost"), null)
                advanceTimeBy(20_000); runCurrent()
                assertEquals("HTTP $status", listOf(expected), failures)
                assertEquals("no provider socket without a grant", 1, requests.size)
            } finally { voice.close(); client.closeNative() }
        }
    }

    @Test fun aSignInThatRanOutBeforeTheFirstGrantIsNamed() = runTest {
        for (refusal in listOf(dev.hermes.android.data.NativeAuthExpiredException(), ApiFailure(401, "Unauthorized", plugin = true), ApiFailure(403, "Plugin not authorized", plugin = true))) {
            val client = client("stored")
            val brief = json("profile" to "default", "selected_session_id" to "stored")
            val (factory, requests) = openedProvider()
            val failures = mutableListOf<String>()
            val voice = DirectVoice(client, "call", "stored", backgroundScope, {}, {}, { failures += it }, credentials = credentials().copy(apiKey = ""),
                admission = CompletableDeferred(json("call_id" to "call", "conversation_id" to "stored")), clock = { currentTime },
                prefetched = brief, earlyContext = CompletableDeferred(brief), greetOnConnect = false, providerSocketFactory = factory,
                refreshGrant = { throw refusal })
            try {
                voice.start(); runCurrent()
                assertEquals("$refusal", listOf(CALL_SIGN_IN_EXPIRED), failures)
                assertEquals("no provider socket without a grant", 0, requests.size)
            } finally { voice.close(); client.closeNative() }
        }
    }

    @Test fun aSignInThatRanOutBeforeAReconnectsContextIsNamed() = runTest {
        val client = client("stored")
        val brief = json("profile" to "default", "selected_session_id" to "stored")
        val (factory, _, opened) = openedProvider()
        val failures = mutableListOf<String>()
        val voice = DirectVoice(client, "call", "stored", backgroundScope, {}, {}, { failures += it }, credentials = credentials(),
            admission = CompletableDeferred(json("call_id" to "call", "conversation_id" to "stored")), clock = { currentTime },
            prefetched = brief, earlyContext = CompletableDeferred(brief), greetOnConnect = false, providerSocketFactory = factory)
        voice.reconnectContextForTest = { dev.hermes.android.data.NativeAuthExpiredException() }
        try {
            voice.start(); runCurrent()
            val (socket, listener) = opened.single()
            listener.onFailure(socket, java.net.SocketException("Synthetic network lost"), null)
            advanceTimeBy(20_000); runCurrent()
            assertEquals(listOf(CALL_SIGN_IN_EXPIRED), failures)
        } finally { voice.close(); client.closeNative() }
    }

    @Test(timeout=15000) fun hermesOnlyTokenRejectionAfterTheGreetingEndsWithProviderRejection() = runBlocking {
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val failed = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored")
        val admission = CompletableDeferred(json("call_id" to "call-synthetic", "conversation_id" to "stored",
            "voice_token" to "fixture-ephemeral-token"))
        val (factory, requests, opened) = openedProvider()
        val noKey = VoiceSessionCredentials("gemini", "", defaultVoiceModel("gemini"), defaultVoiceName("gemini"), "balanced", 0, "fixture-ephemeral-token")
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events += it }, { failed.complete(it) },
            credentials = noKey, providerSocketFactory = factory, admission = admission)
        try {
            voice.start()
            assertTrue("the first session connects", withTimeoutOrNull(6000) { while (events.none { it.optString("state") == "listening" }) delay(5); true } == true)
            val (socket, listener) = opened.first()
            listener.onFailure(socket, java.io.IOException("Token rejected"),
                Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1).code(401).message("Rejected").build())
            assertEquals(providerRejectionMessage("gemini", "key"), withTimeout(4000) { failed.await() })
            assertEquals("no retry with the rejected token", 1, requests.size)
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    @Test(timeout=8000) fun hermesOnlyExpiredTokenWithNoRefreshEndsWithProviderLine() = runBlocking {
        val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val failed = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored")
        val admission = CompletableDeferred(json("call_id" to "call-synthetic", "conversation_id" to "stored",
            "voice_token" to "fixture-ephemeral-token", "voice_token_expires_at" to 1L))
        val factory = WebSocket.Factory { request, _ -> requests += request; error("unexpected socket") }
        val noKey = VoiceSessionCredentials("gemini", "", defaultVoiceModel("gemini"), defaultVoiceName("gemini"), "balanced")
        val voice = DirectVoice(client, "call", "stored", scope, {}, {}, { failed.complete(it) },
            credentials = noKey, providerSocketFactory = factory, admission = admission)
        try {
            voice.start()
            assertEquals("an expired token without a refresh is a provider failure, not a key error", providerRejectionMessage("gemini", ""), withTimeout(3000) { failed.await() })
            assertEquals("an expired Hermes-only token opens no socket", 0, requests.size)
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }


    private fun openedProvider(): Triple<WebSocket.Factory, java.util.concurrent.CopyOnWriteArrayList<Request>, java.util.concurrent.CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>> {
        val requests = java.util.concurrent.CopyOnWriteArrayList<Request>()
        val sockets = java.util.concurrent.CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>()
        val factory = WebSocket.Factory { request, listener ->
            requests += request
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
                override fun send(text: String): Boolean {
                    val frame = JSONObject(text)
                    if (frame.has("setup")) listener.onMessage(this, JSONObject().put("setupComplete", JSONObject()).toString())
                    else if (frame.optString("type") == "session.update") listener.onMessage(this, JSONObject().put("type", "session.updated").toString())
                    return true
                }
            }
            sockets += socket to listener
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            socket
        }
        return Triple(factory, requests, sockets)
    }

    /** Owner, 5 Dec 2026 (option B): a busy Hermes (503) is not a refusal; the start holds and re-reads after the grant. */
    @Test(timeout=15000) fun aTransientServerRefusalOfTheFirstContextReadAlsoWaitsForTheGrant() = runBlocking {
        val reads = AtomicInteger()
        val admission = CompletableDeferred<JSONObject>()
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val fail = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored", contextRead = { if (reads.incrementAndGet() == 1) throw ApiFailure(503, "Hermes is reconnecting", plugin = true) })
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events += it }, { fail.complete(it) },
            credentials = credentials(), providerSocketFactory = providerFactory(true), admission = admission)
        try {
            voice.start()
            assertTrue("The first context read must fail", withTimeoutOrNull(3000) { while (reads.get() == 0) delay(5); true } == true)
            delay(300)
            assertFalse("A 503 must not end the call", fail.isCompleted)
            admission.complete(json("call_id" to "call-synthetic", "conversation_id" to "stored"))
            assertTrue("The call must connect after the re-read", withTimeoutOrNull(6000) { while (events.none { it.optString("state") == "listening" }) delay(5); true } == true)
            assertEquals("The context is read again once the grant landed", 2, reads.get())
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    /** A real refusal still ends the start at once, without waiting for the grant. */
    @Test(timeout=10000) fun aRefusedFirstContextReadStillEndsTheStart() = runBlocking {
        val reads = AtomicInteger()
        val admission = CompletableDeferred<JSONObject>()
        val fail = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored", contextRead = { reads.incrementAndGet(); throw ApiFailure(403, "Refused", plugin = true) })
        val voice = DirectVoice(client, "call", "stored", scope, {}, {}, { fail.complete(it) },
            credentials = credentials(), providerSocketFactory = providerFactory(true), admission = admission)
        try {
            voice.start()
            assertEquals("A refusal is the call's reason, before the grant", CALL_SIGN_IN_EXPIRED, withTimeout(6000) { fail.await() })
            assertEquals("A refused context is never re-read", 1, reads.get())
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    /** Owner, 5 Dec 2026 (option B): an existing chat with no cached context holds its start after a transient first read, then reads again once the grant lands. */
    @Test(timeout=15000) fun transientFirstContextReadWaitsForTheGrantThenReadsAgain() = runBlocking {
        val reads = AtomicInteger()
        val admission = CompletableDeferred<JSONObject>()
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val fail = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored", contextRead = { if (reads.incrementAndGet() == 1) throw java.io.IOException("Network handover") })
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events += it }, { fail.complete(it) },
            credentials = credentials(), providerSocketFactory = providerFactory(true), admission = admission)
        try {
            voice.start()
            assertTrue("The first context read must fail", withTimeoutOrNull(3000) { while (reads.get() == 0) delay(5); true } == true)
            delay(300)
            assertEquals("A transient first read must not be retried before the grant settles", 1, reads.get())
            assertFalse("A transient first read must not end the call", fail.isCompleted)
            assertTrue("The start must hold for the grant, not connect without it", events.none { it.optString("state") == "listening" })
            admission.complete(json("call_id" to "call-synthetic", "conversation_id" to "stored"))
            assertTrue("The call must connect after the re-read", withTimeoutOrNull(6000) { while (events.none { it.optString("state") == "listening" }) delay(5); true } == true)
            assertEquals("The context is read again once the grant landed", 2, reads.get())
            assertTrue("The re-read is the verified context", events.any { it.optString("stage") == "context_ok" })
            assertFalse(fail.isCompleted)
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    /** Owner, 5 Dec 2026 (option B): a context that stays down still ends the call, but only after the grant settles. */
    @Test(timeout=15000) fun aContextThatStaysDownEndsTheCallOnlyAfterTheGrantSettles() = runBlocking {
        val reads = AtomicInteger()
        val admission = CompletableDeferred<JSONObject>()
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val fail = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored", contextRead = { reads.incrementAndGet(); throw java.io.IOException("Network handover") })
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events += it }, { fail.complete(it) },
            credentials = credentials(), providerSocketFactory = providerFactory(true), admission = admission)
        try {
            voice.start()
            assertTrue("The first context read must fail", withTimeoutOrNull(3000) { while (reads.get() == 0) delay(5); true } == true)
            delay(300)
            assertFalse("A down context must not end the call before the grant is heard", fail.isCompleted)
            admission.complete(json("call_id" to "call-synthetic", "conversation_id" to "stored"))
            assertEquals("A down context still ends the call", CALL_HERMES_NO_ANSWER, withTimeout(6000) { fail.await() })
            assertEquals(2, reads.get())
            assertTrue("It ends naming the context stage", events.any { it.optString("stage") == "voice_error" && it.optString("failed_stage") == "context_ok" })
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun pendingGrantAndContextCanFinishAfterTwentySeconds() = runTest {
        val admission = CompletableDeferred<JSONObject>()
        val context = CompletableDeferred<JSONObject?>()
        val events = mutableListOf<JSONObject>()
        val failures = mutableListOf<String>()
        val client = client("stored")
        val voice = DirectVoice(client, "", "stored", backgroundScope, {}, { events += it }, { failures += it },
            credentials = credentials(), providerSocketFactory = providerFactory(true), clock = { currentTime },
            earlyContext = context, admission = admission)
        try {
            voice.start()
            advanceTimeBy(24_000)
            runCurrent()
            assertTrue("The last grant attempt can still be in flight", failures.isEmpty())
            context.complete(json("profile" to "default", "selected_session_id" to "stored"))
            runCurrent()
            assertTrue(events.any { it.optString("stage") == "provider_setup_ok" })
            assertFalse(events.any { it.optString("state") == "listening" })
            admission.complete(json("call_id" to "call-synthetic", "conversation_id" to "stored"))
            runCurrent()
            assertTrue(events.any { it.optString("state") == "listening" })
            assertTrue(failures.isEmpty())
        } finally {
            voice.close()
            client.closeNative()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aLateGrantEntryKeepsTheFullConnectWindow() = runTest {
        val admission = CompletableDeferred<JSONObject>()
        val failures = mutableListOf<String>()
        val client = client("stored")
        // The tap was 22 s ago (a slow teardown); the grant attempt starts now, so the deadline starts now too.
        val voice = DirectVoice(client, "", "stored", backgroundScope, {}, {}, { failures += it },
            credentials = credentials(), providerSocketFactory = providerFactory(true), clock = { currentTime + 22_000 },
            tappedAt = 1, admission = admission, admissionAt = 22_000)
        try {
            voice.start()
            advanceTimeBy(24_000)
            runCurrent()
            assertTrue("A late start keeps its whole window", failures.isEmpty())
            admission.complete(json("call_id" to "call-synthetic", "conversation_id" to "stored"))
            runCurrent()
            assertTrue(failures.isEmpty())
        } finally {
            voice.close()
            client.closeNative()
        }
    }

    @Test(timeout=14000) fun earlyContextIsUsedOnlyAfterItsScopeMatchesAndFallsBackWhenStaleOrCancelled() = runBlocking {
        suspend fun exercise(early: Deferred<JSONObject?>?, expectedReads: Int) {
            val reads=java.util.concurrent.atomic.AtomicInteger()
            val events=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val client=client("stored",contextRead={reads.incrementAndGet()})
            val voice=DirectVoice(client,"call","stored",scope,{}, { events+=it }, {},credentials=credentials(),providerSocketFactory=providerFactory(true),earlyContext=early,earlyContextAt=123)
            try {
                voice.start()
                assertTrue("A scoped context must settle the call start",withTimeoutOrNull(5000) {
                    while(events.none { it.optString("stage")=="context_ok" }) delay(10);true
                }==true)
                assertEquals("Only a valid early read may replace the call's own context read",expectedReads,reads.get())
            } finally { voice.close();scope.cancel();client.closeNative() }
        }
        exercise(CompletableDeferred<JSONObject?>(json("profile" to "default","selected_session_id" to "stored")),0)
        exercise(CompletableDeferred<JSONObject?>(json("profile" to "another-account","selected_session_id" to "stored")),1)
        exercise(CompletableDeferred<JSONObject?>(json("profile" to "default","selected_session_id" to "another-chat")),1)
        val cancelled=CompletableDeferred<JSONObject?>();cancelled.cancel()
        exercise(cancelled,1)
    }

    @Test(timeout=8000) fun setupSenderExceptionEndsAttemptWithSafeMetadata()=runBlocking {
        val events=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val uncaught=java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default+CoroutineExceptionHandler { _,error -> uncaught+=error })
        val client=client("stored")
        val factory=providerFactory(true,onSetup={_,_,_->throw IllegalStateException("synthetic-private-setup-marker")})
        val voice=DirectVoice(client,"call","stored",scope,{}, { events+=it }, {},credentials=credentials(),providerSocketFactory=factory)
        try {
            voice.start()
            assertTrue("A sender exception must settle the setup attempt instead of stranding its waiter",withTimeoutOrNull(2500) {
                while(events.none { it.optString("stage")=="provider_setup_failed" }) delay(10);true
            }==true)
            assertTrue(events.none { it.optString("stage") in setOf("provider_setup_ok","provider_ready","mic_streaming") })
            assertFalse(voice.pcm(ByteArray(640)) { true })
            assertTrue(uncaught.isEmpty())
            val failure=events.first { it.optString("stage")=="provider_setup_failed" }
            assertFalse(failure.toString().contains("synthetic-private-setup-marker"))
            assertFalse(failure.has("text"));assertFalse(failure.has("payload"));assertFalse(failure.has("provider"))
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test fun onlyUnsentNativeStagingMayBeCancelledAtCallEnd() {
        assertTrue(directToolMayCancel("staging_native"))
        assertFalse(directToolMayCancel("submitting_native"))
        assertFalse(outcomeUnknownAtCallEnd(json("function_name" to "hermes_work", "status" to "staging_native")))
        assertTrue(outcomeUnknownAtCallEnd(json("function_name" to "hermes_work", "status" to "submitting_native")))
    }

    private fun gatewayClient(paths: MutableList<String>, tickets: AtomicInteger, posts: MutableList<String> = java.util.concurrent.CopyOnWriteArrayList()): BeaconClient =
        BeaconClient(AuthContext("https://voice-fixture.invalid", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val path = chain.request().url.encodedPath
                paths += path
                if (chain.request().method == "POST") posts += path
                if (path.endsWith("/ws-ticket") || path == "/api/plugins/beacon/mobile/gateway-ticket") tickets.incrementAndGet()
                val body = when {
                    path.endsWith("/context") -> json("profile" to "default", "selected_session_id" to "stored")
                    path.endsWith("/tools") -> json("tools" to JSONArray().put(json("name" to "get_weather", "tool_id" to "a".repeat(64), "description" to "Weather")))
                    else -> json("jobs" to JSONArray())
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }

    @Test(timeout=8000) fun aModelToolCallRunsThroughTheGatewayAndGetsAToolResponse() = runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val started=CompletableDeferred<Pair<WebSocket,WebSocketListener>>()
        val events=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val frames=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val paths=java.util.concurrent.CopyOnWriteArrayList<String>();val tickets=AtomicInteger()
        val client=gatewayClient(paths,tickets)
        val factory=providerFactory(true,onSetup={ socket,listener,_ -> started.complete(socket to listener) },onFrame={ frames+=it })
        val voice=DirectVoice(client,"call","stored",scope,{}, { events+=it }, {},credentials=credentials(),providerSocketFactory=factory)
        try {
            voice.start(); val (socket,listener)=withTimeout(3000) { started.await() }
            withTimeout(3000) { while(events.none { it.optString("state")=="listening" }) delay(5) }
            listener.onMessage(socket,json("toolCall" to json("functionCalls" to JSONArray().put(json("id" to "find-1","name" to "discover_tools","args" to json("query" to "weather"))))).toString())
            withTimeout(3000) { while(frames.none { it.has("toolResponse") }) delay(5) }
            val response=frames.first { it.has("toolResponse") }.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0)
            assertEquals("find-1",response.getString("id"));assertEquals("discover_tools",response.getString("name"))
            assertEquals("get_weather",response.getJSONObject("response").getJSONArray("tools").getJSONObject(0).getString("name"))
            assertTrue(paths.contains("/api/plugins/beacon/mobile/calls/call/tools"))
            assertEquals("A lookup opens no Hermes work",0,tickets.get())
            assertTrue(events.any { it.optString("type")=="tool_receipt"&&it.optString("tool_name")=="discover_tools"&&it.optString("status")=="running" })
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test(timeout=8000) fun aFunctionTheCallDoesNotOfferIsRefusedWithoutRunningAnything() = runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val started=CompletableDeferred<Pair<WebSocket,WebSocketListener>>()
        val events=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val frames=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val paths=java.util.concurrent.CopyOnWriteArrayList<String>();val tickets=AtomicInteger()
        val client=gatewayClient(paths,tickets)
        val factory=providerFactory(true,onSetup={ socket,listener,_ -> started.complete(socket to listener) },onFrame={ frames+=it })
        val voice=DirectVoice(client,"call","stored",scope,{}, { events+=it }, {},credentials=credentials(),providerSocketFactory=factory)
        try {
            voice.start(); val (socket,listener)=withTimeout(3000) { started.await() }
            withTimeout(3000) { while(events.none { it.optString("state")=="listening" }) delay(5) }
            listener.onMessage(socket,json("toolCall" to json("functionCalls" to JSONArray().put(json("id" to "invented","name" to "delete_everything","args" to json())))).toString())
            withTimeout(3000) { while(frames.none { it.has("toolResponse") }) delay(5) }
            val response=frames.first { it.has("toolResponse") }.getJSONObject("toolResponse").getJSONArray("functionResponses").getJSONObject(0).getJSONObject("response")
            assertEquals("failed",response.getString("status"));assertEquals("tool_unknown",response.getString("detail"))
            assertFalse(response.getBoolean("will_update"))
            assertEquals(0,tickets.get());assertTrue(paths.none { it.contains("/tools") })
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test(timeout=8000) fun aFinalOwnerTranscriptIsNotRelayedToHermesAndTheModelAnswersAloud() = runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val started=CompletableDeferred<Pair<WebSocket,WebSocketListener>>()
        val events=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val audio=java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        val paths=java.util.concurrent.CopyOnWriteArrayList<String>();val posts=java.util.concurrent.CopyOnWriteArrayList<String>();val tickets=AtomicInteger()
        val client=gatewayClient(paths,tickets,posts)
        val factory=providerFactory(true,onSetup={ socket,listener,_ -> started.complete(socket to listener) })
        val voice=DirectVoice(client,"call","stored",scope,{ audio+=it }, { events+=it }, {},credentials=credentials(),providerSocketFactory=factory)
        try {
            voice.start(); val (socket,listener)=withTimeout(3000) { started.await() }
            withTimeout(3000) { while(events.none { it.optString("state")=="listening" }) delay(5) }
            // The greeting turn ends, then the owner speaks and the live model answers in its own voice.
            listener.onMessage(socket,json("serverContent" to json("turnComplete" to true)).toString())
            listener.onMessage(socket,json("serverContent" to json("inputTranscription" to json("text" to "What is two plus three?","finished" to true))).toString())
            listener.onMessage(socket,json("serverContent" to json("outputTranscription" to json("text" to "Five."),"modelTurn" to json("parts" to JSONArray().put(json("inlineData" to json("mimeType" to "audio/pcm;rate=24000","data" to "AAE=")))))).toString())
            listener.onMessage(socket,json("serverContent" to json("generationComplete" to true,"turnComplete" to true)).toString())
            withTimeout(3000) { while(audio.isEmpty()||events.none { it.optString("type")=="turn_complete" }) delay(5) }
            delay(150)
            assertEquals("The model's own answer reaches the speaker",1,audio.size)
            assertTrue("The owner's words and the answer reach the call card",events.any { it.optString("role")=="user"&&it.optString("text")=="What is two plus three?" }&&events.any { it.optString("role")=="assistant"&&it.optString("text")=="Five." })
            assertEquals("No Hermes work or native session is opened",0,tickets.get())
            assertTrue("Nothing is posted to the call's jobs",posts.none { it.contains("/jobs") })
            assertTrue("A normal turn shows no verification warning",events.none { it.optString("type")=="warning" })
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    // The reconnect context read now runs beside its provider socket; a failed read fails that attempt, never admits it.
    @Test(timeout=8000) fun failedReconnectContextReadUsesTheReconnectBudgetWithoutAdmittingItsSocket() = runBlocking {
        val contexts=AtomicInteger();val asrConnections=AtomicInteger();val sockets=AtomicInteger()
        val reconnected=CompletableDeferred<Unit>();val failure=CompletableDeferred<String>()
        val admittedOn=java.util.concurrent.CopyOnWriteArrayList<Int>()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val client=client("stored",contextRead={ if(contexts.incrementAndGet()==2) throw java.io.IOException("Network handover") })
        val factory=providerFactory(true,onSetup={ socket,listener,frame ->
            if(asrConnections.incrementAndGet()==1) listener.onFailure(socket,java.io.IOException("Network handover"),null)
        },onRequest={ sockets.incrementAndGet() })
        val voice=DirectVoice(client,"call","stored",scope,{}, {
            if(it.optString("state")=="listening") { admittedOn+=sockets.get();if(sockets.get()==3) reconnected.complete(Unit) }
        }, { failure.complete(it) },credentials=credentials(),providerSocketFactory=factory)
        try {
            voice.start()
            assertTrue("A failed context read must use the reconnect budget",withTimeoutOrNull(5000) { reconnected.await();true }==true)
            assertFalse("The call must stay alive",failure.isCompleted)
            assertEquals(3,contexts.get())
            assertEquals("Three sockets; the one beside the failed read never sends its setup",3,sockets.get())
            assertEquals(2,asrConnections.get())
            assertFalse("The socket beside the failed context read must never be admitted",2 in admittedOn)
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test(timeout=8000) fun rejectedGrokAndOpenAiHandshakesDoNotRetryAsNetworkFailures() = runBlocking {
        for(provider in listOf("grok","openai")) for(code in listOf(400,401,403)) {
            val connections=AtomicInteger();val failed=CompletableDeferred<String>()
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
            // The context stays pending, so a Grok/OpenAI greeting prefetch cannot open a second socket through this factory mid-assertion.
            val context=java.util.concurrent.CountDownLatch(1)
            val client=client("stored",contextRead={ context.await(5,java.util.concurrent.TimeUnit.SECONDS) })
            val factory=rejectedProviderFactory(connections) { socket,listener ->
                listener.onFailure(socket,java.io.IOException("Upgrade refused"),Response.Builder().request(socket.request()).protocol(Protocol.HTTP_1_1).code(code).message("Rejected").build())
            }
            val voice=DirectVoice(client,"call","stored",scope,{}, {}, { failed.complete(it) },credentials=credentials(provider),providerSocketFactory=factory)
            try {
                voice.start()
                assertEquals("$provider HTTP $code",providerRejectionMessage(provider,if(code==400) "model" else "key"),withTimeout(1000) { failed.await() })
                assertEquals(1,connections.get())
            } finally { voice.close();context.countDown();scope.cancel();client.closeNative() }
        }
    }

    @Test(timeout=8000) fun providerRejectionOnClosedStillReportsTheKeyOrModel() = runBlocking {
        for(provider in listOf("grok","openai")) for(code in listOf(1007,1008)) {
            val connections=AtomicInteger();val failed=CompletableDeferred<String>()
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val context=java.util.concurrent.CountDownLatch(1)
            val client=client("stored",contextRead={ context.await(5,java.util.concurrent.TimeUnit.SECONDS) })
            val reason=if(code==1008) "Invalid API key" else "Unknown model"
            val factory=rejectedProviderFactory(connections) { socket,listener ->
                listener.onClosed(socket,code,reason)
            }
            val voice=DirectVoice(client,"call","stored",scope,{}, {}, { failed.complete(it) },credentials=credentials(provider),providerSocketFactory=factory)
            try {
                voice.start()
                assertEquals(providerRejectionMessage(provider,reason),withTimeout(1000) { failed.await() })
                assertEquals(1,connections.get())
            } finally { voice.close();context.countDown();scope.cancel();client.closeNative() }
        }
    }

    @Test(timeout=10000) fun aNativeBackendRequestDuringAHermesUpdateTellsTheModelToTryAgainLater() = runBlocking {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val events=mutableListOf<JSONObject>()
        val client=BeaconClient(AuthContext("https://voice-fixture.invalid",emptyList(),"owner","default",backend="hermes-dashboard"),null) { builder ->
            builder.addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503).message("Fixture")
                    .body(json("detail" to "Hermes is updating").toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val voice=DirectVoice(client,"call","stored",scope,{}, { events+=it }, {},credentials=credentials())
        val method=DirectVoice::class.java.getDeclaredMethod("tool",JSONObject::class.java,java.lang.Long.TYPE,Continuation::class.java).apply { isAccessible=true }
        try {
            runCatching { suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                method.invoke(voice,json("id" to "updating-native","name" to "hermes_work","args" to json("text" to "Owned fixture")),0L,continuation)
            } }
            // The model hears the real state, data only: nothing ran because Hermes is updating.
            val response=told(voice,"updating-native")!!
            assertEquals("failed",response.getString("status"));assertEquals("hermes_updating",response.getString("detail"))
            assertEquals(false,response.get("ran_on_hermes"));assertFalse(response.getBoolean("will_update"));assertFalse(response.has("message"))
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test(timeout=5000) fun rejectedSetupReportsTheProviderReasonWithoutRetrying() = runBlocking {
        val connections = AtomicInteger()
        val failed = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored")
        val factory = WebSocket.Factory { request, listener ->
            connections.incrementAndGet()
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(text: String): Boolean {
                    listener.onClosing(this, 1008, "API key not valid")
                    return true
                }
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
            }
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            socket
        }
        val voice = DirectVoice(client, "call", "stored", scope, {}, {}, { failed.complete(it) },
            credentials = credentials(), providerSocketFactory = factory)
        try {
            voice.start()
            assertEquals(providerRejectionMessage("gemini", "API key not valid"), withTimeout(3000) { failed.await() })
            assertEquals(1, connections.get())
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    /**
     * One call whose every provider setup is closed with [code] and [reason], or whose handshake is refused with that HTTP code and body: the line
     * it ends with, and how many provider sockets it opened. [later] is the reason from the second try on.
     */
    private suspend fun refusedCall(code: Int, reason: String, waitMs: Long, later: String = reason,
                                    chosen: VoiceSessionCredentials = credentials(), onModel: (String) -> Unit = {},
                                    onVoice: (String) -> Unit = {}, onRequest: (Request) -> Unit = {},
                                    onEvent: (JSONObject) -> Unit = {}): Pair<String?, Int> {
        val connections = AtomicInteger()
        val failed = CompletableDeferred<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("stored")
        val factory = WebSocket.Factory { request, listener ->
            onRequest(request)
            val words = if (connections.incrementAndGet() == 1) reason else later
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(text: String): Boolean {
                    JSONObject(text).optJSONObject("setup")?.let { setup ->
                        onModel(setup.getString("model"))
                        onVoice(setup.optJSONObject("generationConfig")?.optJSONObject("speechConfig")?.optJSONObject("voiceConfig")
                            ?.optJSONObject("prebuiltVoiceConfig")?.optString("voiceName").orEmpty())
                        listener.onClosing(this, code, words)
                    }
                    return true
                }
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
            }
            val answer = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
            if (code < 1000) listener.onFailure(socket, java.io.IOException("Upgrade refused"), answer.code(code).body(words.toResponseBody()).build())
            else listener.onOpen(socket, answer.code(101).build())
            socket
        }
        val grant = json("voice_token" to "fixture-ephemeral-token")
        val spec = CallSpec(client, CompletableDeferred(grant), credentials = chosen.withGrant(grant))
        val voice = DirectVoice(client, "call", "stored", scope, {}, onEvent, { failed.complete(it) },
            credentials = requireNotNull(spec.credentials), providerSocketFactory = factory, admission = spec.admission)
        try {
            voice.start()
            return withTimeoutOrNull(waitMs) { failed.await() } to connections.get()
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    @Test(timeout = 8_000) fun anAutomaticModelRefusalTriesTheNextChoiceOnce() = runBlocking {
        val store = dev.hermes.android.data.VoiceKeyStore(linkedMapOf(), { value, _ -> value }, { value, _ -> value })
        val key = "fixture-key-for-refusal"
        val identity = dev.hermes.android.ui.voiceCatalogIdentity(key)
        val available = listOf("models/gemini-5-live", "models/gemini-4-live", "models/gemini-3-live")
        val cache = dev.hermes.android.ui.VoiceCatalogCache
        store.saveKey("gemini", key)
        store.writeCatalog("gemini", identity, dev.hermes.android.ui.VoiceCatalog(available, readAt = 123L))
        val active = requireNotNull(store.session("default"))
        val tried = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            val (message, attempts) = refusedCall(1008, "This model is not supported for bidiGenerateContent", 5_000,
                chosen = active, onModel = { tried += it })
            assertNotNull(message)
            assertEquals(2, attempts)
            assertEquals(available.take(2), tried)
            assertEquals(available.last(), store.session("default")?.model)
        } finally { cache.clear("gemini") }
    }

    @Test(timeout = 8_000) fun hermesGrantRetainsTheAutomaticChoiceThroughTheCallSpec() = runBlocking {
        val cache = dev.hermes.android.ui.VoiceCatalogCache
        val fixture = client("stored")
        val scope = fixture.scope
        val identity = scope.session("").key
        fixture.closeNative()
        val available = listOf("models/gemini-5-live", "models/gemini-4-live")
        val store = dev.hermes.android.data.VoiceKeyStore(linkedMapOf(), { value, _ -> value }, { value, _ -> value })
        store.writeCatalog("gemini", identity, dev.hermes.android.ui.VoiceCatalog(available, listOf("Puck"), readAt = 1L))
        val chosen = store.callSession("default", scope = scope)
        val tried = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            assertEquals(2, refusedCall(1008, "This model is not supported for bidiGenerateContent", 5_000, chosen = chosen,
                onModel = { tried += it }).second)
            assertEquals(available, tried)
        } finally { cache.clear("gemini") }
    }

    @Test(timeout = 8_000) fun providerVoiceRefusalRetriesTheFirstOfferedVoiceExactlyOnce() = runBlocking {
        val chosen = credentials().copy(voice = "nobody-voice", fallbackVoice = "Achernar")
        val tried = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            assertEquals(2, refusedCall(1007, "No matching speaker voice found for name: nobody-voice and language: ", 5_000,
                chosen = chosen, onVoice = { tried += it }).second)
            assertEquals(listOf("nobody-voice", "Achernar"), tried)
        } finally { dev.hermes.android.ui.VoiceCatalogCache.clear("gemini") }
    }

    @Test(timeout = 8_000) fun grokSocket404RetriesOneOtherModel() = runBlocking {
        val key = "fixture-grok-refusal-key"
        val cache = dev.hermes.android.ui.VoiceCatalogCache
        val models = listOf("grok-voice-5", "grok-voice-4")
        cache.refresh("grok", key) { _, _ -> dev.hermes.android.ui.VoiceCatalog(models, listOf("ara")) }
        val chosen = credentials("grok").copy(apiKey = key, model = models.first(), automaticModel = true)
        val tried = java.util.concurrent.CopyOnWriteArrayList<String>()
        try {
            assertEquals(2, refusedCall(404, "", 5_000, chosen = chosen,
                onRequest = { tried += it.url.queryParameter("model").orEmpty() }).second)
            assertEquals(models, tried)
        } finally { cache.clear("grok") }
    }

    @Test(timeout = 8_000) fun automaticHandshake404TriesTheNextModelForGeminiAndOpenAi() = runBlocking {
        val cache = dev.hermes.android.ui.VoiceCatalogCache
        for ((provider, models) in listOf("gemini" to listOf("models/gemini-5-live", "models/gemini-4-live"),
            "openai" to listOf("gpt-realtime-5", "gpt-realtime-4"))) {
            val key = "fixture-refusal-key-$provider"
            cache.refresh(provider, key) { _, _ -> dev.hermes.android.ui.VoiceCatalog(models, listOf("Puck")) }
            val chosen = credentials(provider).copy(apiKey = key, model = models.first(), automaticModel = true)
            try {
                assertEquals(provider, 2, refusedCall(404, "", 5_000, chosen = chosen).second)
                assertEquals(provider, 1, refusedCall(404, "", 5_000, chosen = chosen.copy(automaticModel = false)).second)
            } finally { cache.clear(provider) }
        }
    }

    /**
     * Backlog 81 (CHAT-121 follow-up 11): Gemini refused every call on the demo for money (close 1011 "Your prepayment credits are depleted",
     * from 16 Nov), and the call took it for a passing fault: about six setups in 12 s, then a line about the connection. A refusal for money
     * never heals by retrying: one setup, and the call ends at once with one plain line.
     */
    @Test(timeout = 8000) fun aCallTheProviderRefusesForMoneyEndsAtOnceWithItsOwnLine() = runBlocking {
        val (line, sockets) = refusedCall(1011, "Your prepayment credits are depleted. Please go to AI Studio at https://ai.studio/projects to manage your project and billing.", 3000)
        assertEquals("Your Gemini credits ran out.", line)
        assertEquals("One setup, never sent again", 1, sockets)
    }

    /** Row 222: a used-up limit does not heal within a call's few tries either: one setup, and the line that names it. */
    @Test(timeout = 8000) fun aCallTheProviderRefusesForItsLimitEndsAtOnceWithItsOwnLine() = runBlocking {
        val (line, sockets) = refusedCall(1011, "You exceeded your current quota, please check your plan and billing details.", 3000)
        assertEquals("Gemini's voice limit is used up for now.", line)
        assertEquals("One setup, never sent again", 1, sockets)
    }

    /** Row 222: a refused handshake (HTTP 429) ends the call only when its body says the quota or the money is used up, and the body is never logged. */
    @Test(timeout = 15000) fun aRefusedHandshakeThatNamesAUsedUpQuotaEndsTheCallAtOnce() = runBlocking {
        val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val quota = """{"error":{"code":429,"message":"Quota exceeded for metric 'Synthetic sessions'.","status":"RESOURCE_EXHAUSTED"}}"""
        assertEquals("Gemini's voice limit is used up for now." to 1, refusedCall(429, quota, 3000) { events += it })
        assertTrue("The refusal is recorded", events.any { it.optString("stage") == "provider_error" })
        assertTrue("Its body is not", events.none { "Synthetic sessions" in it.toString() })
        assertEquals("A used-up quota that mentions billing is the limit, not the money", "Gemini's voice limit is used up for now." to 1,
            refusedCall(429, "You exceeded your current quota, please check your plan and billing details.", 3000))
    }

    /** Row 222: a plain "slow down" passes, so the call tries again as before. */
    @Test(timeout = 15000) fun aRefusedHandshakeThatOnlySaysSlowDownIsTriedAgain() = runBlocking {
        val (line, sockets) = refusedCall(429, "Too many requests. Please slow down.", 4000)
        assertTrue("Tried again: $sockets", sockets >= 2)
        assertNull("Still trying", line)
    }

    /** Row 222: a refusal that says nothing at all is no used-up limit either. */
    @Test(timeout = 15000) fun aRefusedHandshakeWithAnEmptyBodyIsTriedAgain() = runBlocking {
        val (line, sockets) = refusedCall(429, "", 4000)
        assertTrue("Tried again: $sockets", sockets >= 2)
        assertNull("Still trying", line)
    }

    /** Row 222: "exhausted" alone, with or without Google's "check quota" hint, is tried again; only when every try ended with it does the call name the limit, with its own fix. */
    @Test(timeout = 60000) fun aBareExhaustedIsTriedAgainAndNamesTheLimitOnlyWhenEveryTryEndedWithIt() = runBlocking {
        val limit = "Gemini's voice limit is used up for now."
        val (line, sockets) = refusedCall(1011, "Resource has been exhausted (e.g. check quota).", 20000)
        assertTrue("Tried again: $sockets", sockets in 2..6)
        assertEquals(limit, line)
        assertEquals(CallFailureAction.VoiceSettings, callFailureAction(line.orEmpty()))
        val (mixed, _) = refusedCall(1011, "Internal error encountered.", 20000, later = "RESOURCE_EXHAUSTED")
        assertNotNull("The call ended", mixed)
        assertNotEquals(limit, mixed)
    }

    /** voice-4: the model answers under the name of the profile that is called; without one it uses the app's own. */
    @Test(timeout = 8000) fun theCallIsSetUpUnderTheCalledProfilesOwnName() = runBlocking {
        suspend fun setupFor(assistant: String): String {
            val setup = CompletableDeferred<String>()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val client = client("stored")
            val factory = WebSocket.Factory { request, listener ->
                val socket = object : WebSocket {
                    override fun request() = request
                    override fun queueSize() = 0L
                    override fun send(text: String): Boolean { if (JSONObject(text).has("setup")) setup.complete(text); return true }
                    override fun send(bytes: ByteString) = false
                    override fun close(code: Int, reason: String?) = true
                    override fun cancel() = Unit
                }
                listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
                socket
            }
            val voice = DirectVoice(client, "call", "stored", scope, {}, {}, {}, credentials = credentials(), providerSocketFactory = factory, assistantName = assistant)
            try { voice.start(); return withTimeout(3000) { setup.await() } } finally { voice.close(); scope.cancel(); client.closeNative() }
        }
        assertTrue(setupFor("Vega").contains("out loud, as Vega,"))
        assertTrue(setupFor("").contains("out loud, as ${dev.hermes.android.data.currentAssistantName},"))
    }

    /** A passing fault keeps its short retry, and the retry is bounded: the call ends after a few tries, never with the money line. */
    @Test(timeout = 30000) fun aPassingProviderFaultIsTriedAgainABoundedNumberOfTimes() = runBlocking {
        val (line, sockets) = refusedCall(1011, "Internal error encountered.", 20000)
        assertTrue("Tried again: $sockets", sockets in 2..6)
        assertNotEquals("Your Gemini credits ran out.", line)
    }

    /** Row 222: the providers' own texts and codes. Only a used-up limit or money ends the call at once; anything else is tried again. */
    @Test fun onlyAUsedUpLimitOrMoneyEndsACallAtOnce() {
        for (limit in listOf("You exceeded your current quota, please check your plan and billing details.", "Quota exceeded for metric 'Synthetic sessions'.", "Usage limit reached",
            "quota_exceeded", "organization_spend_limit_exceeded", "project_spend_limit_exceeded", "api_key_spend_limit_exceeded", "organization_usage_limit_exceeded"))
            assertEquals(limit, PROVIDER_LIMIT_REFUSAL, providerRefusal(limit))
        for (money in listOf("Your prepayment credits are depleted. Please go to AI Studio at https://ai.studio/projects to manage your project and billing.",
            "Billing account is disabled", "Insufficient credits", "credit_balance_exhausted"))
            assertEquals(money, PROVIDER_MONEY_REFUSAL, providerRefusal(money))
        for (passing in listOf("Resource has been exhausted (e.g. check quota).", "RESOURCE_EXHAUSTED", "Rate limit reached for requests", "rate_limit_exceeded", "slow_down", "Too many requests",
            "Internal error encountered.", "The service is currently unavailable.", "Deadline expired before operation could complete.",
            "The session has exceeded its maximum duration limit", "Session closed due to client inactivity", "API key not valid", ""))
            assertNull(passing, providerRefusal(passing))
        assertEquals("Your Gemini credits ran out.", providerRejectionMessage("gemini", PROVIDER_MONEY_REFUSAL))
        assertEquals("Your Grok credits ran out.", providerRejectionMessage("grok", PROVIDER_MONEY_REFUSAL))
        assertEquals("Your OpenAI credits ran out.", providerRejectionMessage("openai", PROVIDER_MONEY_REFUSAL))
        assertEquals("Grok's voice limit is used up for now.", providerRejectionMessage("grok", PROVIDER_LIMIT_REFUSAL))
        assertEquals("OpenAI's voice limit is used up for now.", providerRejectionMessage("openai", PROVIDER_LIMIT_REFUSAL))
    }

    @Test fun everyLineForARefusalIsInEveryLanguage() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { java.io.File(it) }.firstOrNull { java.io.File(it, "src/main/assets/native-locales.json").isFile }) { "Run from the Android project" }
        val catalog = JSONObject(java.io.File(app, "src/main/assets/native-locales.json").readText())
        for ((provider, name) in mapOf("gemini" to "Gemini", "grok" to "Grok", "openai" to "OpenAI")) for (reason in listOf(PROVIDER_MONEY_REFUSAL, PROVIDER_LIMIT_REFUSAL, "key", "model", "")) {
            val line = providerRejectionMessage(provider, reason)
            for (language in catalog.keys()) {
                val translated = catalog.getJSONObject(language).optString(dev.hermes.android.ui.normalized(line))
                assertTrue("$language: $line", translated.contains(name) && (language == "en" || translated != line))
            }
        }
    }

    @Test fun directVoiceAcceptsOpenAiAsASelectedProvider() {
        val client=BeaconClient(AuthContext("https://voice-fixture.invalid",emptyList(),"owner","default",backend="hermes-dashboard"),null)
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val voice=DirectVoice(client,"call","stored",scope,{}, {}, {},credentials=credentials("openai"))
        try {
            assertEquals("openai",DirectVoice::class.java.getDeclaredField("provider").apply { isAccessible=true }.get(voice))
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test(timeout=15000) fun normalVoiceWorkUsesTheSameNativeChatAndCannotReplayAcrossProfiles()=runBlocking {
        for(profile in listOf("default","research")) {
            val prompts=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
            val paths=java.util.concurrent.CopyOnWriteArrayList<String>()
            val factory=WebSocket.Factory { request,listener ->
                val socket=object:WebSocket {
                    override fun request()=request
                    override fun queueSize()=0L
                    override fun send(bytes:ByteString)=false
                    override fun close(code:Int,reason:String?)=true
                    override fun cancel()=Unit
                    override fun send(text:String):Boolean {
                        val frame=JSONObject(text);val method=frame.optString("method")
                        val result=when(method) {
                            "session.active_list" -> json("sessions" to JSONArray().put(json("id" to "runtime","session_key" to "stored","status" to "idle")))
                            "prompt.submit" -> { prompts.add(frame.getJSONObject("params"));json("status" to "streaming","user_row_id" to 7) }
                            else -> json("session_id" to "runtime","stored_session_id" to "stored","info" to json("lazy" to false),"messages" to JSONArray())
                        }
                        if(frame.has("id")) listener.onMessage(this,json("jsonrpc" to "2.0","id" to frame.get("id"),"result" to result).toString())
                        return true
                    }
                }
                listener.onOpen(socket,Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
                listener.onMessage(socket,json("jsonrpc" to "2.0","method" to "event","params" to json("type" to "gateway.ready","payload" to json())).toString())
                socket
            }
            val client=BeaconClient(AuthContext("https://voice-fixture.invalid",emptyList(),"owner",profile,backend="hermes-dashboard"),null,factory) { builder ->
                builder.addInterceptor { chain ->
                    paths.add(chain.request().url.encodedPath)
                    val path=chain.request().url.encodedPath
                    val value=if(path=="/api/plugins/beacon/mobile/gateway-ticket") json("detail" to "Not Found") else if(path.endsWith("/work")) json("job_id" to "native-job","continuation" to true,"submit" to true) else if(path.endsWith("/jobs")) json("job_id" to "native-job") else if(path.endsWith("/calls/call")) json("jobs" to JSONArray()) else json("ticket" to "fixture-ticket")
                    Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if(path=="/api/plugins/beacon/mobile/gateway-ticket") 404 else 200).message("Fixture")
                        .body(value.toString().toResponseBody("application/json".toMediaType())).build()
                }
            }
            val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
            val voice=DirectVoice(client,"call","stored",scope,{}, {}, {},credentials=credentials())
            val tool=DirectVoice::class.java.getDeclaredMethod("tool",JSONObject::class.java,java.lang.Long.TYPE,Continuation::class.java).apply { isAccessible=true }
            suspend fun call(id:String,name:String,args:JSONObject) {
                suspendCoroutineUninterceptedOrReturn<Unit> { continuation -> tool.invoke(voice,json("id" to id,"name" to name,"args" to args),0L,continuation) }
            }
            try {
                call("question","hermes_work",json("text" to "Use this profile's configured tools and memory"))
                call("question","hermes_work",json("text" to "Use this profile's configured tools and memory"))
                assertEquals(1,prompts.size)
                assertEquals(profile,prompts.single().getString("profile"))
                assertEquals("runtime",prompts.single().getString("session_id"))
                assertEquals("voice-live",prompts.single().getString("surface"))
                assertEquals("Use this profile's configured tools and memory",prompts.single().getString("text"))
                call("different-chat","hermes_work",json("text" to "Fixture","separate" to true))
                assertEquals("Extra arguments never reach a second chat",1,prompts.size)
                call("lookup","discover_tools",json("query" to "mail"))
                assertEquals("A lookup submits no prompt",1,prompts.size)
                assertTrue("Tools are found through the call's own gateway",paths.contains("/api/plugins/beacon/mobile/calls/call/tools"))
                assertFalse(paths.any { it.endsWith("/memory")||it.endsWith("/search") })
            } finally { voice.close();scope.cancel();client.closeNative() }
        }
    }

    @Test(timeout=25000) fun delegatedReadinessTimeoutReturnsNotSentWithoutCancellingTheCall() = runBlocking {
        val submitted=AtomicInteger()
        val factory=WebSocket.Factory { request,listener ->
            val socket=object:WebSocket {
                override fun request()=request
                override fun queueSize()=0L
                override fun send(bytes:ByteString)=false
                override fun close(code:Int,reason:String?)=true
                override fun cancel()=Unit
                override fun send(text:String):Boolean {
                    val input=JSONObject(text);val method=input.getString("method")
                    if(method=="prompt.submit") submitted.incrementAndGet()
                    val result=if(method=="session.active_list") json("sessions" to JSONArray().put(json("id" to "runtime","session_key" to "stored","status" to "starting")))
                    else json("session_id" to "runtime","stored_session_id" to "stored","info" to json("lazy" to true),"messages" to JSONArray())
                    listener.onMessage(this,json("jsonrpc" to "2.0","id" to input.getString("id"),"result" to result).toString())
                    return true
                }
            }
            listener.onOpen(socket,Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            socket
        }
        val client=BeaconClient(AuthContext("https://voice-fixture.invalid",emptyList(),"owner","default",backend="hermes-dashboard"),null,factory) { builder ->
            builder.addInterceptor { chain ->
                val missing=chain.request().url.encodedPath=="/api/plugins/beacon/mobile/gateway-ticket"
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if(missing) 404 else 200).message("Fixture")
                    .body((if(missing) json("detail" to "Not Found") else json("ticket" to "fixture-ticket")).toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val voice=DirectVoice(client,"call","stored",scope,{}, {}, {},credentials=credentials())
        try {
            val method=DirectVoice::class.java.getDeclaredMethod("tool",JSONObject::class.java,java.lang.Long.TYPE,Continuation::class.java).apply { isAccessible=true }
            val result=runCatching { suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                method.invoke(voice,json("id" to "work-timeout","name" to "hermes_work","args" to json("text" to "Owned synthetic task")),0L,continuation)
            } }
            assertTrue("The caller must receive a terminal result: ${result.exceptionOrNull()}",result.isSuccess)
            assertTrue(currentCoroutineContext().isActive)
            assertEquals(0,submitted.get())
            val response=told(voice,"work-timeout")!!
            assertEquals("Nothing was sent, so it is a failure, not an unknown outcome","failed",response.getString("status"))
            assertEquals(false,response.get("ran_on_hermes"))
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test(timeout=60000) fun phoneKeyReconnectsShareOneInitialConnectionDeadlineWithoutTokenFetches() = runBlocking {
        val connections=AtomicInteger()
        val failed=CompletableDeferred<String>()
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val client=client("stored")
        val voice=DirectVoice(client,"call","stored",scope,{}, {}, { failed.complete(it) },credentials=credentials(),providerSocketFactory=providerFactory(false) { connections.incrementAndGet() })
        val start=System.nanoTime()
        try {
            voice.start()
            val message=withTimeout(40000) { failed.await() }
            val elapsed=(System.nanoTime()-start)/1_000_000
            assertEquals("A provider that never answers setup is named as the failed stage",CALL_VOICE_NO_ANSWER,message)
            assertTrue("Elapsed $elapsed ms",elapsed in 31000..37000)
            assertTrue(connections.get() in 1..3)
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test fun providerSocketOpensWhileTheScopedContextIsPendingAndAdmissionWaitsForIt() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val contexts=AtomicInteger();val nativeTickets=AtomicInteger();val connections=AtomicInteger()
        val release=java.util.concurrent.CountDownLatch(1)
        val events=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val client = client("stored",contextRead={ contexts.incrementAndGet();release.await(3,java.util.concurrent.TimeUnit.SECONDS) },nativeAdmission={nativeTickets.incrementAndGet()})
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events+=it }, {},credentials=credentials(),providerSocketFactory=providerFactory(true) { connections.incrementAndGet() })
        try {
            voice.start()
            assertEquals("The provider socket must not wait for the Hermes context", true,withTimeoutOrNull(2000) { while(connections.get()==0) delay(5);true })
            delay(150)
            assertEquals("The context read is still pending",1,contexts.get())
            assertFalse("Owner audio waits for the scoped context",voice.pcm(ByteArray(640)) { true })
            assertTrue("Admission waits for the scoped context",events.none { it.optString("state") in setOf("listening","thinking") })
            release.countDown()
            assertEquals(true,withTimeoutOrNull(3000) { while(events.none { it.optString("state")=="listening" }) delay(5);true })
            assertTrue("Owner audio flows once admitted",voice.pcm(ByteArray(640)) { true })
            assertEquals("One scoped context read",1,contexts.get())
            delay(100);assertEquals("Direct voice must not open a native events socket without delegated jobs",0,nativeTickets.get())
        } finally { release.countDown(); voice.close(); scope.cancel(); client.closeNative() }
    }

    // With the socket in parallel a mismatched scope may open the phone-key socket, but it is never admitted.
    @Test fun mismatchedConversationNeverAdmitsTheProviderOrTheMicrophone() = runBlocking {
        val connections = AtomicInteger()
        val failed = CompletableDeferred<String>()
        val events=java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client = client("someone-else")
        val voice = DirectVoice(client, "call", "stored", scope, {}, { events+=it }, { failed.complete(it) },credentials=credentials(),providerSocketFactory=providerFactory(true) { connections.incrementAndGet() })
        try {
            voice.start()
            assertEquals(CALL_HERMES_NO_ANSWER,withTimeout(3000) { failed.await() })
            assertTrue(connections.get() <= 1)
            assertTrue(events.none { it.optString("state") in setOf("listening","thinking") })
            assertTrue(events.none { it.optString("stage")=="provider_ready" })
            assertFalse(voice.pcm(ByteArray(640)) { true })
        } finally { voice.close(); scope.cancel(); client.closeNative() }
    }

    @Test fun reconnectContextRefreshRevalidatesScopeAndNeverAdmitsStaleFallback() = runBlocking {
        val reads=AtomicInteger()
        val client=BeaconClient(AuthContext("https://voice-fixture.invalid",emptyList(),"owner","default",backend="hermes-dashboard"),null) { builder ->
            builder.addInterceptor { chain ->
                val read=reads.incrementAndGet()
                val body=json("profile" to if(read==3) "other" else "default","selected_session_id" to "stored","system_instruction" to "Fresh revision $read")
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val voice=DirectVoice(client,"call","stored",scope,{}, {}, {},credentials=credentials())
        val method=DirectVoice::class.java.getDeclaredMethod("refreshContext",java.lang.Long.TYPE,java.lang.Boolean.TYPE,Continuation::class.java).apply { isAccessible=true }
        suspend fun refresh()=suspendCoroutineUninterceptedOrReturn<Unit> { continuation -> method.invoke(voice,3000L,false,continuation) }
        val context=DirectVoice::class.java.getDeclaredField("context").apply { isAccessible=true }
        val ready=DirectVoice::class.java.getDeclaredField("contextReady").apply { isAccessible=true }
        try {
            refresh();assertEquals("Fresh revision 1",(context.get(voice) as JSONObject).getString("system_instruction"))
            refresh();assertEquals("Fresh revision 2",(context.get(voice) as JSONObject).getString("system_instruction"));assertEquals(true,ready.get(voice))
            assertTrue(runCatching { refresh() }.isFailure);assertEquals(false,ready.get(voice))
            assertEquals("Fresh revision 2",(context.get(voice) as JSONObject).getString("system_instruction"));assertEquals(3,reads.get())
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test fun expiredCallbackConsentHasOnlyOneOutcomeWithItsOriginalNoticeHeld() = runTest {
        callbackWithNoticeHeld(approved = false)
    }

    @Test fun approvedCallbackStartsItsRequestWithTheOriginalNoticeInvalidated() = runTest {
        callbackWithNoticeHeld(approved = true)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun kotlinx.coroutines.test.TestScope.callbackWithNoticeHeld(approved: Boolean) {
        val originalNotice = CALL_NOTICE_MS
        val replies = mutableListOf<JSONObject>()
        var held: (() -> Unit)? = null
        var requestStarted = false
        var noticeClock = 0L
        val link = CallLinkState(clock = { noticeClock }, send = { results, _ -> replies += results.map { it.result } },
            later = { ms, action ->
                if (ms == originalNotice) {
                    if (held == null) held = action
                    // The overdue timer gets the first opportunity as the new notice is armed.
                    else held?.invoke()
                }
            })
        val client = BeaconClient(AuthContext("https://callback-held.example", emptyList(), "owner", "default",
            backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                assertEquals("/api/plugins/beacon/mobile/calls/call/callback", chain.request().url.encodedPath)
                requestStarted = true
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(json("status" to "subscribed").toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val voice = DirectVoice(client, "call", "stored", backgroundScope, {}, {}, {}, credentials = credentials())
        fun field(name: String) = DirectVoice::class.java.getDeclaredField(name).apply { isAccessible = true }.get(voice)
        DirectVoice::class.java.getDeclaredField("link").apply { isAccessible = true }.set(voice, link)
        (field("callBackAskedAt") as java.util.concurrent.atomic.AtomicLong).set(0)
        val words = field("ownerWords") as java.util.concurrent.atomic.AtomicLong
        val tool = DirectVoice::class.java.getDeclaredMethod("tool", JSONObject::class.java, java.lang.Long.TYPE,
            Continuation::class.java).apply { isAccessible = true }
        try {
            val callback = launch {
                suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                    tool.invoke(voice, json("id" to "callback", "name" to "hermes_callback", "args" to json("scope" to "latest")),
                        0L, continuation)
                }
            }
            runCurrent()
            assertNotNull("The original notice has been scheduled", held)
            assertTrue("The callback is waiting for the owner's answer", callback.isActive)
            assertTrue(replies.isEmpty())
            noticeClock = originalNotice
            if (approved) words.incrementAndGet()
            advanceTimeBy(OWNER_WORDS_GRACE_MS + 1)
            callback.join()
            held?.invoke()
            assertEquals(approved, requestStarted)
            assertEquals(listOf(if (approved) "subscribed" else "failed"), replies.map { it.getString("status") })
            if (!approved) assertEquals("owner_has_not_answered", replies.single().getString("detail"))
        } finally { voice.close(); client.closeNative() }
    }

    @Test fun callbackControlUsesTheBoundCallAndNeverReplaysAPost()=runBlocking {
        val posts=AtomicInteger();var httpStatus=200
        val client=BeaconClient(AuthContext("https://voice-fixture.invalid",emptyList(),"owner","default",backend="hermes-dashboard"),null) { builder ->
            builder.addInterceptor { chain ->
                assertEquals("/api/plugins/beacon/mobile/calls/call/callback",chain.request().url.encodedPath)
                val buffer=okio.Buffer();chain.request().body!!.writeTo(buffer)
                assertEquals("latest",JSONObject(buffer.readUtf8()).getString("scope"));posts.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(httpStatus).message("Fixture")
                    .body((if(httpStatus==200) json("subscribed" to true,"job_ids" to JSONArray().put("owned-job")) else json("detail" to "Synthetic unconfirmed receipt")).toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.Default)
        val voice=DirectVoice(client,"call","stored",scope,{}, {}, {},credentials=credentials())
        val tool=DirectVoice::class.java.getDeclaredMethod("tool",JSONObject::class.java,java.lang.Long.TYPE,Continuation::class.java).apply { isAccessible=true }
        suspend fun invoke(id:String,selection:String="latest")=suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
            tool.invoke(voice,json("id" to id,"name" to "hermes_callback","args" to json("scope" to selection)),0L,continuation)
        }
        @Suppress("UNCHECKED_CAST")
        val receipts=DirectVoice::class.java.getDeclaredField("toolReceipts").apply { isAccessible=true }.get(voice) as MutableMap<String,JSONObject>
        receipts["work"]=json("function_name" to "hermes_work","job_id" to "owned-job")
        // The owner said yes after the model's question (device round 1: only then may the call back go on).
        val askedAt=DirectVoice::class.java.getDeclaredField("callBackAskedAt").apply { isAccessible=true }.get(voice) as java.util.concurrent.atomic.AtomicLong
        val words=DirectVoice::class.java.getDeclaredField("ownerWords").apply { isAccessible=true }.get(voice) as java.util.concurrent.atomic.AtomicLong
        fun answered() { askedAt.set(words.get());words.incrementAndGet() }
        answered()
        try {
            invoke("callback");invoke("callback")
            assertEquals(1,posts.get());assertTrue(receipts.getValue("callback").getBoolean("subscribed"))
            invoke("foreign-scope","foreign")
            assertEquals(1,posts.get());assertEquals("invalid_arguments",told(voice,"foreign-scope")!!.getString("detail"))
            // One answer turns the call back on once (REVIEW-E3 finding 1): the next turn-on comes after another answer.
            answered();httpStatus=503;invoke("unknown");invoke("unknown")
            assertEquals("One answer from Hermes is one request, never replayed",2,posts.get())
            assertEquals("failed",told(voice,"unknown")!!.getString("status"));assertEquals("http_503",told(voice,"unknown")!!.getString("detail"))
        } finally { voice.close();scope.cancel();client.closeNative() }
    }

    @Test fun aCancelledHandoverDoesNotKeepTheChatStreamOpen() = runTest {
        val client = client("stored")
        val voice = DirectVoice(client, "call", "stored", backgroundScope, {}, {}, {}, credentials = credentials())
        val link = DirectVoice::class.java.getDeclaredField("link").apply { isAccessible = true }.get(voice) as CallLinkState
        @Suppress("UNCHECKED_CAST")
        val receipts = DirectVoice::class.java.getDeclaredField("toolReceipts").apply { isAccessible = true }.get(voice) as MutableMap<String, JSONObject>
        val open = DirectVoice::class.java.getDeclaredMethod("workOpen").apply { isAccessible = true }
        try {
            link.open("work", "hermes_work", "request", hermes = true, retrySafe = true)
            receipts["work"] = json("function_name" to "hermes_work")
            assertEquals(true, open.invoke(voice))
            link.cancelled("work")
            assertEquals(false, open.invoke(voice))
            link.state("work", "needs_approval", "needs_input")
            assertEquals(true, open.invoke(voice))
        } finally { voice.close(); client.closeNative() }
    }

    @Test fun twoOutagesWithEofAndResetNeverSpendTheProviderBudget() = runTest {
        val client = client("stored")
        val brief = json("profile" to "default", "selected_session_id" to "stored")
        val failures = mutableListOf<String>()
        val setups = mutableListOf<Pair<WebSocket, WebSocketListener>>()
        val healthy = providerFactory(true, onSetup = { ws, listener, _ -> setups += ws to listener })
        var offline = false
        var failedDials = 0
        val dead = rejectedProviderFactory(AtomicInteger()) { ws, listener ->
            if (failedDials++ % 2 == 0) listener.onFailure(ws, java.io.EOFException(), null)
            else listener.onFailure(ws, java.net.SocketException("Synthetic reset"), null)
        }
        val voice = DirectVoice(client, "call", "stored", backgroundScope, {}, {}, { failures += it }, credentials = credentials(),
            clock = { currentTime }, prefetched = brief, earlyContext = CompletableDeferred(brief), greetOnConnect = false,
            providerSocketFactory = WebSocket.Factory { request, listener -> (if (offline) dead else healthy).newWebSocket(request, listener) })
        voice.reconnectContextForTest = { null }
        try {
            voice.start(); runCurrent()
            repeat(2) { index ->
                val (ws, listener) = setups.last()
                offline = true
                listener.onFailure(ws, java.io.EOFException(), null)
                advanceTimeBy(40_000); runCurrent()
                assertEquals(index + 1, setups.size)
                assertTrue("EOFs during outage ${index + 1} cannot exhaust provider attempts", failures.isEmpty())
                offline = false
                voice.networkChanged()
                runCurrent()
                assertEquals(index + 2, setups.size)
            }
            assertTrue(failedDials > 5)
        } finally { voice.close(); client.closeNative() }
    }

    @Test fun aTwentySecondDialOutageResumesTheSameCall() = interruptedNetwork(20_000)
    @Test fun aSeventySecondDialOutageDropsOnce() = interruptedNetwork(70_000)
    @Test fun aTwentySecondOutageWithTheContextFailingFirstResumesTheSameCall() = interruptedNetwork(20_000, tokenOutage = true, contextFirst = true)
    @Test fun aTwentySecondOutageWithTheSocketFailingFirstResumesTheSameCall() = interruptedNetwork(20_000, tokenOutage = true)
    @Test fun aSeventySecondTokenAndContextOutageDropsOnce() = interruptedNetwork(70_000, tokenOutage = true, contextFirst = true)
    @Test fun fiveProviderClosesStillDropTheCall() = interruptedNetwork(20_000, providerCloses = true)
    @Test fun hangingUpDuringTheDialPauseStopsTheCall() = interruptedNetwork(20_000, hangUp = true)

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun interruptedNetwork(outage: Long, providerCloses: Boolean = false, hangUp: Boolean = false, tokenOutage: Boolean = false, contextFirst: Boolean = false) = runTest {
        var back = true
        var grantAttempts = 0
        var contextFailures = 0
        val grant = json("call_id" to "call", "conversation_id" to "stored", "voice_token" to "fixture-token")
        val client = client("stored")
        val failures = mutableListOf<String>()
        val setups = mutableListOf<JSONObject>()
        val states = mutableListOf<String>()
        val brief = json("profile" to "default", "selected_session_id" to "stored")
        var first: Pair<WebSocket, WebSocketListener>? = null
        var attempts = 0
        val healthy = providerFactory(true, onSetup = { ws, listener, frame ->
            setups += frame.getJSONObject("setup")
            if (first == null) first = ws to listener
        })
        val offline = rejectedProviderFactory(AtomicInteger()) { ws, listener ->
            if (providerCloses) listener.onClosing(ws, 1011, "Synthetic provider error")
            else if (!contextFirst) listener.onFailure(ws, java.net.ConnectException("Synthetic network unavailable"), null)
        }
        val voice = DirectVoice(client, "call", "stored", backgroundScope, {}, {
            if (it.optString("type") == "state") states += it.getString("state")
        }, { failures += it }, credentials = credentials().let { if (tokenOutage) it.copy(apiKey = "") else it }, clock = { currentTime },
            admission = if (tokenOutage) CompletableDeferred(grant) else null,
            refreshGrant = if (tokenOutage) ({ if (!back && ++grantAttempts > 1) throw java.net.ConnectException("Synthetic grant outage"); grant }) else null,
            earlyContext = CompletableDeferred(brief), prefetched = brief, greetOnConnect = false,
            providerSocketFactory = WebSocket.Factory { request, listener ->
                attempts++
                (if (back) healthy else offline).newWebSocket(request, listener)
            })
        voice.reconnectContextForTest = {
            if (back || !tokenOutage) null else java.net.ConnectException("Synthetic Hermes outage").also { contextFailures++ }
        }
        try {
            voice.start(); runCurrent()
            assertEquals(listOf("listening"), states)
            val (ws, listener) = checkNotNull(first)
            listener.onMessage(ws, json("sessionResumptionUpdate" to json("resumable" to true, "newHandle" to "fixture-handle")).toString())
            back = false
            if (providerCloses) listener.onClosing(ws, 1011, "Synthetic provider error")
            else if (tokenOutage) listener.onFailure(ws, java.io.EOFException("Synthetic session ended"), null)
            else listener.onFailure(ws, java.net.SocketException("Synthetic network lost"), null)
            runCurrent()
            assertTrue("the same call waits visibly", "reconnecting" in states)
            if (hangUp) {
                voice.close()
                voice.networkChanged()
                val endedAt = attempts
                advanceTimeBy(outage); runCurrent()
                assertEquals(endedAt, attempts)
                assertTrue(failures.isEmpty())
            } else if (providerCloses || outage > 60_000) {
                if (!providerCloses) {
                    advanceTimeBy(59_999); runCurrent()
                    assertTrue("the outage has not yet reached its deadline", failures.isEmpty())
                    advanceTimeBy(outage - 59_999)
                } else advanceTimeBy(outage)
                runCurrent()
                assertEquals(listOf(CALL_DROPPED), failures)
                if (providerCloses) assertEquals(5, attempts)
            } else {
                advanceTimeBy(outage); runCurrent()
                assertTrue("dial failures cannot spend the provider budget", failures.isEmpty())
                if (tokenOutage) {
                    assertTrue("the context read failed during the cut", contextFailures > 0)
                    assertTrue("Hermes cannot mint a token while offline", grantAttempts > 1)
                }
                assertEquals(1, setups.size)
                back = true
                val beforeWake = attempts
                voice.networkChanged()
                advanceTimeBy(500); runCurrent()
                assertEquals("the next dial does not sleep through the network return", beforeWake + 1, attempts)
                assertEquals(2, setups.size)
                assertEquals("fixture-handle", setups.last().getJSONObject("sessionResumption").getString("handle"))
                assertEquals(2, states.count { it == "listening" })
                assertTrue(failures.isEmpty())
            }
        } finally { if (!hangUp) voice.close(); client.closeNative() }
    }

    private fun credentials(provider:String="gemini")=VoiceSessionCredentials(provider,"fixture-provider-key",defaultVoiceModel(provider),defaultVoiceName(provider),"balanced")

    private fun rejectedProviderFactory(connections:AtomicInteger,reject:(WebSocket,WebSocketListener)->Unit)=WebSocket.Factory { request,listener ->
        connections.incrementAndGet()
        val socket=object:WebSocket {
            override fun request()=request
            override fun queueSize()=0L
            override fun send(text:String)=false
            override fun send(bytes:ByteString)=false
            override fun close(code:Int,reason:String?)=true
            override fun cancel()=Unit
        }
        reject(socket,listener)
        socket
    }

    private fun providerFactory(open:Boolean,onGreeting:(WebSocket,WebSocketListener)->Unit={_,_->},onFrame:(JSONObject)->Unit={},onSetup:(WebSocket,WebSocketListener,JSONObject)->Unit={_,_,_->},seenRequest:(Request)->Unit={},onRequest:()->Unit={}):WebSocket.Factory = WebSocket.Factory { request,listener ->
        onRequest()
        seenRequest(request)
        val socket=object:WebSocket {
            override fun request()=request
            override fun queueSize()=0L
            override fun send(bytes:ByteString)=false
            override fun close(code:Int,reason:String?)=true
            override fun cancel()=Unit
            override fun send(text:String):Boolean {
                val frame=JSONObject(text)
                onFrame(frame)
                if(frame.has("setup")) { onSetup(this,listener,frame);listener.onMessage(this,JSONObject().put("setupComplete",JSONObject()).toString()) }
                else if(frame.optString("type")=="session.update") listener.onMessage(this,JSONObject().put("type","session.updated").toString())
                else if(frame.has("clientContent")) onGreeting(this,listener)
                return true
            }
        }
        if(open) listener.onOpen(socket,Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
        socket
    }

    private fun client(session: String, contextRead: () -> Unit = {}, nativeAdmission: () -> Unit = {}): BeaconClient =
        BeaconClient(AuthContext("https://voice-fixture.invalid", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "voice-fixture.invalid")
                val context = request.url.encodedPath.endsWith("/context")
                if(context) contextRead()
                if(request.url.encodedPath.endsWith("/ws-ticket") || request.url.encodedPath == "/api/plugins/beacon/mobile/gateway-ticket") nativeAdmission()
                check(!request.url.encodedPath.endsWith("/token")) { "Phone-held provider keys must not request a Hermes token" }
                val body = if (context) json("profile" to "default", "selected_session_id" to session) else json("detail" to "Synthetic native runtime unavailable")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (context) 200 else 503)
                    .message("Fixture").body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }

    @Test fun noRelayVerificationOrPerUtteranceHandOffRemainsInTheCall() {
        val root = listOf("src/main/java/dev/hermes/android/voice", "app/src/main/java/dev/hermes/android/voice", "beacon-android/app/src/main/java/dev/hermes/android/voice")
            .map { java.io.File(it) }.first { it.isDirectory }
        val sources = root.walk().filter { it.isFile && it.extension == "kt" }.associate { it.name to it.readText() }
        for (gone in listOf("Speech could not be verified", "Speech could not be confirmed", "VoiceFinalItems", "codecDrain", "lastNativeReply"))
            assertTrue("$gone must not exist", sources.none { (_, text) -> text.contains(gone) })
        // A final owner transcript is a caption, never a Hermes request.
        assertFalse(sources.getValue("DirectVoice.kt").contains("Your request is still pending."))
        // Calls contract v3: results carry their real state; the call engine writes no lines for the model to say.
        val engine = listOf("DirectVoice.kt", "CallLinkState.kt", "CallToolLedger.kt", "NativeSubmission.kt").joinToString(" ") { sources.getValue(it) }
        for (gone in listOf("Verified update from Hermes", "Tell the owner", "tell the owner", "Give one brief progress line", "HANDOFF_AFTER_FAILED_LOOKUP",
            "DISCOVER_STILL_STARTING", "VoiceWorkProgress", "discoverWithRetry", "already pending. No new invocation"))
            assertFalse("$gone must not be in the call engine", engine.contains(gone))
    }

    private val queued = java.util.WeakHashMap<DirectVoice, MutableList<JSONObject>>()
    /** What function call [id] was last told: these calls have no provider socket, so the responses wait in the call's control queue. */
    private fun told(voice: DirectVoice, id: String): JSONObject? {
        val frames = queued.getOrPut(voice) { mutableListOf() }
        val controls = DirectVoice::class.java.getDeclaredField("controls").apply { isAccessible = true }.get(voice) as kotlinx.coroutines.channels.Channel<*>
        while (true) {
            val next = controls.tryReceive().getOrNull() ?: break
            frames += JSONObject(next.javaClass.getDeclaredField("json").apply { isAccessible = true }.get(next) as String)
        }
        return frames.flatMap { f -> f.optJSONObject("toolResponse")?.optJSONArray("functionResponses")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty() }
            .lastOrNull { it.optString("id") == id }?.getJSONObject("response")
    }
}
