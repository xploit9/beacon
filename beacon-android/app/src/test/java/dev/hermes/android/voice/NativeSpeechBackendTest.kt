package dev.hermes.android.voice

import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.data.defaultVoiceModel
import dev.hermes.android.data.defaultVoiceName
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn

/** Network doubles preserve the real DirectVoice, native gateway and provider event paths. */
class NativeSpeechBackendTest {
    private class Fixture(private val provider: String = "gemini", private val authority: Boolean = false, stallAfterMs: Long = 20000, sendGatewayReady: Boolean = true,
        private val ownerFence: Any = Any(), private val ownerActive: () -> Boolean = { true }) {
        val runtime = if (authority) "stored" else "runtime"
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val events = CopyOnWriteArrayList<JSONObject>()
        val audio = CopyOnWriteArrayList<ByteArray>()
        val providerSockets = CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>()
        val inputSockets = CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>()
        val providerFrames = CopyOnWriteArrayList<JSONObject>()
        val nativeFrames = CopyOnWriteArrayList<JSONObject>()
        val nativeSockets = CopyOnWriteArrayList<Pair<WebSocket, WebSocketListener>>()
        @Volatile var autoGatewayReady = sendGatewayReady
        val contextRequests = java.util.concurrent.atomic.AtomicInteger()
        val uploads = CopyOnWriteArrayList<JSONObject>()
        val jobPosts = CopyOnWriteArrayList<JSONObject>()
        val workPosts = CopyOnWriteArrayList<JSONObject>()
        val callbackPosts = CopyOnWriteArrayList<JSONObject>()
        val executedPrompts = CopyOnWriteArrayList<JSONObject>()
        val rejectedPrompts = CopyOnWriteArrayList<JSONObject>()
        @Volatile var strictPromptContract = false
        @Volatile var strictCanonicalResume = false
        @Volatile var promptError = 0
        @Volatile var promptErrorMessage = "invalid params for prompt.submit: submission_id: Extra inputs are not permitted"
        @Volatile var dropPromptResponse = false
        @Volatile var approvalError = 0
        @Volatile var approvalDelayMs = 0L
        @Volatile var jobs = JSONArray()
        @Volatile var rowBound = false
        @Volatile var canonicalAlsoRow = false
        @Volatile var autoPlay = true
        @Volatile var fileUnavailable = false
        @Volatile var onStage: () -> Unit = {}
        @Volatile var onInterrupt: (JSONObject) -> Unit = {}
        @Volatile var holdStage = false
        @Volatile var dropStageResponse = false
        @Volatile var holdPrompt = false
        val stageHeld = CompletableDeferred<Unit>()
        val releaseStage = CompletableDeferred<Unit>()
        val stageReleased = CompletableDeferred<Unit>()
        val promptHeld = CompletableDeferred<Unit>()
        val releasePrompt = CompletableDeferred<Unit>()
        @Volatile var admission = json("status" to "started", "admission_id" to "admission-1", "ref" to json("session_id" to runtime))

        val native = WebSocket.Factory { request, listener ->
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
                override fun send(text: String): Boolean {
                    val frame = JSONObject(text)
                    if (!frame.has("method")) return true
                    nativeFrames += frame
                    val method = frame.getString("method")
                    val params = frame.getJSONObject("params")
                    if(method=="session.interrupt") onInterrupt(params)
                    // These closed sets match the installed legacy prompt and canonical resume contracts.
                    if (authority && strictCanonicalResume && method == "session.resume" &&
                        params.keys().asSequence().any { it !in setOf("session_id","profile","source","omit_messages") }) {
                        listener.onMessage(this,json("jsonrpc" to "2.0","id" to frame.get("id"),"error" to json("code" to 4001,"message" to "invalid_params")).toString())
                        return true
                    }
                    if (method == "prompt.submit") {
                        val unknownLegacy = !authority && strictPromptContract &&
                            params.keys().asSequence().any { it !in setOf("session_id","profile","text","surface","queued") }
                        if (unknownLegacy || promptError != 0) {
                            rejectedPrompts += frame
                            listener.onMessage(this,json("jsonrpc" to "2.0","id" to frame.get("id"),"error" to json("code" to (if(unknownLegacy) 4000 else promptError),"message" to promptErrorMessage)).toString())
                            return true
                        }
                        executedPrompts += frame
                        if (dropPromptResponse) {
                            listener.onFailure(this,java.io.IOException("Fixture lost the prompt response"),null)
                            return true
                        }
                    }
                    if (method == "approval.pending") {
                        if (approvalError != 0) {
                            listener.onMessage(this,json("jsonrpc" to "2.0","id" to frame.get("id"),"error" to json("code" to approvalError,"message" to "fixture permanent failure")).toString())
                            return true
                        }
                        if (approvalDelayMs > 0) {
                            val socket = this
                            scope.launch {
                                delay(approvalDelayMs)
                                listener.onMessage(socket,json("jsonrpc" to "2.0","id" to frame.get("id"),"result" to json("approvals" to JSONArray())).toString())
                            }
                            return true
                        }
                    }
                    if(frame.getString("method") in setOf("file.attach","image.attach_bytes")) {
                        onStage()
                        if (dropStageResponse) { listener.onFailure(this, java.io.IOException("Fixture lost stage response"), null); return true }
                    }
                    if(frame.getString("method")=="file.attach" && fileUnavailable) {
                        listener.onMessage(this,json("jsonrpc" to "2.0","id" to frame.get("id"),"error" to json("code" to 5028,"message" to "Fixture attachment unavailable")).toString())
                        return true
                    }
                    val result = when (frame.getString("method")) {
                        "session.active_list" -> json("sessions" to JSONArray().put(json("id" to runtime, "session_key" to "stored", "status" to "idle")))
                        "session.resume" -> if (authority) json("session_id" to runtime, "stored_session_id" to runtime, "info" to json("desktop_protocol" to "hermes-gateway-v1"), "messages" to JSONArray())
                            else json("session_id" to runtime, "stored_session_id" to "stored", "info" to json("lazy" to false), "messages" to JSONArray())
                        "prompt.submit" -> if (authority) json("status" to "started", "admission_id" to "admission-1").apply { if(canonicalAlsoRow) put("user_row_id",101) } else json("status" to "streaming", "user_row_id" to (100 + nativeFrames.count { it.optString("method") == "prompt.submit" }))
                        "prompt.receipt" -> admission
                        "file.attach" -> json("attached" to true, "path" to "/profile/attachments/voice-frame.jpg", "ref_text" to "@file:/profile/attachments/voice-frame.jpg")
                        "image.attach", "image.attach_bytes" -> json("attached" to true, "path" to "/profile/cache/images/voice-frame.jpg", "mime" to "image/jpeg")
                        "session.events.since" -> json("epoch" to "fixture", "latest_seq" to 0, "events" to JSONArray(), "open_requests" to JSONArray())
                        else -> json("session_id" to runtime, "stored_session_id" to "stored", "info" to json("lazy" to false), "messages" to JSONArray())
                    }
                    val reply = json("jsonrpc" to "2.0", "id" to frame.get("id"), "result" to result).toString()
                    if (holdStage && method in setOf("file.attach", "image.attach_bytes")) {
                        val target = this
                        stageHeld.complete(Unit)
                        scope.launch { releaseStage.await(); listener.onMessage(target, reply); stageReleased.complete(Unit) }
                    } else if (holdPrompt && method == "prompt.submit") {
                        val target = this
                        promptHeld.complete(Unit)
                        scope.launch { releasePrompt.await(); listener.onMessage(target, reply) }
                    } else listener.onMessage(this, reply)
                    return true
                }
            }
            nativeSockets += socket to listener
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            if(autoGatewayReady) gatewayReady(nativeSockets.lastIndex,authority)
            socket
        }
        val client = BeaconClient(AuthContext("https://voice-fixture.invalid", emptyList(), "owner", "default", backend = "hermes-dashboard"), null, native) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                if (path.endsWith("/context")) contextRequests.incrementAndGet()
                if (path == "/api/files/upload" || path.endsWith("/jobs") || path.endsWith("/work") || path.endsWith("/callback")) {
                    val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
                    val body = JSONObject(buffer.readUtf8())
                    when {
                        path.endsWith("/jobs") -> jobPosts += body
                        path.endsWith("/work") -> workPosts += body
                        path.endsWith("/callback") -> callbackPosts += body
                        else -> uploads += body
                    }
                }
                val body = when {
                    path == "/api/plugins/beacon/mobile/gateway-ticket" -> json("detail" to "Not Found")
                    path.endsWith("/context") -> json("profile" to "default", "selected_session_id" to "stored")
                    path.endsWith("/ws-ticket") -> json("ticket" to "fixture-ticket")
                    path.endsWith("/jobs") -> json("job_id" to "job-${nativeFrames.count { it.optString("method") == "prompt.submit" }}")
                    path.endsWith("/work") -> json("job_id" to "job-${workPosts.size}","status" to "prepared","continuation" to true,"submit" to true)
                    path.endsWith("/callback") -> json("subscribed" to true,"job_ids" to JSONArray().put("job-${workPosts.size}"))
                    path.endsWith("/calls/call") -> {
                        val rows=if(authority&&admission.optString("status")=="terminal") JSONArray().apply {
                            workPosts.forEachIndexed { i,work -> put(json("job_id" to "job-${i+1}","request_id" to work.getString("request_id"),
                                "stored_session_id" to "stored","runtime_session_id" to runtime,"admission_id" to "admission-1",
                                "status" to if(admission.optString("outcome")=="completed") "done" else "failed",
                                "result" to admission.optJSONObject("result")?.optString("final_response").orEmpty())) }
                        } else jobs
                        json("jobs" to rows).apply { if(rowBound) put("job_linkage","row_bound") }
                    }
                    else -> json("ok" to true)
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (path == "/api/plugins/beacon/mobile/gateway-ticket") 404 else 200).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val speech = WebSocket.Factory { request, listener ->
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
                override fun send(text: String): Boolean {
                    val frame = JSONObject(text); providerFrames += frame
                    val input = frame.has("setup") || frame.optString("type") == "session.update"
                    if (input && inputSockets.none { it.first === this }) inputSockets += this to listener
                    if (frame.has("setup")) listener.onMessage(this, json("setupComplete" to json()).toString())
                    else if (frame.optString("type") == "session.update") listener.onMessage(this, json("type" to "session.updated").toString())
                    return true
                }
            }
            providerSockets += socket to listener
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            socket
        }
        lateinit var voice: DirectVoice
        init {
            voice = DirectVoice(client, "call", "stored", scope, { bytes -> audio += bytes; if(autoPlay) voice.played(bytes.size) }, { events += it }, { events += json("type" to "failure", "message" to it) },
                credentials = VoiceSessionCredentials(provider, "fixture-key", defaultVoiceModel(provider), defaultVoiceName(provider), "balanced"), providerSocketFactory = speech, stallAfterMs = stallAfterMs, ownerFence = ownerFence, ownerActive = ownerActive)
        }

        suspend fun start() {
            voice.start()
            assertTrue("Provider was not admitted", waitFor { events.any { it.optString("state") == "listening" } })
            // The live model finishes its greeting turn; the frames each test sends next are the owner's turn.
            receive(if (provider == "gemini") json("serverContent" to json("turnComplete" to true)) else json("type" to "response.done", "response" to json("status" to "completed")))
        }
        fun gatewayReady(index: Int, canonical: Boolean) {
            val (socket,listener)=nativeSockets[index]
            val payload=JSONObject().apply { if(canonical) put("session_authority",true) }
            listener.onMessage(socket,json("jsonrpc" to "2.0","method" to "event","params" to json("type" to "gateway.ready","payload" to payload)).toString())
        }
        fun receive(frame: JSONObject, index: Int = inputSockets.lastIndex) {
            val (socket, listener) = inputSockets[index]
            listener.onMessage(socket, frame.toString())
        }
        /** What the live model was answered for its tool calls, in the order sent. */
        fun responses() = providerFrames.flatMap { f -> f.optJSONObject("toolResponse")?.optJSONArray("functionResponses")?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty() }.mapNotNull { it.optJSONObject("response") }
        fun answered(status: String) = responses().any { it.optString("status") == status }
        /** How many times the live model got [text] as a hand-over's completed result, its function's own final response. */
        fun completedWith(text: String) = responses().count { it.optString("status") == "completed" && it.optString("result") == text }
        private var calls = 0
        /** The live model calls [name]; the provider's own frame carries it. */
        fun call(name: String, args: JSONObject, id: String = "call-${++calls}") = receive(
            if (provider == "gemini") json("toolCall" to json("functionCalls" to JSONArray().put(json("id" to id, "name" to name, "args" to args))))
            else json("type" to "response.function_call_arguments.done", "call_id" to id, "name" to name, "arguments" to args.toString()))
        fun work(text: String, id: String = "work-${++calls}") = call("hermes_work", json("text" to text), id)
        fun prompts() = nativeFrames.filter { it.optString("method") == "prompt.submit" }
        @Suppress("UNCHECKED_CAST")
        fun pendingVoiceJob(): Job {
            val field = DirectVoice::class.java.getDeclaredField("toolJobs").apply { isAccessible = true }
            val jobs = field.get(voice) as MutableMap<Job, String>
            return synchronized(jobs) { jobs.keys.single() }
        }
        fun close() { voice.close(); scope.cancel(); client.closeNative() }
    }

    companion object {
        private suspend fun waitFor(predicate: () -> Boolean): Boolean = withTimeoutOrNull(2500) {
            while (!predicate()) delay(10)
            true
        } == true
        private fun geminiFinal(text: String) = json("serverContent" to json("inputTranscription" to json("text" to text, "finished" to true)))
        private fun openAiFinal(id: String, text: String) = json("type" to "conversation.item.input_audio_transcription.completed", "item_id" to id, "content_index" to 0, "transcript" to text)
    }

    @Test(timeout = 8000) fun strictLegacyPromptOmitsCanonicalIdsAndLinksActualUserRow() = runBlocking {
        val f = Fixture()
        try {
            f.strictPromptContract = true
            f.start(); f.work("What is two plus three?")
            assertTrue("The strict legacy handler must execute one request and link its row",
                waitFor { f.jobPosts.isNotEmpty() || f.rejectedPrompts.isNotEmpty() })
            assertTrue("A strict 4000 rejection means no legacy handler ran", f.rejectedPrompts.isEmpty())
            assertEquals(1, f.executedPrompts.size)
            val params = f.executedPrompts.single().getJSONObject("params")
            assertFalse(params.has("submission_id")); assertFalse(params.has("input_id"))
            assertEquals("runtime", params.getString("session_id"))
            assertEquals("What is two plus three?", params.getString("text"))
            assertEquals(1, f.jobPosts.size)
            assertEquals(101L, f.jobPosts.single().getLong("user_row_id"))
            assertEquals("runtime", f.jobPosts.single().getString("runtime_session_id"))
            assertEquals("stored", f.jobPosts.single().getString("stored_session_id"))
            val resumes = f.nativeFrames.filter { it.optString("method") == "session.resume" }
            assertTrue(resumes.isNotEmpty())
            assertTrue(resumes.all { !it.getJSONObject("params").getBoolean("close_on_disconnect") &&
                !it.getJSONObject("params").getBoolean("inline_images") })
            assertTrue(resumes.any { it.getJSONObject("params").optBoolean("eager_build") })
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun strictCanonicalResumeKeepsCanonicalSubmissionIdentity() = runBlocking {
        val f = Fixture(authority = true)
        try {
            f.strictCanonicalResume = true
            f.start(); f.work("Check this")
            assertTrue("Canonical resume must accept only its actual fields before submitting",
                waitFor { f.prompts().isNotEmpty() || f.answered("failed") })
            assertEquals(1, f.executedPrompts.size)
            val params = f.executedPrompts.single().getJSONObject("params")
            assertTrue(params.getString("submission_id").isNotBlank())
            assertEquals("stored", params.getString("session_id"))
            assertTrue(f.jobPosts.isEmpty())
            val resumes = f.nativeFrames.filter { it.optString("method") == "session.resume" }
            assertTrue(resumes.isNotEmpty())
            assertTrue(resumes.all { it.getJSONObject("params").keys().asSequence().all { key ->
                key in setOf("session_id","profile","source","omit_messages")
            } })
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun canonicalRecoveryMountsReadOnlyWithoutLegacyLazyFieldsOrAdmission() = runBlocking {
        val f = Fixture(authority = true)
        try {
            f.strictCanonicalResume = true
            val binding = f.client.nativeSession("stored", lazy = true)
            assertEquals("stored", binding.storedSessionId)
            assertEquals("stored", binding.runtimeSessionId)
            assertEquals(binding, f.client.nativeSession("stored", lazy = true))
            val params = f.nativeFrames.single { it.optString("method") == "session.resume" }.getJSONObject("params")
            assertEquals(setOf("session_id", "profile", "source", "omit_messages"), params.keys().asSequence().toSet())
            assertEquals("stored", params.getString("session_id")); assertEquals("default", params.getString("profile"))
            assertEquals("android", params.getString("source")); assertEquals("the bind asks for no history", true, params.opt("omit_messages"))
            val unsupported = runCatching { f.client.nativeRpc("session.resume", json("session_id" to "stored", "lazy" to true)) }.exceptionOrNull()
            assertTrue("The unsupported wire field still fails before resume", unsupported is java.io.IOException && unsupported.message.orEmpty().contains("does not offer lazy"))
            assertEquals(1, f.nativeFrames.count { it.optString("method") == "session.resume" })
            assertTrue("Mounting and cached recovery cannot submit, admit, create or rerun work",
                f.nativeFrames.all { it.optString("method") in setOf("client.capabilities", "session.resume") })
            assertTrue(f.executedPrompts.isEmpty()); assertTrue(f.jobPosts.isEmpty()); assertTrue(f.workPosts.isEmpty())
            assertTrue(f.providerFrames.isEmpty()); assertEquals(0, f.contextRequests.get())
        } finally { f.close() }
    }

    @Test(timeout = 28000) fun coldNativeApprovalReadCanFinishAfterSeventeenSeconds() = runBlocking {
        val f = Fixture(stallAfterMs = 30000)
        try {
            f.strictPromptContract = true
            f.approvalDelayMs = 17000
            f.start(); f.work("Cold native request")
            val outcome = withTimeoutOrNull(22000) {
                while (f.jobPosts.isEmpty() && f.rejectedPrompts.isEmpty() &&
                    !f.answered("failed")) delay(20)
                true
            }
            assertTrue("The native cold read must finish within the enclosing budget", outcome == true)
            assertEquals("A slow approval read must not become a failed preflight", 1, f.jobPosts.size)
            assertEquals(1, f.executedPrompts.size)
            assertEquals(1, f.nativeFrames.count { it.optString("method") == "approval.pending" })
            assertEquals(101L, f.jobPosts.single().getLong("user_row_id"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun permanentNative5032IsNotSentAndIsNotRetried() = runBlocking {
        val f = Fixture()
        try {
            f.approvalError = 5032
            f.start(); f.work("Do work")
            assertTrue(waitFor { f.answered("failed") })
            assertEquals(1, f.nativeFrames.count { it.optString("method") == "approval.pending" })
            assertTrue(f.prompts().isEmpty()); assertTrue(f.jobPosts.isEmpty())
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun legacyInvalidParamsIsDefinitelyNotSent() = runBlocking {
        val f = Fixture()
        try {
            f.promptError = 4000
            f.start(); f.work("Do work")
            assertTrue(waitFor { (f.answered("failed") || f.answered("uncertain")) })
            assertEquals(1, f.rejectedPrompts.size)
            assertTrue("The rejected request cannot run a handler", f.executedPrompts.isEmpty())
            assertTrue(f.jobPosts.isEmpty())
            assertTrue("A legacy pre-handler validation refusal is definite", f.answered("failed"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun unclassifiedLegacy4000StaysUnknownAndNeverReplays() = runBlocking {
        val f = Fixture()
        try {
            f.promptError = 4000
            f.promptErrorMessage = "Some other failure"
            f.start(); f.work("Do work")
            assertTrue(waitFor { f.answered("uncertain") })
            assertEquals(1, f.prompts().size)
            assertTrue(f.jobPosts.isEmpty())
            assertTrue(!f.answered("failed"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun canonical4000LookalikeStaysUnknown() = runBlocking {
        val f = Fixture(authority = true)
        try {
            f.promptError = 4000
            f.start(); f.work("Do work")
            assertTrue(waitFor { f.answered("uncertain") })
            assertEquals(1, f.prompts().size)
            assertTrue(f.jobPosts.isEmpty())
            assertTrue(!f.answered("failed"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun lostPromptResponseRemainsUnknownAndNeverReplays() = runBlocking {
        val f = Fixture()
        try {
            f.dropPromptResponse = true
            f.start(); f.work("Do work")
            assertTrue(waitFor { f.answered("uncertain") })
            assertEquals(1, f.executedPrompts.size)
            assertEquals(1, f.prompts().size)
            assertTrue(f.jobPosts.isEmpty())
            assertTrue(!f.answered("failed"))
        } finally { f.close() }
    }

    private suspend fun hangupDuringHeldStageDoesNotSubmit(authority: Boolean) {
        val f = Fixture(authority = authority)
        try {
            f.holdStage = true; f.start(); f.voice.setVisualState("camera", "starting")
            val sent = CompletableDeferred<Unit>()
            assertTrue(f.voice.image(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte()), { true }, onSent = { sent.complete(Unit) }))
            withTimeout(2000) { sent.await() }
            f.work("What is visible?")
            withTimeout(3000) { f.stageHeld.await() }
            val job = f.pendingVoiceJob()
            val end = f.voice.close()
            f.releaseStage.complete(Unit)
            withTimeout(3000) { f.stageReleased.await(); job.join() }
            assertEquals("No new native prompt may cross hang-up", 0, f.prompts().size)
            assertTrue("An unsent staged request is reported as not sent", end.notSent == 1 && end.submissionUnknown == 0)
            assertTrue("Hang-up must not interrupt unrelated Hermes work", f.nativeFrames.none { it.optString("method") == "session.interrupt" })
            assertTrue(f.jobPosts.isEmpty())
        } finally { f.close() }
    }

    @Test(timeout = 15000) fun hangupDuringHeldLegacyFileStageNeverSubmits() = runBlocking {
        hangupDuringHeldStageDoesNotSubmit(false)
    }

    @Test(timeout = 15000) fun hangupDuringHeldCanonicalImageStageNeverSubmits() = runBlocking {
        hangupDuringHeldStageDoesNotSubmit(true)
    }

    @Test(timeout = 20000) fun heldStageStillSubmitsWhileCallLivesEvenIfOnlyFrameIsRevoked() = runBlocking {
        for (authority in listOf(false, true)) for (revoke in listOf(false, true)) {
            val f = Fixture(authority = authority); val allowed = java.util.concurrent.atomic.AtomicBoolean(true)
            try {
                f.holdStage = true; f.start(); f.voice.setVisualState("camera", "starting")
                val sent = CompletableDeferred<Unit>()
                assertTrue(f.voice.image(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte()), { allowed.get() }, onSent = { sent.complete(Unit) }))
                withTimeout(2000) { sent.await() }; f.work("What is visible?")
                withTimeout(3000) { f.stageHeld.await() }; val job = f.pendingVoiceJob()
                if (revoke) allowed.set(false)
                f.releaseStage.complete(Unit)
                withTimeout(3000) { f.stageReleased.await(); job.join() }
                assertEquals("An owned call submits exactly once", 1, f.prompts().size)
                val prompt = f.prompts().single().getJSONObject("params")
                if (revoke) {
                    assertFalse(prompt.has("attachments")); assertFalse(prompt.getString("text").contains("@file:"))
                    assertTrue(prompt.getString("text").contains("image could not be attached"))
                } else if (authority) assertTrue(prompt.has("attachments"))
                else assertTrue(prompt.getString("text").contains("@file:"))
            } finally { f.close() }
        }
    }

    @Test(timeout = 15000) fun hangupAfterPromptSendSettlesOneAcceptedAttempt() = runBlocking {
        for (authority in listOf(false, true)) {
            val f = Fixture(authority = authority)
            try {
                f.holdPrompt = true; f.start(); f.work("Do the task")
                withTimeout(3000) { f.promptHeld.await() }; val job = f.pendingVoiceJob()
                val end = f.voice.close()
                f.releasePrompt.complete(Unit); withTimeout(3000) { job.join() }
                assertEquals(1, f.prompts().size)
                assertEquals(0, end.notSent); assertEquals(1, end.submissionUnknown)
                assertTrue(f.nativeFrames.none { it.optString("method") == "session.interrupt" })
                if (!authority) assertEquals("The already-sent legacy job is linked once", 1, f.jobPosts.size)
            } finally { f.close() }
        }
    }


    @Test(timeout = 15000) fun lostStageResponseNeverClaimsTheNativePromptWasSent() = runBlocking {
        for (authority in listOf(false, true)) {
            val f = Fixture(authority = authority)
            try {
                f.dropStageResponse = true; f.start(); f.voice.setVisualState("camera", "starting")
                assertTrue(f.voice.image(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()), { true }))
                f.work("What is visible?")
                assertTrue(waitFor { f.answered("failed") })
                assertTrue(f.prompts().isEmpty()); assertTrue(f.jobPosts.isEmpty())
                assertTrue(!f.answered("uncertain"))
            } finally { f.close() }
        }
    }


    @Test(timeout = 12000) fun serviceHangupClaimPreventsPromptWhileTranscriptFenceIsStillRunning() = runBlocking {
        for (authority in listOf(false, true)) {
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            val f = Fixture(authority = authority, ownerFence = closed, ownerActive = { !closed.get() })
            val fenceEntered = CompletableDeferred<Unit>(); val releaseFence = java.util.concurrent.CountDownLatch(1)
            try {
                f.holdStage = true; f.start(); f.voice.setVisualState("camera", "starting")
                assertTrue(f.voice.image(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()), { true }))
                f.work("What is visible?"); withTimeout(3000) { f.stageHeld.await() }
                val job = f.pendingVoiceJob()
                val hangup = async(Dispatchers.Default) {
                    finishCallOnce(closed, { fenceEntered.complete(Unit); releaseFence.await(3, java.util.concurrent.TimeUnit.SECONDS) }) { f.voice.close() }
                }
                withTimeout(2000) { fenceEntered.await() }
                assertTrue(closed.get())
                f.releaseStage.complete(Unit); withTimeout(2000) { f.stageReleased.await(); job.join() }
                assertTrue("Service claim must fence prompts before transcript cleanup completes", f.prompts().isEmpty())
                releaseFence.countDown(); assertTrue(withTimeout(2000) { hangup.await() })
            } finally { releaseFence.countDown(); f.close() }
        }
    }

    @Test(timeout = 5000) fun lateVoiceInitializerDoesNotStartAfterServiceHangupClaim() = runBlocking {
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        assertTrue(finishCallOnce(closed) { })
        val f = Fixture(ownerFence = closed, ownerActive = { !closed.get() })
        try {
            f.voice.start(); delay(200)
            assertEquals("A late initializer cannot request native context", 0, f.contextRequests.get())
            assertTrue(f.providerSockets.isEmpty()); assertTrue(f.nativeFrames.isEmpty())
        } finally { f.close() }
    }

    @Test(timeout = 10000) fun freshOptInFrameReachesTheNativeTurnAsRealImageBytes() = runBlocking {
        val f = Fixture()
        try {
            f.start(); f.voice.setVisualState("camera", "starting")
            val sent = CompletableDeferred<Unit>()
            val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
            assertTrue(f.voice.image(jpeg, { true }, onSent = { sent.complete(Unit) }))
            assertTrue("Captured frame was accepted", withTimeoutOrNull(2000) { sent.await(); true } == true)
            f.work("What is on my camera?")
            assertTrue("Visual question must reach native Hermes", waitFor { f.prompts().size == 1 })
            val methods = f.nativeFrames.map { it.optString("method") }
            val attach = methods.indexOf("file.attach")
            assertTrue("Legacy Hermes must stage a file before prompt.submit", attach >= 0 && attach < methods.indexOf("prompt.submit"))
            val frame = f.nativeFrames[attach].getJSONObject("params")
            assertEquals("runtime", frame.getString("session_id"))
            val expected = java.util.Base64.getEncoder().encodeToString(jpeg)
            assertTrue(frame.getString("data_url").endsWith(expected))
            assertTrue(f.prompts().single().getJSONObject("params").getString("text").contains("@file:/profile/attachments/voice-frame.jpg"))
            assertFalse("Legacy staging must not enqueue an image for a different prompt", methods.contains("image.attach_bytes"))
        } finally { f.close() }
    }

    @Test(timeout = 10000) fun authorityImageIsBoundAtomicallyToTheSameNativeAdmission() = runBlocking {
        val f = Fixture(authority = true)
        try {
            f.start(); f.voice.setVisualState("camera", "starting")
            val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte())
            assertTrue(f.voice.image(jpeg, { true }))
            f.work("What is on my camera?")
            assertTrue(waitFor { f.prompts().size == 1 })
            val attach = f.nativeFrames.single { it.optString("method") == "image.attach_bytes" }.getJSONObject("params")
            assertEquals(java.util.Base64.getEncoder().encodeToString(jpeg), attach.getString("content_base64"))
            val prompt = f.prompts().single().getJSONObject("params")
            val image = prompt.getJSONArray("attachments").getJSONObject(0)
            assertEquals("stored", prompt.getString("session_id"))
            assertEquals("/profile/cache/images/voice-frame.jpg", image.getString("path"))
            assertEquals("image/jpeg", image.getString("mime"))
            assertTrue(prompt.getString("submission_id").isNotBlank())
        } finally { f.close() }
    }

    @Test(timeout = 10000) fun revokedFrameIsNeverUploadedToHermes() = runBlocking {
        val f = Fixture(authority = true)
        try {
            f.start(); f.voice.setVisualState("camera", "starting")
            assertTrue(f.voice.image(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()), { true }))
            f.voice.setVisualState("camera", "off")
            f.work("What is visible?")
            assertTrue(waitFor { f.prompts().size == 1 })
            assertTrue(f.nativeFrames.none { it.optString("method") in setOf("image.attach_bytes", "file.attach") })
            assertFalse(f.prompts().single().getJSONObject("params").has("attachments"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun nativeWorkDoesNotTriggerTheSpeechProviderStallWatch() = runBlocking {
        val f=Fixture(authority=true,stallAfterMs=300)
        try {
            f.start()
            val speech=ByteArray(640).also { for(i in it.indices step 2) { it[i]=(8000 and 255).toByte();it[i+1]=(8000 shr 8).toByte() } }
            repeat(40) { f.voice.pcm(speech) { true };delay(20) }
            f.work("Long native task")
            assertTrue(waitFor { f.prompts().size==1 })
            assertTrue(waitFor { f.answered("handed_over") })
            // The model says its piece about the hand-off; a pending native job is Hermes' to finish, not a stalled provider.
            f.receive(json("serverContent" to json("turnComplete" to true)))
            delay(1200)
            assertEquals("A pending native admission is not a stalled speech provider",1,f.inputSockets.size)
        } finally { f.close() }
    }

    @Test(timeout = 10000) fun unsupportedLegacyFileAttachmentSubmitsWithAnHonestVisualNotice() = runBlocking {
        val f=Fixture()
        try {
            f.fileUnavailable=true;f.start();f.voice.setVisualState("screen","starting")
            assertTrue(f.voice.image(byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte()),{ true }))
            f.work("What is on my screen?");assertTrue(waitFor { f.prompts().size==1 })
            val params=f.prompts().single().getJSONObject("params")
            assertTrue(params.getString("text").contains("image could not be attached"))
            assertFalse(params.has("attachments"))
            assertTrue(waitFor { f.events.any { it.optString("message").contains("could not be attached") } })
        } finally { f.close() }
    }

    @Test(timeout = 10000) fun aFullTextWithoutAFreshImageGoesOutAsItIs() = runBlocking {
        val f=Fixture()
        try {
            f.start();f.voice.setVisualState("camera","starting")
            f.work("Look");assertTrue(waitFor { f.prompts().size==1 })
            assertTrue("The line is there where it fits",f.prompts().single().getJSONObject("params").getString("text").contains("image could not be attached"))
            f.work("x".repeat(16000));assertTrue("${f.responses()}",waitFor { f.prompts().size==2 })
            assertEquals("x".repeat(16000),f.prompts().last().getJSONObject("params").getString("text"))
        } finally { f.close() }
    }

    @Test(timeout = 10000) fun revocationDuringStagingDoesNotBindTheOldImageToTheTurn() = runBlocking {
        val f=Fixture(authority=true);val allowed=java.util.concurrent.atomic.AtomicBoolean(true)
        try {
            f.start();f.voice.setVisualState("camera","starting")
            assertTrue(f.voice.image(byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte()),{ allowed.get() }))
            f.onStage={ allowed.set(false) }
            f.work("What is visible?");assertTrue(waitFor { f.prompts().size==1 })
            val params=f.prompts().single().getJSONObject("params")
            assertFalse(params.has("attachments"));assertTrue(params.getString("text").contains("image could not be attached"))
        } finally { f.close() }
    }


    /** A question Hermes asks during the call; the service says it with the name that was called, in the phone's language (CallAdmissionFailureTest). */
    @Test(timeout = 15000) fun aQuestionDuringTheCallIsSaid() = runBlocking {
        val f = Fixture()
        try {
            f.start(); f.work("First request"); assertTrue(waitFor { f.jobPosts.size == 1 })
            val (socket, listener) = f.nativeSockets.last()
            listener.onMessage(socket, json("jsonrpc" to "2.0", "id" to "ask-1", "method" to "approval",
                "params" to json("session_id" to f.runtime, "request_id" to "req-1", "choices" to JSONArray().put("deny"))).toString())
            assertTrue("The call never said Hermes waits", waitFor { f.events.any { it.optString("message") == CALL_NEEDS_ANSWER } })
        } finally { f.close() }
    }

    @Test(timeout = 15000) fun uncertainContinuingNativeJobRestartsTheLostCollectorWithoutAnotherPrompt() = runBlocking {
        val f = Fixture()
        try {
            f.start(); f.work("First request"); assertTrue(waitFor { f.jobPosts.size == 1 })
            val requestId = f.jobPosts.single().getString("request_id")
            f.jobs = JSONArray().put(json("job_id" to "job-1", "request_id" to requestId, "stored_session_id" to "stored",
                "runtime_session_id" to "runtime", "status" to "uncertain", "will_continue" to true))
            val (socket, listener) = f.nativeSockets.last()
            listener.onFailure(socket, java.io.IOException("fixture loss"), null)
            assertTrue("A continuing uncertain job must recover its collector", withTimeoutOrNull(6500) {
                while (f.nativeSockets.size < 2) delay(20)
                true
            } == true)
            assertEquals("Rejoining must not resubmit the accepted prompt", 1, f.prompts().size)
        } finally { f.close() }
    }


    @Test(timeout = 12000) fun terminalUncertainNativeJobDoesNotRestartTheLostCollector() = runBlocking {
        val f = Fixture()
        try {
            f.start(); f.work("First request"); assertTrue(waitFor { f.jobPosts.size == 1 })
            val requestId = f.jobPosts.single().getString("request_id")
            f.jobs = JSONArray().put(json("job_id" to "job-1", "request_id" to requestId, "stored_session_id" to "stored",
                "runtime_session_id" to "runtime", "status" to "uncertain", "will_continue" to false))
            val (socket, listener) = f.nativeSockets.last()
            listener.onFailure(socket, java.io.IOException("fixture loss"), null)
            delay(3800)
            assertEquals("Terminal uncertainty does not restart a collector", 1, f.nativeSockets.size)
            assertEquals(1, f.prompts().size)
        } finally { f.close() }
    }

    @Test(timeout = 10000) fun aFastFollowupWaitsUntilThePreviousWatchSettles() = runBlocking {
        val f=Fixture()
        try {
            f.start();f.work("First request");assertTrue(waitFor { f.jobPosts.size==1 })
            val requestId=f.jobPosts.single().getString("request_id")
            f.jobs=JSONArray().put(json("job_id" to "job-1","request_id" to requestId,"stored_session_id" to "stored","runtime_session_id" to "runtime",
                "status" to "uncertain","error_code" to "native_turn_pending_confirmation","will_continue" to true))
            f.work("Next request");delay(1400)
            assertEquals("A still-live watch must not receive an unlinked second prompt",1,f.prompts().size)
            f.jobs=JSONArray().put(json("job_id" to "job-1","request_id" to requestId,"stored_session_id" to "stored","runtime_session_id" to "runtime","status" to "done","result" to "First result."))
            assertTrue("The follow-up may start after the watch settles",waitFor { f.prompts().size==2 })
            assertEquals("Next request",f.prompts().last().getJSONObject("params").getString("text"))
        } finally { f.close() }
    }

    @Test(timeout = 10000) fun rowBoundLinkageAllowsAnIndependentFollowupDuringAnOlderUnconfirmedWatch() = runBlocking {
        val f=Fixture()
        try {
            f.rowBound=true;f.start();f.work("First request");assertTrue(waitFor { f.jobPosts.size==1 })
            val requestId=f.jobPosts.single().getString("request_id")
            f.jobs=JSONArray().put(json("job_id" to "job-1","request_id" to requestId,"stored_session_id" to "stored","runtime_session_id" to "runtime",
                "status" to "uncertain","error_code" to "native_turn_pending_confirmation","will_continue" to true))
            f.work("Next request")
            assertTrue("Row-bound linkage must not strand a distinct prompt",waitFor { f.jobPosts.size==2 })
            assertEquals(2,f.prompts().size)
            assertNotEquals(f.jobPosts.first().getLong("user_row_id"),f.jobPosts.last().getLong("user_row_id"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun fullLegacyJobTableRefusesBeforeImageStagingOrNativeMutation() = runBlocking {
        val f=Fixture()
        try {
            f.rowBound=true
            f.jobs=JSONArray().apply { repeat(64) { put(json("job_id" to "old-$it","status" to "done","runtime_session_id" to "runtime")) } }
            f.start();f.voice.setVisualState("camera","starting")
            assertTrue(f.voice.image(byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte()),{ true }))
            f.work("Check this")
            assertTrue(waitFor { f.prompts().isNotEmpty() || f.answered("failed") })
            assertEquals("A full legacy call must refuse before prompt.submit",0,f.prompts().size)
            assertTrue("A refused turn must not stage image bytes",f.nativeFrames.none { it.optString("method") in setOf("file.attach","image.attach_bytes") })
            assertTrue(f.jobPosts.isEmpty())
            assertTrue("The model is told the call reached its work limit", f.responses().any { it.optString("status") == "failed" && it.optString("detail") == "job_capacity" })
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun canonicalAdmissionDoesNotConsumeLegacyJobTableCapacity() = runBlocking {
        val f=Fixture(authority=true)
        try {
            f.rowBound=true;f.canonicalAlsoRow=true
            f.jobs=JSONArray().apply { repeat(64) { put(json("job_id" to "old-$it","status" to "done","runtime_session_id" to "stored")) } }
            f.start();f.work("Check this")
            assertTrue("Canonical admission uses its actual admission receipt",waitFor { f.prompts().size==1 })
            @Suppress("UNCHECKED_CAST")
            val receipts=DirectVoice::class.java.getDeclaredField("toolReceipts").apply { isAccessible=true }.get(f.voice) as Map<String,JSONObject>
            assertTrue("The exact admission must be retained before checking for a job POST",waitFor {
                synchronized(receipts) { receipts.values.any { it.optString("admission_id")=="admission-1" && it.optString("runtime_session_id")=="stored" } }
            })
            assertTrue(f.jobPosts.isEmpty())
        } finally { f.close() }
    }

    /** Owner, 4 Nov 2026: "ask for an email to be drafted and ask for a call back then close" — Hermes finishes it and calls back. */
    @Test(timeout = 8000) fun handingWorkToHermesWithACallbackLinksTheJobSoTheCallBackComes() = runBlocking {
        val f=Fixture(authority=true)
        try {
            f.rowBound=true;f.canonicalAlsoRow=true
            f.start();f.call("hermes_work",json("text" to "Draft the reply to Carlos",GeminiWire.OWNER_ASKED_FOR_CALL_BACK to true))
            assertTrue("Callback intent is durable before native admission",waitFor { f.workPosts.size==1 && f.prompts().size==1 })
            assertTrue(f.workPosts.single().getBoolean("callback"))
            assertEquals(f.workPosts.single().getString("request_id"),f.prompts().single().getJSONObject("params").getString("submission_id"))
            assertTrue("Canonical admission requires no later user-row linkage",f.jobPosts.isEmpty())
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun aCallbackAskedAfterTheHandOffLinksThatWorkWithoutSendingItAgain() = runBlocking {
        val f=Fixture(authority=true)
        try {
            f.rowBound=true;f.canonicalAlsoRow=true
            f.start();f.work("Draft the reply to Carlos")
            @Suppress("UNCHECKED_CAST")
            val receipts=DirectVoice::class.java.getDeclaredField("toolReceipts").apply { isAccessible=true }.get(f.voice) as Map<String,JSONObject>
            assertTrue(waitFor { synchronized(receipts) { receipts.values.any { it.optString("admission_id")=="admission-1" } } })
            assertTrue("Canonical admission needs no legacy row link",f.jobPosts.isEmpty())
            // The model's turn after the hand-over ends (the greeting's turn first), and the owner says yes (device round 1).
            repeat(2) { f.receive(json("serverContent" to json("turnComplete" to true))) }
            f.receive(json("serverContent" to json("inputTranscription" to json("text" to "Yes, call me back."))))
            f.call("hermes_callback",json("scope" to "latest"))
            assertTrue(waitFor { f.callbackPosts.size==1 })
            assertEquals("latest",f.callbackPosts.single().getString("scope"))
            assertEquals("Hermes got the work once",1,f.prompts().size)
        } finally { f.close() }
    }

    @Test(timeout = 12000) fun delayedGatewayReadyNeverFallsBackToLegacyStaging() = runBlocking {
        val f=Fixture(authority=true,sendGatewayReady=false)
        try {
            f.start();f.voice.setVisualState("camera","starting")
            assertTrue(f.voice.image(byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte()),{ true }))
            f.work("What is visible?")
            assertTrue(waitFor { f.nativeSockets.size==1 })
            delay(1800)
            assertTrue("Before gateway.ready neither resume, image nor prompt may be sent",f.nativeFrames.none { it.optString("method") in setOf("session.resume","file.attach","image.attach_bytes","prompt.submit") })
            f.gatewayReady(0,true)
            assertTrue("The same socket's canonical ready permits an atomic image turn",waitFor { f.prompts().size==1 })
            assertTrue(f.nativeFrames.any { it.optString("method")=="image.attach_bytes" })
            assertTrue(f.nativeFrames.none { it.optString("method")=="file.attach" })
            assertTrue(f.prompts().single().getJSONObject("params").has("attachments"))
        } finally { f.close() }
    }

    @Test(timeout = 12000) fun missingGatewayReadyRefusesBeforeAnyNativeMutation() = runBlocking {
        val f=Fixture(authority=true,sendGatewayReady=false)
        try {
            f.start();f.voice.setVisualState("camera","starting")
            assertTrue(f.voice.image(byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte()),{ true }))
            f.work("What is visible?")
            val settled=withTimeoutOrNull(6500) { while(f.prompts().isEmpty() && !f.answered("failed")) delay(10);true }==true
            assertTrue("An unknown ready state must end with an honest refusal",settled)
            assertTrue("No resume, image staging or prompt.submit is safe without gateway.ready",f.nativeFrames.none { it.optString("method") in setOf("session.resume","file.attach","image.attach_bytes","prompt.submit") })
        } finally { f.close() }
    }

    @Test(timeout = 14000) fun staleGatewayReadyCannotAuthorizeAReplacementSocket() = runBlocking {
        val f=Fixture(authority=true,sendGatewayReady=false)
        try {
            f.start();f.voice.setVisualState("camera","starting")
            assertTrue(f.voice.image(byteArrayOf(0xff.toByte(),0xd8.toByte(),0xff.toByte()),{ true }))
            f.work("First request")
            assertTrue(waitFor { f.nativeSockets.size==1 })
            delay(100)
            val (oldSocket,oldListener)=f.nativeSockets[0]
            oldListener.onFailure(oldSocket,java.io.IOException("Fixture disconnect"),null)
            f.gatewayReady(0,true)
            f.work("Second request")
            assertTrue(waitFor { f.nativeSockets.size>=2 })
            delay(1800)
            assertTrue("An old socket's ready event must not authorize a replacement",f.nativeFrames.none { it.optString("method") in setOf("session.resume","file.attach","image.attach_bytes","prompt.submit") })
            f.gatewayReady(1,true)
            assertTrue(waitFor { f.prompts().size==1 })
            assertEquals("Second request",f.prompts().single().getJSONObject("params").getString("text"))
            assertTrue(f.prompts().single().getJSONObject("params").has("attachments"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun cancellingACompletedJobNeverInterruptsItsRuntime() = runBlocking {
        val f = Fixture()
        try {
            f.jobs = JSONArray().put(json("job_id" to "old", "status" to "done", "runtime_session_id" to "runtime"))
                .put(json("job_id" to "new", "status" to "watching", "runtime_session_id" to "runtime"))
            val method = DirectVoice::class.java.getDeclaredMethod("tool", JSONObject::class.java, java.lang.Long.TYPE, Continuation::class.java).apply { isAccessible = true }
            suspendCoroutineUninterceptedOrReturn<Unit> { continuation ->
                method.invoke(f.voice, json("id" to "cancel-old", "name" to "hermes_cancel", "args" to json("job_id" to "old")), 0L, continuation)
            }
            assertTrue("An old job must never interrupt a newer voice or chat turn", f.nativeFrames.none { it.optString("method") == "session.interrupt" })
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun aFinalOwnerTranscriptSubmitsNothingToHermes() = runBlocking {
        for (provider in listOf("gemini", "openai")) {
            val f = Fixture(provider)
            try {
                f.start()
                f.receive(if (provider == "gemini") geminiFinal("What is in my calendar?") else openAiFinal("item-1", "What is in my calendar?"))
                delay(300)
                assertTrue("$provider: the owner's words stay with the live model", f.prompts().isEmpty())
                assertTrue(f.jobPosts.isEmpty())
                assertTrue("$provider: the call card still shows them", f.events.any { it.optString("role") == "user" && it.optString("text") == "What is in my calendar?" })
                assertTrue("$provider: a normal turn shows no verification warning", f.events.none { it.optString("type") == "warning" })
            } finally { f.close() }
        }
    }

    @Test(timeout = 8000) fun theLiveModelsOwnAnswerIsCaptionedAndPlayed() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            f.receive(geminiFinal("What is in my calendar?"))
            f.receive(json("serverContent" to json("outputTranscription" to json("text" to "Your calendar is empty."))))
            f.receive(json("serverContent" to json("modelTurn" to json("parts" to JSONArray().put(json("inlineData" to json("mimeType" to "audio/pcm;rate=24000", "data" to "AAE=")))))))
            f.receive(json("serverContent" to json("generationComplete" to true, "turnComplete" to true)))
            assertTrue("The model's own audio plays", waitFor { f.audio.size == 1 })
            assertTrue(waitFor { f.events.any { it.optString("type") == "turn_complete" } })
            assertTrue(f.events.any { it.optString("role") == "assistant" && it.optString("text").contains("calendar is empty") })
            assertTrue("Answering never goes through Hermes", f.prompts().isEmpty())
        } finally { f.close() }
    }

    @Test(timeout = 12000) fun aReplayedToolCallIdAfterReconnectRunsOnce() = runBlocking {
        val f = Fixture("openai")
        try {
            f.start()
            f.work("Check that", id = "call-1")
            assertTrue("The first call reaches Hermes", waitFor { f.prompts().size == 1 })
            val (socket, listener) = f.inputSockets.first()
            listener.onFailure(socket, java.io.IOException("fixture disconnect"), null)
            assertTrue("Provider must reconnect", waitFor { f.inputSockets.size >= 2 })
            assertTrue("Provider must be admitted after reconnect", waitFor { f.events.count { it.optString("state") == "listening" } >= 2 })
            f.work("Check that", id = "call-1")
            delay(300)
            assertEquals("A replayed call id never runs twice", 1, f.prompts().size)
        } finally { f.close() }
    }

    @Test(timeout = 12000) fun aVerifiedNativeResultIsToldToTheLiveModelAndNeverRenderedByThePhone() = runBlocking {
        val f = Fixture(authority = true)
        try {
            f.start(); f.work("Check this")
            assertTrue(waitFor { f.prompts().size == 1 })
            f.admission = json("status" to "terminal", "outcome" to "completed", "admission_id" to "admission-1", "ref" to json("session_id" to "stored"), "result" to json("final_response" to "Hermes verified it."))
            assertTrue("The result reaches the live model as the hand-over's own answer", withTimeoutOrNull(6000) { while (f.completedWith("Hermes verified it.") == 0) delay(10); true } == true)
            delay(3500)
            assertEquals("It is told once, though the job list is read again", 1, f.completedWith("Hermes verified it."))
            assertTrue("No scripted turn carries it", f.providerFrames.none { it.toString().contains("Verified update from Hermes") })
            assertTrue("The phone renders no speech of its own", f.audio.isEmpty())
        } finally { f.close() }
    }

    @Test(timeout = 18000) fun pendingUncertaintyCanRecoverToAVerifiedNativeReply() = runBlocking {
        val f = Fixture()
        try {
            f.start(); f.work("Check the long task")
            assertTrue(waitFor { f.jobPosts.size == 1 })
            val requestId = f.jobPosts.single().getString("request_id")
            f.jobs = JSONArray().put(json("job_id" to "job-1", "request_id" to requestId, "stored_session_id" to "stored", "runtime_session_id" to "runtime",
                "status" to "uncertain", "error_code" to "native_turn_pending_confirmation", "will_continue" to true))
            // Hermes is still confirming: the hand-over stays open (quietly running), nothing final and nothing scripted is said.
            delay(3500)
            assertTrue(f.answered("handed_over"));assertFalse(f.answered("uncertain"))
            f.jobs = JSONArray().put(json("job_id" to "job-1", "request_id" to requestId, "stored_session_id" to "stored", "runtime_session_id" to "runtime",
                "status" to "done", "result" to "A verified final reply."))
            assertTrue("A later verified result is still told to the model", withTimeoutOrNull(6000) { while (f.completedWith("A verified final reply.") == 0) delay(10); true } == true)
            assertEquals(1, f.completedWith("A verified final reply."))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun cachedLegacyJobCannotInterruptANewerGeneration() = runBlocking {
        val f=Fixture()
        var newerGenerationRunning=true
        val currentGeneration=2
        try {
            f.start()
            f.jobs=JSONArray().put(json("job_id" to "old-generation","status" to "working","runtime_session_id" to "runtime",
                "stored_session_id" to "stored","user_row_id" to 101))
            f.onInterrupt={ params ->
                if(!params.has("execution_generation")||params.optInt("execution_generation")==currentGeneration) newerGenerationRunning=false
            }
            f.call("hermes_cancel",json("job_id" to "old-generation"))
            assertTrue(waitFor { f.responses().isNotEmpty() })
            assertTrue("The current runtime is generation2; a cached row101 from generation1 has no authority to stop it",newerGenerationRunning)
            assertTrue(f.nativeFrames.none { it.optString("method")=="session.interrupt" })
            assertEquals("failed",f.responses().last().getString("status"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun legacyCancellationWithoutExactAuthorityIsNotSentAndNotRetried() = runBlocking {
        val f = Fixture()
        try {
            f.start()
            f.jobs = JSONArray().put(json("job_id" to "new", "status" to "watching", "runtime_session_id" to "runtime"))
            f.call("hermes_cancel", json("job_id" to "new"), "cancel-1")
            assertTrue(waitFor { f.responses().isNotEmpty() })
            assertEquals("failed",f.responses().last().getString("status"))
            assertEquals("exact_cancel_unavailable",f.responses().last().getString("detail"))
            f.call("hermes_cancel", json("job_id" to "new"), "cancel-1")
            assertTrue("The model gets the outcome", waitFor { f.providerFrames.any { it.optJSONObject("toolResponse")?.toString()?.contains("cancel-1") == true } })
            delay(200)
            assertEquals("Neither the original nor a replay may send an unscoped runtime interrupt",0,f.nativeFrames.count { it.optString("method") == "session.interrupt" })
            f.jobs = JSONArray().put(json("job_id" to "waiting", "status" to "submission_unconfirmed", "runtime_session_id" to "runtime"))
            f.call("hermes_cancel", json("job_id" to "waiting"), "cancel-2")
            assertTrue(waitFor { f.responses().size > 1 })
            assertEquals("A job that waits for its start is not finished","exact_cancel_unavailable",f.responses().last().getString("detail"))
        } finally { f.close() }
    }

    @Test(timeout = 8000) fun aStoppedCallJobCarriesTheGoalPauseFlag() = runBlocking {
        val f = Fixture(authority = true)
        try {
            f.start()
            f.admission = json("status" to "started", "admission_id" to "admission-1", "execution_generation" to 2,
                "ref" to json("session_id" to "runtime"))
            f.jobs = JSONArray().put(json("job_id" to "job-1", "status" to "working", "runtime_session_id" to "runtime",
                "stored_session_id" to "stored", "admission_id" to "admission-1"))
            f.call("hermes_cancel", json("job_id" to "job-1"))
            assertTrue("A started call job is interrupted",
                waitFor { f.nativeFrames.any { it.optString("method") == "session.interrupt" } })
            val interrupt = f.nativeFrames.single { it.optString("method") == "session.interrupt" }.getJSONObject("params")
            assertEquals("runtime", interrupt.getString("session_id"))
            assertEquals(2, interrupt.getInt("execution_generation"))
            assertTrue("Stop must also pause a goal", interrupt.has("hold_queue"))
            assertEquals(false, interrupt.getBoolean("hold_queue"))
        } finally { f.close() }
    }
}
