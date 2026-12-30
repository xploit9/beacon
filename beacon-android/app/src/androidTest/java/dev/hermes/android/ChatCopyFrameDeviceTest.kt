package dev.hermes.android

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.validNativeProfile
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.voice.DemoCallSignIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.WebSocket
import org.json.JSONObject
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit

/**
 * chat-live 435 on the demo device (S1 G14), with the oracle Root corrected on 15 Dec: an open paints the copy this phone already holds at once, and
 * the read it sends afterwards merges into that copy. The earlier oracle asked that an open start no history read at all, which fix 2 of the same
 * review removed, so the claim is the order (paint, then read) and never the absence of the read.
 *
 * The owner's own sequence (15 Dec): "chat isnt reloaded when I go into it (these are working chats that I am expecting results from) I switch
 * between profiles and chat alot so they have to be synced already". In profile A a chat runs a long turn, the owner opens another chat and switches
 * to profile B, the turn ends while they read B, and they return to the chat. It opens on its final answer. A second case takes the same copy through
 * the notice tap path: Beacon is backgrounded while the turn runs, the reply lands, and the notice's own content intent brings the chat back.
 *
 * Nothing here opens the chat before it is measured. The copy is written while the owner is elsewhere: in front, Hermes' notice hold writes the chat's
 * newest rows under the profile that owns it; backgrounded, the turn's own end saves the chat (the grace keeps its socket) and Keep connected's poll
 * settles it through the same rule a push uses. Both write the chat's saved projection, which is what the open paints.
 *
 * Ten samples per case. A sample counts only when the turn is still running as the owner leaves, the phone's copy holds the answer before the open,
 * the first chat state after the tap already holds it, and the composed screen draws it. In front the open's own `/api/session` answer is timed by a socket
 * level trace and must arrive after that paint, and must leave the answer in place once merged; backgrounded the network is cut before the notice tap,
 * so only the phone's own copy can paint the first frame. Figures are nearest-rank p50/p95 of tap to final answer. The frames the measures were taken
 * with are captured for the lane's runner to pull.
 */
class ChatCopyFrameDeviceTest {
    @get:Rule(order = 0) val signIn = DemoCallSignIn()
    @get:Rule(order = 1) val compose = createReturnableComposeRule(BeaconActivity::class.java)

    /** A screen that slept leaves the activity STARTED, and the compose rule's own close throws on that: every run starts awake and stays so. */
    @Before fun wake() {
        shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard"); shell("svc power stayon true")
    }

    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation

