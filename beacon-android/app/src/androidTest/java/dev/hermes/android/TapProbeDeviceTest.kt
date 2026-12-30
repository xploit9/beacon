package dev.hermes.android

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import androidx.core.content.FileProvider
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.*
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.rows
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.core.Scope
import dev.hermes.android.core.Draft
import dev.hermes.android.data.checkpointBoxes
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.NativeBoards
import dev.hermes.android.data.boardStatuses
import dev.hermes.android.data.boardTaskFields
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.data.nativeBoardCards
import dev.hermes.android.preferences
import kotlinx.coroutines.CancellationException
import dev.hermes.android.core.copy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assume.assumeTrue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.UUID

/** Titles this harness writes, so only its own synthetic chats are ever deleted. */
private const val PERF_PREFIX = "perf-audit-"
private const val PERF_KANBAN_PREFIX = "perf-audit-kanban-"

private class PerfBoard(val board: String, val taskId: String, val title: String)

/**
 * One per-drawn-frame snapshot. Reads only already-published state: no JSON walk, no semantics fetch, no await.
 * Every field answers one row of the audit: is the destination chat already on screen, does it have rows, is the composer
 * ready, is the picker open, does the chip already show the picked model, which tab and settings page are drawn.
 */
internal class PerfFrame(val at: Long, val session: String, val rows: Int, val projectionReady: Boolean,
    val newChatOpening: Boolean, val initialChatReady: Boolean, val pickerOpen: Boolean, val model: String,
    val tab: String, val morePage: String, val drawer: Boolean, val historyLoading: Boolean, val historyRows: Int,
    val composerEmpty: Boolean, val awaiting: Boolean, val preparingNames: List<String>, val readyNames: List<String>,
    val targetTitle: String, val answering: String?, val chatTitle: String,
    val profile: String, val authenticated: Boolean, val connected: Boolean, val toolOn: Boolean? = null,
    val beaconComposer: Boolean = false)

/** Records one [PerfFrame] per Choreographer frame and answers "when did the tap's result first show". */
internal class PerfFrameProbe(private val vm: BeaconViewModel, private val target: String = "", private val watchTool: String? = null) {
    val frames = java.util.concurrent.CopyOnWriteArrayList<PerfFrame>()
    @Volatile private var recording = true
    private val callback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!recording) return
            val chat = vm.chat.value
            val ui = vm.ui.value
            val toolOn = watchTool?.let { name -> vm.data.value["native-tools"]?.rows("items")?.firstOrNull { it.string("name") == name }?.optBoolean("enabled") }
            frames += PerfFrame(frameTimeNanos, chat.sessionId, chat.messages.size, chat.projectionReady, ui.newChatOpening,
                ui.initialChatReady, vm.catalog.value.isNotBlank(), chat.raw.string("model"), ui.tab, ui.morePage,
                ui.showSessions, ui.historyLoading, ui.sessions.size, vm.composer.value.text.isBlank(), chat.queued.isNotEmpty(),
                vm.attachmentPreparation.value.map { it.string("name") }, vm.attachments.value.map { it.string("name") },
                ui.sessions.firstOrNull { it.string("session_id", it.string("id")) == target }?.string("title").orEmpty(),
                vm.answering.value.values.firstOrNull(), chat.title,
                ui.profile, ui.authenticated, ui.connected, toolOn, ui.beaconComposer)
            Choreographer.getInstance().postFrameCallback(this)
        }
    }
    init {
        // Built on Main by the tap probes; the cold-start probe builds it on the instrumentation thread, which has no Looper.
        if (Looper.myLooper() == Looper.getMainLooper()) Choreographer.getInstance().postFrameCallback(callback)
        else {
            val ready = java.util.concurrent.CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                Choreographer.getInstance().postFrameCallback(callback)
                ready.countDown()
            }
            ready.await(5, java.util.concurrent.TimeUnit.SECONDS)
        }
    }
    fun stop() { recording = false }
    fun nextAfter(at: Long): PerfFrame? = frames.firstOrNull { it.at >= at }
    fun firstAfter(at: Long, predicate: (PerfFrame) -> Boolean): PerfFrame? = frames.firstOrNull { it.at >= at && predicate(it) }
    fun firstReady(at: Long, name: String): PerfFrame? = frames.firstOrNull { it.at >= at && name in it.readyNames }
}

internal fun perfMs(nanos: Long) = Math.round(nanos / 1_000_000.0 * 10) / 10.0

/** The staged demo sign-in, pointed at this run's temporary HTTPS Serve route so every request crosses the delay proxy. */
class PerfProxySignIn(private val port: Int) : ExternalResource() {
    var origin = ""; private set
    val staged get() = origin.isNotBlank()

    override fun before() {
        if (InstrumentationRegistry.getArguments().getString("perfTap") != "1") return
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val file = File(app.filesDir, "live-auth.json")
        if (!file.isFile) return
        val auth = JSONObject(file.readText(Charsets.UTF_8).removePrefix("\uFEFF"))
        // Kept until demo-fixture.py restore, so every fresh-start sample signs in from the same stage.
        val demo = Uri.parse(auth.getString("origin"))
        // Port 0 keeps the staged demo route; the timing runs use this run's temporary HTTPS Serve route.
        val address = if (port == 0) demo.toString().trimEnd('/')
            else demo.buildUpon().encodedAuthority("${demo.host}:$port").build().toString().trimEnd('/')
        require(Uri.parse(address).let { it.scheme == "https" && (port == 0 || it.port == port) }) { "Use the demo endpoint's HTTPS proxy" }
        runBlocking {
            var attempt = 0
            while (true) {
                try { loginLiveTest(app, address, auth); break }
                catch (e: Exception) {
                    if (e is CancellationException || ++attempt >= 4) throw e
                    Thread.sleep(2_000)
                }
            }
            app.preferences.edit {
                it[stringPreferencesKey("origin")] = address
                it[booleanPreferencesKey("setup_complete")] = true
                it[booleanPreferencesKey("setup_active")] = false
                it[stringPreferencesKey("setup_step")] = "done"
            }
        }
        origin = address
    }
}

/**
 * The perf audit's measurement harness, opt-in only:
 *
 *   am instrument -w -r -e class dev.hermes.android.TapProbeDeviceTest#tapToUsable \
 *     -e perfTap 1 -e perfAction switch-chat -e perfSamples 5 dev.hermes.android.debug.test/androidx.test.runner.AndroidJUnitRunner
 *
 * A sample taps once from the main thread and reports three numbers: the tap's own synchronous publication (`state_ms`), the
 * next drawn frame (`next_frame_ms`), and the first frame whose snapshot says the tap's result is on screen (`usable_ms`).
 * The wait deliberately advances the test clock one frame at a time instead of `waitForIdle`, because Compose idling includes
 * the harness's own settling and would hide exactly the wait this audit measures. A cached or optimistic first frame therefore
 * reports a small `usable_ms`; a tap that waits for Hermes reports the request's time instead.
 *
 * Demo Hermes only: [PerfProxySignIn] refuses to run without the staged demo sign-in, and every chat this harness makes carries
 * [PERF_PREFIX] and is deleted by the same run.
 */
