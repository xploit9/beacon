package dev.hermes.android.voice

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.data.defaultVoiceModel
import dev.hermes.android.data.defaultVoiceName
import dev.hermes.android.updates.PluginVersionObservation
import dev.hermes.android.updates.PluginVersions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/** Row 221: a retry inside two minutes rejoins the dropped call, its grant, transcript and resumable provider session. */
class CallRejoinTest {
    private val scope = Scope("https://voice-fixture.invalid", "owner", "default")
    private val droppedAt = 5_000_000L

    private fun dropped(now: Long = droppedAt, active: Boolean = false, reason: String = CALL_DROPPED,
                        requestId: String = "a".repeat(32)) = CallState(active = active, state = "ending", failureReason = reason,
        callId = "call-dropped", conversationScope = scope, endedAt = now, clientRequestId = requestId,
        voiceProvider = "gemini", resumptionHandle = "resume-handle",
        transcripts = listOf(CallTranscript("one", "user", "earlier words")))

    @Test fun aDroppedCallCanRejoinForTwoMinutesAndThenOffersTheOrdinaryRetry() {
        val call = dropped()
        assertTrue(call.canRejoin(droppedAt))
        assertTrue(call.canRejoin(droppedAt + CALL_REJOIN_WINDOW_MS))
        assertEquals("Rejoin", callRetryActionText(call, droppedAt + 1_000))
        assertFalse(call.canRejoin(droppedAt + CALL_REJOIN_WINDOW_MS + 1))
        assertEquals("Call again", callRetryActionText(call, droppedAt + CALL_REJOIN_WINDOW_MS + 1))
        assertFalse(dropped(active = true).canRejoin(droppedAt))
        assertFalse(dropped(reason = "").canRejoin(droppedAt))
        assertFalse(dropped(requestId = "").canRejoin(droppedAt))
        assertFalse(dropped(now = 0).canRejoin(droppedAt))
    }

    /** Audit 190: an older plugin hands out the ended call as it is, so its words would go nowhere. */
    @Test fun onlyAPluginThatReopensTheCallGetsARejoin() {
        fun plugin(version: String) = PluginVersionObservation(scope, PluginVersions(version, version))
        val back = CallRejoin("a".repeat(32), "call-dropped", "gemini", "resume-handle")
        assertEquals(back, dropped().rejoin(plugin("1.2.11"), droppedAt))
        assertEquals("nothing read yet", back, dropped().rejoin(null, droppedAt))
        assertNull(dropped().rejoin(plugin("1.2.10"), droppedAt))
        assertNull(dropped().rejoin(PluginVersionObservation(scope, old = true), droppedAt))
        assertNull(dropped().rejoin(plugin("1.2.11"), droppedAt + CALL_REJOIN_WINDOW_MS + 1))
    }

    @Test fun rejoinReusesTheGrantIdAndTheCallBodyCarriesIt() {
        val request = "b".repeat(32)
        val body = phoneKeyCallBody("gemini", "default", "stored", "Owner", request)
        assertEquals(request, body.getString("client_request_id"))
        assertFalse(phoneKeyCallBody("gemini", "default", "stored", "Owner", null).has("client_request_id"))
        assertTrue(rejoinRefusalFallsBack(409))
        assertTrue(rejoinRefusalFallsBack(404))
        assertFalse(rejoinRefusalFallsBack(401))
        assertFalse(rejoinRefusalFallsBack(503))
        val call = dropped()
        val rejoin = CallRejoin(call.clientRequestId, call.callId, call.voiceProvider, call.resumptionHandle)
        assertEquals(call.clientRequestId, rejoin.clientRequestId)
        assertEquals(call.callId, rejoin.callId)
        assertEquals("resume-handle", rejoin.resumptionHandle)
    }

    private fun credentials(provider: String = "gemini") = VoiceSessionCredentials(provider, "fixture-provider-key",
        defaultVoiceModel(provider), defaultVoiceName(provider), "balanced")

    private fun client() = BeaconClient(AuthContext("https://voice-fixture.invalid", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
        builder.addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val body = if (path.endsWith("/context")) json("profile" to "default", "selected_session_id" to "stored", "capabilities" to json())
            else json("jobs" to org.json.JSONArray())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                .body(body.toString().toResponseBody("application/json".toMediaType())).build()
        }
    }