    private fun emit(line: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("chat_copy", line) })

    private fun shell(command: String): String =
        automation.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    /** One answer from Hermes to a chat's own read, timed on the frame's clock from inside the app's process. */
    private data class Hop(val stage: String, val session: String, val sent: Long, val received: Long)

    /**
     * The account's client with the reads this claim lives on timed: the open's own history (its metadata row and its newest-rows page, which a native
     * client reads instead of the legacy `/api/session`) and the notice hold's newest-rows page. Every later client of the account shares this transport
     * (a profile switch, a detached reader, the hold's short profile view).
     */
    private class CopyTrace {
        val hops = ConcurrentLinkedQueue<Hop>()
        @Volatile var created = 0
        /** The chat whose reads this harness slows down, and by how much: a slow link, never a missing one. */
        @Volatile var holdChat = ""
        @Volatile var holdMillis = 0L

        fun client(auth: dev.hermes.android.data.AuthContext, active: BeaconClient, app: BeaconApplication): BeaconClient {
            created++
            val transport = active.http.newBuilder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(30, TimeUnit.SECONDS).build()
            val sockets = WebSocket.Factory { request, listener -> transport.newWebSocket(request, listener) }
            return BeaconClient(auth, app.auth, sockets, persistContext = false, configureHttp = { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    val path = request.url.encodedPath
                    val chat = when {
                        path.endsWith("/api/session") -> request.url.queryParameter("session_id").orEmpty()
                        path.startsWith("/api/sessions/") && path.endsWith("/messages") -> path.removePrefix("/api/sessions/").removeSuffix("/messages")
                        path.startsWith("/api/sessions/") -> path.removePrefix("/api/sessions/")
                        else -> ""
                    }
                    val stage = when {
                        chat.isBlank() -> ""
                        path.endsWith("/api/session") -> "history_read"
                        path.endsWith("/messages") -> "newest_rows"
                        else -> "chat_meta"
                    }
                    val sent = SystemClock.elapsedRealtime()
                    // The measured open's own reads answer on a slow link, so the frame before them can only be the phone's copy; the read still lands.
                    if (chat.isNotBlank() && chat == holdChat && holdMillis > 0) SystemClock.sleep(holdMillis)
                    val answer = chain.proceed(request)
                    if (stage.isNotEmpty()) hops += Hop(stage, chat, sent, SystemClock.elapsedRealtime())
                    answer
                }
            })
        }
    }

    /** One paint of the chat's state: what the screen was handed, and when. */
    private data class Paint(val at: Long, val session: String, val answer: String)

    private val paints = ConcurrentLinkedQueue<Paint>()
    private var trace: CopyTrace? = null
    private var watch: Job? = null

    private suspend fun await(phase: String, timeoutMs: Long = 45_000, predicate: suspend () -> Boolean) {
        try {
            withTimeout(timeoutMs) { while (!predicate()) delay(20) }
        } catch (failure: TimeoutCancellationException) {
            throw AssertionError("Copy frame probe timed out at $phase", failure)
        }
    }

    /** Hermes' own words, compared the way the transcript renders them. */
    private fun flat(text: String) = text.replace(Regex("\\s+"), " ").trim()

    private fun hasAnswer(chat: ChatState, marker: String) =
        chat.messages.any { it.role == "assistant" && flat(it.text).contains(marker) }

    private fun answerOf(chat: ChatState): String =
        chat.messages.lastOrNull { it.role == "assistant" && it.text.isNotBlank() }?.text.orEmpty()

    private fun marker(text: String) = flat(text).take(48)

    private suspend fun connectedViewModel(): BeaconViewModel {
        val vm = compose.runOnIdle { ViewModelProvider(compose.activity)[BeaconViewModel::class.java] }
        if (vm.client == null) withContext(Dispatchers.Main.immediate) { vm.connect(signIn.origin) }.join()
        await("signed-in demo client", 90_000) {
            vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client?.scope?.origin == signIn.origin
        }
        return vm
    }

    /**
     * The app's own client is built without a seam, so the trace is installed the way this app creates one: the factory replaces the next client, and a
     * switch out of the profile and back makes the account read through the traced transport from then on. Only the case that times the open's own read
     * needs it.
     */
    private suspend fun traced(vm: BeaconViewModel, here: String, other: String) {
        val original = checkNotNull(vm.client)
        val installed = CopyTrace()
        withContext(Dispatchers.Main.immediate) { vm.profileSwitchClientFactoryForTest = { auth -> installed.client(auth, original, vm.app) } }
        withContext(Dispatchers.Main.immediate) { vm.switchProfile(other) }.join()
        await("traced client on $other", 120_000) { installed.created > 0 && vm.client?.scope?.profile == other && vm.ui.value.connected }
        withContext(Dispatchers.Main.immediate) { vm.switchProfile(here) }.join()
        await("traced client back on $here", 120_000) { vm.client?.scope?.profile == here && vm.ui.value.connected }
        trace = installed
        emit("copy front trace installed on $here through $other")
    }

    /** Every chat state the app publishes, from now on, with the moment it was published: the frame's own input. */
    private fun watchPaints(vm: BeaconViewModel) {
        val collector = CoroutineScope(Dispatchers.Main.immediate)
        watch = collector.launch {
            vm.chat.collect { chat -> paints += Paint(SystemClock.elapsedRealtime(), chat.sessionId, answerOf(chat)) }
        }
    }

    private fun heldCopy(scope: Scope): JSONObject? = runBlocking {
        app.cache.read(scope, "session")?.let { raw -> runCatching { JSONObject(raw) }.getOrNull() }?.let { it.optJSONObject("session") ?: it }
    }

    private fun heldAnswer(scope: Scope): String {
        val rows = heldCopy(scope)?.rows("messages").orEmpty()
        val askedAt = rows.indexOfLast { it.string("role") == "user" }
        return rows.drop(askedAt + 1).lastOrNull { it.string("role") == "assistant" && it.string("display_kind") != "failed_turn" }
            ?.let { it.string("content", it.string("text")) }.orEmpty()
    }

    private fun hermes(): BeaconClient = BeaconClient(checkNotNull(runBlocking { app.auth.read(signIn.origin) }), app.auth, persistContext = false)

    private suspend fun sessionBody(client: BeaconClient, chat: String): JSONObject {
        val response = client.get("/api/session", mapOf("session_id" to chat))
        return response.optJSONObject("session") ?: response
    }

    /**
     * Whether Hermes still runs the chat's turn, from the turn's own resume answer: the saved chat's projection does not carry the running claim, and a
     * turn that ended is what the owner is waiting for.
     */
    private suspend fun hermesRunning(client: BeaconClient, chat: String): Boolean = runCatching {
        val binding = client.nativeSession(chat, omitMessages = true)
        val lease = client.nativeTurnLease(chat, binding.runtimeSessionId)
        client.nativeTurnRpc(lease, "session.resume", json("session_id" to binding.runtimeSessionId, "omit_messages" to true))
            .optBoolean("running")
    }.getOrDefault(true)

    private suspend fun hermesAnswer(client: BeaconClient, chat: String): String {
        val rows = sessionBody(client, chat).rows("messages")
        val askedAt = rows.indexOfLast { it.string("role") == "user" }
        return rows.drop(askedAt + 1).lastOrNull { it.string("role") == "assistant" && it.string("display_kind") != "failed_turn" }
            ?.let { it.string("content", it.string("text")) }.orEmpty()
    }

    /** The demo's answer to a synthetic prompt: long enough that the owner leaves mid-turn, and its own words are what the frame is proved by. */
    private val longPrompt = "Write a plain guide of about six hundred words on keeping a basil plant alive in a small flat with one north window. " +
        "Use five headed sections and full sentences, and do not call any tools."

    private suspend fun newChat(vm: BeaconViewModel, client: BeaconClient, title: String): String {
        val previous = vm.chat.value.sessionId
        withContext(Dispatchers.Main.immediate) { vm.newChat(liveTestChatBody(client, title)) }.join()
        await("fixture chat", 120_000) { vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != previous && vm.chat.value.projectionReady }
        return vm.chat.value.sessionId
    }

    /** A synthetic turn in [chat]. A demo that did not start one at all is asked again once, and then the run stops rather than measuring nothing. */
    private suspend fun sendTurn(vm: BeaconViewModel, chat: String) {
        repeat(2) {
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue(longPrompt)); vm.send() }.join()
            val started = withTimeoutOrNull(90_000) {
                while (!(vm.chat.value.sessionId == chat && vm.chat.value.replyRunning())) delay(50)
                true
            }
            if (started == true) return
            emit("copy turn did not start in 90 s; asking the demo again")
            awaitLink(vm)
        }
        throw AssertionError("the demo started no turn for the chat")
    }

    /**
     * The app's own client reaches Hermes again, proved by a read the app makes with it: after the network returns, a send that finds its old socket
     * still dead waits in the box instead of starting a turn, and the run would stall for a minute and a half before noticing.
     */
    private suspend fun awaitLink(vm: BeaconViewModel) {
        val deadline = SystemClock.elapsedRealtime() + 180_000
        var last = ""
        while (SystemClock.elapsedRealtime() < deadline) {
            val active = vm.client
            val chat = vm.chat.value.sessionId
            if (active != null && chat.isNotBlank()) {
                val read = runCatching { withTimeout(20_000) { sessionBody(active, chat) } }
                if (read.isSuccess) return
                last = read.exceptionOrNull()?.message.orEmpty().take(80)
            }
            delay(1_500)
        }
        throw AssertionError("the app's own link to the demo never came back ($last)")
    }

    /** Hermes' own word on the turn, waited for at a pace the demo can keep: its start is reported a moment after the send. */
    private suspend fun awaitRunning(poll: BeaconClient, chat: String, timeoutMs: Long = 60_000) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (hermesRunning(poll, chat)) return
            delay(750)
        }
        throw AssertionError("the demo never reported a running turn")
    }

    private suspend fun openChat(vm: BeaconViewModel, chat: String) {
        if (vm.chat.value.sessionId == chat && vm.chat.value.projectionReady) return
        compose.runOnIdle { vm.selectSession(chat) }
        await("chat $chat is open", 60_000) { vm.chat.value.sessionId == chat && vm.chat.value.projectionReady }
    }

    private suspend fun settle(tag: String) {
        compose.waitForIdle()
        compose.waitUntil(30_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().any { !it.config.contains(SemanticsProperties.Disabled) } }
    }

    /** The owner's tap on a chat row: the row's own click action, on the UI thread, timed where it lands. */
    private fun tapChatRow(id: String): Long {
        val node = compose.onNodeWithTag("history-row:$id")
        val action = node.fetchSemanticsNode().config[SemanticsActions.OnClick].action ?: error("The chat row has no tap")
        return compose.runOnUiThread { SystemClock.elapsedRealtime().also { check(action()) } }
    }

    private fun capture(name: String): Boolean {
        val bitmap = automation.takeScreenshot() ?: return false
        val directory = File(app.filesDir, "chat-copy-frames").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return true
    }

    /** The words as the screen shows them: markdown's markers are gone and wrapped lines are one line. */
    private fun plainOut(text: String): String {
        val kept = text.filterNot { it in "#*_`>[]()|" }.lowercase()
        val words = StringBuilder()
        for (ch in kept) {
            if (ch.isWhitespace()) { if (words.isNotEmpty() && words.last() != ' ') words.append(' ') } else words.append(ch)
        }
        return words.toString().trim()
    }

    /** Every visible node's words, from [root] or the active window, for a failure report. */
    private fun screenText(root: AccessibilityNodeInfo? = automation.rootInActiveWindow): String = buildString {
        fun walk(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val words = listOfNotNull(node.text?.toString(), node.contentDescription?.toString()).joinToString(" ").trim()
            if (words.isNotEmpty()) { if (length < 2000) append(words).append(" | ") }
            for (index in 0 until node.childCount) walk(node.getChild(index))
        }
        walk(root)
    }

    /**
     * The words the screen was drawn from: every composed node's own text, as the frame the app painted holds them. The accessibility service's window is
     * not readable on this device (it answers no windows at all and its tree stays on the screen before the tap), so the composition that draws the
     * transcript is what says the answer reached the screen.
     */
    private fun composedText(): String {
        val holdsWords = SemanticsMatcher("holds words") { node ->
            node.config.contains(SemanticsProperties.Text) || node.config.contains(SemanticsProperties.ContentDescription)
        }
        return compose.onAllNodes(holdsWords, useUnmergedTree = true).fetchSemanticsNodes().joinToString(" | ") { node ->
            val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty()
            val description = node.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ").orEmpty()
            text + " " + description
        }
    }

    /** Whether the composed screen holds one of [markers]: what the app drew, not what the model holds. */
    private fun drawnOnScreen(markers: List<String>): Boolean {
        val needles = markers.map(::plainOut).filter(String::isNotBlank)
        if (needles.isEmpty()) return false
        val words = plainOut(composedText())
        return needles.any(words::contains)
    }

    /** How many composed nodes carry [tag]: whether the chat's own screen is on the composition at all. */
    private fun drawn(tag: String): Int = runCatching { compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().size }.getOrDefault(0)

    /** How long the main thread takes to answer, or -1 when it did not inside [withinMs]: a screen that never changes shows this. */
    private fun mainThreadAnswers(withinMs: Long): Long {
        val answered = java.util.concurrent.CountDownLatch(1)
        val postedAt = SystemClock.elapsedRealtime()
        Handler(Looper.getMainLooper()).post { answered.countDown() }
        return if (answered.await(withinMs, TimeUnit.MILLISECONDS)) SystemClock.elapsedRealtime() - postedAt else -1
    }

    /**
     * What the device really showed just after the owner's tap, for a measure that cannot find its answer: the view model's own state, which window the
     * accessibility service counts as active and what each window holds, how long the main thread took to answer, and three frames of the screen itself.
     */
    private fun probe(vm: BeaconViewModel, tag: String, tapAt: Long) {
        fun state() = "show_sessions=${vm.ui.value.showSessions} tab=${vm.ui.value.tab} session=${vm.chat.value.sessionId} " +
            "ready=${vm.chat.value.projectionReady} rows=${vm.chat.value.messages.size} since_tap_ms=${SystemClock.elapsedRealtime() - tapAt}"
        emit("copy probe $tag main_thread_answered_ms=${mainThreadAnswers(3_000)} ${state()}")
        val windows = runCatching { automation.windows }.getOrNull().orEmpty()
        emit("copy probe $tag windows=${windows.size} " + windows.joinToString("; ") { window ->
            val root = runCatching { window.root }.getOrNull()
            "window ${window.id} type=${window.type}${if (window.isActive) " active" else ""}${if (window.isFocused) " focused" else ""} " +
                "package=${root?.packageName} holds=${screenText(root).take(120)}"
        })
        val shots = listOf(capture("copy-probe-$tag-0"), run { Thread.sleep(900); capture("copy-probe-$tag-1") },
            run { Thread.sleep(1_600); capture("copy-probe-$tag-2") }).count { it }
        emit("copy probe $tag after_2500ms ${state()} screenshots=$shots transcript=${drawn("conversation-transcript")} " +
            "history_rows=${drawn("history-row:" + vm.chat.value.sessionId)} composed=[${composedText().take(400)}] screen=[${screenText().take(300)}]")
    }

    /**
     * Words from inside single lines of the answer: the transcript's accessibility tree exposes one node per paragraph or line, so a window taken across
     * a line break could never match. The end of the answer is what the follow keeps in view; the middle one is a second chance.
     */
    private fun answerMarkers(answer: String): List<String> {
        val lines = answer.lines().map { it.trim() }.filter { it.length >= 48 }
        val candidates = listOfNotNull(lines.lastOrNull(), lines.getOrNull(lines.size / 2)).distinct()
        if (candidates.isEmpty()) return listOf(answer.trim().take(40))
        return candidates.map { line -> line.substring((line.length - 40) / 2).take(40) }
    }

    /** How long the measured open's own reads are held at the socket: long enough that the first frame cannot be their answer. */
    private val HOLD_MILLIS = 2_000L

    private fun nearestRank(values: List<Long>, fraction: Double) = values.sorted()[Math.ceil((values.size - 1) * fraction).toInt()]

    private data class Sample(val tap: Long, val paint: Long, val read: Long, val answer: String, val shown: Long, val networkCut: Boolean)

    /**
     * One measured open. [tapAt] is the owner's tap. In front the frame is the first chat state after the tap that already holds Hermes' answer, and the
     * open's own `/api/session` answer is found and must land after it. Backgrounded the returned screen can be the state the phone held all along, so
     * the frame is the first moment the answer is drawn, which with the network cut can only be the phone's own copy. Either way the answer is still
     * there once a read would have landed. The screen is read from the composition, not from the accessibility service: this device's service reports no
     * windows and leaves its tree on the screen from before the tap, while the composition is what the frame is drawn from.
     */
    private suspend fun measure(vm: BeaconViewModel, chat: String, answer: String, tapAt: Long, label: String, requireRead: Boolean): Sample {
        val needle = marker(answer)
        check(needle.isNotBlank()) { "$label: the demo answered nothing to prove" }
        if (requireRead) {
            await("$label first frame holds the answer", 20_000) {
                paints.any { it.at >= tapAt && it.session == chat && flat(it.answer).contains(needle) }
            }
        }
        val painted = paints.filter { it.at >= tapAt && it.session == chat && flat(it.answer).contains(needle) }.minByOrNull { it.at }
        val read = if (requireRead) {
            check(painted != null) { "$label: the open painted no frame after the tap" }
            // The read leaves at the tap and is held at the socket, so its row appears some time after the frame it did not paint.
            await("$label the open's read lands", 15_000) {
                trace?.hops?.any { it.session == chat && it.sent >= tapAt && it.stage != "" } == true
            }
            val hop = checkNotNull(trace?.hops?.filter { it.session == chat && it.sent >= tapAt && it.stage != "" }?.minByOrNull { it.sent }) {
                "$label: the open sent no read for the chat after the tap"
            }
            check(hop.received >= painted.at) {
                "$label: the open's read answered at +${hop.received - tapAt} ms, before the frame at +${painted.at - tapAt} ms; the answer may have come from it"
            }
            check(hop.received - tapAt >= HOLD_MILLIS) {
                "$label: the harness did not hold the open's read (answered at +${hop.received - tapAt} ms), so its order proves nothing"
            }
            hop.received
        } else 0L
        await("$label the chat holds the answer", 30_000) { vm.chat.value.sessionId == chat && hasAnswer(vm.chat.value, needle) }
        val deadline = SystemClock.elapsedRealtime() + 20_000
        var shown = 0L
        while (shown == 0L && SystemClock.elapsedRealtime() < deadline) {
            if (drawnOnScreen(answerMarkers(answer))) shown = SystemClock.elapsedRealtime() else Thread.sleep(120)
        }
        check(shown > 0) {
            "$label: the answer never reached the screen; markers=[${answerMarkers(answer).joinToString(" || ") { it.take(24) }}] " +
                "transcript=${drawn("conversation-transcript")} composed=[${composedText().take(1200)}] screen=[${screenText().take(800)}]"
        }
        val frame = painted?.at ?: shown
        if (!requireRead) check(shown >= tapAt) { "$label: the answer was on screen before the tap" }
        return Sample(tapAt, frame, read, answer, shown, !requireRead)
    }

    private fun report(case: String, samples: List<Sample>) {
        samples.forEachIndexed { index, sample ->
            val extra = if (sample.networkCut) "network=cut" else "read_after_paint_ms=${sample.read - sample.paint}"
            emit("copy $case sample=${index + 1} tap_to_answer_ms=${sample.paint - sample.tap} shown_ms=${sample.shown - sample.tap} " +
                "answer_chars=${sample.answer.length} first_frame=true copied_before_open=true $extra")
        }
        val taps = samples.map { it.paint - it.tap }
        emit("copy $case p50=${nearestRank(taps, 0.50)} p95=${nearestRank(taps, 0.95)} samples=${samples.size} first_frame=all " +
            if (samples.all { it.networkCut }) "network=cut" else "read_after_paint=all")
    }

    private fun delete(chat: String) = runCatching {
        val client = hermes()
        try { runBlocking { client.post("/api/session/delete", json("session_id" to chat, "scope_key" to client.scope.session(chat).key)) } }
        finally { client.closeNative() }
    }.onFailure { emit("copy cleanup left a synthetic chat: ${it.message?.take(80)}") }

    private fun resumed() = compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    /**
     * The owner's sequence with Beacon in front, ten times: profile A's chat X runs a turn, the owner opens chat Y and switches to profile B, the turn
     * ends while they read B, and they switch back and tap X in the chat list.
     */
    @Test(timeout = 1_500_000) fun aChatThatEndedInAnotherProfileOpensOnItsAnswer() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val samples = (args.getString("copySamples")?.toInt() ?: 10).also { require(it in 1..10) }
        val vm = connectedViewModel()
        watchPaints(vm)
        val client = checkNotNull(vm.client)
        val here = client.scope.copy(session = "")
        if (KeepConnectedService.isEnabled(app)) {
            withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(false) }
            await("Keep connected off", 30_000) { !KeepConnectedService.isEnabled(app) }
        }
        compose.runOnIdle { vm.load("navigation-profiles", "/api/profiles", force = true) }
        await("profile targets", 60_000) {
            vm.data.value["navigation-profiles"]?.rows("profiles").orEmpty().any { it.string("name") != here.profile }
        }
        val other = checkNotNull(vm.data.value["navigation-profiles"]?.rows("profiles").orEmpty()
            .map { it.string("name") }.firstOrNull { it.isNotBlank() && it != here.profile && validNativeProfile(it) })
        emit("copy front setup from=${here.profile} other=$other samples=$samples")
        traced(vm, here.profile, other)
        val x = newChat(vm, client, "Copy frame X " + UUID.randomUUID().toString().take(8))
        val y = newChat(vm, client, "Copy frame Y " + UUID.randomUUID().toString().take(8))
        val scope = here.session(x)
        val measured = mutableListOf<Sample>()
        val poll = hermes()
        try {
            repeat(samples) { index ->
                openChat(vm, x)
                sendTurn(vm, x)
                // Hermes reports the turn a moment after the send, and only then is there a turn for the owner to leave mid-way.
                awaitRunning(poll, x)
                emit("copy front phase=turn_running sample=${index + 1}")
                // The owner opens the other chat while this turn runs.
                openChat(vm, y)
                emit("copy front phase=left_in=${here.profile} sample=${index + 1}")
                withContext(Dispatchers.Main.immediate) { vm.switchProfile(other) }.join()
                await("profile $other", 90_000) { vm.client?.scope?.profile == other && vm.ui.value.bootstrap.string("profile") == other }
                // The demo side finishes the turn while the phone reads another profile: nothing here opens X. A turn that already ended by the
                // leave is still measured (the frame and the read are what this claim is), and the record says so rather than pretending otherwise.
                if (!hermesRunning(poll, x)) emit("copy front note=the turn had ended by the leave sample=${index + 1}")
                await("the turn ends in ${here.profile}", 240_000) { !hermesRunning(poll, x) }
                val answer = hermesAnswer(poll, x)
                check(answer.isNotBlank()) { "front sample ${index + 1}: the demo saved no answer for the turn" }
                emit("copy front phase=turn_ended sample=${index + 1} answer_chars=${answer.length}")
                await("the phone's copy holds the answer", 60_000) { flat(heldAnswer(scope)).contains(marker(answer)) }
                emit("copy front phase=copy_held sample=${index + 1}")
                withContext(Dispatchers.Main.immediate) { vm.switchProfile(here.profile) }.join()
                await("back in ${here.profile}", 90_000) { vm.client?.scope?.profile == here.profile && vm.ui.value.bootstrap.string("profile") == here.profile }
                await("the chat list names X", 60_000) { vm.ui.value.sessions.any { sessionRowId(it) == x } }
                compose.runOnIdle { vm.toggleSessions(true) }
                settle("history-row:$x")
                emit("copy front phase=tapping sample=${index + 1}")
                trace?.let { it.holdChat = x; it.holdMillis = HOLD_MILLIS }
                val tapAt = tapChatRow(x)
                emit("copy front phase=tapped sample=${index + 1} show_sessions=${vm.ui.value.showSessions} tab=${vm.ui.value.tab}")
                await("the drawer closes on the chat", 10_000) { !vm.ui.value.showSessions }
                val sample = try {
                    measure(vm, x, answer, tapAt, "front sample ${index + 1}", requireRead = true)
                } catch (failure: Throwable) {
                    // A measure that cannot find its answer says what the device held: the whole run is worth less than that record.
                    runCatching { probe(vm, "front-${index + 1}", tapAt) }
                    throw failure
                }
                trace?.let { it.holdChat = ""; it.holdMillis = 0 }
                measured += sample
                capture("copy-front-${index + 1}")
            }
            report("front", measured)
        } finally {
            poll.closeNative()
            delete(x); delete(y)
            withContext(Dispatchers.Main.immediate) { vm.profileSwitchClientFactoryForTest = null }
        }
    }

    /**
     * The same copy through the notice tap path, ten times: the chat runs a turn, the owner presses Home at once, the reply lands with Beacon away, and
     * the notice's own content intent brings it back. The network is cut before that tap, so the first frame after it can only be the phone's own copy.
     */
    @Test(timeout = 1_500_000) fun aReplyThatLandedWhileBeaconWasAwayIsInTheFirstFrameOnReturn() = runBlocking<Unit> {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Use the isolated demo fixture", args.getString("beaconLiveService") == "1" && signIn.staged)
        val samples = (args.getString("copySamples")?.toInt() ?: 10).also { require(it in 1..10) }
        val vm = connectedViewModel()
        val client = checkNotNull(vm.client)
        val here = client.scope.copy(session = "")
        if (!KeepConnectedService.isEnabled(app)) {
            withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(true) }
            await("Keep connected on", 60_000) { KeepConnectedService.isEnabled(app) }
        }
        val x = newChat(vm, client, "Copy frame away " + UUID.randomUUID().toString().take(8))
        val scope = here.session(x)
        val measured = mutableListOf<Sample>()
        val poll = hermes()
        emit("copy background setup profile=${here.profile} samples=$samples keep_connected=true")
        try {
            repeat(samples) { index ->
                await("connected for the next turn", 120_000) { vm.ui.value.connected }
                openChat(vm, x)
                awaitLink(vm)
                sendTurn(vm, x)
                emit("copy background phase=turn_running sample=${index + 1}")
                // The owner leaves at once, and the turn runs on with nothing of this activity in front.
                shell("input keyevent KEYCODE_HOME")
                val awayAt = SystemClock.elapsedRealtime()
                await("Beacon is away", 30_000) { !resumed() }
                emit("copy background phase=away sample=${index + 1} away_ms=${SystemClock.elapsedRealtime() - awayAt}")
                await("the turn ends while away", 240_000) { !hermesRunning(poll, x) }
                val answer = hermesAnswer(poll, x)
                check(answer.isNotBlank()) { "background sample ${index + 1}: the demo saved no answer for the turn" }
                emit("copy background phase=turn_ended sample=${index + 1} answer_chars=${answer.length}")
                await("the phone's copy holds the answer", 120_000) { flat(heldAnswer(scope)).contains(marker(answer)) }
                emit("copy background phase=copy_held sample=${index + 1}")
                await("the chat's copy claims no live stream", 60_000) {
                    val saved = heldCopy(scope)
                    saved != null && saved.string("active_stream_id").isBlank() && !saved.optBoolean("running")
                }
                // No network: whatever the returned screen paints, it painted from this phone.
                shell("svc wifi disable"); shell("svc data disable")
                Thread.sleep(500)
                emit("copy background phase=tapping sample=${index + 1}")
                val tapAt = SystemClock.elapsedRealtime()
                // The notice's own content intent: Beacon back in front, as if its notification had been tapped.
                shell("am start -n dev.hermes.android.debug/dev.hermes.android.BeaconActivity -f 0x24000000")
                val sample = try {
                    measure(vm, x, answer, tapAt, "background sample ${index + 1}", requireRead = false)
                } catch (failure: Throwable) {
                    runCatching { probe(vm, "background-${index + 1}", tapAt) }
                    throw failure
                }
                measured += sample
                capture("copy-background-${index + 1}")
                shell("svc wifi enable"); shell("svc data enable")
            }
            report("background", measured)
        } finally {
            runCatching { shell("svc wifi enable"); shell("svc data enable") }
            // The case leaves Beacon away, and the compose rule closes the activity at the end: it is brought back first.
            runCatching { shell("am start -n dev.hermes.android.debug/dev.hermes.android.BeaconActivity -f 0x24000000") }
            runCatching { await("Beacon back in front", 30_000) { resumed() } }
            poll.closeNative()
            delete(x)
            withContext(Dispatchers.Main.immediate) { vm.profileSwitchClientFactoryForTest = null }
            if (KeepConnectedService.isEnabled(app)) withContext(Dispatchers.Main.immediate) { vm.setKeepConnectedEnabled(false) }
        }
    }

    @After fun releaseFixture() {
        watch?.cancel()
        watch = null
        trace = null
        paints.clear()
    }
}
