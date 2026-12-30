package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.core.resolveAttachmentReference
import dev.hermes.android.core.rows
import dev.hermes.android.ChatState
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.withStorageFailures
import dev.hermes.android.core.PendingSend
import kotlinx.coroutines.flow.MutableStateFlow
import dev.hermes.android.chatApprovalReadQuery
import dev.hermes.android.ui.settingsSearchEntries
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class NativeGatewayProtocolTest {
    @Test fun approvalQueryForAChatWithoutRuntimeNeverSendsSessionResume() = runBlocking {
        val wire = Wire()
        val c = client(wire)
        try {
            val chat = ChatState(sessionId = "stored-a", raw = json("model" to "saved-chat-model"))
            val result = c.get("/api/approval/mode", chatApprovalReadQuery(chat))
            assertEquals("manual", result.getString("profile_mode"))
            assertTrue(wire.sent.none { it.string("method") in setOf("session.resume", "session.create", "prompt.submit") })
            assertFalse(chatApprovalReadQuery(chat.copy(raw = json("runtime_session_id" to "runtime-a"))).containsKey("passive"))
        } finally { c.closeNative() }
    }

    private class Wire : WebSocket.Factory {
        val requests = mutableListOf<Request>()
        val sent = mutableListOf<JSONObject>()
        var approvalMode = "manual"
        var ignoreApprovalWrite = false
        var ignoreYoloWrite = false
        var yoloAcknowledgement = "0"
        var sessionBypass: Boolean? = false
        var resumeYoloPresent = true
        /** Hermes saves a chat's YOLO in model_config (null: same as the live flag); [savedRow] false = not saved yet (404). */
        var savedYolo: Boolean? = null
        var savedRow = true
        var metadataStatus: Int? = null
        var savedArchived = false
        var model = "profile-model"
        var profileModel = "profile-model"
        var reasoning = "medium"
        var resumeWorking = false
        var unpersisted = false
        var failPrompt = false
        var silentPrompt = false
        var activeListFailure = false
        var replayEpoch = "epoch-a"
        var replayTruncated = false
        var openRequests = JSONArray()
        var heldReplay: JSONObject? = null
        fun releaseReplay() = listener.onMessage(ws, checkNotNull(heldReplay).toString())
        var holdReplay = false
        var emitReady = true
        var readyPayload: JSONObject? = json()
        /** Hermes' `commands.catalog` answer; null keeps the one-command default. */
        var catalog: JSONObject? = null
        /** A shared gateway's resume: one id for the chat (gateway/session_controls.py), as a canonical binding requires. */
        var canonicalResume = false
        /** The stored chat each resume binds; another value binds a different chat on its own socket (two models in one process). */
        var resumeStoredId = "stored-a"
        /**
         * A JSON-RPC error (code, message) Hermes answers a method with instead of a result. A canonical socket's ping is one: AuthorityConnection.ping
         * (gateway/session_controls.py:540-544) refuses any non-empty params, and every app request carries the profile, so the probe is answered 4001.
         */
        val rpcErrors = mutableMapOf("ping" to (4001 to "invalid_params"))
        /** Methods Hermes never answers (a socket gone half-open: frames leave, nothing comes back). */
        val silentMethods = mutableSetOf<String>()
        var pingDelayMs = 0L
        @Volatile var holdPing = false
        private val heldPings = java.util.concurrent.ConcurrentLinkedQueue<String>()
        fun releasePing() {
            val reply = heldPings.poll() ?: return
            listener.onMessage(ws, reply)
            pingAnswered.complete(Unit)
        }
        val pingSent = CompletableDeferred<Unit>()
        val pingAnswered = CompletableDeferred<Unit>()
        val promptSubmitted = CompletableDeferred<Unit>()
        val opened = CompletableDeferred<Unit>()
        var legacyPhotoHistory = false
        var historyProfile = "work"
        var historyMessages = JSONArray()
        // Two chat reads of one open run on their own threads and both land here (as in NativeGatewayBindingTest).
        val httpRequests = java.util.Collections.synchronizedList(mutableListOf<Request>())
        var activeSessions = JSONArray().put(json("id" to "runtime-a", "session_key" to "stored-a", "status" to "working"))
        var replayEvents = JSONArray().put(json("session_id" to "runtime-a", "seq" to 1, "type" to "message.delta", "payload" to json("text" to "hello")))
        lateinit var listener: WebSocketListener
        lateinit var ws: WebSocket
        fun displayText(row: JSONObject, inline: Boolean): String {
            val parts = row.optJSONArray("content") ?: return row.string("content", row.string("text"))
            return (0 until parts.length()).joinToString("") { index -> parts.getJSONObject(index).let { part ->
                if (part.string("type") == "text") part.string("text") else "\n" + if (inline) part.getJSONObject("image_url").getString("url") else "[image]"
            } }
        }
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            requests.add(request); this.listener = listener
            ws = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
                override fun send(text: String): Boolean {
                    val call = JSONObject(text); sent.add(call)
                    if (!call.has("method")) return true
                    if (call.getString("method") in silentMethods) return true
                    if (call.getString("method") == "ping") pingSent.complete(Unit)
                    if (call.getString("method") == "prompt.submit") promptSubmitted.complete(Unit)
                    rpcErrors[call.getString("method")]?.let { (code, message) ->
                        val reply = json("jsonrpc" to "2.0", "id" to call.getString("id"), "error" to json("code" to code, "message" to message)).toString()
                        if (call.getString("method") == "ping" && holdPing) {
                            heldPings.add(reply)
                            return true
                        }
                        if (call.getString("method") == "ping" && pingDelayMs > 0) java.util.concurrent.CompletableFuture.delayedExecutor(pingDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS).execute {
                            listener.onMessage(this, reply); pingAnswered.complete(Unit)
                        } else listener.onMessage(this, reply)
                        return true
                    }
                    if (failPrompt && call.getString("method") == "prompt.submit") {
                        listener.onFailure(this, IOException("Lost response"), null); return true
                    }
                    if (silentPrompt && call.getString("method") == "prompt.submit") return true
                    val result = when(call.getString("method")) {
                        "session.create", "session.resume" -> json("session_id" to "runtime-a", (if (unpersisted) "stored_session_id" else "session_key") to resumeStoredId, "message_count" to historyMessages.length(), "info" to json("model" to model, "provider" to "fixture", "reasoning_effort" to reasoning).apply { if (resumeYoloPresent) put("yolo", sessionBypass) },
                            "messages" to JSONArray((0 until historyMessages.length()).map { index -> historyMessages.getJSONObject(index).let { row ->
                                json("role" to row.string("role"), "text" to displayText(row, call.getJSONObject("params").optBoolean("inline_images", true)), "row_id" to row.opt("id")).apply { if (row.has("display_kind")) put("display_kind", row.opt("display_kind")) }
                            } })).apply { if (resumeWorking) put("running", true).put("status", "working").put("inflight", json("user" to "Existing turn")) }
                        "session.events.since" -> json("epoch" to replayEpoch, "latest_seq" to 2, "events" to replayEvents, "truncated" to replayTruncated, "open_requests" to openRequests)
                        "session.history" -> if (legacyPhotoHistory) json("messages" to JSONArray().put(json("role" to "user", "text" to
                            "data:image/jpeg;base64," + java.util.Base64.getEncoder().encodeToString(ByteArray(7 * 1024 * 1024))))) else JSONObject()
                        "session.active_list" -> { if (activeListFailure) throw IllegalArgumentException("Synthetic status failure"); json("sessions" to activeSessions) }
                        "prompt.submit" -> json("status" to "streaming", "user_row_id" to 42)
                        "session.steer" -> json("status" to "queued")
                        "session.list" -> json("sessions" to JSONArray().put(json("id" to "visible", "title" to "Visible title", "secret_metadata" to "not-searchable")).apply { if (call.getJSONObject("params").optBoolean("include_hidden")) { put(json("id" to "hidden", "title" to "Archived title")); put(json("id" to "hidden", "title" to "Archived title")) } })
                        "config.get" -> json("value" to if (call.getJSONObject("params").string("key") == "reasoning") reasoning else approvalMode)
                        "config.set" -> {
                            val params = call.getJSONObject("params"); val key = params.getString("key"); val value = params.getString("value")
                            if (key == "approvals.mode" && !ignoreApprovalWrite) approvalMode = value
                            if (key == "model") { if (params.string("scope") == "session") model = value.substringBefore(" --provider ") else profileModel = value.substringBefore(" --provider ") }
                            if (key == "reasoning") reasoning = value
                            val echo = if (key == "yolo") yoloAcknowledgement else value
                            if (key == "yolo" && !ignoreYoloWrite && echo == (if (value in setOf("1", "on")) "1" else "0") && (value != "off" || sessionBypass != null)) sessionBypass = value in setOf("1", "on", "true")
                            if (key == "yolo" && !ignoreYoloWrite && echo == (if (value in setOf("1", "on")) "1" else "0")) savedYolo = value in setOf("1", "on", "true")
                            json("key" to key, "value" to echo)
                        }
                        "commands.catalog" -> catalog ?: json("pairs" to JSONArray().put(JSONArray().put("/help").put("Help")))
                        "session.set_hidden" -> json("session_key" to call.getJSONObject("params").string("session_id"), "hidden" to call.getJSONObject("params").getBoolean("hidden"))
                        "session.archive" -> { savedArchived = call.getJSONObject("params").getBoolean("archived"); json("session_key" to call.getJSONObject("params").string("session_id"), "archived" to savedArchived) }
                        else -> JSONObject()
                    }
                    if (canonicalResume && call.getString("method") == "session.resume") result.put("session_id", resumeStoredId).put("stored_session_id", resumeStoredId)
                    val response = json("jsonrpc" to "2.0", "id" to call.getString("id"), "result" to result)
                    if (holdReplay && call.string("method") == "session.events.since") heldReplay = response
                    else listener.onMessage(this, response.toString())
                    return true
                }
            }
            listener.onOpen(ws, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols").build())
            if (emitReady) ready(readyPayload)
            opened.complete(Unit)
            return ws
        }
        fun ready(payload: JSONObject?) = listener.onMessage(ws,
            json("jsonrpc" to "2.0", "method" to "event", "params" to json("type" to "gateway.ready", "payload" to payload)).toString())
        fun event(session: String, seq: Int) = listener.onMessage(ws, json("method" to "event", "params" to json("session_id" to session, "seq" to seq, "type" to "message.delta", "payload" to json("text" to "x"))).toString())
        fun raw(frame: JSONObject) = listener.onMessage(ws, frame.toString())
        fun secureRequest(id: String, method: String, params: JSONObject) = listener.onMessage(ws,
            json("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to params).toString())
        fun cancelRequest(id: String, method: String) = listener.onMessage(ws,
            json("method" to "event", "params" to json("session_id" to "runtime-a", "type" to "request.cancel", "payload" to json("id" to id, "method" to method))).toString())
    }
    /** Synthetic stock dashboard history routes; [historyStatus] fails the native transcript read itself. */
    private fun client(wire: Wire? = null, voiceStatus: Int = 404, historyStatus: Int = 200, authCookies: List<String> = emptyList(), voiceSetCookie: String? = null, requestCookies: MutableList<Pair<String, String?>>? = null, authStore: AuthStore? = null): BeaconClient = BeaconClient(AuthContext("https://native.example", authCookies, "owner", "work", backend = "hermes-dashboard"), authStore, wire) { builder ->
        builder.addInterceptor { chain ->
            val voice = chain.request().url.encodedPath.endsWith("/voice-history")
            val path = chain.request().url.encodedPath
            wire?.httpRequests?.add(chain.request())
            // This application-interceptor fixture skips OkHttp's BridgeInterceptor. Replay its cookie
            // steps against the actual call's client, so a detached request exercises its own jar.
            val jar = (chain.call().javaClass.getMethod("getClient").invoke(chain.call()) as OkHttpClient).cookieJar
            val cookieHeader = jar.loadForRequest(chain.request().url).joinToString("; ") { "${it.name}=${it.value}" }.ifBlank { null }
            // Two chat reads of one open run on their own threads; this fixture is shared, so its list takes them one at a time.
            requestCookies?.let { list -> synchronized(list) { list.add(path to cookieHeader) } }
            val history = path == "/api/sessions/stored-a/messages"
            val payload = when {
                path == CANONICAL_TICKET_PATH -> json("detail" to "Not Found")
                voice -> json("session_id" to "stored-a", "profile" to "work", "events" to JSONArray())
                path == "/api/sessions/stored-a" -> json("id" to "stored-a", "profile" to "work", "title" to "Fixture title", "message_count" to 0, "model" to wire?.profileModel,
                    "archived" to if (wire?.savedArchived == true) 1 else 0,
                    "model_config" to json("yolo_mode" to (wire?.savedYolo ?: (wire?.sessionBypass == true))).toString())
                path == "/api/sessions/hidden" -> json("id" to "hidden", "title" to "Archived title", "profile" to "work", "hidden" to 1, "message_count" to 2)
                path == "/api/sessions/stored-a/messages/around" -> json("session_id" to "stored-a", "profile" to "work", "messages" to JSONArray((0 until (wire?.historyMessages?.length() ?: 0)).map { wire!!.historyMessages.getJSONObject(it) }.filter { it.optLong("id") == chain.request().url.queryParameter("row_id")?.toLong() }))
                history -> {
                    if (wire?.legacyPhotoHistory == true) {
                        assertEquals("false", chain.request().url.queryParameter("inline_images"))
                        assertEquals("500", chain.request().url.queryParameter("limit"))
                    }
                    val rows = wire?.historyMessages ?: JSONArray()
                    json("session_id" to "stored-a", "profile" to (wire?.historyProfile ?: "work"), "messages" to JSONArray((0 until rows.length()).map { index -> JSONObject(rows.getJSONObject(index).toString()).apply {
                        if (has("content") && chain.request().url.queryParameter("inline_images") == "false") put("content", wire!!.displayText(this, false))
                    } }), "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to rows.length()))
                }
                path == "/api/sessions" -> json("sessions" to if (chain.request().url.queryParameter("archived") == "only") JSONArray()
                    .put(json("id" to "hidden", "title" to "Archived title", "profile" to "work", "archived" to true))
                    .put(json("id" to "pin-only", "title" to "Pinned title", "profile" to "work", "pinned" to true, "archived" to false))
                    else JSONArray().put(json("id" to "visible", "title" to "Visible title", "profile" to "work", "secret_metadata" to "not-searchable")))
                path == "/api/fs/list" -> json("entries" to JSONArray().put(json("name" to "notes.md", "path" to "/workspace/notes.md", "isDirectory" to false)))
                path.startsWith("/api/plugins/beacon/mobile/sessions") -> error("Native history must not use the optional plugin: $path")
                else -> json("ticket" to "fixture-single-use-ticket")
            }
            val status = if (path == CANONICAL_TICKET_PATH) 404 else if (voice) voiceStatus else if (history) historyStatus else if (path == "/api/sessions/stored-a") wire?.metadataStatus ?: if (wire?.savedRow == false) 404 else 200 else 200
            val response = Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(status).message("Fixture").apply {
                if (voice && voiceSetCookie != null) addHeader("Set-Cookie", voiceSetCookie)
            }.body((if (status == 200 || path == CANONICAL_TICKET_PATH) payload else json("detail" to "Fixture failure")).toString().toResponseBody("application/json".toMediaType())).build()
            val received = Cookie.parseAll(chain.request().url, response.headers)
            if (received.isNotEmpty()) jar.saveFromResponse(chain.request().url, received)
            response
        }
    }
    @Test fun chatApprovalMenuCannotWriteAnyProfileMode() = runBlocking {
        val wire = Wire().apply { sessionBypass = true }; val c = client(wire)
        for (mode in nativeApprovalModes) {
            assertTrue(runCatching { c.call("/api/approval/mode", method = "POST", data = json("session_id" to "stored-a", "mode" to mode, "scope_key" to c.scope.session("stored-a").key)) }.isFailure)
        }
        assertTrue(wire.sent.isEmpty())
        c.call("/api/approval/mode", method = "POST", data = json("session_id" to "stored-a", "yolo" to false, "scope_key" to c.scope.session("stored-a").key))
        val writes = wire.sent.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
        assertEquals(1, writes.size)
        assertEquals("yolo", writes.single().string("key"))
        assertEquals("session", writes.single().string("scope"))
        assertEquals("manual", wire.approvalMode)
        c.closeNative()
    }
    @Test fun passiveApprovalReadIsLazyAndCannotClaimAnUnreportedBypassIsOff() = runBlocking {
        val wire = Wire().apply { resumeYoloPresent = false; savedYolo = false }; val c = client(wire)
        val result = c.get("/api/approval/mode", mapOf("session_id" to "stored-a"))
        assertEquals("manual", result.string("profile_mode"))
        assertFalse(result.getBoolean("session_status_known"))
        assertTrue(result.isNull("session_bypass"))
        val resumes = wire.sent.filter { it.string("method") == "session.resume" }
        assertEquals(1, resumes.size)
        assertTrue(resumes.single().getJSONObject("params").getBoolean("lazy"))
        assertTrue(resumes.single().getJSONObject("params").getBoolean("omit_messages"))
        assertTrue(wire.sent.none { it.string("method") == "config.set" })
        c.closeNative()
    }
    @Test fun connectionAuthorityUsesItsReadyCapabilityWithoutAttachingASession() = runBlocking {
        for (capability in listOf(null, false, true)) {
            val wire = Wire().apply { readyPayload = json().apply { capability?.let { put("session_authority", it) } } }
            val c = client(wire)
            try {
                repeat(2) { assertEquals(capability == true, c.nativeSessionAuthority()) }
                assertEquals(1, wire.requests.size)
                assertEquals(listOf("client.capabilities"), wire.sent.map { it.string("method") })
                assertEquals(0, c.nativeSessionSnapshot().length())
            } finally { c.closeNative() }
        }
    }
    @Test fun invalidReadinessCannotSelectALegacyControlPath() = runBlocking {
        for (payload in listOf(null, json("session_authority" to "false"), json("session_authority" to JSONObject.NULL))) {
            for (control in listOf("approval", "archive", "stop")) {
                val wire = Wire().apply { readyPayload = payload }; val c = client(wire)
                try {
                    val error = runCatching {
                        when (control) {
                            "approval" -> c.get("/api/approval/mode", mapOf("session_id" to "stored-a"))
                            "archive" -> c.post("/api/session/archive", json("session_id" to "stored-a", "archived" to false))
                            else -> c.get("/api/chat/cancel", mapOf("stream_id" to "runtime-a"))
                        }
                    }.exceptionOrNull()
                    assertTrue("$control must reject unknown readiness: $error", error is IOException)
                    assertTrue(wire.sent.none { it.string("method") in setOf("session.resume", "session.create", "session.archive", "session.set_hidden", "session.interrupt") })
                } finally { c.closeNative() }
            }
        }
    }
    @Test fun missingReadinessFailsWithoutAttachingOrInterruptingASession() = runBlocking {
        val wire = Wire().apply { emitReady = false }; val c = client(wire)
        try {
            val error = withTimeout(6_000) { runCatching { c.get("/api/chat/cancel", mapOf("stream_id" to "runtime-a")) }.exceptionOrNull() }
            assertTrue(error is IOException && error.message.orEmpty().contains("readiness"))
            assertEquals(listOf("client.capabilities"), wire.sent.map { it.string("method") })
        } finally { c.closeNative() }
    }
    @Test fun authorityReadRejectsAConnectionOrIdentityChangedWhileAwaitingReady() = runBlocking {
        for (change in listOf("connection", "identity")) {
            val wire = Wire().apply { emitReady = false }; val c = client(wire)
            try {
                val pending = async { runCatching { c.nativeSessionAuthority() }.exceptionOrNull() }
                withTimeout(2_000) { wire.opened.await() }
                yield()
                wire.ready(json("session_authority" to true))
                if (change == "connection") c.closeNative()
                else {
                    // Invalidate the same generation used by real identity changes without also closing the socket.
                    val generation = BeaconClient::class.java.getDeclaredField("scopeGeneration").apply { isAccessible = true }.get(c) as java.util.concurrent.atomic.AtomicLong
                    generation.incrementAndGet()
                }
                assertTrue("$change must invalidate the completed readiness value", withTimeout(2_000) { pending.await() } is IOException)
                assertEquals(listOf("client.capabilities"), wire.sent.map { it.string("method") })
            } finally { c.closeNative() }
        }
    }
    @Test fun profileManualAndAutoCanOnlyBeChangedThroughProfileSettings() = runBlocking {
        val wire = Wire(); val c = client(wire)
        for (mode in listOf("manual", "smart")) {
            val result = c.call("/api/profile/approval-mode", method = "POST", data = json("mode" to mode, "scope_key" to c.scope.key))
            assertEquals(mode, result.string("value"))
        }
        assertTrue(runCatching { c.call("/api/profile/approval-mode", method = "POST", data = json("mode" to "off", "scope_key" to c.scope.key)) }.isFailure)
        assertTrue(runCatching { c.call("/api/profile/approval-mode", method = "POST", data = json("mode" to "manual", "scope_key" to c.scope.key, "session_id" to "stored-a")) }.isFailure)
        val writes = wire.sent.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
        assertEquals(2, writes.size)
        assertTrue(writes.all { it.string("key") == "approvals.mode" && !it.has("session_id") && it.string("profile") == "work" })
        c.closeNative()
    }
    @Test fun approvalReadUsesTheSavedYoloWhenResumeOmitsIt() = runBlocking {
        val wire = Wire().apply { resumeYoloPresent = false; savedYolo = true }; val c = client(wire)
        val result = c.get("/api/approval/mode", mapOf("session_id" to "stored-a"))
        assertTrue(result.getBoolean("session_status_known"))
        assertTrue(result.getBoolean("session_bypass"))
        wire.savedRow = false
        val unsaved = c.get("/api/approval/mode", mapOf("session_id" to "stored-a"))
        assertFalse("An unreported effective bypass is unknown", unsaved.getBoolean("session_status_known"))
        assertTrue(unsaved.isNull("session_bypass"))
        c.closeNative()
    }
    @Test fun perChatYoloWriteIsConfirmedByTheSavedFlagWhenResumeOmitsIt() = runBlocking {
        val wire = Wire().apply { resumeYoloPresent = false; yoloAcknowledgement = "1" }; val c = client(wire)
        val written = c.call("/api/approval/mode", method = "POST", data = json("session_id" to "stored-a", "yolo" to true, "scope_key" to c.scope.session("stored-a").key))
        assertTrue(written.getBoolean("session_status_known"))
        assertTrue(written.getBoolean("session_bypass"))
        val beforeRefresh = wire.requests.count { it.url.encodedPath == "/api/ws" }
        val refreshed = c.get("/api/approval/mode", mapOf("session_id" to "stored-a"))
        assertEquals(beforeRefresh + 1, wire.requests.count { it.url.encodedPath == "/api/ws" })
        assertTrue(refreshed.getBoolean("session_status_known"))
        assertTrue(refreshed.getBoolean("session_bypass"))
        val write = wire.sent.single { it.getString("method") == "config.set" }.getJSONObject("params")
        assertEquals("yolo", write.getString("key")); assertEquals("1", write.getString("value"))
        assertEquals("session", write.getString("scope")); assertEquals("runtime-a", write.getString("session_id"))
        c.closeNative()
    }
    @Test fun profileManualModeDoesNotHideAConversationBypass() = runBlocking {
        val wire = Wire().apply { sessionBypass = true; ignoreYoloWrite = true }; val c = client(wire)
        val result = c.get("/api/approval/mode", mapOf("session_id" to "stored-a"))
        assertEquals("off", result.getString("value")); assertEquals("manual", result.getString("profile_mode"))
        assertTrue(result.getBoolean("session_bypass")); assertEquals("stored-a", result.getString("session_id"))
        assertTrue(runCatching { c.call("/api/approval/mode", method="POST", data=json("session_id" to "stored-a", "mode" to "manual", "scope_key" to c.scope.session("stored-a").key)) }.isFailure)
        c.closeNative()
    }
    @Test fun perChatYoloUsesRuntimeSessionAndRefreshesItsEffectiveState() = runBlocking {
        val wire = Wire().apply { yoloAcknowledgement = "1" }; val c = client(wire)
        val result = c.call("/api/approval/mode", method = "POST", data = json("session_id" to "stored-a", "yolo" to true, "scope_key" to c.scope.session("stored-a").key))
        val write = wire.sent.single { it.getString("method") == "config.set" }.getJSONObject("params")
        assertEquals("yolo", write.getString("key")); assertEquals("1", write.getString("value"))
        assertEquals("session", write.getString("scope")); assertEquals("runtime-a", write.getString("session_id"))
        assertTrue(result.getBoolean("session_bypass")); assertEquals("manual", result.getString("profile_mode"))
        assertEquals("stored-a", result.getString("session_id"))
        c.closeNative()
    }
    @Test fun perChatYoloRejectsAFalseEnableEcho() = runBlocking {
        val wire = Wire().apply { yoloAcknowledgement = "0" }; val c = client(wire)
        assertTrue(runCatching { c.call("/api/approval/mode", method = "POST", data = json("session_id" to "stored-a", "yolo" to true, "scope_key" to c.scope.session("stored-a").key)) }.isFailure)
        val write = wire.sent.single { it.getString("method") == "config.set" }.getJSONObject("params")
        assertEquals("yolo", write.getString("key")); assertEquals("1", write.getString("value"))
        assertFalse(wire.sent.any { it.getString("method") == "config.set" && it.getJSONObject("params").getString("key") == "approvals.mode" })
        c.closeNative()
    }
    @Test fun perChatYoloCanBeDisabledToRestoreProfilePolicy() = runBlocking {
        val wire = Wire().apply { sessionBypass = true }; val c = client(wire)
        val result = c.call("/api/approval/mode", method = "POST", data = json("session_id" to "stored-a", "yolo" to false, "scope_key" to c.scope.session("stored-a").key))
        val write = wire.sent.single { it.getString("method") == "config.set" }.getJSONObject("params")
        assertEquals("yolo", write.getString("key")); assertEquals("0", write.getString("value"))
        assertEquals("runtime-a", write.getString("session_id")); assertEquals("session", write.getString("scope"))
        assertFalse(result.getBoolean("session_bypass")); assertEquals("manual", result.getString("value"))
        c.closeNative()
    }
    @Test fun approvalModeNeverChangesIfNativeBypassWasNotDisabled() = runBlocking {
        val wire = Wire().apply { yoloAcknowledgement = "1" }; val c = client(wire)
        assertTrue(runCatching { c.call("/api/approval/mode", method="POST", data=json("session_id" to "stored-a", "mode" to "smart", "scope_key" to c.scope.session("stored-a").key)) }.isFailure)
        assertFalse(wire.sent.any { it.getString("method") == "config.set" && it.getJSONObject("params").getString("key") == "approvals.mode" })
        c.closeNative()
    }
    @Test fun approvalsDoNotReportSuccessWhenEffectiveReadbackDiffers() = runBlocking {
        val wire = Wire().apply { ignoreApprovalWrite = true }; val c = client(wire)
        assertTrue(runCatching { c.call("/api/profile/approval-mode", method="POST", data=json("mode" to "smart", "scope_key" to c.scope.key)) }.isFailure)
        assertEquals("manual", wire.approvalMode)
        c.closeNative()
    }
    @Test fun approvalsRejectUnknownModeExtraFieldsAndForeignProfileBeforeAnyNativeWrite() = runBlocking {
        val wire = Wire(); val c = client(wire)
        for (body in listOf(json("session_id" to "stored-a", "mode" to "always", "scope_key" to c.scope.session("stored-a").key),json("session_id" to "stored-a", "mode" to "off", "scope_key" to c.scope.session("stored-a").key, "scope" to "global"),json("session_id" to "stored-a", "yolo" to true, "scope_key" to "other-account"),json("session_id" to "other-session", "yolo" to true, "scope_key" to c.scope.session("stored-a").key))) {
            assertTrue(runCatching { c.call("/api/approval/mode", method="POST", data=body) }.isFailure)
        }
        assertTrue(runCatching { c.get("/api/approval/mode",mapOf("profile" to "other")) }.isFailure)
        assertTrue(wire.sent.isEmpty())
        wire.approvalMode="unknown-native-mode"
        assertTrue(runCatching { c.get("/api/approval/mode", mapOf("session_id" to "stored-a")) }.isFailure)
        assertFalse(wire.sent.any { it.getString("method") == "config.set" })
        c.closeNative()
    }

    @Test fun modelChangeRetainsBoundedSavedPhotosAndConfirmedLiveSettings() = runBlocking {
        val wire = Wire().apply {
            resumeWorking = true
            historyMessages = JSONArray().put(json("id" to 77, "role" to "user", "content" to JSONArray()
                .put(json("type" to "text", "text" to "Canonical photo\n@image:/workspace/original.png"))
                .put(json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,AQID")))))
                .put(json("id" to 78, "role" to "user", "content" to JSONArray()
                    .put(json("type" to "text", "text" to "Inline-only photo"))
                    .put(json("type" to "image_url", "image_url" to json("url" to "data:image/jpeg;base64,BAUG")))))
        }
        val c = client(wire)
        try {
            val session = c.post("/api/session/update", json("session_id" to "stored-a", "model" to "selected-model", "model_provider" to "fixture")).getJSONObject("session")
            assertEquals("selected-model", session.getString("model"))
            assertEquals("fixture", session.getString("model_provider"))
            assertEquals("medium", session.getString("reasoning_effort"))
            assertEquals("runtime-a", session.getString("runtime_session_id"))
            assertEquals("runtime-a", session.getString("active_stream_id"))
            assertEquals("working", session.getString("status"))
            assertEquals("stored-a", session.getString("session_id"))
            assertEquals("work", session.getString("profile"))
            val rows = session.getJSONArray("messages")
            assertEquals(2, rows.length())
            repeat(2) { index ->
                val row = rows.getJSONObject(index)
                assertTrue("Compact model-change history must retain its saved image receipt", row.optJSONArray("attachments")?.length() == 1)
                val attachment = row.getJSONArray("attachments").getJSONObject(0)
                val reference = resolveAttachmentReference(attachment, c.scope.session("stored-a")) as NativeReference.HistoryImage
                assertEquals(77L + index, reference.rowId)
                assertEquals(0, reference.imageIndex)
                val image = c.historyImage(reference)
                assertArrayEquals(if (index == 0) byteArrayOf(1, 2, 3) else byteArrayOf(4, 5, 6), image.bytes)
                assertEquals(if (index == 0) "image/png" else "image/jpeg", image.mime)
            }
            assertEquals(500, session.getInt("history_limit"))
            assertEquals("original.png", rows.getJSONObject(0).getJSONArray("attachments").getJSONObject(0).getString("name"))
            assertEquals("profile-model", wire.profileModel)
            assertTrue(wire.sent.filter { it.string("method") == "config.set" }.all { it.getJSONObject("params").string("scope") == "session" })
            assertTrue(wire.sent.filter { it.string("method") == "session.resume" }.all { !it.getJSONObject("params").getBoolean("inline_images") && !it.getJSONObject("params").getBoolean("omit_messages") })
            val reads = wire.httpRequests.filter { it.url.encodedPath.contains("/messages") }
            assertTrue(reads.isNotEmpty())
            assertTrue(reads.all { it.url.queryParameter("profile") == "work" })
            assertTrue(wire.httpRequests.none { it.url.encodedPath == "/api/fs/download" })
            assertTrue(wire.sent.none { it.string("method") in setOf("session.history", "prompt.submit") })
        } finally { c.closeNative() }
    }

    @Test fun modelChangeRejectsUnverifiedHistoryInsteadOfPublishingBareGatewayRows() = runBlocking {
        for (failure in listOf("metadata", "page", "profile")) {
            val wire = Wire().apply { unpersisted = true; metadataStatus = if (failure == "metadata") 403 else null; historyProfile = if (failure == "profile") "foreign" else "work" }
            val c = client(wire, historyStatus = if (failure == "page") 403 else 200)
            try {
                val error = runCatching { c.post("/api/session/update", json("session_id" to "stored-a", "model" to "selected-model")) }.exceptionOrNull()
                assertNotNull("An unverified transcript must not be published", error)
                if (failure != "profile") assertTrue(error is ApiFailure && error.status == 403)
                assertTrue(wire.sent.none { it.string("method") == "prompt.submit" })
            } finally { c.closeNative() }
        }
    }

    @Test fun modelChangeKeepsAnOwnedUnpromptedShellUsableBeforeItsRestRowExists() = runBlocking {
        for (marker in listOf(false, true)) {
            val wire = Wire().apply {
                unpersisted = true; savedRow = false
                if (marker) historyMessages.put(json("role" to "user", "content" to "Runtime model changed", "display_kind" to "model_switch"))
            }
            val c = client(wire)
            try {
                val session = runCatching { c.post("/api/session/update", json("session_id" to "stored-a", "model" to "selected-model", "model_provider" to "fixture")).getJSONObject("session") }
                    .getOrElse { throw AssertionError("A confirmed owned unprompted shell must not require a persisted REST row", it) }
                assertEquals("selected-model", session.getString("model"))
                assertEquals("runtime-a", session.getString("runtime_session_id"))
                assertEquals("stored-a", session.getString("session_id"))
                assertEquals(if (marker) 1 else 0, session.getJSONArray("messages").length())
                assertEquals("profile-model", wire.profileModel)
                assertTrue(wire.httpRequests.none { it.url.encodedPath.endsWith("/messages") })
                assertTrue(wire.sent.none { it.string("method") == "prompt.submit" })
            } finally { c.closeNative() }
        }
    }

    @Test fun modelChangeCannotTreatMissingPersistedOrRealUserHistoryAsAnEmptyShell() = runBlocking {
        for (unpersisted in listOf(false, true)) {
            val wire = Wire().apply {
                this.unpersisted = unpersisted; savedRow = false
                if (unpersisted) historyMessages.put(json("role" to "user", "content" to "An actual saved user message"))
            }
            val c = client(wire)
            try {
                val error = runCatching { c.post("/api/session/update", json("session_id" to "stored-a", "model" to "selected-model")) }.exceptionOrNull()
                assertTrue("A missing historical row remains an authority failure", error is ApiFailure && error.status == 404)
            } finally { c.closeNative() }
        }
    }

    @Test fun modelReasoningAndYoloWritesRemainSessionScoped() = runBlocking {
        val wire = Wire().apply { yoloAcknowledgement = "1" }; val c = client(wire)
        c.call("/api/session/update", method = "POST", data = json("session_id" to "stored-a", "model" to "chat-model", "model_provider" to "fixture"))
        c.call("/api/reasoning", method = "POST", data = json("session_id" to "stored-a", "effort" to "high"))
        c.call("/api/approval/mode", method = "POST", data = json("session_id" to "stored-a", "yolo" to true, "scope_key" to c.scope.session("stored-a").key))
        val writes = wire.sent.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
        assertEquals(listOf("model", "reasoning", "yolo"), writes.map { it.string("key") })
        assertTrue(writes.all { it.string("scope") == "session" && it.string("session_id") == "runtime-a" && it.string("profile") == "work" })
        assertEquals("manual", wire.approvalMode)
        c.closeNative()
    }

    /** A typed /model, /reasoning or /fast is this chat's own setting, never the profile's. A typed /reasoning is the composer's pick
     *  (BeaconViewModel.runSlashCommand calls setReasoning), so its level is written through /api/reasoning; a display preference there is local. */
    @Test fun configSlashCommandsUseSessionWritesAndRejectProfileMutation() = runBlocking {
        val wire = Wire(); val c = client(wire)
        for ((name, arg) in listOf("model" to "chat-model --provider fixture", "fast" to "normal")) {
            c.call("/api/commands/exec", method = "POST", data = json("session_id" to "stored-a", "name" to name, "argument" to arg))
        }
        c.post("/api/reasoning", json("session_id" to "stored-a", "effort" to "high"))
        val writes = wire.sent.filter { it.string("method") == "config.set" }.map { it.getJSONObject("params") }
        assertEquals(listOf("model", "fast", "reasoning"), writes.map { it.string("key") })
        assertTrue(writes.all { it.string("scope") == "session" && it.string("session_id") == "runtime-a" })
        // A level is a config write on the chat's own socket, never a command Hermes runs off this chat.
        assertTrue(wire.sent.none { it.string("method") in setOf("slash.exec", "command.dispatch") })
        val before = wire.sent.size
        for ((path, body) in listOf(
            "/api/reasoning" to json("session_id" to "stored-a", "effort" to "high", "display" to "hide"),
            "/api/commands/exec" to json("session_id" to "stored-a", "name" to "model", "argument" to "other --global"),
            "/api/commands/exec" to json("session_id" to "stored-a", "name" to "approvals", "argument" to "off"),
            "/api/commands/exec" to json("session_id" to "stored-a", "name" to "yolo", "argument" to "on"),
        )) { assertTrue(path, runCatching { c.post(path, body) }.isFailure) }
        assertEquals(before, wire.sent.size)
        c.closeNative()
    }

    @Test fun archiveMergesVerifiedHiddenChatsWithoutPinnedContaminationOrResumes() = runBlocking {
        val wire = Wire(); val c = client(wire)
        val rows = c.get("/api/sessions", mapOf("include_archived" to "1")).getJSONArray("sessions")
        assertEquals(1, rows.length())
        assertEquals("hidden", rows.getJSONObject(0).string("session_id"))
        assertTrue(rows.getJSONObject(0).getBoolean("archived"))
        assertTrue(wire.sent.none { it.string("method") == "session.resume" || it.string("method") == "session.create" })
        assertTrue(wire.sent.filter { it.string("method") == "session.list" }.all { it.getJSONObject("params").string("profile") == "work" })
        c.closeNative()
    }

    @Test fun unarchiveClearsBothHermesArchiveAndBeaconHiddenFlags() = runBlocking {
        val wire = Wire().apply { savedArchived = true }; val c = client(wire)
        val result = c.call("/api/session/archive", method = "POST", data = json("session_id" to "stored-a", "archived" to false))
        assertFalse(result.getBoolean("hidden"))
        assertFalse(wire.savedArchived)
        assertEquals(listOf("session.archive", "session.set_hidden"), wire.sent.filter { it.string("method") != "client.capabilities" }.map { it.string("method") })
        c.closeNative()
    }

    @Test fun aProcessBypassCannotBeReportedAsAskFirstAfterAFalseDisableEcho() = runBlocking {
        val wire = Wire().apply { sessionBypass = true; ignoreYoloWrite = true }; val c = client(wire)
        assertTrue(runCatching { c.call("/api/approval/mode", method = "POST", data = json("session_id" to "stored-a", "yolo" to false, "scope_key" to c.scope.session("stored-a").key)) }.isFailure)
        c.closeNative()
    }

    @Test fun createPublishesAckAndPassiveHistoryNeverResumesAnAgent() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire, 500)
        val created = c.post("/api/session/new")
        assertEquals("stored-a", created.getString("session_id"))
        assertTrue(created.getBoolean("acknowledged_shell"))
        assertEquals(listOf("client.capabilities", "session.create"), wire.sent.map { it.getString("method") })
        wire.sent.clear()
        val fetched = c.get("/api/session", mapOf("session_id" to "stored-a"))
        assertEquals("stored-a", fetched.getString("session_id"))
        assertEquals(0, wire.sent.count { it.getString("method") == "session.resume" })
        assertEquals(0, wire.sent.count { it.getString("method") == "session.history" })
        assertFalse(fetched.getBoolean("voice_transcripts_available"))
    }
    @Test fun guideUsesNativeCorrectionAndNeverPromptSubmit() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        val binding = c.nativeSession("stored-a")
        assertTrue(c.post("/api/chat/steer", json("session_id" to "stored-a", "runtime_session_id" to binding.runtimeSessionId, "text" to "correction")).getBoolean("accepted"))
        val before = wire.sent.size
        assertTrue(runCatching { c.post("/api/chat/steer", json("session_id" to "stored-a", "runtime_session_id" to binding.runtimeSessionId, "text" to "correction", "attachments" to JSONArray().put(json("id" to "media")))) }.isFailure)
        assertEquals(before, wire.sent.size)
        assertTrue(wire.sent.any { it.getString("method") == "session.steer" })
        assertTrue(wire.sent.none { it.getString("method") == "prompt.submit" })
    }
    @Test fun displayPreferenceCannotBecomeReasoningMutation() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        assertTrue(runCatching { c.post("/api/reasoning", json("session_id" to "stored-a", "display" to "hide")) }.isFailure)
        assertTrue(wire.sent.none { it.getString("method") == "config.set" })
        assertTrue(runCatching { c.post("/api/chat/start", json("message" to "missing selection")) }.isFailure)
        assertTrue(wire.sent.none { it.getString("method") == "session.create" })
    }
    /** Hermes' catalog for one profile: built-ins, a quick command, a plugin command and a skill (tui_gateway/command_discovery.py `command_catalog`). */
    private fun hermesCatalog() = json(
        "pairs" to JSONArray(listOf(listOf("/help", "Show available commands"), listOf("/new", "Start a new session"), listOf("/history", "Show conversation history"),
            listOf("/model", "Switch model"), listOf("/queue", "Queue a prompt"), listOf("/usage", "Show token usage"), listOf("/logs", "Show recent gateway log lines"),
            listOf("/standup", "exec: ./standup.sh"), listOf("/deploy", "Ship it"), listOf("/research", "Research a topic")).map { JSONArray(it) }),
        "categories" to JSONArray().put(json("name" to "User commands", "pairs" to JSONArray().put(JSONArray(listOf("/standup", "exec: ./standup.sh")))))
            .put(json("name" to "Plugin commands", "pairs" to JSONArray().put(JSONArray(listOf("/deploy", "Ship it"))))),
        "skills" to json("/research" to json("usage" to 1, "origin" to "local")),
    )
    @Test fun onASharedGatewayTheCatalogMarksTheBuiltInsItWillNotRunForThePhone() = runBlocking<Unit> {
        val wire = Wire().apply {
            readyPayload = json("session_authority" to true)
            catalog = hermesCatalog().put("commands", json("/new" to json("slash_exec" to false),
                "/history" to json("slash_exec" to false), "/queue" to json("slash_exec" to false), "/usage" to json("slash_exec" to true)))
        }
        val c = client(wire)
        try {
            val catalog = c.get("/api/commands/catalog", mapOf("session_id" to "stored-a"))
            val rows = catalog.getJSONArray("commands").let { list -> (0 until list.length()).map { list.getJSONObject(it) } }.associateBy { it.string("name") }
            assertEquals("stored-a", wire.sent.single { it.string("method") == "commands.catalog" }.getJSONObject("params").string("session_id"))
            assertEquals(setOf("new", "history"), rows.filterValues { it.has("runs") && !it.optBoolean("runs") }.keys)
            for (own in listOf("standup", "deploy", "research")) assertTrue(own, rows.getValue(own).optBoolean("own") && !rows.getValue(own).has("runs"))
        } finally { c.closeNative() }
    }
    @Test fun withoutASharedGatewayHermesRunsEveryBuiltInSoNoneIsMarked() = runBlocking<Unit> {
        val wire = Wire().apply { catalog = hermesCatalog() }; val c = client(wire)
        try {
            val catalog = c.get("/api/commands/catalog")
            val rows = catalog.getJSONArray("commands")
            assertEquals("Hermes' own groups reach the Commands page, in its order", listOf("User commands", "Plugin commands"),
                catalog.getJSONArray("categories").let { list -> (0 until list.length()).map { list.getJSONObject(it).getString("name") } })
            assertEquals(10, rows.length())
            assertTrue((0 until rows.length()).none { rows.getJSONObject(it).has("runs") })
        } finally { c.closeNative() }
    }
    @Test fun aFailedReadinessReadCannotCertifyTheUnscopedCommandList() = runBlocking {
        val wire = Wire().apply { emitReady = false; catalog = hermesCatalog() }
        val c = client(wire)
        try {
            val error = runCatching { c.get("/api/commands/catalog", mapOf("session_id" to "stored-a")) }.exceptionOrNull()
            assertTrue("A missing readiness answer must fail the catalogue read", error is IOException)
            assertTrue("The failed read must not ask for an unscoped substitute", wire.sent.none { it.string("method") == "commands.catalog" })
        } finally { c.closeNative() }
    }
    @Test fun aLegacyCatalogueNeverClaimsASessionItDidNotAskFor() = runBlocking {
        val wire = Wire().apply { catalog = hermesCatalog() }
        val c = client(wire)
        try {
            val catalog = c.get("/api/commands/catalog", mapOf("session_id" to "stored-a"))
            assertFalse(wire.sent.single { it.string("method") == "commands.catalog" }.getJSONObject("params").has("session_id"))
            assertEquals("The answer did not come from this chat", "", catalog.string("session_id"))
            assertEquals(false, catalog.opt("shared"))
        } finally { c.closeNative() }
    }
    @Test fun theCommandsWireMarksOnlyTheSkillInvocationWhenSettingsFindsABuiltInCollision() = runBlocking<Unit> {
        val wire = Wire().apply { catalog = hermesCatalog() }
        val client = client(wire)
        try {
            val commands = client.get("/api/commands/catalog").rows("commands")
            val research = NativeSkill("research", "Research a topic", "test", true, "synthetic")
            val collisions = listOf("model" to true, "model" to false, "Model" to true)
            for ((name, enabled) in collisions) {
                val skills = listOf(NativeSkill(name, "A different model skill", "test", enabled, "synthetic"), research)
                val entries = settingsSearchEntries(skills, emptyList(), commands)
                assertTrue("$name enabled=$enabled", entries.any { it.label == "/model" && it.route == "Commands" && it.detail == "Change model" })
                assertTrue(entries.none { it.label == "/research" && it.route == "Commands" })
            }
            assertTrue(settingsSearchEntries(listOf(NativeSkill("model", "", "test", false, "synthetic")), emptyList(), commands)
                .any { it.label == "/research" && it.route == "Commands" })
        } finally { client.closeNative() }
    }
    @Test fun onASharedGatewayACommandRunsThroughSlashExecLikeHermesOwnClients() = runBlocking<Unit> {
        val wire = Wire().apply { readyPayload = json("session_authority" to true); canonicalResume = true }; val c = client(wire)
        try {
            c.post("/api/commands/exec", json("session_id" to "stored-a", "name" to "help", "argument" to ""))
            c.post("/api/commands/exec", json("session_id" to "stored-a", "name" to "/usage", "argument" to "  "))
            c.post("/api/commands/exec", json("session_id" to "stored-a", "name" to "title", "argument" to "Trip plan"))
            val runs = wire.sent.filter { it.string("method") == "slash.exec" }.map { it.getJSONObject("params") }
            assertEquals(listOf("help", "usage", "title Trip plan"), runs.map { it.string("command") })
            assertTrue(runs.all { it.string("session_id") == "stored-a" })
            assertTrue(wire.sent.none { it.string("method") == "command.dispatch" })
        } finally { c.closeNative() }
    }
    /** Review R26 Should 1: without a shared gateway, slash.exec would run a client-run command such as /new in Hermes' slash worker, not in this chat. */
    @Test fun withoutASharedGatewayACommandGoesToCommandDispatchNeverToTheSlashWorker() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        try {
            c.post("/api/commands/exec", json("session_id" to "stored-a", "name" to "new", "argument" to ""))
            c.post("/api/commands/exec", json("session_id" to "stored-a", "name" to "research", "argument" to "tides"))
            val dispatched = wire.sent.filter { it.string("method") == "command.dispatch" }.map { it.getJSONObject("params") }
            assertEquals(listOf("new" to "", "research" to "tides"), dispatched.map { it.string("name") to it.string("arg") })
            assertTrue(dispatched.all { it.string("session_id") == "runtime-a" })
            assertTrue(wire.sent.none { it.string("method") == "slash.exec" })
        } finally { c.closeNative() }
    }
    @Test fun aCommandHermesRefusesIsNotAskedAgainAndSaysItWorksOnlyOnAComputer() = runBlocking<Unit> {
        // A shared gateway refuses what it does not run with unsupported_command, code 4001 (gateway/session_commands.py:456-458, session_controls.py:369-373).
        val wire = Wire().apply { readyPayload = json("session_authority" to true); canonicalResume = true; rpcErrors["slash.exec"] = 4001 to "unsupported_command" }; val c = client(wire)
        try {
            val error = runCatching { c.post("/api/commands/exec", json("session_id" to "stored-a", "name" to "history", "argument" to "")) }.exceptionOrNull()
            assertTrue("$error", error is ApiFailure)
            assertEquals("This command works only on a computer.", appErrorText(error!!))
            assertTrue(wire.sent.none { it.string("method") == "command.dispatch" })
        } finally { c.closeNative() }
    }
    /** A shared gateway answers with the code (gateway/session_tui_config.py), an older one with its sentence (tui_gateway/methods_config_set.py). */
    @Test fun fastOnAModelWithoutItNamesTheReason() = runBlocking<Unit> {
        for ((code, said) in listOf(4001 to "fast_unavailable", 4002 to "fast mode is not available for this model")) {
            val wire = Wire().apply { readyPayload = json("session_authority" to true); canonicalResume = true; rpcErrors["config.set"] = code to said }; val c = client(wire)
            try {
                val error = runCatching { c.post("/api/commands/exec", json("session_id" to "stored-a", "name" to "fast", "argument" to "fast")) }.exceptionOrNull()
                assertEquals("This model has no fast mode.", appErrorText(error!!))
            } finally { c.closeNative() }
        }
    }
    @Test fun catalogBrowsingDoesNotCreateAndArchivedSearchUsesBoundedIdentities() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        val catalog = c.get("/api/commands/catalog")
        assertEquals("help", catalog.getJSONArray("commands").getJSONObject(0).getString("name"))
        assertEquals(listOf("client.capabilities", "commands.catalog"), wire.sent.map { it.getString("method") })
        val archive = c.get("/api/sessions", mapOf("include_archived" to "1"))
        assertEquals(1, archive.getJSONArray("sessions").length())
        assertEquals("hidden", archive.getJSONArray("sessions").getJSONObject(0).getString("session_id"))
        assertTrue(archive.getJSONArray("sessions").getJSONObject(0).getBoolean("archived"))
        assertEquals(200, archive.getInt("limit"))
        assertEquals(0, c.get("/api/sessions/search", mapOf("q" to "not-searchable")).getJSONArray("sessions").length())
        assertEquals(1, c.get("/api/sessions/search", mapOf("q" to "Visible title")).getJSONArray("sessions").length())
        assertTrue(wire.sent.none { it.getString("method") == "session.create" })
    }
    @Test(timeout = 10000) fun aVerifiedSecurePromptUsesItsOriginalSocketOnlyOnce() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = launch { gateway.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
        try {
            withTimeout(3000) { while (wire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            wire.secureRequest("secure-1", "vault.code", json("session_id" to binding.runtimeSessionId, "site" to "example.test", "hint" to "Authenticator"))
            val shown = withTimeoutOrNull(1500) { prompts.receive() }
            assertNotNull("A verified, session-bound prompt reaches the secure form", shown)
            assertFalse(shown.toString().contains("123456"))
            val marker = shown!!.getJSONObject("params").getString("secure_connection")
            assertTrue("The form is bound to the delivering socket", marker.isNotBlank())
            val other = NativeGateway(c.forAuthorizedProfile("other"), wire)
            try { assertTrue(runCatching { other.answerServerRequest("vault.code", "secure-1", binding.runtimeSessionId, json("value" to "123456", "secure_connection" to marker)) }.isFailure) }
            finally { other.close() }
            assertTrue(gateway.answerServerRequest("vault.code", "secure-1", binding.runtimeSessionId, json("value" to "123456", "secure_connection" to marker)).optBoolean("ok"))
            val answers = wire.sent.filter { !it.has("method") && it.optString("id") == "secure-1" && it.has("result") }
            assertEquals(1, answers.size)
            assertEquals("123456", answers.single().getJSONObject("result").getString("value"))
            assertTrue("The response is single-use", runCatching { gateway.answerServerRequest("vault.code", "secure-1", binding.runtimeSessionId, json("value" to "123456", "secure_connection" to marker)) }.isFailure)
            wire.secureRequest("secure-1", "vault.code", json("session_id" to binding.runtimeSessionId, "site" to "example.test"))
            assertNull("A retired request cannot be reopened", withTimeoutOrNull(250) { prompts.receive() })
            assertEquals(1, wire.requests.size)
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
    }

    @Test(timeout = 10000) fun aSecurePromptNeedsNoPluginRouteAndCancellationRetiresTheRequest() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = launch { gateway.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
        try {
            withTimeout(3000) { while (wire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            wire.secureRequest("secure-cancel", "vault.code", json("session_id" to binding.runtimeSessionId, "site" to "example.test"))
            val shown = withTimeoutOrNull(1500) { prompts.receive() }
            assertNotNull("Hermes' own question reaches the phone with no plugin route involved", shown)
            assertTrue("The app asked no plugin route", wire.httpRequests.none { it.url.encodedPath.startsWith("/api/plugins/beacon/mobile/vault") })
            wire.cancelRequest("secure-cancel", "vault.code")
            val marker = shown!!.getJSONObject("params").optString("secure_connection")
            assertTrue(runCatching { gateway.answerServerRequest("vault.code", "secure-cancel", binding.runtimeSessionId, json("value" to "123456", "secure_connection" to marker)) }.isFailure)
            assertTrue(wire.sent.none { !it.has("method") && it.optString("id") == "secure-cancel" && it.has("result") })
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
    }

    @Test(timeout = 10000) fun eachSecurePromptKeepsHermesOwnWindowNotAShorterOne() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = launch { gateway.events { if (it.optString("method").startsWith("vault.")) prompts.send(it) } }
        try {
            withTimeout(3000) { while (wire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            val windows = mapOf("vault.save_login" to 180_000L, "vault.code" to 180_000L, "vault.unlock_prompt" to 120_000L)
            windows.entries.forEachIndexed { index, (method, expected) ->
                val params = json("session_id" to binding.runtimeSessionId)
                when (method) {
                    "vault.save_login" -> params.put("origin", "https://example.test").put("site", "example.test")
                    "vault.code" -> params.put("site", "example.test")
                    else -> params.put("backend", "onepassword").put("display_name", "1Password")
                }
                val before = System.nanoTime() / 1_000_000
                wire.secureRequest("window-$index", method, params)
                val left = withTimeout(3000) { prompts.receive() }.getJSONObject("params").getLong("secure_expires_ms") - before
                assertTrue("$method keeps Hermes' ${expected / 1000} s, not a shorter one (left $left ms)", left in (expected - 5_000)..(expected + 1_000))
            }
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
    }

    @Test(timeout = 10000) fun aQuestionOpenWhenTheScreenStopsListeningComesBackOnReplayWithItsOriginalDeadline() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        var collector = launch { gateway.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
        try {
            withTimeout(3000) { while (wire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            wire.secureRequest("held-1", "vault.code", json("session_id" to binding.runtimeSessionId, "site" to "example.test"))
            val first = withTimeout(3000) { prompts.receive() }.getJSONObject("params")
            collector.cancelAndJoin() // the app leaves the screen: the chat stops collecting
            assertTrue("A question nobody can see cannot be answered", runCatching { gateway.answerServerRequest("vault.code", "held-1", binding.runtimeSessionId,
                json("value" to "123456", "secure_connection" to first.getString("secure_connection"))) }.isFailure)
            assertTrue("Hermes was not told 'no'", wire.sent.none { !it.has("method") && it.optString("id") == "held-1" })
            delay(30)
            wire.openRequests = JSONArray().put(json("id" to "held-1", "method" to "vault.code", "params" to json("session_id" to binding.runtimeSessionId, "site" to "example.test")))
            collector = launch { gateway.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
            val again = withTimeout(3000) { prompts.receive() }.getJSONObject("params")
            assertEquals("The same question returns", "example.test", again.getString("site"))
            assertEquals("It keeps Hermes' original deadline", first.getLong("secure_expires_ms"), again.getLong("secure_expires_ms"))
            assertTrue(gateway.answerServerRequest("vault.code", "held-1", binding.runtimeSessionId, json("value" to "123456", "secure_connection" to again.getString("secure_connection"))).optBoolean("ok"))
            assertEquals(1, wire.sent.count { !it.has("method") && it.optString("id") == "held-1" && it.has("result") })
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
    }

    @Test(timeout = 10000) fun aQuestionThatArrivesWhileNoScreenListensTellsTheAppOnceAndWaitsInTheQueue() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val told = java.util.concurrent.CopyOnWriteArrayList<String>()
        NativeGateway.secureAwaiting = { _, method, _, _ -> told += method }
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        try {
            wire.secureRequest("away-1", "vault.save_login", json("session_id" to binding.runtimeSessionId, "origin" to "https://example.test", "site" to "example.test"))
            withTimeout(3000) { while (told.isEmpty()) yield() }
            assertEquals(listOf("vault.save_login"), told.toList())
            val collector = launch { gateway.events { if (it.optString("method") == "vault.save_login") prompts.send(it) } }
            try {
                val shown = withTimeout(3000) { prompts.receive() }.getJSONObject("params")
                assertEquals("The queued question is delivered when the app returns", "https://example.test", shown.getString("origin"))
                assertEquals("Being listened to, it does not tell the app again", 1, told.size)
            } finally { collector.cancelAndJoin() }
        } finally { NativeGateway.secureAwaiting = null; gateway.close(); c.closeNative() }
    }

    @Test(timeout = 10000) fun aWithdrawalReachesTheHeldNoticesWithoutAViewer() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val removed = mutableListOf<Triple<Scope, String, String>>()
        val prior = NativeGateway.secureWithdrawn
        NativeGateway.secureWithdrawn = { scope, method, id -> removed.add(Triple(scope, method, id)) }
        try {
            val binding = gateway.session("stored-a")
            wire.secureRequest("srq-away", "vault.code", json("session_id" to binding.runtimeSessionId, "site" to "example.test"))
            wire.cancelRequest("srq-other", "clarify")
            wire.cancelRequest("srq-away", "vault.code")
            assertEquals(listOf(Triple(c.scope.session("stored-a"), "vault.code", "srq-away")), removed)
        } finally { NativeGateway.secureWithdrawn = prior; gateway.close(); c.closeNative() }
    }

    /**
     * steer-129 part 5: the app's own socket stays open between requests, and nothing reads its events on the chat path. A long reply fills its
     * queue (that once dropped the socket), and a question Hermes also sends it then has no room. The socket stays, bound; a request on it
     * answers there; and a reader that starts later shows the question once (from Hermes' replay) and answers it once, on the same socket.
     */
    @Test(timeout = 10000) fun theAppsOwnSocketWithNoReaderOutlivesAFullEventQueue() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        try {
            val binding = gateway.session("stored-a")
            repeat(NATIVE_EVENT_QUEUE + 44) { wire.event(binding.runtimeSessionId, it + 2) }
            val question = json("session_id" to binding.runtimeSessionId, "site" to "example.test")
            wire.secureRequest("flood-1", "vault.code", question)
            assertEquals("medium", gateway.rpc("config.get", json("key" to "reasoning")).string("value"))
            assertTrue("still bound", gateway.hasLiveBinding("stored-a"))
            assertEquals("on the same socket", 1, wire.requests.size)
            wire.openRequests = JSONArray().put(json("id" to "flood-1", "method" to "vault.code", "params" to question))
            val seen = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val questions = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val collector = launch { gateway.events { if (it.optString("method") == "vault.code") questions.send(it) else seen.send(it) } }
            try {
                val shown = withTimeout(3000) { questions.receive() }.getJSONObject("params")
                assertTrue(gateway.answerServerRequest("vault.code", "flood-1", binding.runtimeSessionId, json("value" to "123456", "secure_connection" to shown.getString("secure_connection"))).optBoolean("ok"))
                // Past the queue (its first events kept, the rest dropped): the next live event, or the gap Hermes' replay fills, has been read.
                wire.event(binding.runtimeSessionId, NATIVE_EVENT_QUEUE + 2)
                withTimeout(3000) { while (true) { val f = seen.receive(); if (f.optString("method") == "reconciliation.required" || f.optJSONObject("params")?.let { it.optLong(JOINED_SEQ, it.optLong("seq")) } == NATIVE_EVENT_QUEUE + 2L) break } }
                assertTrue("shown once", questions.tryReceive().isFailure)
                assertEquals("answered once", 1, wire.sent.count { !it.has("method") && it.optString("id") == "flood-1" && it.has("result") })
                assertEquals("still on the same socket", 1, wire.requests.size)
            } finally { collector.cancelAndJoin() }
        } finally { gateway.close(); c.closeNative() }
    }

    /** steer-129 part 6: the app's socket kept through a short stay in the background answers Hermes' ping once, before its next request, and stays. */
    @Test(timeout = 10000) fun aSocketKeptThroughTheBackgroundIsCheckedOnceAndKept() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        try {
            gateway.session("stored-a")
            gateway.markKept()
            repeat(2) { assertEquals("medium", gateway.rpc("config.get", json("key" to "reasoning")).string("value")) }
            assertEquals("checked once, first", listOf("ping", "config.get", "config.get"), wire.sent.mapNotNull { it.optString("method").ifBlank { null } }.dropWhile { it != "ping" })
            assertEquals("on the same socket", 1, wire.requests.size)
            assertTrue("still bound", gateway.hasLiveBinding("stored-a"))
        } finally { gateway.close(); c.closeNative() }
    }

    /**
     * REVIEW-DELTA7-129 SHOULD 2: a canonical kept-socket probe is answered with 4001 invalid_params, and that refusal is proof of life: the request
     * goes on the same socket. If the catch ever stops treating a refusal as an answer, this socket is ended and the request opens a new one.
     */
    @Test(timeout = 10000) fun aKeptSocketAnsweredOnlyWithARefusalStillCarriesTheRequest() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        try {
            gateway.session("stored-a")
            gateway.markKept()
            assertEquals("medium", gateway.rpc("config.get", json("key" to "reasoning")).string("value"))
            assertEquals("the refusal was the answer: one socket", 1, wire.requests.size)
            assertEquals("checked once, first", listOf("ping", "config.get"), wire.sent.mapNotNull { it.optString("method").ifBlank { null } }.dropWhile { it != "ping" })
            assertTrue("still bound", gateway.hasLiveBinding("stored-a"))
        } finally { gateway.close(); c.closeNative() }
    }

    /**
     * REVIEW-DELTA7-129 SHOULD 3, scenario B, and REVIEW-DELTA8-129 S1: two models live in one process (the activity's and the assist overlay's). The activity
     * keeps A through its grace while the overlay shows B in front: each socket follows only its own model's chat, so neither makes the other look off screen.
     * There is no process-wide chat on screen any more (BusyTurnSendUiTest.anotherModelsChatInFrontLeavesThisModelsGraceAlone is the device case).
     */
    @Test(timeout = 15000) fun aKeptChatBelongsToTheModelWhoseClientKeptIt() = runBlocking<Unit> {
        val a = client(Wire())
        val b = client(Wire().apply { resumeStoredId = "assistant-chat" })
        try {
            a.nativeSession("stored-a")
            b.nativeSession("assistant-chat")
            a.nativeKeptChat(a.scope.session("stored-a"))
            b.nativeKeptChat(b.scope.session("assistant-chat"))
            assertFalse("the activity's kept chat is still its own", a.nativeOffScreen())
            assertFalse("the overlay's chat in front is its own", b.nativeOffScreen())
            a.nativeKeptChat(null)
            assertTrue("a model that shows and keeps nothing lets its socket go", a.nativeOffScreen())
            assertFalse("the overlay's is untouched", b.nativeOffScreen())
        } finally { a.closeNative(); b.closeNative() }
    }

    /** steer-129 part 6: a kept socket that no longer answers (a frozen app, a changed network) is ended; the next request goes on a new one. */
    @Test(timeout = 15000) fun aKeptSocketThatNoLongerAnswersIsReplacedBeforeTheNextRequest() = runBlocking<Unit> {
        val wire = Wire().apply { silentMethods += "ping" }; val c = client(wire); val gateway = NativeGateway(c, wire)
        try {
            gateway.session("stored-a")
            gateway.markKept()
            assertEquals("medium", gateway.rpc("config.get", json("key" to "reasoning")).string("value"))
            assertEquals("a new socket", 2, wire.requests.size)
            assertFalse("the binding went with its socket", gateway.hasLiveBinding("stored-a"))
        } finally { gateway.close(); c.closeNative() }
    }

    /** steer-129 part 6: a turn on a kept socket that no longer answers is refused before anything is sent: never in doubt. */
    @Test(timeout = 15000) fun aTurnOnAKeptSocketThatNoLongerAnswersIsNeverSent() = runBlocking<Unit> {
        val wire = Wire().apply { silentMethods += "ping" }; val c = client(wire); val gateway = NativeGateway(c, wire)
        try {
            val binding = gateway.session("stored-a")
            val lease = gateway.turnLease("stored-a")
            gateway.markKept()
            val error = runCatching { gateway.turnRpc(lease, "prompt.submit", json("session_id" to binding.runtimeSessionId, "text" to "hello")) }.exceptionOrNull()
            assertTrue("refused as not sent: $error", error is NativeTurnNotSent)
            assertEquals(0, wire.sent.count { it.optString("method") == "prompt.submit" })
        } finally { gateway.close(); c.closeNative() }
    }

    /** steer-129 part 7: a turn on a socket that has heard nothing for [NATIVE_TURN_CHECK_IDLE_MS] is checked first; a silent one (Hermes' host gone unseen) never takes it. */
    @Test(timeout = 15000) fun aTurnOnASocketSilentLongerThanTheCheckIsNeverSent() = runBlocking<Unit> {
        val wire = Wire().apply { silentMethods += "ping" }; val c = client(wire); val gateway = NativeGateway(c, wire)
        val real = idleSocketNowMs
        try {
            val binding = gateway.session("stored-a")
            val lease = gateway.turnLease("stored-a")
            idleSocketNowMs = { real() + NATIVE_TURN_CHECK_IDLE_MS + 1 }
            val error = runCatching { gateway.turnRpc(lease, "prompt.submit", json("session_id" to binding.runtimeSessionId, "text" to "hello")) }.exceptionOrNull()
            assertTrue("refused as not sent: $error", error is NativeTurnNotSent)
            assertEquals(0, wire.sent.count { it.optString("method") == "prompt.submit" })
        } finally { idleSocketNowMs = real; gateway.close(); c.closeNative() }
    }

    /** steer-129 part 7: a turn on a socket that heard Hermes within [NATIVE_TURN_CHECK_IDLE_MS] goes at once, with no check (the fast paths). */
    @Test(timeout = 15000) fun aTurnOnASocketHeardRecentlyGoesWithoutACheck() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        try {
            val binding = gateway.session("stored-a")
            val lease = gateway.turnLease("stored-a")
            runCatching { gateway.turnRpc(lease, "prompt.submit", json("session_id" to binding.runtimeSessionId, "text" to "hello")) }
            assertEquals("no check first", 0, wire.sent.count { it.optString("method") == "ping" })
            assertEquals("the turn went", 1, wire.sent.count { it.optString("method") == "prompt.submit" })
        } finally { gateway.close(); c.closeNative() }
    }

    private fun connectionOf(gateway: NativeGateway): Any =
        NativeGateway::class.java.getDeclaredField("connection").apply { isAccessible = true }.get(gateway)
            ?: throw AssertionError("No Native connection")

    private fun fieldOf(target: Any, name: String): Any? =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)

    @Suppress("UNCHECKED_CAST")
    private fun composerViewModel(client: BeaconClient, streamId: String, saving: (() -> Boolean)? = null): Pair<BeaconViewModel, CoroutineScope> {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val vm = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, BeaconViewModel::class.java) as BeaconViewModel
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        fun set(name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
        set("viewModelScope", scope.withStorageFailures())
        listOf("clientDrawn", "sourceScopeDrawn", "cachedOwnerDrawn", "newChatDrawn").forEach { set(it, androidx.compose.runtime.mutableStateOf(Any())) }
        set("app", BeaconApplication())
        set("client", client)
        set("_chat", MutableStateFlow(ChatState(sessionId = "stored-a", streamId = streamId)))
        set("_composer", MutableStateFlow(TextFieldValue("")))
        set("_composerLimit", MutableStateFlow<String?>(null))
        set("_attachments", MutableStateFlow(emptyList<JSONObject>()))
        set("_ui", MutableStateFlow(AppState(authenticated = true)))
        set("composerRevision", 0L)
        set("composerEdits", 0L)
        set("pending", mutableMapOf<String, PendingSend>())
        set("sentComposerEdits", mutableMapOf<String, Pair<String, Long>>())
        set("foreground", true)
        if (saving != null) runCatching {
            BeaconViewModel::class.java.getDeclaredField("typingSavingForTest").apply { isAccessible = true }.set(vm, saving)
        }
        return vm to scope
    }

    @Test(timeout = 15000) fun aTypingCheckLeavesTheLineFreshForTheSend() = runBlocking<Unit> {
        val wire = Wire().apply { pingDelayMs = 300 }; val c = client(wire); val gateway = NativeGateway(c, wire)
        val real = idleSocketNowMs
        try {
            assertNull("no connection: no check", gateway.typingCheck())
            assertTrue("no connection: no ping or socket", wire.requests.isEmpty())
            val binding = gateway.session("stored-a"); val lease = gateway.turnLease("stored-a")
            assertNull("a fresh line is not due", gateway.typingCheck())
            idleSocketNowMs = { real() + NATIVE_TYPING_CHECK_MS + 1 }
            val check = requireNotNull(gateway.typingCheck())
            val checking = launch(start = CoroutineStart.UNDISPATCHED) { check() }
            withTimeout(3000) { wire.pingSent.await() }
            withTimeout(3000) { wire.pingAnswered.await() }
            checking.join()
            assertEquals("the turn goes on the checked line", "streaming", gateway.turnRpc(lease, "prompt.submit",
                json("session_id" to binding.runtimeSessionId, "text" to "hello")).optString("status"))
            val methods = wire.sent.mapNotNull { it.optString("method").ifBlank { null } }
            assertEquals("Send asks for no second ping", 1, methods.count { it == "ping" })
            assertTrue("ping answers before the prompt", methods.indexOf("ping") < methods.indexOf("prompt.submit"))
        } finally { idleSocketNowMs = real; gateway.close(); c.closeNative() }
    }

    /** A typing ping is sent and forgotten: while it is unanswered the socket stays quiet and nothing is pending; a late answer only refreshes heardAt. */
    @Test(timeout = 10000) fun aTypingCheckWithNoAnswerLeavesTheSocketAndTheNextSendGoesOnce() = runBlocking<Unit> {
        val wire = Wire().apply { holdPing = true }; val c = client(wire); val gateway = NativeGateway(c, wire)
        val real = idleSocketNowMs
        var checking: Job? = null
        try {
            val binding = gateway.session("stored-a"); val lease = gateway.turnLease("stored-a")
            val mine = connectionOf(gateway)
            val before = fieldOf(mine, "heardAt") as Long
            idleSocketNowMs = { real() + NATIVE_TYPING_CHECK_MS + 1 }
            val check = requireNotNull(gateway.typingCheck())
            checking = launch(start = CoroutineStart.UNDISPATCHED) { check() }
            withTimeout(3_000) { wire.pingSent.await() }
            assertTrue("the socket stands after no answer", gateway.hasLiveBinding("stored-a"))
            assertFalse("a typing check does not keep the socket", fieldOf(mine, "kept") as Boolean)
            assertTrue("quiet while the ping is out", gateway.quiet())
            assertTrue("nothing is pending while the ping is out", (fieldOf(mine, "pending") as Map<*, *>).isEmpty())
            assertFalse("the ping is unanswered", wire.pingAnswered.isCompleted)
            wire.releasePing()
            withTimeout(3_000) { wire.pingAnswered.await() }
            checking.join()
            assertTrue("no reach probe for a typing check", wire.httpRequests.none { it.url.encodedPath == "/api/status" })
            assertTrue("a late answer refreshes heardAt", (fieldOf(mine, "heardAt") as Long) > before)
            val answer = gateway.turnRpc(lease, "prompt.submit", json("session_id" to binding.runtimeSessionId, "text" to "hello"))
            assertEquals("streaming", answer.optString("status"))
            assertEquals("the next Send goes once", 1, wire.sent.count { it.optString("method") == "prompt.submit" })
            assertEquals("the late answer leaves Send no second ping", 1, wire.sent.count { it.optString("method") == "ping" })
        } finally { wire.releasePing(); checking?.cancel(); idleSocketNowMs = real; gateway.close(); c.closeNative() }
    }

    /** A Send and another request go while a typing ping is still unanswered. */
    @Test(timeout = 15000) fun aSendAndAnotherRequestDuringATypingCheckGoWithoutWaiting() = runBlocking<Unit> {
        val wire = Wire().apply { holdPing = true }; val c = client(wire); val gateway = NativeGateway(c, wire)
        val real = idleSocketNowMs
        var checking: Job? = null
        try {
            val binding = gateway.session("stored-a"); val lease = gateway.turnLease("stored-a")
            idleSocketNowMs = { real() + NATIVE_TYPING_CHECK_MS + 1 }
            val check = requireNotNull(gateway.typingCheck())
            checking = launch(start = CoroutineStart.UNDISPATCHED) { check() }
            withTimeout(3_000) { wire.pingSent.await() }
            val send = async {
                gateway.turnRpc(lease, "prompt.submit", json("session_id" to binding.runtimeSessionId, "text" to "hello"))
            }
            val other = async { gateway.rpc("config.get", json("key" to "reasoning")) }
            val sent = withTimeoutOrNull(1_000) { send.await() }
            val answer = withTimeoutOrNull(1_000) { other.await() }
            assertNotNull("Send is not held behind the check", sent)
            assertNotNull("another request is not held behind the check", answer)
            assertFalse("the check is still waiting for its answer", wire.pingAnswered.isCompleted)
            wire.releasePing()
            withTimeout(3_000) { checking.join() }
            val methods = wire.sent.mapNotNull { it.optString("method").ifBlank { null } }
            assertEquals("one ping in all", 1, methods.count { it == "ping" })
            assertEquals("the other request goes", 1, methods.count { it == "config.get" })
            assertEquals("the Send goes once", 1, methods.count { it == "prompt.submit" })
            assertEquals("all on the checked socket", 1, wire.requests.size)
        } finally { wire.releasePing(); checking?.cancel(); idleSocketNowMs = real; gateway.close(); c.closeNative() }
    }

    /** A markKept during a typing check is never cleared by the check. */
    @Test(timeout = 15000) fun markKeptDuringATypingCheckStaysTrue() = runBlocking<Unit> {
        val wire = Wire().apply { holdPing = true }; val c = client(wire); val gateway = NativeGateway(c, wire)
        val real = idleSocketNowMs
        var checking: Job? = null
        try {
            gateway.session("stored-a")
            val mine = connectionOf(gateway)
            idleSocketNowMs = { real() + NATIVE_TYPING_CHECK_MS + 1 }
            val check = requireNotNull(gateway.typingCheck())
            checking = launch(start = CoroutineStart.UNDISPATCHED) { check() }
            withTimeout(3_000) { wire.pingSent.await() }
            gateway.markKept()
            assertTrue(fieldOf(mine, "kept") as Boolean)
            wire.releasePing()
            withTimeout(3_000) { checking.join() }
            assertTrue("markKept during a typing check stands", fieldOf(mine, "kept") as Boolean)
        } finally { wire.releasePing(); checking?.cancel(); idleSocketNowMs = real; gateway.close(); c.closeNative() }
    }

    /** Saving power or data is read on IO once per due window and holds the ping back; not saving lets it go. */
    @Test(timeout = 15000) fun savingIsReadOncePerTypingWindowAndBlocksItsPing() = runBlocking<Unit> {
        val wire = Wire()
        val c = client(wire)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        var saver = true
        val (vm, vmScope) = composerViewModel(c, "") { reads.incrementAndGet(); saver }
        val real = idleSocketNowMs
        try {
            c.nativeSession("stored-a")
            idleSocketNowMs = { real() + NATIVE_TYPING_CHECK_MS + 1 }
            fun type(count: Int, prefix: Char) { for (i in 1..count) vm.composer(TextFieldValue("$prefix$i")) }
            type(20, 'a')
            withTimeoutOrNull(300) { wire.pingSent.await() }
            assertEquals("saving gets no typing ping", 0, wire.sent.count { it.optString("method") == "ping" })
            withTimeout(2_000) { while (reads.get() < 1) delay(10) }
            assertEquals("twenty letters within 2.5 s read it once", 1, reads.get())
            idleSocketNowMs = { real() + NATIVE_TYPING_CHECK_MS * 2 + 2 }
            type(20, 'b')
            withTimeout(2_000) { while (reads.get() < 2) delay(10) }
            assertEquals("the next 2.5 s window reads it once", 2, reads.get())
            assertEquals("still no ping while it saves", 0, wire.sent.count { it.optString("method") == "ping" })
            saver = false
            idleSocketNowMs = { real() + NATIVE_TYPING_CHECK_MS * 3 + 3 }
            type(20, 'c')
            withTimeout(2_000) { wire.pingSent.await() }
            assertEquals("not saving lets one check ping through", 1, wire.sent.count { it.optString("method") == "ping" })
            assertEquals("the last window read it once", 3, reads.get())
        } finally { idleSocketNowMs = real; vmScope.cancel(); c.closeNative() }
    }

    /** The ViewModel's own client is quiet while a reply streams on a detached client; the chat's streamId suppresses typing pings. */
    @Test(timeout = 15000) fun aStreamingReplyGetsNoTypingPing() = runBlocking<Unit> {
        val wire = Wire()
        val c = client(wire)
        val (vm, vmScope) = composerViewModel(c, "runtime-live") { false }
        val real = idleSocketNowMs
        try {
            c.nativeSession("stored-a")
            idleSocketNowMs = { real() + NATIVE_TYPING_CHECK_MS + 1 }
            vm.composer(TextFieldValue("Hello"))
            withTimeoutOrNull(600) { wire.pingSent.await() }
            assertEquals("no ping while the chat streams a reply", 0, wire.sent.count { it.optString("method") == "ping" })
        } finally { idleSocketNowMs = real; vmScope.cancel(); c.closeNative() }
    }

    @Test(timeout = 10000) fun anAttachedSocketIsNotACompleteVaultListingUntilReplayArrives() = runBlocking {
        val wire = Wire().apply { holdReplay = true; replayEvents = JSONArray() }
        val c = client(wire)
        val gateway = NativeGateway(c, wire)
        gateway.session("stored-a")
        val scope = c.scope.session("stored-a")
        val authority = c.nativeAuthorityVersion()
        val collector = launch { gateway.events {} }
        try {
            withTimeout(3000) { while (wire.heldReplay == null) yield() }
            assertFalse("A cold empty inventory cannot withdraw a held notice", NativeGateway.secureLinkLive(scope, authority))
            wire.releaseReplay()
            withTimeout(3000) { while (!NativeGateway.secureLinkLive(scope, authority)) yield() }
            assertTrue(NativeGateway.pendingSecureRequests(scope, authority).isEmpty())
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
        assertFalse(NativeGateway.secureLinkLive(scope, authority))
    }

    @Test(timeout = 10000) fun sameIdOnTwoSocketsCanOnlyBeAnsweredOnTheMarkedOriginalSocket() = runBlocking {
        val firstWire = Wire(); val secondWire = Wire()
        val firstClient = client(firstWire); val secondClient = client(secondWire)
        val first = NativeGateway(firstClient, firstWire); val second = NativeGateway(secondClient, secondWire)
        val firstBinding = first.session("stored-a"); val secondBinding = second.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val firstCollector = launch { first.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
        val secondCollector = launch { second.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
        try {
            withTimeout(3000) { while (firstWire.sent.none { it.optString("method") == "session.events.since" } || secondWire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            firstWire.secureRequest("shared-id", "vault.code", json("session_id" to firstBinding.runtimeSessionId, "site" to "first.example"))
            val firstPrompt = withTimeoutOrNull(1500) { prompts.receive() }
            assertNotNull("The first entitled socket delivers the prompt", firstPrompt)
            secondWire.secureRequest("shared-id", "vault.code", json("session_id" to secondBinding.runtimeSessionId, "site" to "second.example"))
            val secondPrompt = withTimeoutOrNull(1500) { prompts.receive() }
            assertNotNull("The second entitled socket delivers its own prompt", secondPrompt)
            val firstMarker = firstPrompt!!.getJSONObject("params").getString("secure_connection")
            val secondMarker = secondPrompt!!.getJSONObject("params").getString("secure_connection")
            assertNotEquals(firstMarker, secondMarker)
            val pending = NativeGateway.pendingSecureRequests(firstClient.scope.session("stored-a"), firstClient.nativeAuthorityVersion())
            assertTrue(pending.any { it.optString("secure_connection") == firstMarker })
            assertTrue(pending.any { it.optString("secure_connection") == secondMarker })
            assertTrue("Another profile cannot inspect the prompts", NativeGateway.pendingSecureRequests(firstClient.scope.copy(profile = "other").session("stored-a"), firstClient.nativeAuthorityVersion()).isEmpty())
            assertTrue(runCatching { first.answerServerRequest("vault.code", "shared-id", firstBinding.runtimeSessionId, json("value" to "123456", "secure_connection" to "wrong")) }.isFailure)
            assertTrue(second.answerServerRequest("vault.code", "shared-id", firstBinding.runtimeSessionId, json("value" to "123456", "secure_connection" to firstMarker)).optBoolean("ok"))
            assertEquals(1, firstWire.sent.count { !it.has("method") && it.optString("id") == "shared-id" && it.has("result") })
            assertEquals(0, secondWire.sent.count { !it.has("method") && it.optString("id") == "shared-id" && it.has("result") })
            assertTrue(NativeGateway.pendingSecureRequests(firstClient.scope.session("stored-a"), firstClient.nativeAuthorityVersion()).none { it.optString("secure_connection") == firstMarker })
            assertTrue(first.answerServerRequest("vault.code", "shared-id", secondBinding.runtimeSessionId, json("value" to "654321", "secure_connection" to secondMarker)).optBoolean("ok"))
            assertEquals(1, secondWire.sent.count { !it.has("method") && it.optString("id") == "shared-id" && it.has("result") })
        } finally { firstCollector.cancelAndJoin(); secondCollector.cancelAndJoin(); first.close(); second.close(); firstClient.closeNative(); secondClient.closeNative() }
    }

    @Test(timeout = 15000) fun idlePeersCannotHideOriginalSocketPrompts() = runBlocking {
        val c = client(Wire())
        val peers = List(160) { Wire().let { wire -> NativeGateway(c, wire) to wire } }
        val byGateway = peers.toMap()
        val field = NativeGateway::class.java.getDeclaredField("gateways").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST") val registry = field.get(null) as MutableSet<NativeGateway>
        // Choose from the actual weak-map order; 158 strongly retained idle peers precede these two.
        val selected = synchronized(registry) { registry.filter { it in byGateway }.takeLast(2) }
        val first = selected[0]; val second = selected[1]
        val firstWire = byGateway.getValue(first); val secondWire = byGateway.getValue(second)
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        var firstCollector: Job? = null; var secondCollector: Job? = null
        try {
            val firstBinding = first.session("stored-a"); val secondBinding = second.session("stored-a")
            firstCollector = launch { first.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
            secondCollector = launch { second.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
            withTimeout(3000) { while (firstWire.sent.none { it.optString("method") == "session.events.since" } || secondWire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            firstWire.secureRequest("crowded-id", "vault.code", json("session_id" to firstBinding.runtimeSessionId, "site" to "first.example"))
            val firstMarker = withTimeout(1500) { prompts.receive() }.getJSONObject("params").getString("secure_connection")
            secondWire.secureRequest("crowded-id", "vault.code", json("session_id" to secondBinding.runtimeSessionId, "site" to "second.example"))
            val secondMarker = withTimeout(1500) { prompts.receive() }.getJSONObject("params").getString("secure_connection")
            assertNotEquals(firstMarker, secondMarker)
            assertTrue(synchronized(registry) { registry.take(128).none { it === first || it === second } })
            val pending = NativeGateway.pendingSecureRequests(c.scope.session("stored-a"), c.nativeAuthorityVersion())
            assertTrue("idle registry entries must not hide the first original socket", pending.any { it.optString("secure_connection") == firstMarker })
            assertTrue("idle registry entries must not hide the second original socket", pending.any { it.optString("secure_connection") == secondMarker })
            assertTrue(NativeGateway.pendingSecureRequests(c.scope.copy(profile = "other").session("stored-a"), c.nativeAuthorityVersion()).isEmpty())
            assertTrue(runCatching { first.answerServerRequest("vault.code", "crowded-id", firstBinding.runtimeSessionId, json("value" to "123456", "secure_connection" to "wrong")) }.isFailure)
            assertTrue(second.answerServerRequest("vault.code", "crowded-id", firstBinding.runtimeSessionId, json("value" to "123456", "secure_connection" to firstMarker)).optBoolean("ok"))
            assertEquals(1, firstWire.sent.count { !it.has("method") && it.optString("id") == "crowded-id" && it.has("result") })
            assertEquals(0, secondWire.sent.count { !it.has("method") && it.optString("id") == "crowded-id" && it.has("result") })
            assertTrue(first.answerServerRequest("vault.code", "crowded-id", secondBinding.runtimeSessionId, json("value" to "654321", "secure_connection" to secondMarker)).optBoolean("ok"))
            assertEquals(1, secondWire.sent.count { !it.has("method") && it.optString("id") == "crowded-id" && it.has("result") })
        } finally { firstCollector?.cancelAndJoin(); secondCollector?.cancelAndJoin(); peers.forEach { it.first.close() }; c.closeNative() }
    }

    @Test(timeout = 10000) fun anAlreadyExpiredServerPromptIsNeverPresentedOrAnswered() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = launch { gateway.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
        try {
            withTimeout(3000) { while (wire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            wire.secureRequest("expired", "vault.code", json("session_id" to binding.runtimeSessionId, "site" to "example.test", "expires_at_ms" to System.currentTimeMillis() - 1))
            assertNull(withTimeoutOrNull(500) { prompts.receive() })
            assertTrue(runCatching { gateway.answerServerRequest("vault.code", "expired", binding.runtimeSessionId,
                json("value" to "123456", "secure_connection" to "stale")) }.isFailure)
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
    }

    @Test(timeout = 10000) fun closingTheOriginalSocketRemovesItsPendingSecurePrompt() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = launch { try { gateway.events { if (it.optString("method") == "vault.code") prompts.send(it) } } catch (_: IOException) { } }
        try {
            withTimeout(3000) { while (wire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            wire.secureRequest("closed-socket", "vault.code", json("session_id" to binding.runtimeSessionId, "site" to "example.test"))
            val marker = withTimeout(3000) { prompts.receive() }.getJSONObject("params").getString("secure_connection")
            gateway.close()
            assertTrue(NativeGateway.pendingSecureRequests(c.scope.session("stored-a"), c.nativeAuthorityVersion()).isEmpty())
            assertTrue(runCatching { gateway.answerServerRequest("vault.code", "closed-socket", binding.runtimeSessionId,
                json("value" to "123456", "secure_connection" to marker)) }.isFailure)
            assertTrue(wire.sent.none { !it.has("method") && it.optString("id") == "closed-socket" && it.has("result") })
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
    }

    @Test(timeout = 10000) fun anUnverifiedSavedAuthorityCannotExposeASecurePrompt() = runBlocking {
        val prefs = java.lang.reflect.Proxy.newProxyInstance(android.content.SharedPreferences::class.java.classLoader,
            arrayOf(android.content.SharedPreferences::class.java)) { _, method, args ->
            if (method.name == "getString") args!![1] else error("Unexpected preference operation")
        } as android.content.SharedPreferences
        val store = AuthStore(object : android.content.ContextWrapper(null) {
            override fun getSharedPreferences(name: String, mode: Int) = prefs
        }, AppCipher())
        val wire = Wire(); val c = client(wire, authStore = store); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val collector = launch { gateway.events { if (it.optString("method") == "vault.code") prompts.send(it) } }
        try {
            withTimeout(3000) { while (wire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            wire.secureRequest("old-epoch", "vault.code", json("session_id" to binding.runtimeSessionId, "site" to "example.test"))
            withTimeout(3000) { while (wire.sent.none { it.optString("id") == "old-epoch" && it.has("error") }) yield() }
            assertNull(withTimeoutOrNull(100) { prompts.receive() })
            val marker = "unavailable"
            val old = c.nativeAuthorityVersion()
            assertTrue(NativeGateway.pendingSecureRequests(c.scope.session("stored-a"), old).isEmpty())
            store.authorityEpoch.mutate {
                assertNull(c.nativeAuthorityVersion())
                assertTrue(NativeGateway.pendingSecureRequests(c.scope.session("stored-a"), c.nativeAuthorityVersion()).isEmpty())
                assertTrue(runCatching { gateway.answerServerRequest("vault.code", "old-epoch", binding.runtimeSessionId,
                    json("value" to "123456", "secure_connection" to marker)) }.isFailure)
            }
            assertTrue(NativeGateway.pendingSecureRequests(c.scope.session("stored-a"), c.nativeAuthorityVersion()).isEmpty())
            assertTrue(runCatching { gateway.answerServerRequest("vault.code", "old-epoch", binding.runtimeSessionId,
                json("value" to "123456", "secure_connection" to marker)) }.isFailure)
            assertTrue(wire.sent.none { !it.has("method") && it.optString("id") == "old-epoch" && it.has("result") })
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
    }

    @Test(timeout = 10000) fun eachVerifiedSecureMethodSendsOnlyItsValueAndDropsUnknownPromptFields() = runBlocking {
        val wire = Wire(); val c = client(wire); val gateway = NativeGateway(c, wire)
        val binding = gateway.session("stored-a")
        val prompts = kotlinx.coroutines.channels.Channel<JSONObject>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val methods = listOf("vault.save_login", "vault.code", "vault.unlock_prompt", "secret")
        val collector = launch { gateway.events { if (it.optString("method") in methods) prompts.send(it) } }
        try {
            withTimeout(3000) { while (wire.sent.none { it.optString("method") == "session.events.since" }) yield() }
            methods.forEachIndexed { index, method ->
                val params = json("session_id" to binding.runtimeSessionId, "private" to "private-canary")
                when (method) {
                    "vault.save_login" -> params.put("origin", "https://example.test").put("site", "example.test")
                    "vault.code" -> params.put("site", "example.test")
                    "vault.unlock_prompt" -> params.put("backend", "manager").put("display_name", "Manager")
                    else -> params.put("env_var", "API_TOKEN").put("prompt", "Enter the token")
                }
                val id = "secure-$index"; wire.secureRequest(id, method, params)
                val shown = withTimeout(3000) { prompts.receive() }
                assertFalse(shown.toString().contains("private-canary"))
                val marker = shown.getJSONObject("params").getString("secure_connection")
                val value = if (method == "vault.save_login") json("identifier" to "test" + 64.toChar() + "example.test", "password" to "synthetic-password").toString() else "synthetic-value"
                assertTrue(gateway.answerServerRequest(method, id, binding.runtimeSessionId, json("value" to value, "secure_connection" to marker)).optBoolean("ok"))
                val result = wire.sent.single { !it.has("method") && it.optString("id") == id && it.has("result") }.getJSONObject("result")
                assertEquals(setOf("value"), result.keys().asSequence().toSet())
                assertEquals(value, result.getString("value"))
            }
        } finally { collector.cancelAndJoin(); gateway.close(); c.closeNative() }
    }

    @Test fun ticketAdmissionAndSessionIdentitiesAreSeparate() = runBlocking<Unit> {
        val wire = Wire(); val gateway = NativeGateway(client(), wire)
        val binding = gateway.session(null)
        assertEquals("stored-a", binding.storedSessionId)
        assertEquals("runtime-a", binding.runtimeSessionId)
        assertNull(wire.requests.single().url.queryParameter("ticket"))
        assertEquals("hermes-gateway-v1, hermes-gateway-ticket.fixture-single-use-ticket", wire.requests.single().header("Sec-WebSocket-Protocol"))
        assertEquals(listOf("client.capabilities", "session.create"), wire.sent.map { it.getString("method") })
        val create = wire.sent.single { it.getString("method") == "session.create" }.getJSONObject("params")
        assertEquals("work", create.getString("profile"))
        assertFalse(create.getBoolean("close_on_disconnect"))
        gateway.close()
        gateway.rpc("session.history", json("session_id" to "runtime-a"))
        assertEquals(2, wire.requests.size)
        assertTrue(wire.sent.none { it.getString("method") == "session.interrupt" })
        gateway.close()
    }
    @Test fun connectionTicketCannotInjectAnotherWebSocketSubprotocol() {
        assertEquals("fixture-single-use-ticket", nativeConnectionTicket("fixture-single-use-ticket"))
        assertTrue(runCatching { nativeConnectionTicket("ticket,another-protocol") }.isFailure)
    }
    @Test fun acceptedPromptMetadataIsPreservedAndLostAckIsNeverRetried() = runBlocking<Unit> {
        val wire = Wire(); val gateway = NativeGateway(client(), wire)
        assertEquals(42, gateway.rpc("prompt.submit", json("session_id" to "runtime-a", "text" to "fixture")).getInt("user_row_id"))
        wire.failPrompt = true
        assertTrue(runCatching { gateway.rpc("prompt.submit", json("session_id" to "runtime-a", "text" to "fixture")) }.isFailure)
        assertEquals(2, wire.sent.count { it.getString("method") == "prompt.submit" })
        gateway.close()
    }
    @Test fun replayAndLiveFramesStayScopedAndDeduplicated() = runBlocking<Unit> {
        val wire = Wire(); val gateway = NativeGateway(client(), wire)
        gateway.session("stored-a")
        wire.event("foreign-runtime", 1); wire.event("runtime-a", 1); wire.event("runtime-a", 2)
        val received = mutableListOf<Long>()
        val stop = IOException("fixture-stop")
        try { gateway.events { frame -> if (frame.optJSONObject("params")?.optString("type") != "gateway.ready") { val seq = frame.getJSONObject("params").getLong("seq"); received.add(seq); if (seq == 2L) throw stop } } } catch (e: IOException) { assertSame(stop, e) }
        assertEquals(listOf(1L, 2L), received)
        assertEquals("android", wire.sent.first { it.getString("method") == "session.resume" }.getJSONObject("params").getString("source"))
        gateway.close()
    }

    @Test(timeout = 15_000) fun truncatedEpochAndGapRecoveryUseCompactStoredHistoryWithoutRebindingOrResending() = runBlocking {
        for (reason in listOf("truncated", "epoch", "gap")) {
            val wire = Wire().apply {
                legacyPhotoHistory = true
                historyMessages = JSONArray().put(json("id" to 77, "role" to "user", "content" to "Old photo\n[image]"))
                replayEvents = JSONArray()
            }
            val c = client(wire)
            try {
                c.nativeSession("stored-a")
                c.nativeReplay(lastId = "runtime-a:1")
                when (reason) {
                    "truncated" -> wire.replayTruncated = true
                    "epoch" -> wire.replayEpoch = "epoch-b"
                    else -> wire.event("runtime-a", 3)
                }
                val reconciled = CompletableDeferred<JSONObject>()
                val stop = IOException("fixture-stop")
                try { c.nativeEvents { frame ->
                    if (frame.string("method") == "reconciliation.required") {
                        reconciled.complete(frame.getJSONObject("params")); throw stop
                    }
                } } catch (error: IOException) { assertSame(reason, stop, error) }
                val params = withTimeout(1000) { reconciled.await() }
                assertEquals("runtime-a", params.getString("session_id"))
                val history = params.getJSONObject("history")
                assertEquals("stored-a", history.getString("session_id"))
                assertEquals(500, history.getInt("history_limit"))
                assertEquals(77L, history.getJSONArray("messages").getJSONObject(0).getLong("row_id"))
                assertEquals("Old photo\n[image]", history.getJSONArray("messages").getJSONObject(0).getString("content"))
                c.nativeRpc("config.get", json("key" to "reasoning"))
                assertEquals("Reconciliation must retain its socket", 1, wire.requests.size)
                assertEquals(1, wire.sent.count { it.string("method") == "session.resume" })
                assertTrue(wire.sent.none { it.string("method") in setOf("session.history", "prompt.submit") })
            } finally { c.closeNative() }
        }
    }

    @Test(timeout = 10_000) fun compactReconciliationRejectsForeignProfileAndReadFailure() = runBlocking {
        for (foreign in listOf(false, true)) {
            val wire = Wire().apply { replayTruncated = true; historyProfile = if (foreign) "foreign" else "work" }
            val c = client(wire, historyStatus = if (foreign) 200 else 403)
            try {
                c.nativeSession("stored-a")
                var delivered = false
                val failure = runCatching { c.nativeEvents { delivered = true; error("fixture-stop") } }.exceptionOrNull()
                assertNotNull(failure)
                assertFalse("Rejected history must not be delivered", delivered)
                if (!foreign) assertTrue(failure is ApiFailure && failure.status == 403)
                assertTrue(wire.sent.none { it.string("method") in setOf("session.history", "prompt.submit") })
            } finally { c.closeNative() }
        }
    }
    @Test fun currentTurnReplayDoesNotTerminateOnAnOlderCompletion() = runBlocking<Unit> {
        val wire = Wire(); val gateway = NativeGateway(client(), wire)
        gateway.session("stored-a")
        wire.replayEvents = JSONArray()
            .put(json("session_id" to "runtime-a", "seq" to 1, "type" to "message.complete"))
            .put(json("session_id" to "runtime-a", "seq" to 2, "type" to "message.start"))
            .put(json("session_id" to "runtime-a", "seq" to 3, "type" to "message.delta", "payload" to json("text" to "current")))
        gateway.prepareReplay()
        val types = mutableListOf<String>(); val stop = IOException("fixture-stop")
        try { gateway.events { frame -> val type = frame.getJSONObject("params").getString("type"); if (type != "gateway.ready") { types.add(type); if (type == "message.delta") throw stop } } } catch (e: IOException) { assertSame(stop, e) }
        assertEquals(listOf("message.start", "message.delta"), types)
        gateway.close()
    }

    @Test fun unverifiedLegacyIdentityCannotMintNativeTicket() = runBlocking<Unit> {
        val wire = Wire(); val client = BeaconClient(AuthContext("https://native.example", emptyList(), "legacy-owner", csrf = "legacy-csrf"))
        val gateway = NativeGateway(client, wire)
        assertTrue(runCatching { gateway.rpc("session.create", JSONObject()) }.isFailure)
        assertTrue(wire.requests.isEmpty())
    }

    @Test(timeout = 10000) fun wordsThatWaitedAreHandedOverInOneStepAndNothingElseMoves() = runBlocking<Unit> {
        val wire = Wire().apply { replayEvents = JSONArray() }; val c = client(wire); val gateway = NativeGateway(c, wire)
        val seen = mutableListOf<JSONObject>(); val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        try {
            val session = gateway.session("stored-a").runtimeSessionId
            fun frame(seq: Int, type: String, text: String?, admission: String = "one") = wire.raw(json("method" to "event", "params" to json("session_id" to session,
                "seq" to seq, "type" to type, "admission_id" to admission, "payload" to json("text" to (text ?: JSONObject.NULL)))))
            val ready = CompletableDeferred<Unit>()
            val collector = launch { gateway.events(onReady = { ready.complete(Unit) }) { val event = it.getJSONObject("params"); if (event.optLong("seq") > 0) { seen += event; entered.complete(Unit); release.await() } } }
            ready.await()
            wire.event(session, 2)
            entered.await()
            seen.clear()
            repeat(500) { frame(it + 3, "message.delta", "w$it ") }
            frame(503, "message.delta", null)
            frame(504, "message.delta", "next "); frame(505, "message.delta", "part")
            frame(506, "tool.start", ""); frame(507, "message.delta", "after"); frame(508, "message.delta", "another turn", "two")
            release.complete(Unit)
            withTimeout(5000) { while (seen.lastOrNull()?.optLong("seq") != 508L) yield() }
            assertEquals("each text in one step, everything else in its place", listOf((0 until 500).joinToString("") { "w$it " }, "null", "next part", "", "after", "another turn"),
                seen.map { it.getJSONObject("payload").string("text", "null") })
            assertEquals("the next look asks from the last word taken along", listOf(502L, 503L, 505L, 506L, 507L, 508L), seen.map { it.optLong(JOINED_SEQ, it.optLong("seq")) })
            assertTrue("no gap is seen after joined words", wire.sent.none { it.optString("method") == "session.history" })
            collector.cancelAndJoin()
        } finally { gateway.close(); c.closeNative() }
    }

    @Test fun overflowCannotLoseConnectionTermination() = runBlocking<Unit> {
        val wire = Wire(); val gateway = NativeGateway(client(), wire)
        val entered = CompletableDeferred<Unit>(); val release = CompletableDeferred<Unit>()
        val collector = async { runCatching { gateway.events { if (it.optJSONObject("params")?.optString("type") != "gateway.ready") { entered.complete(Unit); release.await() } } }.exceptionOrNull() }
        while (wire.requests.isEmpty()) yield()
        wire.event("unbound", 1); entered.await()
        repeat(NATIVE_EVENT_QUEUE + 1) { wire.event("unbound", it + 2) }
        release.complete(Unit)
        val failure = withTimeout(2000) { collector.await() }
        assertTrue(failure is IOException && failure.message.orEmpty().contains("overflow"))
        gateway.close()
    }
    @Test fun explicitCloseWakesIdleCollectorAndNewConnectionIsIndependent() = runBlocking<Unit> {
        val wire = Wire(); val gateway = NativeGateway(client(), wire)
        val collector = async { runCatching { gateway.events { } }.exceptionOrNull() }
        while (wire.requests.isEmpty()) yield()
        gateway.close()
        assertTrue(withTimeout(2000) { collector.await() } is IOException)
        gateway.rpc("session.history", json("session_id" to "runtime-a"))
        assertEquals(2, wire.requests.size)
        gateway.close()
    }
    @Test fun rpcTimeoutIsUnknownOutcomeButCallerCancellationRemainsCancellation() = runBlocking<Unit> {
        val wire = Wire().apply { silentPrompt = true }; val gateway = NativeGateway(client(), wire, 30)
        val error = runCatching { gateway.rpc("prompt.submit", JSONObject()) }.exceptionOrNull()
        assertTrue(error is IOException && error.message.orEmpty().contains("outcome may be unknown"))
        assertEquals(1, wire.sent.count { it.getString("method") == "prompt.submit" })
        val longGateway = NativeGateway(client(), wire, 60000)
        val cancelled = async { runCatching { longGateway.rpc("prompt.submit", JSONObject()) }.exceptionOrNull() }
        while (wire.sent.count { it.getString("method") == "prompt.submit" } < 2) yield()
        cancelled.cancel()
        assertTrue(runCatching { cancelled.await() }.exceptionOrNull() is CancellationException)
        gateway.close(); longGateway.close()
    }
    @Test fun onlyOneCollectorOwnsEachConnectionAndUnboundSequencesNeverFetchNullHistory() = runBlocking<Unit> {
        val wire = Wire(); val gateway = NativeGateway(client(), wire)
        val received = CompletableDeferred<Unit>()
        val collector = async { runCatching { gateway.events { if (it.optJSONObject("params")?.optString("type") != "gateway.ready" && it.getJSONObject("params").getInt("seq") == 4) received.complete(Unit) } }.exceptionOrNull() }
        while (wire.requests.isEmpty()) yield()
        assertTrue(runCatching { gateway.events { } }.exceptionOrNull() is IllegalStateException)
        wire.event("unbound", 1); wire.event("unbound", 4)
        withTimeout(2000) { received.await() }
        assertTrue(wire.sent.none { it.getString("method") == "session.history" })
        gateway.close(); collector.await()
    }
    @Test fun stopWithRuntimeIdNeverCreatesOrResumesASession() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        c.get("/api/chat/cancel", mapOf("stream_id" to "runtime-a"))
        assertEquals(listOf("client.capabilities", "session.interrupt"), wire.sent.map { it.getString("method") })
        assertEquals("runtime-a", wire.sent.single { it.getString("method") == "session.interrupt" }.getJSONObject("params").getString("session_id"))
        assertTrue(runCatching { c.get("/api/chat/cancel") }.isFailure)
        assertEquals(2, wire.sent.size)
    }

    @Test fun missingVoiceArchiveDoesNotBlockNativeHistoryButNativeAuthFailurePropagates() = runBlocking<Unit> {
        // The voice archive is an optional plugin read: even its own 401 is not a native sign-in decision.
        for (status in listOf(401, 403, 404, 500)) {
            val c = client(Wire(), status)
            val snapshot = c.get("/api/session", mapOf("session_id" to "stored-a"))
            assertEquals("stored-a", snapshot.getString("session_id"))
            assertFalse(snapshot.getBoolean("voice_transcripts_available"))
        }
        val error = runCatching { client(Wire(), voiceStatus = 200, historyStatus = 401).get("/api/session", mapOf("session_id" to "stored-a")) }.exceptionOrNull()
        assertTrue("A native history 401 stays fatal: $error", error is ApiFailure && error.status == 401)
    }

    @Test fun optionalVoiceHistoryCannotRotateOrDeleteNativeCookies() = runBlocking<Unit> {
        val cookie = Cookie.Builder().name("hermes_session").value("verified").domain("native.example").path("/").secure().httpOnly().build().toString()
        for ((status, setCookie) in listOf(
            200 to "hermes_session=rotated; Path=/; Secure; HttpOnly",
            401 to "hermes_session=; Max-Age=0; Path=/; Secure; HttpOnly",
        )) {
            val requests = mutableListOf<Pair<String, String?>>()
            val c = client(voiceStatus = status, authCookies = listOf(cookie), voiceSetCookie = setCookie, requestCookies = requests)
            val authBefore = c.auth
            val cookiesBefore = c.jar.snapshot()

            val history = c.get("/api/session", mapOf("session_id" to "stored-a"))
            assertEquals(status == 200, history.getBoolean("voice_transcripts_available"))
            assertEquals("Optional Set-Cookie cannot mutate native auth", authBefore, c.auth)
            assertEquals("Optional Set-Cookie cannot mutate the parent's jar", cookiesBefore, c.jar.snapshot())

            c.nativeGet("/api/sessions")
            assertEquals("hermes_session=verified", requests.last { it.first == "/api/sessions" }.second)
            assertEquals(authBefore, c.auth)
            c.closeNative()
        }
    }

    @Test fun activeSessionStatusRequiresExactRuntimeAndStoredIdentity() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        assertEquals("working", c.nativeSessionStatus("stored-a", "runtime-a"))
        val request = wire.sent.last { it.string("method") == "session.active_list" }
        assertEquals("runtime-a", request.getJSONObject("params").getString("current_session_id"))
        assertEquals("work", request.getJSONObject("params").getString("profile"))

        for (status in listOf("idle", "working", "waiting")) {
            wire.activeSessions = JSONArray().put(json("id" to "runtime-a", "session_key" to "stored-a", "status" to status))
            assertEquals(status, c.nativeSessionStatus("stored-a", "runtime-a"))
        }
        for (row in listOf(
            json("id" to "runtime-other", "session_key" to "stored-a", "status" to "idle"),
            json("id" to "runtime-a", "session_key" to "stored-other", "status" to "idle"),
            json("id" to "runtime-a", "session_key" to "stored-a", "status" to "starting"),
            json("id" to "runtime-a", "session_key" to "stored-a", "status" to "resuming"),
            json("id" to "runtime-a", "session_key" to "stored-a", "status" to 1),
        )) {
            wire.activeSessions = JSONArray().put(row)
            assertNull(c.nativeSessionStatus("stored-a", "runtime-a"))
        }
        wire.activeSessions = JSONArray()
        assertNull(c.nativeSessionStatus("stored-a", "runtime-a"))
        wire.activeSessions = JSONArray().put(json("id" to "runtime-a", "session_key" to "stored-a", "status" to "idle"))
            .put(json("id" to "runtime-a", "session_key" to "stored-a", "status" to "idle"))
        assertNull(c.nativeSessionStatus("stored-a", "runtime-a"))
        wire.activeSessions = JSONArray().put(json("id" to "runtime-a", "session_key" to "stored-a", "status" to "idle"))
            .put(json("id" to "runtime-a", "session_key" to "stored-other", "status" to "working"))
        assertNull(c.nativeSessionStatus("stored-a", "runtime-a"))
        wire.activeSessions = JSONArray().put(json("id" to "runtime-a", "session_key" to "stored-a", "status" to "idle"))
            .put(json("id" to "runtime-other", "session_key" to "stored-a", "status" to "working"))
        assertNull(c.nativeSessionStatus("stored-a", "runtime-a"))
        wire.activeListFailure = true
        assertTrue(runCatching { c.nativeSessionStatus("stored-a", "runtime-a") }.isFailure)
        c.closeNative()
    }

    @Test fun methodOnlyCompletionClosesLogicalChatStream() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        val types = mutableListOf<String>()
        val collector = async { c.stream("/api/chat/stream", mapOf("session_id" to "stored-a")) { types.add(it.type) } }
        while (wire.sent.count { it.getString("method") == "session.events.since" } < 2) yield()
        wire.listener.onMessage(wire.ws, json("method" to "message.complete", "params" to json("text" to "complete")).toString())
        withTimeout(2000) { collector.await() }
        assertEquals("done", types.last())
    }

    @Test(timeout = 5_000) fun nativeStatusTextReachesChatWarningsWithLegacyFallbacks() = runBlocking<Unit> {
        val cases = listOf(
            json("kind" to "status", "text" to "Native status") to "Native status",
            json("kind" to "lifecycle", "text" to "Retrying with another model.", "message" to "Legacy message", "error" to "Legacy error") to "Retrying with another model.",
            json("message" to "Legacy message", "error" to "Legacy error") to "Legacy message",
            json("error" to "Legacy error") to "Legacy error",
            json("text" to "", "message" to "Legacy message") to "Legacy message",
            json("text" to "  ", "error" to "Legacy error") to "Legacy error",
            json("text" to null, "error" to "Legacy error") to "Legacy error",
            JSONObject() to "Hermes needs your attention.",
        )
        val wire = Wire(); val c = client(wire)
        val statuses = mutableListOf<String>()
        val collector = async {
            c.stream("/api/chat/stream", mapOf("session_id" to "stored-a")) { event ->
                if (event.type == "warning") {
                    val payload = event.payload()
                    assertEquals("stored-a", payload.getString("session_id"))
                    statuses.add(payload.string("message", payload.string("error", "Hermes needs your attention.")))
                }
            }
        }
        try {
            withTimeout(2_000) { while (wire.sent.count { it.string("method") == "session.events.since" } < 2) yield() }
            cases.forEachIndexed { index, (payload, _) ->
                wire.listener.onMessage(wire.ws, json("method" to "event", "params" to json("session_id" to "runtime-a", "seq" to index + 3,
                    "type" to "status.update", "payload" to payload)).toString())
            }
            wire.listener.onMessage(wire.ws, json("method" to "message.complete", "params" to json("text" to "complete")).toString())
            withTimeout(2_000) { collector.await() }
            assertEquals(cases.map { it.second }, statuses)
        } finally { collector.cancelAndJoin(); c.closeNative() }
    }

    @Test(timeout = 5_000) fun reviewSummaryReachesTheChatAsALearningLine() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        val warnings = mutableListOf<JSONObject>()
        val collector = async {
            c.stream("/api/chat/stream", mapOf("session_id" to "stored-a")) { event ->
                if (event.type == "review_summary") warnings.add(event.payload())
            }
        }
        try {
            withTimeout(2_000) { while (wire.sent.count { it.string("method") == "session.events.since" } < 2) yield() }
            wire.listener.onMessage(wire.ws, json("method" to "event", "params" to json("session_id" to "runtime-a", "seq" to 3,
                "type" to "review.summary", "payload" to json("text" to "💾 Self-improvement review: Skill 'synthetic-note' patched"))).toString())
            wire.listener.onMessage(wire.ws, json("method" to "event", "params" to json("session_id" to "runtime-a", "seq" to 4,
                "type" to "review.summary", "payload" to json("text" to ""))).toString())
            wire.listener.onMessage(wire.ws, json("method" to "message.complete", "params" to json("text" to "complete")).toString())
            withTimeout(2_000) { collector.await() }
            assertEquals(1, warnings.size)
            assertEquals("💾 Self-improvement review: Skill 'synthetic-note' patched", warnings.single().string("message"))
        } finally { collector.cancelAndJoin(); c.closeNative() }
    }

    @Test(timeout = 5_000) fun fallbackAndSideResultsMapToTheirOwnChatLines() = runBlocking<Unit> {
        val wire = Wire(); val c = client(wire)
        val seen = mutableListOf<Pair<String, JSONObject>>()
        val collector = async {
            c.stream("/api/chat/stream", mapOf("session_id" to "stored-a")) { event -> seen.add(event.type to event.payload()) }
        }
        try {
            withTimeout(2_000) { while (wire.sent.count { it.string("method") == "session.events.since" } < 2) yield() }
            val events = listOf(
                "status.update" to json("kind" to "fallback", "text" to "Switched to fallback model: synthetic"),
                "status.update" to json("kind" to "compacted", "text" to "Context compression complete"),
                "btw.complete" to json("text" to "synthetic answer", "question" to "why", "task_id" to "t1"),
                "background.complete" to json("text" to "synthetic result", "task_id" to "t2"),
                "plugin.card" to json("text" to "synthetic card", "card_id" to "card-1"),
                "notification.show" to json("text" to "synthetic notice", "key" to "k1"),
                "notification.clear" to json("key" to "k1"),
                "session.control.update" to json("control" to json("goal" to json("title" to "synthetic goal", "status" to "active"), "revision" to "r1")),
                "todo.updated" to json("todos" to JSONArray().put(json("id" to "1", "content" to "synthetic step", "status" to "pending")), "revision" to 2),
            )
            events.forEachIndexed { index, (type, payload) ->
                wire.listener.onMessage(wire.ws, json("method" to "event", "params" to json("session_id" to "runtime-a", "seq" to index + 3,
                    "type" to type, "payload" to payload)).toString())
            }
            wire.listener.onMessage(wire.ws, json("method" to "message.complete", "params" to json("text" to "complete")).toString())
            withTimeout(2_000) { collector.await() }
            assertEquals(listOf("fallback_switch", "compaction", "btw_complete", "background_complete", "plugin_card", "notification", "notification_clear", "control", "todo"),
                seen.map { it.first }.filter { it !in setOf("server_turn_started", "metering", "done") })
            assertEquals("Switched to fallback model: synthetic", seen.first { it.first == "fallback_switch" }.second.string("message"))
            assertEquals("Context compression complete", seen.first { it.first == "compaction" }.second.string("message"))
            assertEquals("synthetic answer", seen.first { it.first == "btw_complete" }.second.string("message"))
            assertEquals("why", seen.first { it.first == "btw_complete" }.second.string("question"))
        } finally { collector.cancelAndJoin(); c.closeNative() }
    }

    @Test fun workspaceFileListUsesTheAuthorizedProfileAndRejectsAnotherProfile() = runBlocking {
        val wire = Wire(); val c = client(wire)
        try {
            val result = c.get("/api/list", mapOf("session_id" to "stored-a", "path" to "/workspace"))
            assertEquals("notes.md", result.getJSONArray("entries").getJSONObject(0).getString("name"))
            val request = wire.httpRequests.single()
            assertEquals("/api/fs/list", request.url.encodedPath)
            assertEquals("/workspace", request.url.queryParameter("path"))
            assertEquals("work", request.url.queryParameter("profile"))
            assertTrue(runCatching { c.get("/api/list", mapOf("session_id" to "stored-a", "path" to "/workspace", "profile" to "other")) }.isFailure)
            assertEquals(1, wire.httpRequests.size)
            assertTrue(wire.sent.isEmpty())
        } finally { c.closeNative() }
    }

    @Test fun bootstrapWithoutPluginStillMintsATicket() = runBlocking<Unit> {
        val wire = Wire()
        val httpRequests = mutableListOf<Request>()
        val c = BeaconClient(AuthContext("https://native.example", emptyList(), profile = "work"), null, wire) { builder ->
            builder.addInterceptor { chain ->
                httpRequests += chain.request()
                val path = chain.request().url.encodedPath
                val payload = when (path) {
                    "/api/auth/me" -> json("user_id" to "owner", "provider" to "basic")
                    "/api/profiles" -> json("profiles" to JSONArray().put(json("name" to "work")))
                    "/api/auth/ws-ticket" -> json("ticket" to "fixture-single-use-ticket")
                    else -> null
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(if (payload == null) 404 else 200).message("Fixture")
                    .body((payload ?: json("detail" to "Not Found")).toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val boot = c.bootstrap()
        assertEquals("not_probed", boot.getJSONObject("optional_features").getString("plugin"))
        assertEquals("hermes-dashboard", c.auth.backend)
        assertEquals("owner", c.auth.owner)
        assertTrue(httpRequests.none { it.url.encodedPath.startsWith("/api/plugins/") })
        val binding = c.nativeSession("stored-a")
        assertEquals("stored-a", binding.storedSessionId)
        assertEquals("hermes-gateway-v1, hermes-gateway-ticket.fixture-single-use-ticket", wire.requests.single().header("Sec-WebSocket-Protocol"))
        assertNull(wire.requests.single().header("Authorization"))
        assertEquals("native.example", wire.requests.single().url.host)
        assertEquals(listOf("client.capabilities", "session.resume"), wire.sent.map { it.getString("method") })
        assertEquals("work", wire.sent.single { it.getString("method") == "session.resume" }.getJSONObject("params").getString("profile"))
        c.closeNative()
    }

    @Test fun redirectedOrBlankTicketNeverOpensASocket() = runBlocking<Unit> {
        val redirected = Wire()
        val redirectClient = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard"), null, redirected) { builder ->
            builder.addInterceptor { chain ->
                val missing = chain.request().url.encodedPath == CANONICAL_TICKET_PATH
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (missing) 404 else 302).message("Found")
                    .addHeader("Location", "https://other.example/api/auth/ws-ticket")
                    .body(json("detail" to if (missing) "Not Found" else "Redirect").toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        assertTrue(runCatching { NativeGateway(redirectClient, redirected).rpc("session.create", JSONObject()) }.isFailure)
        assertTrue(redirected.requests.isEmpty())

        val injected = Wire()
        val blankTicket = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard"), null, injected) { builder ->
            builder.addInterceptor { chain ->
                val missing = chain.request().url.encodedPath == CANONICAL_TICKET_PATH
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (missing) 404 else 200).message("Fixture")
                    .body((if (missing) json("detail" to "Not Found") else json("ticket" to "bad ticket")).toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        assertTrue(runCatching { NativeGateway(blankTicket, injected).rpc("session.create", JSONObject()) }.isFailure)
        assertTrue(injected.requests.isEmpty())
    }

}