    private class Provider(private val refuseResume: Boolean = false) {
        val sockets = CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>()
        val frames = CopyOnWriteArrayList<JSONObject>()
        val factory = WebSocket.Factory { request, listener ->
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
                override fun send(text: String): Boolean {
                    val frame = JSONObject(text)
                    frames += frame
                    if (frame.has("setup")) {
                        val resumed = frame.getJSONObject("setup").optJSONObject("sessionResumption")?.optString("handle").orEmpty().isNotBlank()
                        if (refuseResume && resumed) {
                            listener.onClosing(this, 1008, "BidiGenerateContent session not found or expired")
                        } else {
                            listener.onMessage(this, json("setupComplete" to json()).toString())
                        }
                    }
                    return true
                }
            }
            sockets += socket to listener
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            socket
        }
    }

    private suspend fun await(timeoutMs: Long = 5_000, predicate: () -> Boolean) {
        assertTrue(withTimeoutOrNull(timeoutMs) { while (!predicate()) delay(10); true } == true)
    }

    @Test(timeout = 15_000) fun aRejoinUsesTheHandleAndSendsNoScriptedGreeting() = runBlocking {
        val provider = Provider()
        val events = CopyOnWriteArrayList<JSONObject>()
        val refused = AtomicBoolean(false)
        val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val voice = DirectVoice(client(), "call", "stored", voiceScope, {}, { events += it }, {}, credentials(),
            providerSocketFactory = provider.factory,
            prefetched = json("profile" to "default", "selected_session_id" to "stored", "capabilities" to json()),
            recentSpeech = { "user: earlier words" }, initialResume = "owned-handle", greetOnConnect = false,
            onRejoinRefused = { refused.set(true) })
        try {
            voice.start()
            await { events.any { it.optString("state") == "listening" } }
            val setup = provider.frames.first { it.has("setup") }.getJSONObject("setup")
            assertEquals("owned-handle", setup.getJSONObject("sessionResumption").getString("handle"))
            assertFalse(setup.getJSONObject("systemInstruction").toString().contains("earlier words"))
            assertTrue("a rejoin opens without the scripted greeting", provider.frames.none { it.has("clientContent") })
            assertEquals("owned-handle", voice.resumptionHandle)
            assertFalse(refused.get())
            assertEquals(1, provider.sockets.size)
        } finally { voice.close(); voiceScope.cancel(); client().closeNative() }
    }

    @Test(timeout = 15_000) fun aRejoinWithoutAHandleCarriesTheRecentSpeechInsteadOfGreeting() = runBlocking {
        val provider = Provider()
        val events = CopyOnWriteArrayList<JSONObject>()
        val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val voice = DirectVoice(client(), "call", "stored", voiceScope, {}, { events += it }, {}, credentials(),
            providerSocketFactory = provider.factory,
            prefetched = json("profile" to "default", "selected_session_id" to "stored", "capabilities" to json()),
            recentSpeech = { "user: earlier words" }, initialResume = null, greetOnConnect = false)
        try {
            voice.start()
            await { events.any { it.optString("state") == "listening" } }
            val setup = provider.frames.first { it.has("setup") }.getJSONObject("setup")
            assertFalse(setup.getJSONObject("sessionResumption").has("handle"))
            assertTrue(setup.getJSONObject("systemInstruction").toString().contains("earlier words"))
            assertTrue("a fresh provider session on rejoin carries no scripted greeting", provider.frames.none { it.has("clientContent") })
            assertEquals("", voice.resumptionHandle)
        } finally { voice.close(); voiceScope.cancel(); client().closeNative() }
    }

    @Test(timeout = 15_000) fun aRefusedRejoinHandleSignalsFreshStartWithoutShowingAFailure() = runBlocking {
        val provider = Provider(refuseResume = true)
        val events = CopyOnWriteArrayList<JSONObject>()
        val failures = CopyOnWriteArrayList<String>()
        val refused = AtomicBoolean(false)
        val refusedCount = java.util.concurrent.atomic.AtomicInteger()
        val voiceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val voice = DirectVoice(client(), "call", "stored", voiceScope, {}, { events += it }, { failures += it }, credentials(),
            providerSocketFactory = provider.factory,
            prefetched = json("profile" to "default", "selected_session_id" to "stored", "capabilities" to json()),
            initialResume = "expired-handle", greetOnConnect = false, onRejoinRefused = { refusedCount.incrementAndGet(); refused.set(true) })
        try {
            voice.start()
            await { refused.get() }
            delay(250)
            assertEquals(1, refusedCount.get())
            assertTrue("the app retries with a fresh call instead of showing a failure", failures.isEmpty())
            assertEquals(1, provider.sockets.size)
            assertEquals("", voice.resumptionHandle)
        } finally { voice.close(); voiceScope.cancel(); client().closeNative() }
    }

    @Test fun theCallPathsKeepTheReplayIdentityHandleAndFreshFallback() {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }
        val service = File(root, "src/main/java/dev/hermes/android/voice/BeaconCallService.kt").readText().replace("\r\n", "\n")
        val model = File(root, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n")
        val voice = File(root, "src/main/java/dev/hermes/android/voice/DirectVoice.kt").readText().replace("\r\n", "\n")
        assertTrue("Rejoin reuses the dropped call's client_request_id", "phoneKeyCallBody(voiceSettings.provider, frozen.auth.profile, conversationId, ownerName, grantRequestId, needsToken = needsToken)" in service)
        assertTrue("Rejoin keeps the transcript seed", "transcripts = transcriptSeed" in service)
        assertTrue("Rejoin passes the last resumption handle", "initialResume=spec.rejoin?.resumptionHandle" in service)
        assertTrue("Rejoin suppresses the scripted greeting", "greetOnConnect=spec.rejoin==null" in service)
        assertTrue("Refused replay starts a fresh grant silently", "fallBackFromRejoin()" in service && "rejoinRefusalFallsBack" in service)
        assertTrue("Provider handle refusal starts a fresh call after teardown", "fallbackFreshRejoin(pending,this@BeaconCallService)" in service)
        assertTrue("Provider handle refusal asks DirectVoice for the fallback", "onRejoinRefused" in voice && "code in setOf(1007,1008)" in voice)
        assertTrue("Retry passes the dropped call's transcripts", "seedTranscripts = if (rejoin != null) dropped.transcripts else emptyList()" in model)
    }
}
