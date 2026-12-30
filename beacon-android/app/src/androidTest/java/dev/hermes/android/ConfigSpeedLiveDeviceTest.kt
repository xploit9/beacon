package dev.hermes.android

import android.os.Bundle
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.newProfileBody
import dev.hermes.android.data.validNativeProfile
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.Assume.assumeTrue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/** Opt-in live samples on the demo fixture, with one sign-in and a disposable chat. */
class ConfigSpeedLiveDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val compose = createAndroidComposeRule<BeaconActivity>()

    private fun emit(sample: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("config_speed", sample)
        })
    }

    private suspend fun await(phase: String, timeoutMs: Long = 45_000, predicate: () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!predicate()) delay(20) }
        } catch (failure: TimeoutCancellationException) {
            throw AssertionError("Config probe timed out at $phase", failure)
        }
    }

    private suspend fun connectedViewModel(trace: ConfigTrace? = null): BeaconViewModel {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        emit("startup authenticated=${vm.ui.value.authenticated} connected=${vm.ui.value.connected} restoring=${vm.ui.value.restoringSession}")
        if (trace != null) {
            val original = checkNotNull(vm.client)
            withContext(Dispatchers.Main.immediate) {
                vm.profileSwitchClientFactoryForTest = { auth -> trace.client(auth, original, vm.app) }
            }
            if (trace.created == 0) withContext(Dispatchers.Main.immediate) { vm.connect(signIn.origin) }.join()
        }
        if (trace?.created == 0 || !vm.ui.value.connected || vm.client?.scope?.origin != signIn.origin) {
            withContext(Dispatchers.Main.immediate) { vm.connect(signIn.origin) }.join()
        }
        await("signed-in demo client", 90_000) {
            vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client?.scope?.origin == signIn.origin
        }
        emit("demo client verified")
        return vm
    }

    private fun settle(tag: String) {
        compose.waitUntil(30_000) {
            compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { !it.config.contains(SemanticsProperties.Disabled) }
        }
    }

    private fun modelClick(provider: String, model: String, pending: () -> Boolean): Long {
        compose.onNodeWithTag("composer-model-effort").performClick()
        compose.onNodeWithTag("composer-choose-model").performClick()
        settle("models-search")
        val search = compose.onNodeWithTag("models-search")
        search.performTextInput(model)
        val tag = "model:$provider:$model"
        settle(tag)
        return timedClick(tag, pending)
    }

    private fun timedClick(tag: String, pending: (() -> Boolean)? = null): Long {
        val node = compose.onNodeWithTag(tag)
        val action = node.fetchSemanticsNode().config[SemanticsActions.OnClick].action ?: error("Missing click for ${tag.substringBefore(':')}")
        return compose.runOnUiThread {
            SystemClock.elapsedRealtime().also {
                check(action())
                if (pending != null) check(pending()) { "The selected row started no config write" }
            }
        }
    }

    private suspend fun sessionInfo(client: BeaconClient, id: String, binding: String): JSONObject {
        val snapshot = client.nativeTurnRpc(client.nativeTurnLease(id, binding), "session.resume",
            json("session_id" to binding, "omit_messages" to true))
        return snapshot.optJSONObject("info") ?: snapshot
    }

    private class ConfigTrace {
        data class Mark(val stage: String, val sent: Long, val received: Long)
        val marks = ConcurrentLinkedQueue<Mark>()
        @Volatile var created = 0

        fun client(auth: dev.hermes.android.data.AuthContext, active: BeaconClient, app: BeaconApplication): BeaconClient {
            created++
            val transport = active.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(30, TimeUnit.SECONDS).build()
            val sockets = WebSocket.Factory { request, listener ->
                val waiting = ConcurrentHashMap<String, Pair<String, Long>>()
                var proxy: WebSocket? = null
                fun wrap(socket: WebSocket): WebSocket = synchronized(waiting) {
                    proxy ?: object : WebSocket by socket {
                        override fun send(text: String): Boolean {
                            val frame = JSONObject(text)
                            val params = frame.optJSONObject("params")
                            val stage = when (frame.string("method")) {
                                "session.resume" -> if (params?.optBoolean("omit_messages") == true) "resume_thin" else "resume_full"
                                "session.mutate" -> "mutation"
                                "config.get" -> if (params?.string("key") == "reasoning") "reasoning_read" else ""
                                "config.set" -> if (params?.string("key") == "reasoning") "reasoning_write" else ""
                                else -> ""
                            }
                            if (stage.isNotEmpty()) waiting[frame.get("id").toString()] = stage to SystemClock.elapsedRealtime()
                            return socket.send(text)
                        }
                    }.also { proxy = it }
                }
                val opening = SystemClock.elapsedRealtime()
                val socket = transport.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        marks += Mark("socket_upgrade", opening, SystemClock.elapsedRealtime())
                        listener.onOpen(wrap(webSocket), response)
                    }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val received = SystemClock.elapsedRealtime()
                        val frame = JSONObject(text)
                        if (frame.has("result") || frame.has("error")) waiting.remove(frame.opt("id").toString())?.let { (stage, sent) ->
                            marks += Mark(stage, sent, received)
                        }
                        listener.onMessage(wrap(webSocket), text)
                    }
                    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.onMessage(wrap(webSocket), bytes)
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = listener.onClosing(wrap(webSocket), code, reason)
                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(wrap(webSocket), code, reason)
                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = listener.onFailure(wrap(webSocket), t, response)
                })
                wrap(socket)
            }
            return BeaconClient(auth, app.auth, sockets, persistContext = false, configureHttp = { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    val path = request.url.encodedPath
                    val method = request.method
                    val stage = when {
                        path.endsWith("/model-capabilities") -> "model_capabilities"
                        path.endsWith("/api/session/update") && method == "POST" -> "session_update"
                        (path.endsWith("/api/reasoning") || path.endsWith("/api/mobile/beacon/reasoning")) && method == "POST" -> "reasoning_update"
                        path.endsWith("/api/session") && method == "GET" -> "session_read"
                        path.endsWith("/api/sessions") && method == "GET" -> "sessions_list"
                        path.endsWith("/api/chat/start") && method == "POST" -> "turn_submit"
                        path.startsWith("/api/sessions/") && path.endsWith("/messages") -> "passive_history"
                        path.endsWith("/gateway-ticket") -> "ticket"
                        else -> ""
                    }
                    val sent = SystemClock.elapsedRealtime()
                    chain.proceed(request).also {
                        if (stage.isNotEmpty()) marks += Mark(stage, sent, SystemClock.elapsedRealtime())
                    }
                }
            })
        }
    }

    private suspend fun awaitTurn(client: BeaconClient, id: String, binding: String, admission: String): JSONObject = withTimeout(75_000) {
        suspend fun receipt(): JSONObject {
            try {
                return client.nativeTurnRpc(client.nativeTurnLease(id, binding), "prompt.receipt",
                    json("session_id" to binding, "admission_id" to admission, "include_result" to true))
            } catch (_: dev.hermes.android.data.NativeTurnNotSent) {
                val current = client.nativeSession(id, omitMessages = true)
                return client.nativeTurnRpc(client.nativeTurnLease(id, current.runtimeSessionId), "prompt.receipt",
                    json("session_id" to current.runtimeSessionId, "admission_id" to admission, "include_result" to true))
            }
        }
        var answer = receipt()
        while (answer.string("status") != "terminal") {
            delay(350)
            answer = receipt()
        }
        answer
    }

    @Test(timeout = 900_000) fun toolsetToggleConfirmsTheDemoWrite() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val count = (args.getString("configSamples")?.toInt() ?: 20).also { require(it in 1..20) }
        val vm = connectedViewModel()
        val initial = checkNotNull(vm.client)
        val from = initial.scope.profile
        val profile = "qa-" + UUID.randomUUID().toString().replace("-", "")
        val admin = initial.detached()
        var created = false
        try {
            created = admin.nativeRequest("/api/profiles", "POST", newProfileBody(profile, from, "Config timing fixture")).optBoolean("ok")
            check(created) { "Demo profile creation was not confirmed" }
            withContext(Dispatchers.Main.immediate) { vm.switchProfile(profile) }.join()
            await("toolset fixture profile") { vm.client?.scope?.profile == profile && vm.ui.value.bootstrap.string("profile") == profile }
            val client = checkNotNull(vm.client)
            val path = "/api/tools/toolsets"
            val name = "session_search"
            suspend fun enabled(): Boolean = client.nativeGet(path, mapOf("profile" to profile)).rows("items")
                .single { it.string("name") == name && it.string("source") != "plugin" }.getBoolean("enabled")
            var before = enabled()
            val tag = "tool-row:$name"
            repeat(count) { index ->
                compose.runOnIdle { vm.more("Tools & commands") }
                settle("tools-search")
                compose.onNodeWithTag("tools-search").performTextClearance()
                compose.onNodeWithTag("tools-search").performTextInput(name)
                settle(tag)
                val start = timedClick(tag)
                await("toolset confirmation") {
                    vm.ui.value.notice == "Saved for new chats" &&
                        vm.data.value["native-tools"]?.rows("items")?.singleOrNull { it.string("name") == name }?.optBoolean("enabled") == !before
                }
                val ui = SystemClock.elapsedRealtime()
                val after = enabled()
                val verifiedAt = SystemClock.elapsedRealtime()
                emit("toolset iteration=${index + 1} settled_ms=${ui-start} verify_ms=${verifiedAt-ui} confirmed=${after != before}")
                check(after != before) { "Hermes did not retain the toolset toggle" }
                val previous = vm.chat.value.sessionId
                withContext(Dispatchers.Main.immediate) { vm.newChat(liveTestChatBody(client, "Toolset timing ${index + 1}")) }.join()
                await("toolset next chat") {
                    vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady
                }
                val id = vm.chat.value.sessionId
                val binding = client.nativeSession(id, omitMessages = true)
                val submission = client.post("/api/chat/start", json("session_id" to id,
                    "message" to "Reply only with OK. Toolset fixture sample ${index + 1}.", "client_request_id" to UUID.randomUUID().toString()))
                val admitted = SystemClock.elapsedRealtime()
                val terminal = awaitTurn(client, id, binding.runtimeSessionId, submission.getString("admission_id"))
                val terminalAt = SystemClock.elapsedRealtime()
                val info = sessionInfo(client, id, binding.runtimeSessionId)
                val enabledToolsets = info.getJSONArray("enabled_toolsets").strings()
                val proved = terminal.string("outcome") == "completed" && !info.optBoolean("lazy", true) && (name in enabledToolsets) == after
                emit("toolset iteration=${index + 1} admitted_ms=${admitted-start} turn_ms=${terminalAt-start} usage_verify_ms=${SystemClock.elapsedRealtime()-terminalAt} toolset_proved=$proved")
                check(proved) { "Hermes' next turn did not have the saved toolset selection" }
                before = after
                compose.runOnIdle { vm.notice("") }
            }
        } finally {
            try {
                if (created) {
                    withContext(Dispatchers.Main.immediate) { vm.switchProfile(from) }.join()
                    check(admin.nativeRequest("/api/profiles/$profile", "DELETE").optBoolean("ok"))
                }
            } finally {
                admin.closeNative()
            }
        }
    }

    @Test(timeout = 900_000) fun profileSwitchLoadsTheDemoProfiles() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val count = (args.getString("configSamples")?.toInt() ?: 20).also { require(it in 1..20) }
        val fresh = args.getString("configProfileMode") != "warm"
        val vm = connectedViewModel()
        val initial = checkNotNull(vm.client)
        val from = initial.scope.profile
        compose.runOnIdle { vm.load("navigation-profiles", "/api/profiles", force = true) }
        await("profile targets") { vm.data.value["navigation-profiles"]?.rows("profiles").orEmpty().any { it.string("name") != from } }
        val other = checkNotNull(vm.data.value["navigation-profiles"]?.rows("profiles")
            ?.map { it.string("name") }?.firstOrNull { it.isNotBlank() && it != from && validNativeProfile(it) })
        val fixture = listOf(from, other)
        val admin = initial.detached()
        val chats = mutableMapOf<String, String>()
        val indexReadAt = BeaconViewModel::class.java.getDeclaredField("indexReadAt").apply { isAccessible = true }
        try {
            for (profile in fixture) {
                if (profile != from) withContext(Dispatchers.Main.immediate) { vm.switchProfile(profile) }.join()
                await("prepare profile") { vm.client?.scope?.profile == profile && vm.ui.value.bootstrap.string("profile") == profile }
                val before = vm.chat.value.sessionId
                withContext(Dispatchers.Main.immediate) { vm.newChat(json("title" to "Config timing fixture")) }.join()
                await("prepare profile chat") { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != before && vm.chat.value.projectionReady }
                val chat = vm.chat.value.sessionId
                val setupPrompt = "Reply only with OK. This is a config fixture setup turn."
                withContext(Dispatchers.Main.immediate) {
                    vm.composer(TextFieldValue(setupPrompt))
                    vm.send()
                }
                await("prepare profile turn") { vm.chat.value.sessionId == chat && vm.chat.value.messages.lastOrNull()?.role == "assistant" && vm.chat.value.streamId.isBlank() }
                if (!fresh) await("prepare cached settings") { vm.data.value["native-tools"]?.has("items") == true }
                chats[profile] = chat
            }
            compose.runOnIdle { vm.load("navigation-profiles", "/api/profiles", force = true) }
            await("profile catalog") {
                val rows = vm.data.value["navigation-profiles"]?.rows("profiles").orEmpty()
                rows.any { it.string("name") == fixture[0] } && rows.any { it.string("name") == fixture[1] }
            }
            repeat(count) { i ->
                val target = fixture[i % 2]
                // Expire the target's cached settings before the tap, while leaving its chat and index caches alone.
                // A warm repeat can intentionally keep a settings read obtained within the two-minute TTL.
                if (fresh) withContext(Dispatchers.Main.immediate) { vm.screens.invalidate(initial.scope.copy(profile = target), "/api/tools/toolsets") }
                compose.runOnIdle { vm.toggleSessions(false) }
                compose.waitForIdle()
                compose.onNodeWithTag("navigation-toggle").performClick()
                settle("navigation-profile")
                compose.onNodeWithTag("navigation-profile").performClick()
                settle("navigation-profile-menu")
                val tag = "navigation-profile-option:$target"
                settle(tag)
                val tappedWallTime = System.currentTimeMillis()
                val start = timedClick(tag)
                await("profile identity") { vm.client?.scope?.profile == target && vm.ui.value.bootstrap.string("profile") == target }
                val identity = SystemClock.elapsedRealtime()
                val chat = chats.getValue(target)
                await("profile live chat and model") { vm.chat.value.sessionId == chat && vm.chat.value.projectionReady && vm.chat.value.raw.string("model").isNotBlank() }
                val shown = SystemClock.elapsedRealtime()
                fun listed() = vm.ui.value.sessions.any { it.string("id", it.string("session_id")) == chat }
                fun settingsReady() = vm.data.value["native-tools"]?.let {
                    val at = it.optLong("_cached_at")
                    it.has("items") && !it.optBoolean("_stale") && at > 0 && (at >= tappedWallTime) == fresh
                } == true
                try {
                    await("profile chat list and settings") {
                        indexReadAt.getLong(vm) >= tappedWallTime && listed() && settingsReady()
                    }
                } catch (failure: AssertionError) {
                    emit("profile stopped identity_ms=${identity-start} chat_model_ui_ms=${shown-start} index_fresh=${indexReadAt.getLong(vm) >= tappedWallTime} chat_listed=${listed()} settings_ready=${settingsReady()} expected_fresh=$fresh")
                    throw failure
                }
                val hydrated = SystemClock.elapsedRealtime()
                val client = checkNotNull(vm.client).detached()
                try {
                    val listing = client.get("/api/sessions")
                    val listAt = SystemClock.elapsedRealtime()
                    val tools = client.nativeGet("/api/tools/toolsets", mapOf("profile" to target))
                    val settingsAt = SystemClock.elapsedRealtime()
                    check(listing.rows("sessions").any { it.string("id", it.string("session_id")) == chat })
                    check(tools.has("items"))
                    emit("profile iteration=${i + 1} identity_ms=${identity-start} chat_model_ui_ms=${shown-start} hydrated_ms=${hydrated-start} list_probe_ms=${listAt-hydrated} settings_probe_ms=${settingsAt-listAt} settings_fresh=$fresh")
                } finally {
                    client.closeNative()
                }
            }
        } finally {
            try {
                withContext(Dispatchers.Main.immediate) { vm.switchProfile(from) }.join()
                for ((profile, chat) in chats) {
                    val cleanup = admin.forAuthorizedProfile(profile)
                    try { cleanup.post("/api/session/delete", json("session_id" to chat, "scope_key" to initial.scope.copy(profile = profile).session(chat).key)) }
                    finally { cleanup.closeNative() }
                }
            } finally {
                admin.closeNative()
            }
        }
    }

    @Test(timeout = 900_000) fun modelAndReasoningUseTheDemoSession() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val count = (args.getString("configSamples")?.toInt() ?: 20).also { require(it in 1..20) }
        val kind = args.getString("configSampleKind") ?: "model"
        check(kind in setOf("model", "reasoning"))
        val trace = if (args.getString("configTrace") == "1") ConfigTrace() else null
        val vm = connectedViewModel(trace)
        val previous = vm.chat.value.sessionId
        val client = checkNotNull(vm.client)
        val body = liveTestChatBody(client, "Config timing " + UUID.randomUUID())
        withContext(Dispatchers.Main.immediate) { vm.newChat(body) }.join()
        await("disposable chat") { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady }
        val id = vm.chat.value.sessionId
        try {
            val binding = client.nativeSession(id, omitMessages = true)
            val lease = client.nativeTurnLease(id, binding.runtimeSessionId)
            emit("transport authority=${lease.authority} kind=$kind")
            check(lease.authority) { "The probe expects the pinned Hermes session authority" }
            val modelIds = listOf("command-code/deepseek-deepseek-v4.1-flash", "gpt-6.1-sol")
            val routes = if (kind == "model") {
                val rows = client.get("/api/models").rows("groups")
                modelIds.associateWith { model ->
                    rows.firstOrNull { group -> group.rows("models").any { it.string("id") == model } }
                        ?.string("provider_id")?.takeIf { it.isNotBlank() } ?: error("A configured demo model is absent from the picker")
                }
            } else emptyMap()
            val proofField = if (kind == "model") "model" else "reasoning_effort"
            var providerLimited = 0
            repeat(count) { i ->
                val before = sessionInfo(client, id, binding.runtimeSessionId).string(proofField)
                val selected: String
                val start: Long
                if (kind == "model") {
                    selected = modelIds.first { it != before }
                    start = modelClick(routes.getValue(selected), selected) { vm.modelSaving.value.isNotBlank() }
                } else {
                    compose.runOnIdle { vm.openCatalog("Reasoning") }
                    val options = listOf("low", "medium", "high", "minimal", "xhigh", "max", "ultra", "none")
                    fun offered(level: String) = level != before && compose.onAllNodesWithTag("reasoning-level:$level")
                        .fetchSemanticsNodes().any { it.config.getOrNull(SemanticsProperties.Selected) != true }
                    compose.waitUntil(30_000) {
                        options.any(::offered)
                    }
                    selected = options.first(::offered)
                    start = timedClick("reasoning-level:$selected") { vm.reasoningSaving.value }
                }
                // The chip the owner watches: the picked value as soon as the tap paints it, before Hermes' answer settles the rest.
                await("$kind shows the pick", 20_000) {
                    if (kind == "model") vm.chat.value.raw.string("model") == selected else vm.chat.value.sessionReasoningEffort == selected
                }
                val painted = SystemClock.elapsedRealtime()
                await("$kind pending clears") { vm.modelSaving.value.isBlank() && !vm.reasoningSaving.value }
                val ui = SystemClock.elapsedRealtime()
                val window = trace?.marks?.filter { it.sent >= start && it.received <= ui }.orEmpty()
                window.forEach { mark ->
                    emit("hop kind=$kind sample=${i + 1} stage=${mark.stage} from_tap_ms=${mark.sent-start} duration_ms=${mark.received-mark.sent}")
                }
                trace?.marks?.clear()
                val proofStarted = SystemClock.elapsedRealtime()
                val proof = sessionInfo(client, id, binding.runtimeSessionId).string(proofField)
                val confirmed = SystemClock.elapsedRealtime()
                emit("$kind iteration=${i + 1} painted_ms=${painted-start} settled_ms=${ui-start} answer_ms=${ui-painted} verify_ms=${confirmed-proofStarted} confirmed=${proof == selected}")
                check(proof == selected) { "Hermes did not confirm the changed $kind" }
                val prompt = "Reply only with OK. Config fixture sample ${i + 1}."
                val submitted = client.post("/api/chat/start", json(
                    "session_id" to id, "message" to prompt, "client_request_id" to UUID.randomUUID().toString(),
                ))
                val admission = submitted.getString("admission_id")
                check(submitted.optBoolean("accepted") && admission.isNotBlank())
                val admitted = SystemClock.elapsedRealtime()
                val terminal = awaitTurn(client, id, binding.runtimeSessionId, admission)
                val turnDone = SystemClock.elapsedRealtime()
                val stored = client.nativeGet("/api/sessions/$id", mapOf("profile" to client.scope.profile))
                val session = stored.optJSONObject("session") ?: stored
                val routed = session.string("model")
                val completed = terminal.string("outcome") == "completed"
                val rateLimited = terminal.optJSONObject("result")?.let { result ->
                    Regex("\\b429\\b|rate limit", RegexOption.IGNORE_CASE).containsMatchIn(
                        listOf(result.string("error"), result.string("turn_exit_reason")).joinToString(" "),
                    )
                } ?: false
                val modelProved = routed.isNotBlank() && (kind != "model" || routed == selected)
                val effortProved = kind != "reasoning" || sessionInfo(client, id, binding.runtimeSessionId).let {
                    completed && !it.optBoolean("lazy", true) && it.string("reasoning_effort") == selected
                }
                emit("$kind iteration=${i + 1} admitted_ms=${admitted-start} turn_ms=${turnDone-start} usage_verify_ms=${SystemClock.elapsedRealtime()-turnDone} model_proved=$modelProved effort_proved=$effortProved completed=$completed rate_limited=$rateLimited")
                // The pick is already measured; a provider 429 only costs this sample's turn proof, so it is counted, not fatal.
                if (rateLimited) providerLimited++
                check(modelProved) { "Hermes did not record the selected model for the completed admission" }
                if (!rateLimited) check(effortProved) { "Hermes' resident agent did not report the selected reasoning effort after the new execution" }
            }
            emit("$kind samples=$count provider_limited=$providerLimited")
            check(providerLimited < count) { "The demo provider rate-limited every sample, so no turn proved the pick" }
        } finally {
            try { client.post("/api/session/delete", json("session_id" to id, "scope_key" to client.scope.session(id).key)) }
            finally { if (trace != null) withContext(Dispatchers.Main.immediate) { vm.profileSwitchClientFactoryForTest = null } }
        }
    }

    @Test(timeout = 220_000) fun busyBeaconChatAppliesDeferredPicksWhenItsTurnEnds() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val vm = connectedViewModel()
        val active = checkNotNull(vm.client)
        val client = active.detached()
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) { vm.newChat(liveTestChatBody(client, "Deferred config timing fixture")) }.join()
        await("deferred fixture chat") { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady }
        val id = vm.chat.value.sessionId
        val scope = client.scope.session(id)
        try {
            val binding = client.nativeSession(id, omitMessages = true)
            val lease = client.nativeTurnLease(id, binding.runtimeSessionId)
            check(lease.authority)
            suspend fun freshSnapshot(): Pair<dev.hermes.android.data.NativeTurnLease, JSONObject> {
                val current = client.nativeSession(id, omitMessages = true)
                val currentLease = client.nativeTurnLease(id, current.runtimeSessionId)
                return currentLease to client.nativeTurnRpc(currentLease, "session.resume", json("session_id" to current.runtimeSessionId, "omit_messages" to true))
            }
            val before = client.nativeTurnRpc(lease, "session.resume", json("session_id" to binding.runtimeSessionId, "omit_messages" to true)).getJSONObject("info")
            val oldModel = before.getString("model")
            val oldEffort = before.string("reasoning_effort")
            val model = listOf("command-code/deepseek-deepseek-v4.1-flash", "gpt-6.1-sol").first { it != oldModel }
            val provider = client.get("/api/models").rows("groups").first { group -> group.rows("models").any { it.string("id") == model } }.getString("provider_id")
            val effort = listOf("high", "low").first { it != oldEffort }
            withContext(Dispatchers.Main.immediate) {
                vm.composer(TextFieldValue("Use the clarify tool now to ask exactly one question: 'Which color?' with choices 'Amber' and 'Blue'. After my choice, say only the color. Use no other tool."))
                vm.send()
            }
            await("running clarification", 75_000) { vm.chat.value.sessionId == id && vm.chat.value.clarification != null }
            suspend fun defer(operation: String, payload: JSONObject): JSONObject {
                val (runningLease, running) = freshSnapshot()
                check(running.getBoolean("running"))
                return client.nativeTurnRpc(runningLease, "session.mutate", json("session_id" to runningLease.binding.runtimeSessionId,
                    "request_id" to UUID.randomUUID().toString(), "expected_revision" to running.getLong("revision"),
                    "expected_generation" to running.getLong("execution_generation"), "operation" to operation, "payload" to payload))
            }
            val reasoningReceipt = defer("reasoning", json("effort" to effort))
            val modelReceipt = defer("model", json("model" to model, "provider" to provider))
            check(reasoningReceipt.string("status") == "deferred" && modelReceipt.string("status") == "deferred")
            val during = freshSnapshot().second.getJSONObject("info")
            check(during.string("model") == oldModel && during.string("reasoning_effort") == oldEffort)
            val start = SystemClock.elapsedRealtime()
            withContext(Dispatchers.Main.immediate) { vm.clarify("Amber", checkNotNull(vm.chat.value.clarification), scope) }
            await("held turn ends", 75_000) { vm.chat.value.sessionId == id && !vm.chat.value.replyRunning() }
            val turnEnded = SystemClock.elapsedRealtime()
            val after = withTimeout(12_000) {
                var info = freshSnapshot().second.getJSONObject("info")
                while (info.string("model") != model || info.string("reasoning_effort") != effort) {
                    delay(150)
                    info = freshSnapshot().second.getJSONObject("info")
                }
                info
            }
            val row = client.nativeGet("/api/sessions/$id", mapOf("profile" to scope.profile))
            val stored = row.optJSONObject("session") ?: row
            check(stored.getString("model") == model)
            val source = after.getString("source")
            check(source in setOf("local", "cli", "tui", "gui", "desktop", "acp")) {
                "Deferred picks apply only through Hermes' local surfaces; this chat reported $source"
            }
            emit("deferred local_surface=true source=$source model_applied=true effort_applied=true no_followup_turn=true reply_end_ms=${turnEnded-start} confirm_after_reply_ms=${SystemClock.elapsedRealtime()-turnEnded}")
        } finally {
            try { runCatching { client.post("/api/session/delete", json("session_id" to id, "scope_key" to scope.key)) } }
            finally { client.closeNative() }
        }
    }

    private var lastCapture: ByteArray? = null

    /** One PNG of the screen as it is. The emulator can hand back the frame already captured, so a repeat is re-taken. */
    private fun capture(name: String) {
        compose.waitForIdle()
        val directory = java.io.File(compose.activity.filesDir, "native-experience/speed-config").apply { mkdirs() }
        var bytes = frame()
        repeat(4) {
            if (lastCapture != null && bytes.contentEquals(lastCapture)) {
                SystemClock.sleep(300)
                compose.waitForIdle()
                bytes = frame()
            }
        }
        java.io.File(directory, "$name.png").writeBytes(bytes)
        lastCapture = bytes
    }

    private fun frame(): ByteArray {
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "no screenshot" }
        return java.io.ByteArrayOutputStream().use { out ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
            bitmap.recycle()
            out.toByteArray()
        }
    }

    /**
     * The owner's own sequence on the demo: pick a model while a turn runs, then pick again from idle.
     *
     * Stated prediction, from the pinned Hermes source: a pick cannot change the running turn's route or level. The model
     * setter keeps a busy session's pick for the next claim (`tui_gateway/methods_config_set.py:189-191`) and the canonical
     * mutation defers (`gateway/session_mutations.py:140-146`); the reasoning setter is the one with no busy guard
     * (`methods_config_set.py:414`), which is how 1.2.10's post-pick level write could reach the agent running the turn and
     * have the provider refuse the in-flight request. This probe therefore asserts the chat still reports the model its turn
     * runs and the level that turn holds while the pick waits, and that the turn reaches its own end with no model rejection.
     * The chat is moved onto the turn's model from idle first, so the turn streams a real reply while the pick waits.
     */
    @Test(timeout = 900_000) fun ownerSequencePicksDuringARunningTurnAndFromIdle() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val vm = connectedViewModel()
        val client = checkNotNull(vm.client)
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) { vm.newChat(liveTestChatBody(client, "Owner sequence " + UUID.randomUUID())) }.join()
        await("owner sequence chat") { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady }
        val id = vm.chat.value.sessionId
        try {
            suspend fun route(model: String) = client.get("/api/models").rows("groups").firstOrNull { group ->
                group.rows("models").any { it.string("id") == model }
            }?.string("provider_id").orEmpty()
            val models = listOf("command-code/deepseek-deepseek-v4.1-flash", "gpt-6.1-sol")
            val start = sessionInfo(client, id, client.nativeSession(id, omitMessages = true).runtimeSessionId).string("model")
            val target = models.first { it != start }
            val provider = route(target).also { check(it.isNotBlank()) { "The demo picker does not offer $target" } }
            emit("owner_sequence start_model=$start target=$target provider=$provider")

            // The turn runs the model the pick will leave, so it streams a real reply while the pick waits.
            val setupTap = modelClick(provider, target) { vm.modelSaving.value.isNotBlank() || vm.modelDeferred.value }
            await("chat runs the turn's model", 30_000) { vm.modelSaving.value.isBlank() && vm.chat.value.raw.string("model") == target }
            emit("owner_sequence turn_model=$target setup_ms=${SystemClock.elapsedRealtime() - setupTap} committed=${sessionInfo(client, id, client.nativeSession(id, omitMessages = true).runtimeSessionId).string("model")}")

            // 1. A turn that is still running when the pick lands.
            withContext(Dispatchers.Main.immediate) {
                vm.composer(TextFieldValue("Write a two hundred word poem about rain in five stanzas. Only the poem."))
                vm.send()
            }
            await("turn running", 90_000) { vm.chat.value.sessionId == id && vm.chat.value.replyRunning() }
            val backProvider = route(start).also { check(it.isNotBlank()) { "The demo picker does not offer $start" } }
            val tapped = modelClick(backProvider, start) { vm.modelSaving.value.isNotBlank() || vm.modelDeferred.value }
            await("chip shows the pick", 20_000) { vm.chat.value.raw.string("model") == start }
            val shown = SystemClock.elapsedRealtime()
            val deferred = vm.modelDeferred.value
            capture("owner-1-pick-during-turn")

            // 2. Hermes answers: a pick on a running turn is kept for the next claim, and the turn keeps its route.
            await("Hermes answer for the running pick", 20_000) { vm.modelSaving.value.isBlank() }
            val answered = SystemClock.elapsedRealtime()
            val live = vm.chat.value.replyRunning()
            emit("owner_sequence answer_while_running running=$live")
            check(live) { "The turn ended before Hermes answered the pick, so the pick was not made during a turn" }
            val during = sessionInfo(client, id, client.nativeSession(id, omitMessages = true).runtimeSessionId)
            emit("owner_sequence during_turn model=${during.string("model")} effort=${during.string("reasoning_effort")} running=${during.optBoolean("running")}")
            check(during.string("model") == target) { "The pick reached the running turn's model: ${during.string("model")}" }
            emit("owner_sequence running_pick tap_to_chip_ms=${shown - tapped} tap_to_answer_ms=${answered - tapped} deferred=$deferred")
            emit("owner_sequence running_answer chip=${vm.chat.value.raw.string("model")} deferred=${vm.modelDeferred.value} error=${vm.modelPickError.value.take(80)} notice=${vm.ui.value.notice.take(60)}")

            // 3. The running turn must not fail because of the pick (the owner's recording showed a model rejection right after one).
            await("turn ends", 240_000) { vm.chat.value.sessionId == id && !vm.chat.value.replyRunning() }
            val turnEnded = SystemClock.elapsedRealtime()
            val reply = vm.chat.value.messages.lastOrNull { it.role == "assistant" && it.text.isNotBlank() }
            val failure = reply?.failure.orEmpty()
            val rejected = listOf("model_not_found", "model_entitlement", "provider_policy_blocked", "format_error").any { failure.contains(it) }
            emit("owner_sequence running_turn ended_ms=${turnEnded - answered} words=${reply?.text?.take(40)}, failure=${failure.take(120)}, rejected=$rejected")
            emit("owner_sequence after_turn chip=${vm.chat.value.raw.string("model")} deferred=${vm.modelDeferred.value} error=${vm.modelPickError.value.take(80)}")
            capture("owner-2-turn-ended")
            check(!rejected) { "A pick during a running turn broke that turn: $failure" }

            // 4. The same pick from idle: no dialog, no notice, and Hermes records it as the chat's model.
            val idleTap = modelClick(backProvider, start) { vm.modelSaving.value.isNotBlank() || vm.modelDeferred.value }
            await("idle pick answer", 30_000) {
                vm.modelSaving.value.isBlank() && !vm.modelDeferred.value && vm.chat.value.raw.string("model") == start
            }
            val idleApplied = SystemClock.elapsedRealtime()
            val committed = sessionInfo(client, id, client.nativeSession(id, omitMessages = true).runtimeSessionId)
            emit("owner_sequence idle_pick tap_to_chip_ms=${idleApplied - idleTap} committed=${committed.string("model")} deferred=${vm.modelDeferred.value}")
            check(vm.form.value == null) { "A pick opened a confirmation form" }
            check(vm.ui.value.notice.isBlank()) { "A pick raised a notice: ${vm.ui.value.notice}" }
            check(committed.string("model") == start) { "Hermes kept ${committed.string("model")} while the chip shows $start" }
            capture("owner-3-idle-pick")
        } finally {
            try { runCatching { client.post("/api/session/delete", json("session_id" to id, "scope_key" to client.scope.session(id).key)) } }
            finally { client.closeNative() }
        }
    }

}
