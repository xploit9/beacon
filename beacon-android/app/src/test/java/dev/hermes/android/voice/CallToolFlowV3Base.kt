package dev.hermes.android.voice

import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.VoiceSessionCredentials
import kotlinx.coroutines.*
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The fake Hermes and the fake live provider of the CallToolFlowV3 tests, which are three classes so that they can run side by side.
 *
 * Calls contract v3 against a fake Hermes serving the contract fixtures (copied from lane A's tests/fixtures/calls_v3): a tool is one
 * request, late results come once over the updates channel, a hand-over is one request, a lost answer is a state and then the result,
 * and a 1.2.0 plugin still gets the 1.2.0 requests.
 */
abstract class CallToolFlowV3Base {
    protected fun fixture(name: String) = JSONObject(javaClass.classLoader!!.getResource("calls_v3/$name.json")!!.readText())

    protected class Hermes(private val parent: CallToolFlowV3Base) : Dispatcher() {
        val requests = CopyOnWriteArrayList<Pair<RecordedRequest, JSONObject>>()
        val pages = LinkedBlockingQueue<JSONObject>()
        @Volatile var invoke: (JSONObject, Int) -> MockResponse = { body, _ -> ok(parent.fixture("invoke_completed").put("request_id", body.getString("request_id"))) }
        @Volatile var decision: (String) -> JSONObject = { JSONObject() }
        @Volatile var status: (String) -> JSONObject = { JSONObject() }
        @Volatile var handover: (JSONObject) -> JSONObject = { body -> parent.fixture("handover_queued").put("request_id", body.getString("request_id"))
            .put("callback_consent", if (body.optBoolean("callback")) "requested" else "unset") }
        @Volatile var schedule: (JSONObject) -> MockResponse = { ok(JSONObject().put("status", "scheduled").put("request_id", it.optString("request_id"))) }
        /** Hermes is out of reach: every request loses its connection. */
        @Volatile var down = false
        /** tailnet-129: Hermes answers nothing at all (a frozen tailnet path): every request waits, as on a link that went silent. */
        @Volatile var silent = false
        @Volatile var handoverCode = 200
        @Volatile var context: JSONObject? = null
        /** Whether a hand-over request is lost on the way back (its connection drops after the request). */
        @Volatile var handoverLost: () -> Boolean = { false }
        /** How many of the next updates polls lose their connection. */
        @Volatile var updatesLost = 0
        /** While set, Hermes holds every updates poll (its long wait) until it is released. */
        @Volatile var updatesHold: java.util.concurrent.CountDownLatch? = null
        fun ok(value: JSONObject) = MockResponse().setBody(value.toString()).setHeader("Content-Type", "application/json")
        fun paths() = requests.map { it.first.requestUrl!!.encodedPath }
        fun bodies(suffix: String) = requests.filter { it.first.requestUrl!!.encodedPath.endsWith(suffix) }.map { it.second }
        override fun dispatch(request: RecordedRequest): MockResponse {
            val path = request.requestUrl!!.encodedPath
            val text = request.body.readUtf8()
            val body = if (text.isBlank()) JSONObject() else JSONObject(text)
            requests += request to body
            if (down) return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
            if (silent) return MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            return when {
                path.endsWith("/tools/invoke") -> invoke(body, requests.count { it.first.requestUrl!!.encodedPath.endsWith("/tools/invoke") })
                path.endsWith("/updates") && updatesLost > 0 -> { updatesLost--;MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST) }
                path.endsWith("/updates") && updatesHold != null -> { updatesHold?.await(20, TimeUnit.SECONDS)
                    ok(JSONObject().put("call_id", "call").put("events", JSONArray()).put("next_after", request.requestUrl!!.queryParameter("after")!!.toLong()).put("reset", false).put("closed", false)) }
                path.endsWith("/updates") -> ok(pages.poll(300, TimeUnit.MILLISECONDS)
                    ?: JSONObject().put("call_id", "call").put("events", JSONArray()).put("next_after", request.requestUrl!!.queryParameter("after")!!.toLong()).put("reset", false).put("closed", false))
                path.endsWith("/schedule-callback") -> schedule(body)
                path.endsWith("/decision") -> ok(decision(path.split("/").dropLast(1).last()))
                path.contains("/tools/requests/") -> ok(status(path.substringAfterLast("/")))
                path.endsWith("/handover") && handoverLost() -> MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                path.endsWith("/handover") -> ok(handover(body)).setResponseCode(handoverCode)
                path.endsWith("/context") && context != null -> ok(JSONObject(context.toString()))
                path.endsWith("/calls/call") -> ok(JSONObject().put("jobs", JSONArray()))
                else -> ok(JSONObject())
            }
        }
    }

    protected inner class Call(context: JSONObject, clock: () -> Long = { System.nanoTime() / 1_000_000 }, noticeAfterMs: Long = CALL_NOTICE_MS, held: () -> Boolean = { false }) {
        val server = MockWebServer()
        val hermes = Hermes(this@CallToolFlowV3Base)
        val frames = CopyOnWriteArrayList<JSONObject>()
        val events = CopyOnWriteArrayList<JSONObject>()
        val failures = CopyOnWriteArrayList<String>()
        /** The model's audio as the call plays it, in order. */
        val audio = CopyOnWriteArrayList<ByteArray>()
        /** Every provider session the call set up, newest last. */
        val sessions = CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>()
        /** How many setups that declare one of the context's own tools the provider refuses with 1007 before setupComplete. */
        @Volatile var refuseDeclaringSetups = 0
        /** How many setups that resume a session the provider refuses (1008, the session is gone) before setupComplete. */
        @Volatile var refuseResumedSetups = 0
        /** The close code of such a refusal (1008: the session is gone; 1011: a transient error). */
        @Volatile var refuseResumedCode = 1008
        /** While set, sending a tool response waits for it (the call's writer stalls, as on a starved phone). */
        @Volatile var holdToolResponses: java.util.concurrent.CountDownLatch? = null
        private val opened = CompletableDeferred<Pair<WebSocket, WebSocketListener>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val client: BeaconClient
        internal val voice: DirectVoice
        init {
            // tailnet-129: every case shares this origin, and a case that cuts Hermes off (down, silent) can leave it out of reach: each starts clean.
            dev.hermes.android.data.HermesReach.answered("https://native.example")
            hermes.context = JSONObject(context.toString()).put("profile", "default").put("selected_session_id", "stored")
            server.dispatcher = hermes;server.start()
            client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
                builder.addInterceptor { chain ->
                    val original = chain.request()
                    chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()).build())
                }
            }
            val factory = WebSocket.Factory { request, listener ->
                val socket = object : WebSocket {
                    override fun request() = request
                    override fun queueSize() = 0L
                    override fun send(bytes: ByteString) = false
                    override fun close(code: Int, reason: String?) = true
                    override fun cancel() = Unit
                    override fun send(text: String): Boolean {
                        val frame = JSONObject(text);frames += frame
                        if (frame.has("toolResponse")) holdToolResponses?.await(5, TimeUnit.SECONDS)
                        if (frame.has("setup") && refuseResumedSetups > 0 && frame.getJSONObject("setup").optJSONObject("sessionResumption")?.has("handle") == true) {
                            refuseResumedSetups--;listener.onClosing(this, refuseResumedCode, if (refuseResumedCode == 1008) "BidiGenerateContent session not found or expired" else "Internal error");return true
                        }
                        if (frame.has("setup") && refuseDeclaringSetups > 0 && text.contains("\"notes_search\"")) {
                            refuseDeclaringSetups--;listener.onClosing(this, 1007, "setup.tools[0].function_declarations[12].parameters: synthetic refusal");return true
                        }
                        if (frame.has("setup")) { sessions += this to listener;listener.onMessage(this, JSONObject().put("setupComplete", JSONObject()).toString());opened.complete(this to listener) }
                        return true
                    }
                }
                listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
                socket
            }
            voice = DirectVoice(client, "call", "stored", scope, { audio += it }, { events += it }, { failures += it }, VoiceSessionCredentials("gemini", "fixture-provider-key"),
                providerSocketFactory = factory, clock = clock, prefetched = JSONObject(context.toString()).put("profile", "default").put("selected_session_id", "stored"), noticeAfterMs = noticeAfterMs, held = held, translate = { translated += it;"$it, in his language" })
        }
        suspend fun start() {
            voice.start()
            withTimeout(3000) { opened.await() }
            withTimeout(3000) { while (events.none { it.optString("state") == "listening" }) delay(5) }
        }
        suspend fun firstSession() = opened.await()
        /** Any server frame on the newest session (a resumption update, a close). */
        fun server(value: JSONObject) { val (socket, listener) = sessions.last();listener.onMessage(socket, value.toString()) }
        /** The live model's server content on the newest session (its turn's end, the owner's transcribed words). */
        fun content(value: JSONObject) { val (socket, listener) = sessions.last();listener.onMessage(socket, json("serverContent" to value).toString()) }
        suspend fun model(id: String, name: String, args: JSONObject) {
            val (socket, listener) = opened.await()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray().put(json("id" to id, "name" to name, "args" to args)))).toString())
        }
        /** Every function response for [id] as sent, with its scheduling and willContinue. */
        fun responses(id: String) = frames.flatMap { f -> f.optJSONObject("toolResponse")?.optJSONArray("functionResponses")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty() }
            .filter { it.optString("id") == id }
        /** Each look into the app's words. */
        val translated = CopyOnWriteArrayList<String>()
        /** What the live model was answered for function call [id], in order. */
        fun told(id: String) = frames.flatMap { f -> f.optJSONObject("toolResponse")?.optJSONArray("functionResponses")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty() }
            .filter { it.optString("id") == id }.map { it.getJSONObject("response") }
        suspend fun until(timeoutMs: Long = 4000, predicate: () -> Boolean) = assertTrue(withTimeoutOrNull(timeoutMs) { while (!predicate()) delay(10);true } == true)
        fun requestId(id: String) = java.util.UUID.nameUUIDFromBytes("call:$id".toByteArray(Charsets.UTF_8)).toString()
        /** The tool responses sent, each as its list of function responses. */
        fun toolResponses() = frames.mapNotNull { it.optJSONObject("toolResponse")?.optJSONArray("functionResponses") }
            .map { a -> (0 until a.length()).map { a.getJSONObject(it) } }
        /** The function responses that asked the model to answer (WHEN_IDLE), in order. */
        fun prompts() = toolResponses().flatten().filter { it.optString("scheduling") == "WHEN_IDLE" }
        fun close() { voice.close();scope.cancel();client.closeNative();server.shutdown() }
    }

    protected fun v3() = fixture("context_v3")

    protected fun v2() = VersionSkew120PluginTest.v120Context()

    /**
     * Contract sections 6 and 8: the timeline a 1.2.0 plugin takes knows only its own statuses and error codes. The call engine's
     * tool_receipt events carry those, or one of the three link states the call service maps to them (running, unavailable +
     * network, uncertain + timeout), and the phone's own states carry no error code at all.
     */
    protected fun timelineSafe(call: Call) {
        val v2 = setOf("ready", "running", "needs_approval", "transferred", "completed", "failed", "denied", "expired", "uncertain", "cancelled", "unavailable", "not_sent", "submission_unconfirmed")
        val mapped = setOf("still_running", "hermes_unreachable", "lost_result")
        val codes = Regex("http_[45][0-9]{2}|timeout|dns|tls|network|invalid_response|tool_http_failure|admission_rejected|memory_lookup_busy|memory_lookup_timeout|memory_lookup_failed|hermes_updating")
        for (event in call.events.filter { it.optString("type") == "tool_receipt" }) {
            val status = event.getString("status")
            assertTrue("$status is a 1.2.0 status or a mapped link state", status in v2 || status in mapped)
            if (status in mapped) assertFalse("A link state carries no error code of its own", event.has("error_code"))
            else if (event.has("error_code") && !event.has("tool")) assertTrue(event.getString("error_code"), codes.matches(event.getString("error_code")))
        }
    }
}
