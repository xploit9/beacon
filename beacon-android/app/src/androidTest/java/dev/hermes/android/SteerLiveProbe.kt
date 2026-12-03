package dev.hermes.android

import android.os.Bundle
import android.os.SystemClock.elapsedRealtime
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * steer-129: Steer and Queue timings on the demo, inside CardsLiveTest's isolated login and cleanup (beaconSteerCases=case,case,...).
 * Records only method names, event types, gate flags, the app's own notice lines and times from the tap; the words are synthetic.
 */
internal class SteerLiveProbe(
    private val compose: AndroidComposeTestRule<ActivityScenarioRule<BeaconActivity>, BeaconActivity>,
    private val vm: BeaconViewModel,
) {
    private val serial = AtomicInteger()
    @Volatile private var session = ""
    @Volatile var expectedTitle = ""
    @Volatile var createdSession = ""
        private set
    @Volatile private var tap = 0L
    private val lines = AtomicInteger()
    private val firstEvents = ConcurrentHashMap<String, Long>()
    private val marks = ConcurrentHashMap<String, Long>()
    private val queuedSubmits = AtomicInteger()
    private val startupFailures = AtomicInteger()
    @Volatile private var queuedWords = ""
    @Volatile private var stream: WebSocket? = null

    fun record(line: String) {
        android.util.Log.i("Steer129", line)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("steer129", line) })
    }
    private fun since() = elapsedRealtime() - tap
    private fun mark(key: String) { if (tap > 0) marks.putIfAbsent(key, since()) }
    private fun log(line: String) { if (tap > 0 && lines.incrementAndGet() <= 900) record(line) }
    private fun startupFailure(kind: String, port: Int, status: Int?, failure: Throwable?) {
        if (tap == 0L && startupFailures.incrementAndGet() <= 8)
            record("startup kind=$kind port=$port status=$status failure=${failure?.javaClass?.simpleName}")
    }

    fun observeSockets(app: BeaconApplication) {
        vm.profileSwitchClientFactoryForTest = { auth ->
            lateinit var client: BeaconClient
            val factory = object : WebSocket.Factory {
                override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
                    val link = serial.incrementAndGet()
                    log("socket open link=$link dt=${since()}")
                    mark("socket:first")
                    val pending = ConcurrentHashMap<String, String>()
                    var namedCreate: String? = null
                    var wrapper: WebSocket? = null
                    val lock = Any()
                    fun wrap(ws: WebSocket): WebSocket = synchronized(lock) {
                        wrapper ?: object : WebSocket by ws {
                            override fun send(text: String): Boolean {
                                val frame = runCatching { JSONObject(text) }.getOrNull()
                                val method = frame?.string("method").orEmpty()
                                if (method == "session.create" && expectedTitle.isNotBlank() && frame?.optJSONObject("params")?.string("title") == expectedTitle) namedCreate = frame.string("id")
                                if (method.isNotBlank()) {
                                    frame?.string("id")?.takeIf(String::isNotBlank)?.let { pending[it] = method }
                                    // steer-129 part 6: which chat a resume asks for.
                                    val target = if (method == "session.resume") " sid=" + frame?.optJSONObject("params")?.string("session_id").orEmpty().take(12) else ""
                                    log("rpc send link=$link method=$method$target dt=${since()}")
                                    mark("send:$method")
                                }
                                if (method == "session.events.since" && session.isNotBlank() && frame?.optJSONObject("params")?.string("session_id") == session) stream = this
                                val wrote = ws.send(text)
                                if (wrote && tap > 0 && method == "prompt.submit" && queuedWords.isNotBlank() &&
                                    frame?.optJSONObject("params")?.string("text") == queuedWords) {
                                    queuedSubmits.incrementAndGet()
                                    mark("queued:submit")
                                }
                                return wrote
                            }
                        }.also { wrapper = it }
                    }
                    val bridge = object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) { log("socket ready link=$link dt=${since()}"); listener.onOpen(wrap(webSocket), response) }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val frame = runCatching { JSONObject(text) }.getOrNull()
                            if (namedCreate != null && frame?.string("id") == namedCreate) {
                                val response = frame?.optJSONObject("result")
                                createdSession = response?.string("stored_session_id", response.string("session_id")).orEmpty()
                                namedCreate = null
                            }
                            val params = frame?.optJSONObject("params")
                            val event = params?.string("type").orEmpty()
                            if (tap > 0 && event.isNotBlank() && session.isNotBlank() && params?.string("session_id") == session && firstEvents.putIfAbsent(event, since()) == null) {
                                log("event link=$link type=$event dt=${since()}")
                                mark("event:$event")
                            }
                            frame?.let { pending.remove(it.string("id")) }?.let { method ->
                                // steer-129 part 6: a resume Hermes answered from a live session (reuse) or from its saved row (lazy).
                                val path = if (method == "session.resume") " lazy=" + frame.optJSONObject("result")?.optJSONObject("info")?.opt("lazy") + " status=" + frame.optJSONObject("result")?.string("status").orEmpty() else ""
                                log("rpc reply link=$link method=$method error=${frame.has("error")}$path dt=${since()}")
                                mark("reply:$method")
                            }
                            listener.onMessage(wrap(webSocket), text)
                        }
                        override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.onMessage(wrap(webSocket), bytes)
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = listener.onClosing(wrap(webSocket), code, reason)
                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = listener.onClosed(wrap(webSocket), code, reason)
                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            startupFailure("socket", request.url.port, response?.code, t)
                            listener.onFailure(wrap(webSocket), t, response)
                        }
                    }
                    return wrap(client.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(30, TimeUnit.SECONDS).build().newWebSocket(request, bridge))
                }
            }
            client = BeaconClient(auth, app.auth, socketFactory = factory, persistContext = false, configureHttp = { builder ->
                builder.addInterceptor(Interceptor { chain ->
                    val path = chain.request().url.encodedPath.let { if (session.isNotBlank()) it.replace(session, "{chat}") else it }
                    val started = since()
                    try {
                        chain.proceed(chain.request()).also {
                            if (!it.isSuccessful) startupFailure("http", chain.request().url.port, it.code, null)
                        }
                    } catch (failure: java.io.IOException) {
                        startupFailure("http", chain.request().url.port, null, failure)
                        throw failure
                    } finally {
                        if (!path.endsWith("/gateway/ws")) { log("http ${chain.request().method} $path dt=$started took=${since() - started}"); mark("http:$path") }
                    }
                })
                // steer-129 part 5: where a socket's opening goes. OkHttp gives a WebSocket upgrade no event listener (RealWebSocket.connect sets
                // EventListener.NONE), but a network interceptor sees it once the connection is up (connect, proxy and TLS done): its entry is that
                // moment, and its return is the plugin's 101.
                builder.addNetworkInterceptor(Interceptor { chain ->
                    if (!chain.request().url.encodedPath.endsWith("/gateway/ws")) chain.proceed(chain.request()) else {
                        val up = since()
                        val response = chain.proceed(chain.request())
                        log("ws upgrade connected=$up switched=${since()} code=${response.code}")
                        response
                    }
                })
            })
            client
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(name: String): T = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as T

    /** The inputs of every gate a Steer or Queue tap meets, read on the main thread as the tap sees them. */
    private fun gates(scope: Scope): String = compose.runOnUiThread {
        val c = vm.chat.value
        val collector = field<Map<String, BeaconClient>>("streamClients")[scope.key] != null
        val streamJob = field<Map<String, Job>>("streams")[scope.key]?.isActive == true
        val pendingSend = field<Map<String, Any>>("pending")[scope.key] != null
        val drain = field<Map<String, Job>>("queueDrains")[scope.key]?.isActive == true
        "uncertain=${c.uncertain.isNotBlank()} pending=$pendingSend approval=${c.approval != null} question=${c.clarification != null} stream=${c.streamId.isNotBlank()} " +
            "collector=$collector streamJob=$streamJob drain=$drain tools=${c.liveTools.size} text=${c.liveText.length} busy=${vm.preferences.value.busySendAction} " +
            "status='${c.status}' rawEmpty=${c.raw.length() == 0} queued=${c.queued.map { it.state + "/" + it.kind }}"
    }

    private suspend fun await(ms: Long, what: String, ready: suspend () -> Boolean) {
        try { withTimeout(ms) { while (!ready()) delay(10) } } catch (e: TimeoutCancellationException) { throw AssertionError("Timed out waiting for $what") }
    }

    /** Watches the view model from the tap: each state of the tapped message, the stream going on and off, and the notice line. */
    private fun watch(words: String, scope: Scope): Job = CoroutineScope(Dispatchers.Default).launch {
        var lastState = ""; var lastStream: Boolean? = null; var lastNotice = vm.ui.value.notice; var lastStatus = ""; var lastList = ""; var lastDrain: Boolean? = null; var lastLook: Boolean? = null
        while (isActive) {
            val c = vm.chat.value
            val list = c.queued.filter { it.state !in setOf("sent", "settled") }.joinToString(",") { (if (it.text == words) "*" else "") + it.state + "/" + it.kind + (if (it.held.isNotBlank()) "/held" else "") }
            if (list != lastList) { log("box [$list] uncertain=${c.uncertain.isNotBlank()} dt=${since()}"); lastList = list }
            val drain = withContext(Dispatchers.Main.immediate) { field<Map<String, Job>>("queueDrains")[scope.key]?.isActive == true }
            if (drain != lastDrain) { log("drain ${if (drain) "on" else "off"} dt=${since()}"); lastDrain = drain }
            // steer-129 part 4 (UX review P0-2): the tapped row's running line while a reopened chat looks at its turn.
            val looking = vm.turnLook.value?.second?.let { id -> c.queued.firstOrNull { it.id == id }?.text == words } == true
            if (looking != lastLook) { if (lastLook != null) { log("look ${if (looking) "on" else "off"} dt=${since()}"); mark("look:${if (looking) "on" else "off"}") }; lastLook = looking }
            val item = c.queued.firstOrNull { it.text == words }
            val state = item?.let { "${it.state}/${it.kind}" } ?: (if (c.messages.any { it.role == "user" && it.text.contains(words) }) "row" else "")
            if (state != lastState) { log("item state=$state dt=${since()}"); mark("item:$state"); lastState = state }
            val on = c.streamId.isNotBlank()
            if (on != lastStream) { if (lastStream != null) { log("stream ${if (on) "on" else "off"} dt=${since()}"); mark("stream:${if (on) "on" else "off"}") }; lastStream = on }
            val notice = vm.ui.value.notice
            if (notice != lastNotice) { log("notice='$notice' dt=${since()}"); if (notice.isNotBlank()) mark("notice"); lastNotice = notice }
            if (c.status != lastStatus) { log("status='${c.status}' dt=${since()}"); lastStatus = c.status }
            delay(10)
        }
    }

    private fun begin() { lines.set(0); firstEvents.clear(); marks.clear(); tap = elapsedRealtime() }

    /**
     * The owner's 400 ms rule (Root msg_e5917a1677f5): the first frame drawn after the tap whose state holds the words outside the composer, and the
     * first whose composer no longer holds them. Read in the view tree's draw pass, so no test synchronisation sits between the frame and the sample.
     */
    private val undraws = mutableListOf<() -> Unit>()
    private fun drawWatch(words: String) {
        val view = compose.activity.window.decorView
        var bubble = false; var cleared = false
        val listener = android.view.ViewTreeObserver.OnDrawListener {
            if (tap == 0L) return@OnDrawListener
            val c = vm.chat.value
            if (!bubble && (c.queued.any { it.text == words } || c.messages.any { it.role == "user" && it.text.contains(words) })) { bubble = true; log("drawn bubble dt=${since()}"); mark("drawn:bubble") }
            if (!cleared && vm.composer.value.text != words) { cleared = true; log("drawn composer-cleared dt=${since()}"); mark("drawn:cleared") }
        }
        compose.runOnUiThread { view.viewTreeObserver.addOnDrawListener(listener) }
        undraws += { compose.runOnUiThread { if (view.viewTreeObserver.isAlive) view.viewTreeObserver.removeOnDrawListener(listener) } }
    }

    /** The owner's tap on the composer's send button (Steer or Queue while a reply runs), from its own semantics action. */
    private suspend fun tapComposer(scope: Scope, words: String, case: String): Job {
        compose.onNodeWithTag("message-input").performTextReplacement(words)
        compose.waitForIdle()
        record("case=$case tap=composer gates: ${gates(scope)}")
        val action = requireNotNull(compose.onNodeWithTag("message-send").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val watcher = watch(words, scope)
        drawWatch(words)
        compose.runOnUiThread { begin(); check(action()) }
        return watcher
    }

    private suspend fun tapRowSteer(scope: Scope, id: String, words: String, case: String): Job {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("queue-steer:$id").fetchSemanticsNodes().isNotEmpty() }
        record("case=$case tap=row-steer gates: ${gates(scope)}")
        val action = requireNotNull(compose.onNodeWithTag("queue-steer:$id").fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        val watcher = watch(words, scope)
        compose.runOnUiThread { begin(); check(action()) }
        return watcher
    }

    /** The bubble or box row with the words, outside the composer. */
    private fun shown(words: String) = compose.onAllNodes(hasText(words, substring = true) and !hasSetTextAction()).fetchSemanticsNodes().isNotEmpty()

    private suspend fun awaitShown(words: String, case: String) {
        val found = runCatching { compose.waitUntil(10_000) { shown(words) } }.isSuccess
        record("case=$case shown=$found shownMs=${since()}")
    }

    private suspend fun startTurn(kind: String, join: Boolean = true) {
        val words = when (kind) {
            "tool" -> "Use your terminal tool to run exactly: sleep 25 && echo steer-qa-done . Then reply with one short line."
            "card" -> "Use the write_file tool to write the single word synthetic to this exact path and nothing else: beacon-steer-qa-${java.util.UUID.randomUUID().toString().take(8)}/AGENTS.md. Use no other tool. Then say whether it was written."
            else -> "Write a 400 word story about a lighthouse keeper named Ida. Plain text only. Do not use any tools."
        }
        val job = withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(words)); vm.send() }
        if (join) job.join()
    }

    private val approved = mutableSetOf<String>()
    private suspend fun approveOnce(scope: Scope) {
        val card = vm.chat.value.approval ?: return
        if (!approved.add(card.string("approval_id", card.string("id")))) return
        val choices = card.optJSONArray("choices")?.let { c -> (0 until c.length()).map(c::getString) }.orEmpty()
        withContext(Dispatchers.Main.immediate) { vm.approval(choices.firstOrNull { it.contains("once") } ?: "once", card, scope) }
        record("approved a step once")
    }

    private suspend fun deny(scope: Scope) {
        val card = vm.chat.value.approval ?: return
        val choices = card.optJSONArray("choices")?.let { c -> (0 until c.length()).map(c::getString) }.orEmpty()
        withContext(Dispatchers.Main.immediate) { vm.approval(choices.firstOrNull { it.contains("deny") } ?: "deny", card, scope) }
    }

    private suspend fun awaitTool(scope: Scope) {
        await(180_000, "the tool step") {
            if (vm.chat.value.approval != null) approveOnce(scope)
            vm.chat.value.liveTools.isNotEmpty() && vm.chat.value.approval == null
        }
        delay(1_500)
    }

    private suspend fun setBusy(action: String) {
        withContext(Dispatchers.Main.immediate) { vm.setBusySendAction(action) }
        await(15_000, "busy action $action") { vm.preferences.value.busySendLoaded && vm.preferences.value.busySendAction == action }
    }

    private suspend fun deleteSecondChat(scope: Scope, recordedId: String, title: String) {
        val reader = requireNotNull(vm.client).takeIf { it.scope == scope.copy(session = "") }?.detached()
            ?: error("The isolated account changed before cleanup")
        try {
            val id = if (recordedId.isNotBlank()) recordedId else {
                val matches = reader.get("/api/sessions/search", mapOf("q" to title)).rows("sessions").filter { it.string("title") == title }
                check(matches.size <= 1) { "The synthetic comparison chat is ambiguous" }
                matches.singleOrNull()?.string("session_id").orEmpty()
            }
            if (id.isBlank()) { record("cleanup second not-created=true"); return }
            suspend fun present(): Boolean = try {
                val response = reader.get("/api/session", mapOf("session_id" to id))
                val row = response.optJSONObject("session") ?: response
                check(row.string("session_id") == id && row.string("title") in setOf(title, "")) { "Unexpected cleanup target" }
                true
            } catch (failure: dev.hermes.android.data.ApiFailure) {
                if (failure.status == 404) false else throw failure
            }
            repeat(4) {
                if (!present()) { record("cleanup second session=$id gone=true"); return }
                withContext(Dispatchers.Main.immediate) { vm.conversationAction(id, "/api/session/delete", done = "Deleted") }.join()
                delay(1_200)
            }
            check(!present()) { "The isolated comparison chat still exists" }
            record("cleanup second session=$id gone=true")
        } finally { reader.closeNative() }
    }

    private suspend fun idle(scope: Scope, what: String, ms: Long = 300_000) {
        await(ms, what) {
            if (vm.chat.value.approval != null) approveOnce(scope)
            vm.chat.value.streamId.isBlank() && vm.chat.value.queued.none { it.state in setOf("queued", "sending") } && vm.chat.value.uncertain.isBlank()
        }
        delay(2_000)
    }

    private fun summary(case: String, extra: String = "") {
        val m = marks.toSortedMap().entries.joinToString(" ") { "${it.key}=${it.value}" }
        val endToPost = marks["event:message.complete"]?.let { end -> marks["queued:submit"]?.minus(end) }
        val reopenToPost = marks["reopen"]?.let { open -> marks["queued:submit"]?.minus(open) }
        // steer-129 part 6: the return to the app (the background cases' "resume" mark) to the queued post.
        val returnToPost = marks["resume"]?.let { back -> marks["queued:submit"]?.minus(back) }
        // tapToPostMs: the tap to the message's prompt.submit (the History send's own time).
        record("SUMMARY case=$case submits=${queuedSubmits.get()} endToPostMs=$endToPost reopenToPostMs=$reopenToPost returnToPostMs=$returnToPost tapToPostMs=${marks["queued:submit"]} $extra $m")
    }

    suspend fun run(cases: List<String>, scope: Scope) {
        session = scope.session
        for ((n, case) in cases.withIndex()) {
            record("case=$case n=$n start")
            var watcher: Job? = null
            val app = InstrumentationRegistry.getInstrumentation().targetContext
            val keepBefore = dev.hermes.android.push.KeepConnectedService.isEnabledFor(app, scope.copy(session = ""))
            val savedTitle = expectedTitle
            val savedCreated = createdSession
            var comparisonTitle = ""
            var comparisonId = ""
            var movedAway = false
            try {
                val words = "Steer QA $n. End your reply with the word ORANGE."
                queuedWords = words
                queuedSubmits.set(0)
                when (case) {
                    "steer-text" -> {
                        startTurn("text")
                        await(180_000, "the story words") { vm.chat.value.liveText.length > 60 }
                        watcher = tapComposer(scope, words, case); awaitShown(words, case)
                        await(60_000, "the steer to settle") { vm.chat.value.queued.any { it.text == words && it.state != "sending" } || marks.containsKey("notice") && vm.chat.value.queued.none { it.text == words } }
                        idle(scope, "the steered turn")
                    }
                    "steer-tool" -> {
                        startTurn("tool"); awaitTool(scope)
                        watcher = tapComposer(scope, words, case); awaitShown(words, case)
                        await(60_000, "the steer to settle") { vm.chat.value.queued.any { it.text == words && it.state != "sending" } || marks.containsKey("notice") && vm.chat.value.queued.none { it.text == words } }
                        idle(scope, "the steered turn")
                    }
                    "steer-bg" -> {
                        startTurn("tool"); awaitTool(scope)
                        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                        delay(4_000)
                        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                        watcher = tapComposer(scope, words, case); awaitShown(words, case)
                        await(60_000, "the steer to settle") { vm.chat.value.queued.any { it.text == words && it.state != "sending" } || marks.containsKey("notice") && vm.chat.value.queued.none { it.text == words } }
                        idle(scope, "the steered turn")
                    }
                    "early" -> {
                        // The tap right after the first send, while it is still on its way, then again every 700 ms until one is taken.
                        startTurn("tool", join = false)
                        var refused = 0
                        for (attempt in 0 until 12) {
                            watcher?.cancel()
                            watcher = tapComposer(scope, words, "$case#$attempt")
                            delay(700)
                            if (vm.chat.value.queued.any { it.text == words }) break
                            refused++
                            record("case=$case attempt=$attempt refused notice='${vm.ui.value.notice}'")
                        }
                        record("case=$case refusedBeforeTaken=$refused")
                        idle(scope, "the early turn")
                    }
                    "queue", "queue-bg", "queue-steer", "queue-switch", "queue-bg-keep", "queue-reopen", "queue-return" -> {
                        setBusy("queue")
                        if (case == "queue-bg-keep" && !keepBefore) {
                            withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(true) }
                            await(30_000, "Keep connected foreground service") { dev.hermes.android.push.KeepConnectedService.isHoldingProcessFor(app, scope.copy(session = "")) }
                        }
                        if (case == "queue-reopen" && keepBefore) withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(false) }
                        startTurn("tool"); awaitTool(scope)
                        watcher = tapComposer(scope, words, case); awaitShown(words, case)
                        await(20_000, "the queued row") { vm.chat.value.queued.any { it.text == words && it.state == "queued" } }
                        if (case in setOf("queue-switch", "queue-bg-keep", "queue-reopen", "queue-return")) {
                            comparisonTitle = "Beacon outbox QA B ${java.util.UUID.randomUUID()}"
                            expectedTitle = comparisonTitle
                            createdSession = ""
                            withContext(Dispatchers.Main.immediate) {
                                vm.newChat(json("title" to comparisonTitle, "model" to "command-code/deepseek-deepseek-v4.1-flash", "model_provider" to "custom:opencodex"))
                            }.join()
                            await(60_000, "chat B") { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != scope.session && vm.chat.value.projectionReady }
                            comparisonId = vm.chat.value.sessionId
                            mark("closed")
                        }
                        if (case == "queue-steer") {
                            val id = vm.chat.value.queued.first { it.text == words }.id
                            watcher?.cancel(); summary("$case-queue-tap")
                            watcher = tapRowSteer(scope, id, words, case)
                            await(60_000, "the row steer to settle") { vm.chat.value.queued.any { it.text == words && it.state != "sending" && it.state != "queued" } }
                        }
                        if (case in setOf("queue-bg", "queue-bg-keep", "queue-reopen")) {
                            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
                            movedAway = true
                            // The turn ends while Beacon is away (the tool sleeps 25 s from its start).
                            if (case == "queue-bg-keep") await(90_000, "A's queued row while away") { queuedSubmits.get() > 0 }
                            else delay(40_000)
                            record("case=$case away dt=${since()} gates: ${gates(scope)}")
                            mark("resume")
                            if (case == "queue-reopen") {
                                check(queuedSubmits.get() == 0) { "A's row already posted before reopening" }
                                withContext(Dispatchers.Main.immediate) {
                                    mark("reopen")
                                    vm.selectSession(scope.session)
                                }
                            }
                            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                            movedAway = false
                        }
                        if (case == "queue-return") {
                            // steer-129 part 5: Part 4's reopen, in the foreground: B stays open while A's turn ends (the tool sleeps 25 s), then A opens again.
                            delay(45_000)
                            record("case=$case sentWhileBOpen=${queuedSubmits.get() > 0} dt=${since()}")
                            withContext(Dispatchers.Main.immediate) { mark("reopen"); vm.selectSession(scope.session) }
                        }
                        if (case == "queue-switch") await(90_000, "A's queued row while B is open") { queuedSubmits.get() > 0 }
                        if (comparisonId.isNotBlank()) {
                            if (case != "queue-reopen" && case != "queue-return") withContext(Dispatchers.Main.immediate) { vm.selectSession(scope.session) }
                            await(60_000, "reopen A") { vm.chat.value.sessionId == scope.session && vm.chat.value.projectionReady }
                        }
                        if (case != "queue-steer") {
                            await(150_000, "the queued message to go") { vm.chat.value.queued.none { it.text == words && it.state == "queued" } && queuedSubmits.get() > 0 }
                        }
                        idle(scope, "the queued turn")
                        if (case != "queue-steer") check(queuedSubmits.get() == 1) { "Expected exactly one actual queued post" }
                        setBusy("steer")
                    }
                    "history-send" -> {
                        // steer-129 part 5 (Root msg_77a94d1c1eeb (3)): the chat opened from History while idle (it has messages, so the open drops its
                        // phone-made mark), then a send: tap to post.
                        comparisonTitle = "Beacon outbox QA B ${java.util.UUID.randomUUID()}"
                        expectedTitle = comparisonTitle
                        createdSession = ""
                        withContext(Dispatchers.Main.immediate) {
                            vm.newChat(json("title" to comparisonTitle, "model" to "command-code/deepseek-deepseek-v4.1-flash", "model_provider" to "custom:opencodex"))
                        }.join()
                        await(60_000, "chat B") { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != scope.session && vm.chat.value.projectionReady }
                        comparisonId = vm.chat.value.sessionId
                        withContext(Dispatchers.Main.immediate) { vm.selectSession(scope.session) }
                        await(60_000, "A from History") { vm.chat.value.sessionId == scope.session && vm.chat.value.projectionReady && vm.chat.value.streamId.isBlank() }
                        delay(3_000)
                        watcher = tapComposer(scope, words, case)
                        await(90_000, "the History send to post") { queuedSubmits.get() > 0 }
                        idle(scope, "the History send's turn")
                    }
                    "steer-card", "queue-card" -> {
                        if (case == "queue-card") setBusy("queue")
                        startTurn("card")
                        await(180_000, "the approval card") { vm.chat.value.approval != null }
                        delay(1_500)
                        watcher = tapComposer(scope, words, case)
                        delay(3_000)
                        record("case=$case taken=${vm.chat.value.queued.any { it.text == words }} notice='${vm.ui.value.notice}' gates: ${gates(scope)}")
                        deny(scope)
                        idle(scope, "the card turn")
                        if (case == "queue-card") setBusy("steer")
                    }
                    else -> error("Unknown steer case $case")
                }
            } catch (e: Throwable) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                record("case=$case failed=${e.javaClass.simpleName}:${e.message?.take(160)} gates: ${gates(scope)}")
                runCatching { if (vm.chat.value.streamId.isNotBlank()) withContext(Dispatchers.Main.immediate) { vm.cancel() }.join() }
                runCatching { idle(scope, "after a failed case", 90_000) }
                runCatching { if (vm.preferences.value.busySendAction != "steer") setBusy("steer") }
                if (case in setOf("queue-switch", "queue-bg-keep", "queue-reopen")) throw e
            } finally {
                watcher?.cancel()
                undraws.forEach { runCatching { it() } }; undraws.clear()
                summary(case)
                tap = 0L
                queuedWords = ""
                val second = comparisonId.ifBlank { createdSession.takeIf { comparisonTitle.isNotBlank() && it != savedCreated }.orEmpty() }
                expectedTitle = savedTitle
                createdSession = savedCreated
                withContext(NonCancellable) {
                    if (movedAway) compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
                    try {
                        if (comparisonTitle.isNotBlank()) deleteSecondChat(scope, second, comparisonTitle)
                    } finally {
                        val kept = dev.hermes.android.push.KeepConnectedService.isEnabledFor(app, scope.copy(session = ""))
                        if (kept != keepBefore) {
                            withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(keepBefore) }
                            await(30_000, "restore Keep connected") { dev.hermes.android.push.KeepConnectedService.isEnabledFor(app, scope.copy(session = "")) == keepBefore }
                        }
                        record("cleanup case=$case keepRestored=true")
                    }
                }
            }
        }
    }
}