class TapProbeDeviceTest {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val proxyPort = InstrumentationRegistry.getArguments().getString("perfProxyPort")?.toIntOrNull() ?: 8448
    @get:Rule(order = 0) val signIn = PerfProxySignIn(proxyPort)
    @get:Rule(order = 1) val rule = createAndroidComposeRule<BeaconActivity>()

    private val args get() = InstrumentationRegistry.getArguments()
    private data class AttachPick(val uri: Uri, val name: String, val file: File)
    @Volatile private var attachNames: List<String> = emptyList()
    @Volatile private var toggleOn: Boolean? = null
    @Volatile private var historyStarted = false
    /** Whether the phone already held the tapped chat when the tap landed (perf-g's warm): read just before the tap. */
    @Volatile private var tapHadCopy: Boolean? = null
    @Volatile private var tapClient: Any? = null
    @Volatile private var tapAdmission: Any? = null
    /** The synthetic chats this run made, by profile, so cleanup can clear their phone cache too. */
    private val seededChats = mutableListOf<Pair<String, String>>()

    @Test(timeout = 3_600_000) fun tapToUsable() = runBlocking<Unit> {
        assumeTrue("Opt-in perf probe", args.getString("perfTap") == "1" && signIn.staged)
        val action = requireNotNull(args.getString("perfAction")) { "perfAction is required" }
        val pageTarget = args.getString("perfTarget").orEmpty()
        val samples = args.getString("perfSamples")?.toIntOrNull() ?: 5
        val fromProfile = args.getString("perfFrom").orEmpty()
        lateinit var vm: BeaconViewModel
        rule.runOnIdle { vm = ViewModelProvider(rule.activity)[BeaconViewModel::class.java] }
        // The count proxy carries REST but not the native websocket, so `connected` can stay false; the
        // chat reads the probe measures are REST. Record it and continue once signed in.
        rule.waitUntil(90_000) { vm.ui.value.authenticated && !vm.ui.value.restoringSession && vm.client != null }
        // Let the startup prefetch settle, so the tap measures Kanban's own reads, not a busy main thread.
        runCatching { rule.waitUntil(15_000) { vm.data.value.values.none { it.optBoolean("_loading") } } }
        Thread.sleep(2_000)
        var perfBoard: PerfBoard? = null
        try {
            if (action == "kanban") perfBoard = ensureKanbanTask(vm)
            if (action == "settings-toggle") {
                withContext(Dispatchers.Main.immediate) { vm.more("Tools & commands") }
                rule.waitUntil(60_000) { vm.data.value["native-tools"]?.rows("items")?.any { it.string("source") != "plugin" } == true }
                Thread.sleep(500)
            }
            if (action == "profile-switch") {
                require(fromProfile.isNotBlank() && pageTarget.isNotBlank()) { "perfFrom and perfTarget are required" }
                // The destination has been seen before: its saved screens, chat and draft are what the tap paints.
                withContext(Dispatchers.Main.immediate) { vm.chooseProfile(pageTarget) }
                rule.waitUntil(90_000) { vm.ui.value.profile == pageTarget && vm.ui.value.connected && !vm.ui.value.restoringSession }
                // The demo profiles hold no chats: make a disposable destination chat, then give it a saved transcript.
                val destChat = ensureChat(vm, -1)
                seededChats += pageTarget to destChat
                withContext(Dispatchers.Main.immediate) { vm.selectSession(destChat) }
                rule.waitUntil(60_000) { vm.chat.value.sessionId == destChat && vm.chat.value.projectionReady }
                withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue("$PERF_PREFIX-draft")) }
                vm.checkpointNow()
                withContext(Dispatchers.Main.immediate) { vm.chooseProfile(fromProfile) }
                rule.waitUntil(90_000) { vm.ui.value.profile == fromProfile && vm.ui.value.connected && !vm.ui.value.restoringSession }
                // The destination has no running work now, so its saved screen stays the transcript seeded here.
                seedSavedChat(requireNotNull(vm.client).scope.copy(profile = pageTarget), destChat)
                // One return trip paints the seeded chat from cache and keeps it with its box for the measured tap.
                withContext(Dispatchers.Main.immediate) { vm.chooseProfile(pageTarget) }
                rule.waitUntil(90_000) { vm.ui.value.profile == pageTarget && vm.ui.value.connected && !vm.ui.value.restoringSession }
                rule.waitUntil(60_000) { vm.chat.value.sessionId == destChat && vm.chat.value.messages.isNotEmpty() && vm.composer.value.text.isNotBlank() }
                withContext(Dispatchers.Main.immediate) { vm.chooseProfile(fromProfile) }
                rule.waitUntil(90_000) { vm.ui.value.profile == fromProfile && vm.ui.value.connected && !vm.ui.value.restoringSession }
            }
            repeat(samples) { index ->
                // A switch needs two chats: the one on screen before the tap, and the destination the tap opens.
                val target = when (action) {
                    "switch-chat" -> {
                        val from = ensureChat(vm, index * 2)
                        val to = ensureChat(vm, index * 2 + 1)
                        seededChats += vm.ui.value.profile to from
                        seededChats += vm.ui.value.profile to to
                        seedSavedChat(vm, from)
                        seedSavedChat(vm, to)
                        // Both chats have been seen before: the measured tap returns to one from the other.
                        openDirect(vm, to)
                        rule.waitUntil(60_000) { vm.chat.value.sessionId == to && vm.chat.value.projectionReady }
                        openDirect(vm, from)
                        rule.waitUntil(60_000) { vm.chat.value.sessionId == from && vm.chat.value.projectionReady }
                        seedSavedChat(vm, to)
                        to
                    }
                    "first-open" -> {
                        val from = ensureChat(vm, index * 2)
                        val fresh = ensureChat(vm, index * 2 + 1)
                        seededChats += vm.ui.value.profile to from
                        seededChats += vm.ui.value.profile to fresh
                        seedSavedChat(vm, from)
                        seedSavedChat(vm, fresh)
                        openDirect(vm, from)
                        rule.waitUntil(60_000) { vm.chat.value.sessionId == from && vm.chat.value.projectionReady }
                        fresh
                    }
                    // The chat the warm wrote (perf-g): a listed chat with messages, so the tick reads it and its paint is its
                    // transcript. A chat with none paints an empty screen, which no tap probe can tell from a tap that never landed.
                    "warm-open" -> {
                        // A listed chat that holds messages: its paint is its transcript, and the chat itself is never seeded or
                        // deleted here (only the phone's cached copy of it is).
                        val fresh = listedChatWithMessages(vm) ?: ensureChat(vm, index).also { seededChats += vm.ui.value.profile to it }
                        // The phone forgets this chat first: the finding is about a chat it does not hold yet, so both trees start even.
                        val scope = requireNotNull(vm.client).scope.session(fresh)
                        app.cache.forgetRecentSession(scope)
                        app.cache.delete(scope, "session")
                        withContext(Dispatchers.Main.immediate) { vm.refreshSessions() }
                        // Give the tick's own read the time it needs; a base build never writes it, and the sample simply waits.
                        withContext(Dispatchers.Default) {
                            val until = System.currentTimeMillis() + 12_000
                            while (System.currentTimeMillis() < until && app.cache.read(scope, "session") == null) delay(200)
                        }
                        fresh
                    }
                    // A resume, then the first tap: the return's own work is in the air when the tap lands.
                    "resume-tap" -> {
                        val from = ensureChat(vm, index * 2)
                        // The destination holds messages, so its paint is its transcript on both trees.
                        val to = listedChatWithMessages(vm) ?: ensureChat(vm, index * 2 + 1).also { seededChats += vm.ui.value.profile to it }
                        seededChats += vm.ui.value.profile to from
                        seedSavedChat(vm, from)
                        seedSavedChat(vm, to)
                        openDirect(vm, from)
                        rule.waitUntil(60_000) { vm.chat.value.sessionId == from && vm.chat.value.projectionReady }
                        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
                        rule.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
                        to
                    }
                    "call-tap" -> pageTarget
                    "send", "beacon-open" -> ensureChat(vm, index)
                    "rename", "archive", "delete" -> ensureChat(vm, index).also { id ->
                        settle(vm)
                        seedRow(vm, id)
                        rule.waitUntil(60_000) { rowTitle(vm, id).isNotBlank() }
                    }
                    "approval" -> ensureChat(vm, index).also { id ->
                        settle(vm)
                        withContext(Dispatchers.Main.immediate) { vm.selectSession(id) }
                        rule.waitUntil(60_000) { vm.chat.value.sessionId == id && vm.chat.value.projectionReady }
                    }
                    "settings-toggle" -> pageTarget.ifBlank {
                        vm.data.value["native-tools"]?.rows("items")?.firstOrNull { it.string("source") != "plugin" }?.string("name").orEmpty()
                    }
                    else -> pageTarget
                }
                if (action == "beacon-open") {
                    // The tap is a tab tap: be elsewhere first.
                    withContext(Dispatchers.Main.immediate) { vm.tab("Chat") }
                    rule.waitUntil(60_000) { vm.ui.value.tab == "Chat" }
                }
                if (action == "call-tap") {
                    withContext(Dispatchers.Main.immediate) { vm.tab("Chat") }
                    rule.waitUntil(60_000) { vm.ui.value.tab == "Chat" }
                }
                if (action == "kanban") {
                    withContext(Dispatchers.Main.immediate) { vm.tab("Tasks") }
                    rule.waitUntil(60_000) { vm.ui.value.tab == "Tasks" }
                    seedKanban(vm, requireNotNull(perfBoard))
                    val seeded = vm.data.value[kanbanBoardKey(perfBoard.board)]
                        ?.let { runCatching { nativeBoardCards(it) }.getOrNull() }
                    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                        putString("perf_seed", "cards=${seeded?.size ?: -1} boards=${vm.data.value.containsKey(KANBAN_BOARDS_KEY)}")
                    })
                }
                if (action == "attach") {
                    // The composer needs a selected chat for its picker admission; a fresh start may have none.
                    if (vm.chat.value.sessionId.isBlank()) {
                        rule.waitUntil(60_000) { vm.ui.value.sessions.isNotEmpty() }
                        rule.runOnIdle { vm.ui.value.sessions.firstOrNull()?.let(vm::openConversation) }
                    }
                    // A delayed bootstrap can still replace the client and its sign-in after "connected"; let that settle.
                    awaitStableClient(vm)
                    rule.waitUntil(60_000) { vm.chat.value.sessionId.isNotBlank() && vm.attachmentPickerRequest() != null }
                }
                val picks = if (action == "attach") withContext(Dispatchers.IO) { attachFiles(index) } else emptyList()
                attachNames = picks.map { it.name }
                // Choreographer needs the UI thread's looper; the test thread has none.
                lateinit var probe: PerfFrameProbe
                withContext(Dispatchers.Main.immediate) { probe = PerfFrameProbe(vm, target, if (action == "settings-toggle") target else null) }
                tapHadCopy = if (action == "warm-open") withContext(Dispatchers.Default) {
                    runCatching { app.cache.read(requireNotNull(vm.client).scope.session(target), "session") != null }.getOrDefault(false)
                } else null
                var tapAt = 0L
                var publishedAt = 0L
                var immediateTitle = ""
                var hadRows = 0
                withContext(Dispatchers.Main.immediate) {
                    tapAt = System.nanoTime()
                    if (action in setOf("rename", "archive", "delete")) seedRow(vm, target)
                    // Round 4: what the phone already had on screen when the tap landed, so a cache-first paint is judged
                    // only where a saved copy exists to paint.
                    hadRows = vm.ui.value.sessions.size
                    tap(vm, action, target, picks)
                    immediateTitle = rowTitle(vm, target)
                    publishedAt = System.nanoTime()
                }
                val usable = if (action == "kanban")
                    awaitKanban(probe, publishedAt, requireNotNull(perfBoard).taskId)
                else awaitUsable(probe, vm, action, target, publishedAt)
                if (action == "attach" && picks.isNotEmpty()) {
                    val picked = picks.map { it.name }
                    val ready = vm.attachments.value.map { it.string("name") }.filter { it in picked }
                    val prep = vm.attachmentPreparation.value.joinToString(";") { row -> "${row.string("status")}=${row.string("name")}:${row.string("error")}" }
                    check(ready == picked) { "picked order: $ready picked=$picked prep=${prep.ifBlank { "none" }} clientSame=${vm.client === tapClient} admissionSame=${vm.client?.capturedSignInAdmission() === tapAdmission}" }
                }
                val next = probe.nextAfter(publishedAt)
                // Round 4: the saved copy's own frame (a cache-first paint must not wait for the read) and the frame the
                // answer landed on. Both are reported beside the unchanged three marks, never instead of them.
                val cached = probe.firstAfter(publishedAt) { it.historyRows > 0 }
                val answeredAt = historyAnsweredAt(vm)?.takeIf { it >= publishedAt }
                val fresh = answeredAt?.let { at -> probe.firstAfter(at) { it.historyRows > 0 } }
                val freshMs = if (answeredAt != null && fresh != null) perfMs(fresh.at - answeredAt) else null
                // Round 4c: Root's rule measures the fresh paint from the moment the answer arrived, so the app work
                // between the answer and the publish is a number here instead of time hidden inside the frame after it.
                val respondedAt = historyResponseAt(vm)?.takeIf { it >= publishedAt }
                val answerWorkMs = if (respondedAt != null && answeredAt != null) perfMs(answeredAt - respondedAt) else null
                val freshFromResponse = respondedAt?.let { at -> probe.firstAfter(at) { it.historyRows > 0 } }
                val freshResponseMs = if (respondedAt != null && freshFromResponse != null) perfMs(freshFromResponse.at - respondedAt) else null
                // The frame interval the paint waited through: a long one says the main thread was busy, not the read.
                val frameGapMs = fresh?.let { frame -> probe.frames.getOrNull(probe.frames.indexOf(frame) - 1)?.let { perfMs(frame.at - it.at) } }
                val chips = picks.joinToString(",") { pick ->
                    "${pick.name}=${probe.firstReady(publishedAt, pick.name)?.let { perfMs(it.at - publishedAt) } ?: "none"}"
                }
                probe.stop()
                val prep = vm.attachmentPreparation.value.joinToString(";") { row -> "${row.string("status")}=${row.string("name")}" }
                // Root (round 3): the drawn History in order, so a single-read History can be proved to show the same
                // chats in the same order as the per-profile path did.
                val drawn = vm.ui.value.sessions.take(10).joinToString(",") { it.string("session_id", it.string("id")) }
                val detail = "session=${vm.chat.value.sessionId.take(12)} rows=${vm.chat.value.messages.size} draft=${vm.composer.value.text.take(16)} " +
                    "model=${vm.chat.value.raw.string("model").take(24)} tab=${vm.ui.value.tab} page=${vm.ui.value.morePage} " +
                    "kanban=${perfBoard?.taskId?.take(12).orEmpty()}" +
                    " chips=${chips.ifBlank { "none" }} prep=${prep.ifBlank { "none" }}" +
                    " target=${target.take(20)} targetTitle=${rowTitle(vm, target).take(40)} wanted=${lastTapTitle.take(40)} " +
                    "immediateTitle=${immediateTitle.take(40)} " +
                    "pending=${vm.conversationPending.value.size} error=${vm.ui.value.error.take(80)} notice=${vm.ui.value.notice.take(40)}" +
                    " historyRows=${vm.ui.value.sessions.size} ids=$drawn"
                // perf-g: whether the phone held this chat before the tap is what the warm buys, so the line says it.
                val warmed = if (action == "warm-open") " warm=" + (tapHadCopy?.let { if (it) "yes" else "no" } ?: "no") else ""
                val line = "PERF_TAP $action sample=${index + 1} state_ms=${perfMs(publishedAt - tapAt)} " +
                    "next_frame_ms=${next?.let { perfMs(it.at - publishedAt) } ?: "none"} " +
                    "usable_ms=${usable?.let { perfMs(it.at - publishedAt) } ?: "none"} " +
                    "cached_ms=${cached?.let { perfMs(it.at - publishedAt) } ?: "none"} fresh_ms=${freshMs ?: "none"} " +
                    "answer_work_ms=${answerWorkMs ?: "none"} fresh_response_ms=${freshResponseMs ?: "none"} " +
                    "frame_gap_ms=${frameGapMs ?: "none"} " +
                    "had=$hadRows $detail$warmed"
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("perf", line) })
                // Round 4c, Root's completeness rule: every row this History drew, with the facts the parity question
                // needs, so "one id on one side only" can be named instead of inferred from a first-ten window.
                for ((rowIndex, row) in vm.ui.value.sessions.withIndex()) {
                    val rowAction = "PERF_ROW $action sample=${index + 1} i=${rowIndex + 1}"
                    val facts = "id=${row.string("session_id", row.string("id"))}" +
                        " profile=${row.string("profile").ifBlank { vm.ui.value.profile }}" +
                        " user=${row.string("user_id", "-")}" +
                        " source=${row.string("source", "-")}/${row.string("created_source", "-")}" +
                        " archived=${if (row.optBoolean("archived")) 1 else 0}" +
                        " hidden=${if (row.optBoolean("hidden")) 1 else 0}" +
                        " pinned=${if (row.optBoolean("pinned")) 1 else 0}" +
                        " delegate=${if (row.toString().contains("_delegate_from")) 1 else 0}" +
                        " last=${row.optLong("last_active", row.optLong("started_at", 0))}"
                    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("perf_row", "$rowAction $facts") })
                }
                clearPicks(vm, picks)
                if (action == "profile-switch") {
                    withContext(Dispatchers.Main.immediate) { vm.chooseProfile(fromProfile) }
                    rule.waitUntil(90_000) { vm.ui.value.profile == fromProfile && vm.ui.value.connected && !vm.ui.value.restoringSession }
                }
            }
        } finally {
            if (action == "profile-switch") {
                runCatching {
                    if (vm.ui.value.profile != pageTarget) {
                        withContext(Dispatchers.Main.immediate) { vm.chooseProfile(pageTarget) }
                        rule.waitUntil(90_000) { vm.ui.value.profile == pageTarget && vm.ui.value.connected && !vm.ui.value.restoringSession }
                    }
                    deleteOnlyOurs(vm)
                    deleteChats(vm, seededChats.filter { it.first == vm.ui.value.profile }.map { it.second })
                    clearSeededChats(vm)
                    withContext(Dispatchers.Main.immediate) { vm.chooseProfile(fromProfile) }
                    rule.waitUntil(90_000) { vm.ui.value.profile == fromProfile && vm.ui.value.connected && !vm.ui.value.restoringSession }
                }
            } else {
                deleteOnlyOurs(vm)
                deleteChats(vm, seededChats.filter { it.first == vm.ui.value.profile }.map { it.second })
                clearSeededChats(vm)
            }
            perfBoard?.let { deleteOnlyOurKanban(vm, it) }
        }
    }

    /**
     * Finding 1: one saved-screen start per sample. The activity is recreated, which builds a new ViewModel and runs the same
     * encrypted restore and handshake as an app start; the process's warm singletons make this a lower bound, and the method is
     * reported as such. The saved chat and its draft must read usable while the handshake is still in the air.
     */
    @Test(timeout = 3_600_000) fun coldStartUsable() = runBlocking<Unit> {
        assumeTrue("Opt-in perf probe", args.getString("perfTap") == "1" && signIn.staged)
        val samples = args.getString("perfSamples")?.toIntOrNull() ?: 5
        lateinit var vm: BeaconViewModel
        rule.runOnIdle { vm = ViewModelProvider(rule.activity)[BeaconViewModel::class.java] }
        rule.waitUntil(90_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client != null }
        try {
            val saved = ensureChat(vm, 0)
            seededChats += vm.ui.value.profile to saved
            val seedScope = requireNotNull(vm.client).scope
            withContext(Dispatchers.Main.immediate) { vm.selectSession(saved) }
            rule.waitUntil(60_000) { vm.chat.value.sessionId == saved && vm.chat.value.projectionReady }
            withContext(Dispatchers.Main.immediate) { vm.composer(TextFieldValue("$PERF_PREFIX-draft")) }
            vm.checkpointNow()
            repeat(samples) { index ->
                // recreate() reuses the Activity's ViewModelStore; clearing it makes the next Activity build the model and
                // run the saved restore from scratch (the process stays warm, so this is reported as a lower bound).
                rule.runOnIdle { rule.activity.viewModelStore.clear() }
                // Let the cleared model's last cache writes land, then seed the saved screen the next model reads.
                Thread.sleep(400)
                seedSavedChat(seedScope, saved)
                val started = System.nanoTime()
                rule.activityRule.scenario.recreate()
                val fresh = ViewModelProvider(rule.activity)[BeaconViewModel::class.java]
                val publishedAt = System.nanoTime()
                val probe = PerfFrameProbe(fresh)
                val usable = awaitUsable(probe, fresh, "cold-start", saved, publishedAt)
                val next = probe.nextAfter(publishedAt)
                probe.stop()
                val detail = "session=${fresh.chat.value.sessionId.take(12)} rows=${fresh.chat.value.messages.size} draft=${fresh.composer.value.text.take(16)} " +
                    "connected=${fresh.ui.value.connected} tab=${fresh.ui.value.tab} page=${fresh.ui.value.morePage}"
                val line = "PERF_TAP cold-start sample=${index + 1} state_ms=${perfMs(publishedAt - started)} " +
                    "next_frame_ms=${next?.let { perfMs(it.at - publishedAt) } ?: "none"} " +
                    "usable_ms=${usable?.let { perfMs(it.at - publishedAt) } ?: "none"} $detail"
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("perf", line) })
                vm = fresh
                rule.waitUntil(90_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client != null }
            }
        } finally {
            deleteOnlyOurs(vm)
            deleteChats(vm, seededChats.filter { it.first == vm.ui.value.profile }.map { it.second })
            clearSeededChats(vm)
        }
    }

    /** The card is painted from the saved board and no loading bar covers it. */
    private suspend fun awaitKanban(probe: PerfFrameProbe, publishedAt: Long, taskId: String): PerfFrame? {
        val deadline = SystemClock.elapsedRealtime() + 120_000
        var first = true
        val priorAutoAdvance = rule.mainClock.autoAdvance
        rule.mainClock.autoAdvance = false
        try { while (SystemClock.elapsedRealtime() < deadline) {
            val card = rule.onAllNodesWithTag("kanban-edit:$taskId").fetchSemanticsNodes().isNotEmpty()
            val bar = rule.onAllNodes(androidx.compose.ui.test.SemanticsMatcher.keyIsDefined(
                androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
            val check = perfMs(System.nanoTime() - publishedAt)
            if (first) {
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("perf_first", "card=$card bar=$bar check_ms=$check frames=${probe.frames.size}")
                })
                first = false
            }
            if (card && !bar) {
                val frame = probe.frames.lastOrNull { it.at >= publishedAt && it.tab == "Kanban" }
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("perf_usable", "at_ms=$check frame_tab=${frame?.tab} frame_ms=${frame?.let { perfMs(it.at - publishedAt) }}")
                })
                frame?.let { return it }
            }
            rule.mainClock.advanceTimeByFrame()
        } } finally { rule.mainClock.autoAdvance = priorAutoAdvance }
        return null
    }

    /** The three picked chips must exist before the tap handler returns; the base had none until the first read finished. */
    @Test(timeout = 300_000) fun attachChipsAtTap() = runBlocking<Unit> {
        assumeTrue("Opt-in perf probe", args.getString("perfTap") == "1" && signIn.staged)
        lateinit var vm: BeaconViewModel
        rule.runOnIdle { vm = ViewModelProvider(rule.activity)[BeaconViewModel::class.java] }
        rule.waitUntil(90_000) { vm.ui.value.authenticated && vm.ui.value.connected && !vm.ui.value.restoringSession && vm.client != null }
        val picks = withContext(Dispatchers.IO) { attachFiles(99) }
        try {
            withContext(Dispatchers.Main.immediate) {
                tap(vm, "attach", "", picks)
                assertEquals("every picked file shows its chip at the tap", picks.size, vm.attachmentPreparation.value.size)
            }
        } finally {
            clearPicks(vm, picks)
            deleteOnlyOurs(vm)
        }
    }

    private suspend fun clearPicks(vm: BeaconViewModel, picks: List<AttachPick>) {
        if (picks.isEmpty()) return
        withContext(Dispatchers.Main.immediate) {
            @Suppress("UNCHECKED_CAST")
            val jobs = BeaconViewModel::class.java.getDeclaredField("uploadJobs").apply { isAccessible = true }.get(vm) as Map<String, Job>
            jobs.values.toList().forEach { it.cancel() }
            while (vm.attachments.value.isNotEmpty()) vm.removeAttachment(0)
            vm.attachmentPreparation.value.forEach { vm.dismissAttachmentPreparation(it.string("id")) }
        }
        picks.forEach { it.file.delete() }
    }

    /** Waits until the client, its sign-in admission, screen data and UI have held for five seconds, so a delayed bootstrap cannot replace them under the tap. */
    private suspend fun awaitStableClient(vm: BeaconViewModel) {
        var client = vm.client
        var admission = client?.capturedSignInAdmission()
        var data = vm.data.value
        var ui = vm.ui.value
        var since = SystemClock.elapsedRealtime()
        val deadline = since + 60_000
        while (SystemClock.elapsedRealtime() < deadline) {
            delay(200)
            val nextClient = vm.client
            val nextAdmission = nextClient?.capturedSignInAdmission()
            val nextData = vm.data.value
            val nextUi = vm.ui.value
            if (nextClient !== client || nextAdmission !== admission || nextData !== data || nextUi != ui) {
                client = nextClient
                admission = nextAdmission
                data = nextData
                ui = nextUi
                since = SystemClock.elapsedRealtime()
            } else if (client != null && admission != null && SystemClock.elapsedRealtime() - since >= 5_000) return
        }
        error("the client, sign-in and screen did not settle")
    }

    /** Advances one frame at a time until [predicate] holds for a frame after [publishedAt]; a null answer is a timeout. */
    private suspend fun awaitUsable(probe: PerfFrameProbe, vm: BeaconViewModel, action: String, target: String,
                                    publishedAt: Long): PerfFrame? {
        val deadline = SystemClock.elapsedRealtime() + 120_000
        while (SystemClock.elapsedRealtime() < deadline) {
            probe.firstAfter(publishedAt, usablePredicate(action, target, vm))?.let { return it }
            // The test clock is advanced from the test thread: advancing it from Main would wait on itself.
            rule.mainClock.advanceTimeByFrame()
        }
        return null
    }

    /**
     * Round 4: the moment the drawer's list read answered, in the same clock as the frame timestamps. Read by name
     * because this probe is also built against the unchanged base app, which has no such field: an absent mark is a
     * `none`, never a build failure.
     */
    private fun historyAnsweredAt(vm: BeaconViewModel): Long? = runCatching {
        val field = BeaconViewModel::class.java.getDeclaredField("historyAnsweredAt").apply { isAccessible = true }
        field.getLong(vm)
    }.getOrNull()?.takeIf { it > 0 }

    /** Round 4c: when the list read's own answer arrived, read by name for the same reason as [historyAnsweredAt]. */
    private fun historyResponseAt(vm: BeaconViewModel): Long? = runCatching {
        val field = BeaconViewModel::class.java.getDeclaredField("historyResponseAt").apply { isAccessible = true }
        field.getLong(vm)
    }.getOrNull()?.takeIf { it > 0 }

    private fun usablePredicate(action: String, target: String, vm: BeaconViewModel): (PerfFrame) -> Boolean = when (action) {
        // The empty chat's composer is drawn and ready (fix21b owns this behaviour; measured here for the table).
        "new-chat" -> { f -> f.session.isBlank() && f.initialChatReady && !f.newChatOpening }
        // The tapped chat is drawn with its rows, cached or fresh.
        "switch-chat" -> { f -> f.session == target && f.rows > 0 && f.projectionReady }
        "first-open" -> { f -> f.session == target && f.rows > 0 && f.projectionReady }
        // The tab paints its own screen first: the composer behind the handle look-up counts, once the chat behind it does too.
        // The tab switched and shows its own screen at once: the composer behind the handle look-up, else the chat.
        "beacon-open" -> { f -> f.tab == "Beacon" && (f.beaconComposer || f.session.isNotBlank()) }
        // The chat the tick's warm read paints on the tap (perf-g, finding 3). The harness opens a chat it just made, which holds no
        // messages, so its paint is the chat's own screen: rows > 0 would wait for a message that chat never had.
        "warm-open" -> { f -> f.session == target && f.rows > 0 && f.projectionReady }
        // The first tap after a return draws its saved chat.
        "resume-tap" -> { f -> f.session == target && f.rows > 0 && f.projectionReady }
        // The picker is drawn; whether its list is a skeleton is the finding, not part of "usable".
        "model-picker" -> { f -> f.pickerOpen }
        // The chip already shows the picked model and the picker is closed.
        "model-pick" -> { f -> f.model == target && !f.pickerOpen }
        "reasoning-sheet" -> { f -> f.pickerOpen }
        "drawer" -> { f -> f.drawer }
        // The list has rows (the cached index or the answer); a skeleton under them is judged from the request log, not here.
        "history" -> { f -> f.drawer && f.historyRows > 0 }
        // The real drawer tap: the saved index draws its rows on the first frame and the refresh follows.
        "history-open" -> { f -> f.drawer && f.historyRows > 0 }
        // The all-profiles read finished: with one saved index, this is the refresh's own wait, not the first paint.
        "history-all" -> { f -> historyStarted && !f.historyLoading }
        // The switch itself already shows the new value, before Hermes' PUT and refresh.
        "settings-toggle" -> { f -> toggleOn != null && f.toolOn == toggleOn }
        "settings-page" -> { f -> f.tab == "More" && f.morePage == target }
        // Every picked chip is usable, each as soon as its own local read and adoption finished.
        "attach" -> { f -> attachNames.isNotEmpty() && attachNames.all { it in f.readyNames } }
        // The destination profile's saved chat and saved draft are on screen, before its confirmation returns.
        "profile-switch" -> { f -> f.profile == target && f.rows > 0 && !f.composerEmpty }
        // A start that already shows the saved screens and draft, and reads connected from the saved sign-in.
        "cold-start" -> { f -> f.authenticated && f.connected && f.session.isNotBlank() && f.rows > 0 && !f.composerEmpty }
        // The words left the composer: the phone's own send takes them synchronously, which is what "sent at the tap" means.
        "send" -> { f -> f.composerEmpty || f.awaiting }
        // The row already shows the name the tap gave it, before Hermes answered.
        "rename" -> { f -> f.targetTitle == lastTapTitle }
        // The row already left the list (archive or delete).
        "archive", "delete" -> { f -> f.targetTitle.isBlank() }
        // The chosen approval answer is already the card's state.
        "approval" -> { f -> f.answering == lastTapTitle }
        // The call's screen is the Beacon tab; the call itself connects behind it (perf-g, finding 25).
        "call-tap" -> { f -> f.tab == "Beacon" }
        else -> { _ -> false }
    }

    /** A listed chat that holds messages and is not the one on screen: the tap probes need a transcript to paint. */
    private fun listedChatWithMessages(vm: BeaconViewModel): String? {
        fun usable(row: JSONObject) = row.optInt("message_count") > 0 &&
            row.string("session_id", row.string("id")).let { it.isNotBlank() && it != vm.chat.value.sessionId }
        val row = vm.ui.value.sessions.firstOrNull(::usable) ?: return null
        return row.string("session_id", row.string("id")).takeIf { it.isNotBlank() }
    }

    private fun tap(vm: BeaconViewModel, action: String, target: String, picks: List<AttachPick> = emptyList()) {
        when (action) {
            "new-chat" -> vm.newChat()
            "switch-chat" -> openDirect(vm, target)
            "first-open" -> openDirect(vm, target)
            "beacon-open" -> vm.tab("Beacon")
            "model-picker" -> vm.openCatalog("Model & provider")
            "model-pick" -> vm.pickModel(target, vm.chat.value.raw.string("model_provider"))
            "reasoning-sheet" -> vm.openCatalog("Reasoning")
            "drawer" -> vm.toggleSessions(true)
            "history" -> { vm.toggleSessions(true); vm.refreshSessions() }
            "history-open" -> vm.toggleSessions(true)
            "history-all" -> { vm.refreshSessions(allProfiles = true); historyStarted = vm.ui.value.historyLoading }
            "settings-toggle" -> {
                val record = vm.data.value["native-tools"] ?: error("Tools are not loaded")
                val row = record.rows("items").firstOrNull { it.string("name") == target } ?: error("No tool $target")
                val on = !row.optBoolean("enabled")
                toggleOn = on
                vm.setToolEnabled(false, target, on, profile = requireNotNull(vm.client).scope.profile)
            }
            "settings-page" -> vm.more(target)
            "kanban" -> vm.tab("Kanban")
            "profile-switch" -> vm.chooseProfile(target)
            "attach" -> {
                val request = vm.attachmentPickerRequest()
                tapClient = vm.client
                tapAdmission = vm.client?.capturedSignInAdmission()
                picks.forEach { requireNotNull(vm.uploadPickedAttachment(it.uri, request)) { "The attach action needs a live picker request" } }
                // Recorded here: the picked chips are published by the tap itself (the base waited for the first provider read and the upload lock).
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("perf_attach", "chips_at_tap=${vm.attachmentPreparation.value.size} picked=${picks.size}")
                })
            }
            "warm-open", "resume-tap" -> openDirect(vm, target)
            "call-tap" -> vm.callBeacon()
            "send" -> { vm.composer(TextFieldValue("$PERF_PREFIX${System.nanoTime()}")); vm.send() }
            "rename" -> { lastTapTitle = "${PERF_PREFIX}renamed-${System.nanoTime()}"; vm.conversationAction(target, "/api/session/rename", JSONObject().put("title", lastTapTitle), "Renamed") }
            "archive" -> { vm.conversationAction(target, "/api/session/archive", JSONObject().put("archived", true), "Archived"); forgetSeededRow(vm, target) }
            "delete" -> { vm.conversationAction(target, "/api/session/delete", done = "Deleted"); forgetSeededRow(vm, target) }
            "approval" -> {
                val chat = vm.chat.value
                val scope = requireNotNull(vm.authenticatedScope())
                val id = "perf-approval-${System.nanoTime()}"
                val prompt = JSONObject().put("approval_id", id).put("id", id).put("session_id", chat.sessionId)
                    .put("scope_key", scope.key).put("description", "Synthetic perf approval")
                    .put("choices", JSONArray().put("Allow once").put("Deny"))
                chatFlow(vm).value = chat.copy(approval = prompt)
                lastTapTitle = "Allow once"
                vm.approval("Allow once", prompt, scope)
            }
            else -> error("Unknown perfAction $action")
        }
    }

    /** Three 3 MiB files in the app's shareable cache: big enough for the staging windows to span drawn frames. */
    private fun attachFiles(index: Int): List<AttachPick> {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val directory = File(app.cacheDir, "exports").apply { mkdirs() }
        val stamp = System.nanoTime()
        return (1..3).map { number ->
            val name = "perf-c-attach-$index-$number-$stamp.txt"
            val file = File(directory, name)
            file.outputStream().use { out ->
                val block = ByteArray(64 * 1024)
                repeat(3 * 1024 * 1024 / block.size) { out.write(block) }
            }
            AttachPick(FileProvider.getUriForFile(app, app.packageName + ".files", file), name, file)
        }
    }

    private var lastTapTitle = ""

    @Suppress("UNCHECKED_CAST")
    private fun chatFlow(vm: BeaconViewModel) =
        BeaconViewModel::class.java.getDeclaredField("_chat").apply { isAccessible = true }.get(vm)
            as kotlinx.coroutines.flow.MutableStateFlow<ChatState>

    private fun open(vm: BeaconViewModel, id: String) {
        vm.ui.value.sessions.firstOrNull { it.string("session_id", it.string("id")) == id }?.let(vm::openConversation)
    }

    private fun openDirect(vm: BeaconViewModel, id: String) {
        vm.openConversation(json("session_id" to id, "title" to "$PERF_PREFIX$id"))
    }

    /** The destination's saved screen: the demo chats are empty, and the measured open must paint these rows at the tap. */
    private suspend fun seedSavedChat(vm: BeaconViewModel, id: String) {
        val owner = requireNotNull(vm.client).scope
        val scope = owner.session(id)
        val messages = JSONArray()
            .put(JSONObject().put("role", "user").put("row_id", 101).put("text", "Saved question"))
            .put(JSONObject().put("role", "assistant").put("row_id", 102).put("text", "Saved answer"))
        app.cache.write(scope, "session", JSONObject().put("session_id", id).put("profile", scope.profile)
            .put("title", "$PERF_PREFIX-saved").put("messages", messages).toString())
    }

    private fun rowTitle(vm: BeaconViewModel, id: String) =
        vm.ui.value.sessions.firstOrNull { it.string("session_id", it.string("id")) == id }?.string("title").orEmpty()

    /** Best effort: let the screen's own reads finish so the tap starts from a drawn, quiet list. */
    private fun settle(vm: BeaconViewModel) {
        runCatching { rule.waitUntil(20_000) { !vm.ui.value.historyLoading && !vm.ui.value.newChatOpening } }
        Thread.sleep(500)
    }

    /** One disposable synthetic chat per sample; a title with [PERF_PREFIX] is what cleanup finds. */
    private suspend fun ensureChat(vm: BeaconViewModel, index: Int): String {
        val c = requireNotNull(vm.client?.detached())
        return try {
            withContext(Dispatchers.Default) {
                val key = "$PERF_PREFIX${System.nanoTime()}-$index"
                c.post("/api/session/new", JSONObject().put("title", key).put("request_id", key))
                    .let { (it.optJSONObject("session") ?: it).getString("session_id") }
            }
        } finally { c.closeNative() }
    }

    /** One synthetic Kanban task on the demo's current board, so the saved board has a card to paint. */
    private suspend fun ensureKanbanTask(vm: BeaconViewModel): PerfBoard {
        val c = requireNotNull(vm.client?.detached())
        return try {
            var attempt = 0
            var found: PerfBoard? = null
            while (found == null) {
                try {
                    val repo = NativeBoards(c)
                    val (boards, current) = repo.choices()
                    val board = current.takeIf { slug -> boards.any { it.slug == slug } } ?: boards.firstOrNull()?.slug
                        ?: error("The demo has no Kanban board")
                    val title = "$PERF_KANBAN_PREFIX${System.nanoTime()}"
                    val (task, _) = repo.create(board, boardTaskFields(title, "", ""), UUID.randomUUID().toString())
                    found = PerfBoard(board, task.id, title)
                } catch (e: Exception) {
                    if (e is CancellationException || ++attempt >= 4) throw e
                    withContext(Dispatchers.Default) { Thread.sleep(2_000) }
                }
            }
            requireNotNull(found)
        } finally { c.closeNative() }
    }

    /** The saved board's document, in the same shape NativeBoards.read keeps. */
    private fun seedKanban(vm: BeaconViewModel, perf: PerfBoard) {
        val row = JSONObject().put("id", perf.taskId).put("title", perf.title).put("body", "")
            .put("status", "todo").put("assignee", "").put("priority", 0)
        val columns = JSONArray(boardStatuses.keys.map { status ->
            JSONObject().put("name", status).put("tasks", JSONArray(if (status == "todo") listOf(row) else emptyList<JSONObject>()))
        })
        vm.storeData(KANBAN_BOARDS_KEY, JSONObject().put("boards", JSONArray().put(
            JSONObject().put("slug", perf.board).put("name", "Personal"))).put("current", perf.board))
        vm.storeData(kanbanBoardKey(perf.board), JSONObject().put("columns", columns))
    }

    /** Deletes only tasks this harness made, then says how many went. */
    private suspend fun deleteOnlyOurKanban(vm: BeaconViewModel, perf: PerfBoard) {
        val c = vm.client?.detached() ?: return
        var deleted = 0
        try {
            withContext(Dispatchers.Default) {
                val repo = NativeBoards(c)
                repo.read(perf.board).filter { it.title.startsWith(PERF_KANBAN_PREFIX) }.forEach { task ->
                    if (runCatching { repo.delete(perf.board, task.id) }.isSuccess) deleted++
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
        } finally { c.closeNative() }
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("perf_kanban_cleanup", "deleted=$deleted") })
    }

    /** A saved transcript for [id] in the phone's cache: the demo profiles have no chats to restore, and the seeded rows are deleted below. */
    private suspend fun seedSavedChat(owner: Scope, id: String) {
        val scope = owner.session(id)
        val messages = JSONArray()
            .put(JSONObject().put("role", "user").put("row_id", "$PERF_PREFIX$id-1").put("text", "Saved question"))
            .put(JSONObject().put("role", "assistant").put("row_id", "$PERF_PREFIX$id-2").put("text", "Saved answer"))
        app.cache.write(scope, "session", JSONObject().put("session_id", id).put("title", "$PERF_PREFIX-saved")
            .put("messages", messages).toString())
        app.cache.checkpointBoxes(listOf(scope to Draft(text = "$PERF_PREFIX-draft")))
        app.cache.write(owner, "selected-session", id, protected = true)
        val bytes = app.cache.read(scope, "session")?.length ?: 0
        InstrumentationRegistry.getInstrumentation().sendStatus(2,
            Bundle().apply { putString("perf_seed", "profile=${owner.profile} id=$id bytes=$bytes") })
    }

    private suspend fun clearSeededChats(vm: BeaconViewModel) {
        val scope = vm.client?.scope ?: return
        for ((profile, chat) in seededChats) runCatching {
            val owner = scope.copy(profile = profile, session = "")
            app.cache.delete(owner.session(chat), "session")
            app.cache.delete(owner.session(chat), "draft")
            if (app.cache.read(owner, "selected-session") == chat) app.cache.delete(owner, "selected-session")
        }
        seededChats.clear()
    }

    /** Deletes the tracked synthetic chats by id: they are empty, so the app's list (which hides them) cannot find them. */
    private suspend fun deleteChats(vm: BeaconViewModel, ids: List<String>) {
        val c = vm.client?.detached() ?: return
        var deleted = 0
        try {
            withContext(Dispatchers.Default) {
                for (id in ids.distinct()) {
                    if (runCatching { c.post("/api/session/delete", JSONObject().put("session_id", id)) }.isSuccess) deleted++
                }
            }
        } finally { c.closeNative() }
        InstrumentationRegistry.getInstrumentation().sendStatus(2,
            Bundle().apply { putString("perf_delete", "deleted=$deleted of ${ids.distinct().size}") })
    }

    /** Deletes every chat this prefix made and nothing else, then says how many went. */
    private suspend fun deleteOnlyOurs(vm: BeaconViewModel) {
        val c = vm.client?.detached() ?: return
        var deleted = 0
        try {
            withContext(Dispatchers.Default) {
                c.get("/api/sessions", mapOf("profile" to c.scope.profile)).rows("sessions")
                    .filter { it.string("title").startsWith(PERF_PREFIX) }
                    .map { it.string("session_id", it.string("id")) }.distinct()
                    .forEach { id -> if (runCatching { c.post("/api/session/delete", JSONObject().put("session_id", id)) }.isSuccess) deleted++ }
            }
        } finally { c.closeNative() }
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("perf_cleanup", "deleted=$deleted") })
    }

    @Suppress("UNCHECKED_CAST")
    private fun seededRows(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("confirmedSessions")
        .apply { isAccessible = true }.get(vm) as MutableMap<String, JSONObject>
    private fun seededKey(vm: BeaconViewModel, id: String) = "${vm.client?.scope?.copy(session = "")?.key}:$id"
    private fun forgetSeededRow(vm: BeaconViewModel, id: String) { seededRows(vm).remove(seededKey(vm, id)) }

    /** A demo shell has no list row until its first message; the measurement row stands for the real created chat. */
    @Suppress("UNCHECKED_CAST")
    private fun seedRow(vm: BeaconViewModel, id: String) {
        // The measured list is the ordinary chat list, never the archived view the drawer may have been left on.
        BeaconViewModel::class.java.getDeclaredField("sessionIndexArchived").apply { isAccessible = true }.setBoolean(vm, false)
        val ui = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(vm)
            as kotlinx.coroutines.flow.MutableStateFlow<AppState>
        val state = ui.value
        if (state.sessions.any { it.string("session_id", it.string("id")) == id }) return
        val profile = vm.client?.scope?.profile ?: state.profile
        val row = json("session_id" to id, "profile" to profile, "title" to "${PERF_PREFIX}$id", "message_count" to 1)
        ui.value = state.copy(sessions = listOf(row) + state.sessions)
        // The app lists a chat it made itself until the server's list catches up; this row stands for that same confirmed chat.
        seededRows(vm)[seededKey(vm, id)] = row
    }

}
