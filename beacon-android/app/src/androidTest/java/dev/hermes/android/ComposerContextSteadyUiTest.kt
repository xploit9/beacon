package dev.hermes.android

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.runtime.SideEffect
import androidx.compose.material3.ProgressIndicatorDefaults
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.data.CHAT_APPROVAL_PATH
import dev.hermes.android.data.screenRequest
import dev.hermes.android.ui.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * context-129 (owner, 29 Nov: "the context window that is supposed to be in the chatbox doesn't show, bugs out and loads"). The composer's ring reads Hermes'
 * own usage record through the real `load`, against the synthetic native fixture answering in Hermes' own shapes (gateway/session_usage.py `usage_stats`/`_context`,
 * gateway/session_tui_reads.py `_stored_breakdown`). Every case samples each drawn frame, so a ring that blanks and comes back fails. Synthetic data only.
 */
class ComposerContextSteadyUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "context-129").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val fontScale: Float) {
        Dark("dark", true, false, 1f), Light("light", false, false, 1f), ArabicDark("ar-dark", true, true, 1f), LargeLight("large-light", false, false, 1.3f),
        ArabicLarge("ar-large", true, true, 1.3f)
    }
    private val look = mutableStateOf(Look.Dark)
    private val shown = mutableStateOf(false)
    /** The unfolded phone's width (about 685 dp on the test phone). */
    private val unfolded = mutableStateOf(false)

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<T>
    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }
    private fun say(line: String) {
        println("CONTEXT_129 $line")
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("context129", line) })
    }

    private fun key(vm: BeaconViewModel, chat: String) = "native-usage:${vm.ui.value.profile}:$chat"
    private fun request(chat: String) = screenRequest("/api/session/usage", mapOf("session_id" to chat))
    private suspend fun forgetChats(vm: BeaconViewModel, scope: Scope) {
        for (chat in listOf("chat-a", "chat-b")) {
            vm.screens.remove(scope, key(vm, chat), request(chat))
            vm.screens.remove(scope, "picker:approvals", screenRequest(CHAT_APPROVAL_PATH, mapOf("session_id" to chat)))
            val prefix = JSONArray(listOf(chat)).toString().removeSuffix("]") + ","
            for (path in listOf("/api/reasoning&", "/api/mobile/beacon/reasoning&")) for (i in 0 until 20)
                vm.screens.remove(scope, "picker:reasoning", (vm.screens.newest(scope, "picker:reasoning", path + prefix) ?: break).request)
        }
        vm.screens.flush(scope)
    }

    /** The record the app keeps after a read of a chat whose agent is loaded: Hermes' session.stats with its context_breakdown folded in (NativeOperations). */
    private fun reading(used: Long, window: Long, compressions: Int = 0) = json(
        "input_tokens" to 24_000, "output_tokens" to 3_000, "prompt_tokens" to 24_000, "completion_tokens" to 3_000, "total_tokens" to 27_000, "api_calls" to 3,
        "last_prompt_tokens" to used, "context_tokens" to used, "context_length" to window, "context_used" to used, "context_max" to window,
        "context_percent" to Math.round(used * 100.0 / window).toInt(), "context_source" to "provider_usage", "context_estimated" to false,
        "compression_count" to compressions, "model" to "synthetic-model")
    /** Hermes' session.stats for a chat whose agent is loaded. */
    private fun loadedStats(used: Long, window: Long) = json(
        "input_tokens" to 24_000, "output_tokens" to 3_000, "cache_read_tokens" to 0, "cache_write_tokens" to 0, "prompt_tokens" to 24_000, "completion_tokens" to 3_000,
        "total_tokens" to 27_000, "reasoning_tokens" to 0, "api_calls" to 3, "last_prompt_tokens" to used, "context_tokens" to used, "context_length" to window,
        "config_context_length" to JSONObject.NULL, "context_source" to "provider_usage", "compression_count" to 0, "last_turn_tokens" to 0, "active_subagents" to 0,
        "model" to "synthetic-model", "provider" to "fixture")
    private fun loadedBreakdown(used: Long, window: Long) = json("categories" to JSONArray().put(json("id" to "conversation", "label" to "Conversation", "tokens" to used,
        "color" to "var(--context-usage-conversation)")), "estimated_total" to used, "context_max" to window, "context_used" to used,
        "context_percent" to Math.round(used * 100.0 / window).toInt(), "context_estimated" to false, "context_source" to "provider_usage", "model" to "synthetic-model")
    /** The same reads with no agent loaded (not run since Hermes started, or reaped): zeros, no window, and the breakdown's 0/0/0 beside its frozen prompt. */
    private fun agentlessStats(compressions: Int = 0) = json(
        "input_tokens" to 0, "output_tokens" to 0, "cache_read_tokens" to 0, "cache_write_tokens" to 0, "prompt_tokens" to 0, "completion_tokens" to 0,
        "total_tokens" to 0, "reasoning_tokens" to 0, "api_calls" to 0, "last_prompt_tokens" to 0, "context_tokens" to 0, "context_length" to JSONObject.NULL,
        "config_context_length" to JSONObject.NULL, "context_source" to JSONObject.NULL, "compression_count" to compressions, "last_turn_tokens" to 0,
        "active_subagents" to 0, "model" to "", "provider" to "")
    private fun agentlessBreakdown() = json("categories" to JSONArray().put(json("id" to "system_prompt", "label" to "System prompt", "tokens" to 9_000,
        "color" to "var(--context-usage-system)")), "estimated_total" to 9_000, "context_max" to 0, "context_percent" to 0, "context_used" to 0,
        "context_estimated" to false, "context_source" to "provider_usage", "model" to "")

    private fun sentence(percent: Int, used: String, window: String) = "Context $percent% used, $used of $window tokens"

    /** [canonical]: Hermes' session authority, which the phone has through the plugin's socket to the running gateway (as the owner's and the demo's).
     *  Without it (Hermes' stock socket: an older plugin, or a gateway the plugin cannot reach) the ring never resumes a chat to read it (context-129
     *  part 4, A2). The fixture has no canonical compress, so those cases run on the plain gateway. */
    private fun withFixture(canonical: Boolean = true, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        runBlocking { app.readTranslations("ar") }
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        val store = ViewModelStore()
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = canonical }
        runBlocking {
            app.auth.persist(fixture.client.auth)
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
        }
        lateinit var vm: BeaconViewModel
        val account = fixture.scope.copy(profile = "", session = "")
        var screensRow: String? = null
        var screensTaken = false
        try {
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, profile = fixture.scope.profile, authenticated = true,
                    owner = fixture.scope.owner, connected = true, restoringSession = false, bootstrap = json("voice" to json("available" to false)),
                    sessions = fixture.sessions.keys.sorted().map(fixture::snapshot))
                val snapshot = fixture.snapshot("chat-a").apply { if (canonical) { remove("runtime_session_id"); put("model_provider", string("provider")) } }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
            }
            // Hermes keeps a chat's token totals on its stored row (agent/turn_usage.py), which the app reads when the live counters are empty.
            for (chat in listOf("chat-a", "chat-b")) fixture.sessions.getValue(chat).getJSONObject("info").put("input_tokens", 24_000).put("output_tokens", 3_000)
            // The saved row is on disk and shared by every fixture class: each case starts with no saved ring, reasoning or approval of chat-a/chat-b,
            // and the row goes back as it was after (the switch case saves Low/High and "Don't ask" there).
            runBlocking { vm.screens.open(fixture.scope); forgetChats(vm, fixture.scope) }
            screensRow = runBlocking { app.cache.read(account, "screens") }
            screensTaken = true
            compose.runOnIdle { flow<Map<String, JSONObject>>(vm, "_data").update { it - key(vm, "chat-a") - key(vm, "chat-b") } }
            compose.setContent {
                val current = look.value
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density * if (unfolded.value) .6f else 1f, current.fontScale),
                    LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    NativeLocalization(if (current.arabic) "ar" else "en") { BeaconTheme(dark = current.dark) {
                        CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) {
                            val ringColor = ProgressIndicatorDefaults.linearColor
                            SideEffect { accent = ringColor }
                            Surface(Modifier.fillMaxSize()) { Box(Modifier.fillMaxSize().statusBarsPadding()) { if (shown.value) ChatScreen(vm) } }
                        }
                    } }
                }
            }
            block(vm, fixture)
        } finally {
            fixture.releaseHistoryList.countDown()
            fixture.releaseReasoningOptions.countDown()
            fixture.releaseCreateAcknowledgement()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking {
                // Every fixture class opens chat-a: a kept ring, reasoning or approval would show there first. A flush running as the view model closed lands late, so check once more.
                if (screensTaken) repeat(2) {
                    if (app.cache.read(account, "screens") != screensRow) { val row = screensRow; if (row == null) app.cache.delete(account, "screens") else app.cache.write(account, "screens", row) }
                    delay(1_500)
                }
                app.preferences.edit { prior[originKey]?.let { value -> it[originKey] = value } ?: it.remove(originKey) }
                app.auth.remove(fixture.scope.origin)
            }
        }
    }

    /** What the phone keeps for a chat whose ring was read before: the saved answer, and its copy in memory as the start-up hydration puts it. */
    private fun saved(vm: BeaconViewModel, fixture: NativeExperienceFixture, chat: String, record: JSONObject) {
        vm.screens.set(fixture.scope, key(vm, chat), record, request(chat))
        compose.runOnIdle { vm.storeData(key(vm, chat), record.copy().put("_stale", true)) }
    }

    private fun pause(ms: Long) { val start = SystemClock.elapsedRealtime(); compose.waitUntil(ms + 5_000) { SystemClock.elapsedRealtime() - start >= ms } }

    /** Each drawn frame that shows the composer: its ring (the spoken sentence, or null when it has none), the approval shield's
     *  description (with "disabled" when it cannot be tapped) and what the model chip says (model, then reasoning: beside a long name the level's word is not drawn). */
    private class Frame(val ms: Long, val ring: String?, val shield: String = "", val chip: List<String> = emptyList(),
        val title: String = "", val skeleton: Boolean = false, val atEnd: Boolean? = null, val firstRow: Int = -1, val tail: String = "")
    private fun sampleWhile(ms: Long, until: () -> Boolean = { true }, onTestThread: () -> Unit = {}, action: () -> Unit): List<Frame> {
        val view = compose.activity.window.decorView
        val frames = CopyOnWriteArrayList<Frame>()
        val start = SystemClock.elapsedRealtime()
        val listener = ViewTreeObserver.OnDrawListener {
            var ring: String? = null
            var composer = false
            var shield = ""
            var title = ""
            var skeleton = false
            val chip = mutableListOf<String>()
            fun node(n: SemanticsNode) {
                if (!n.layoutInfo.isPlaced) return
                when (n.config.getOrNull(SemanticsProperties.TestTag)) {
                    "composer-context" -> ring = n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
                    "composer-model-effort" -> { composer = true; n.config.getOrNull(SemanticsProperties.ContentDescription)?.forEach { chip += it.split(", ") } }
                    "chat-header-title" -> title = n.children.firstNotNullOfOrNull { it.config.getOrNull(SemanticsProperties.Text)?.joinToString { t -> t.text } }.orEmpty()
                    "chat-skeleton" -> skeleton = true
                    "composer-approvals" -> shield = n.config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty() +
                        if (SemanticsProperties.Disabled in n.config) " (disabled)" else ""
                }
                n.children.forEach(::node)
            }
            fun walk(v: View) {
                if (v is ViewRootForTest) node(v.semanticsOwner.unmergedRootSemanticsNode)
                if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            android.view.inspector.WindowInspector.getGlobalWindowViews().forEach(::walk)
            val list = dev.hermes.android.ui.TranscriptScrollProbe.state
            // The tail as drawn: last visible row of all rows, and the pixels of it still below the viewport. At the end = the last row's bottom within 2 px
            // of the viewport's end (a sub-pixel remainder rounds to 1 px and leaves canScrollForward true).
            val layout = list?.layoutInfo
            val last = layout?.visibleItemsInfo?.lastOrNull()
            val gap = last?.let { it.offset + it.size - (layout.viewportEndOffset - layout.afterContentPadding) }
            val tail = if (last == null || gap == null) "" else "${last.index}/${layout.totalItemsCount}+$gap"
            val atEnd = list?.let { last != null && gap != null && last.index == layout.totalItemsCount - 1 && gap <= 2 }
            if (composer) frames += Frame(SystemClock.elapsedRealtime() - start, ring, shield, chip.toList(), title, skeleton, atEnd, list?.firstVisibleItemIndex ?: -1, tail)
            view.postInvalidateOnAnimation()
        }
        try {
            compose.runOnIdle { view.viewTreeObserver.addOnDrawListener(listener); view.invalidate(); action() }
            onTestThread()
            // waitUntil drives the test's frame clock, so compositions and the composer's own reads run as they do in the app (a sleep would freeze them).
            runCatching { compose.waitUntil(20_000) { until() } }.onFailure { say("sample: condition not met in 20 s") }
            val settled = SystemClock.elapsedRealtime()
            compose.waitUntil(ms + 5_000) { SystemClock.elapsedRealtime() - settled >= ms }
        } finally { compose.runOnUiThread { view.viewTreeObserver.removeOnDrawListener(listener) } }
        return frames.toList()
    }
    /** A resume made to read the ring: session.resume, then the ring's own usage call on that socket (as the base read did). Other reads may resume a chat whose
     *  saved copy still names a runtime (the plain-gateway fixture keeps one), so only this pair is the ring's. */
    private fun ringResumes(frames: List<JSONObject>) = frames.zipWithNext().count { (one, next) ->
        one.string("method") == "session.resume" && next.string("method") in setOf("session.usage", "session.stats", "session.context_breakdown") }
    private fun usageReads(fixture: NativeExperienceFixture, chat: String) = fixture.requests.count {
        it.string("method") in setOf("session.usage", "session.stats") && it.optJSONObject("params")?.string("session_id")?.let { id -> id == chat || id == "runtime-$chat" } == true
    }
    private fun settled(vm: BeaconViewModel, fixture: NativeExperienceFixture, chat: String, reads: Int) =
        usageReads(fixture, chat) > reads && key(vm, chat) !in vm.refreshing.value
    private fun report(case: String, frames: List<Frame>, expected: String) {
        val first = frames.indexOfFirst { it.ring == expected }
        val after = if (first < 0) emptyList() else frames.drop(first)
        val blank = after.count { it.ring == null }
        say("case=$case frames=${frames.size} firstRingMs=${frames.getOrNull(first)?.ms ?: -1} blankAfterFirst=$blank " +
            "lastBlankMs=${after.lastOrNull { it.ring == null }?.ms ?: -1} last='${frames.lastOrNull()?.ring}' distinct=${frames.map { it.ring }.distinct()}")
        assertTrue("$case: the composer was never drawn", frames.isNotEmpty())
    }
    private fun capture(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
        File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }
    private fun captureEveryLook(name: String) {
        // Screenshots lag a look change by a frame or two: let the window settle before each one.
        for (next in Look.entries) { look.value = next; compose.waitForIdle(); pause(700); capture("$name-${next.key}") }
        look.value = Look.Dark; compose.waitForIdle()
    }
    /** A short screen recording (shell's own folder, pulled after the run), only when asked: --arg context129Record=1. */
    private fun <T> recording(name: String, block: () -> T): T {
        if (InstrumentationRegistry.getArguments().getString("context129Record") != "1") return block()
        val path = "/data/local/tmp/context-129-$name.mp4"
        val recorder = Thread { runCatching { shell("screenrecord --bit-rate 4000000 --time-limit 30 $path") } }.apply { isDaemon = true; start() }
        pause(800)
        try { return block() } finally {
            pause(800)
            shell("pkill -2 screenrecord")
            recorder.join(5_000)
            say("recording=$path")
        }
    }

    /** The owner's case: an idle chat whose agent Hermes no longer holds (since a restart, or reaped) answers with no window. The ring the phone knew stays, in every frame. */
    @Test fun anIdleChatKeepsItsLastReadingWhenHermesHasNoAgentLoaded() = withFixture { vm, fixture ->
        saved(vm, fixture, "chat-a", reading(384_000, 1_000_000))
        fixture.usageAnswers["chat-a"] = agentlessStats()
        fixture.breakdownAnswers["chat-a"] = agentlessBreakdown()
        val expected = sentence(38, "384K", "1M")
        val frames = sampleWhile(1_500, until = { settled(vm, fixture, "chat-a", 0) }) { shown.value = true }
        report("idle-agentless", frames, expected)
        say("record=${vm.data.value[key(vm, "chat-a")]?.let { r -> listOf("context_used", "context_tokens", "context_length", "context_max", "context_percent").associateWith { r.opt(it) } }}")
        captureEveryLook("idle-agentless")
        assertTrue("the first frame already shows the known ring: ${frames.take(3).map { it.ring }}", frames.firstOrNull()?.ring == expected)
        assertEquals("frames without the known ring", emptyList<Long>(), frames.filter { it.ring != expected }.map { it.ms })
    }

    /** Switching between two chats Hermes holds no agent for: each chat's own ring, in every frame, before and after its read lands. */
    @Test fun switchingChatsShowsEachChatsReadingInEveryFrame() = withFixture { vm, fixture ->
        saved(vm, fixture, "chat-a", reading(384_000, 1_000_000))
        saved(vm, fixture, "chat-b", reading(120_000, 1_000_000))
        for (chat in listOf("chat-a", "chat-b")) { fixture.usageAnswers[chat] = agentlessStats(); fixture.breakdownAnswers[chat] = agentlessBreakdown() }
        val a = sentence(38, "384K", "1M"); val b = sentence(12, "120K", "1M")
        compose.runOnIdle { shown.value = true }
        AwaitDiagnostics.await(compose, { "reads=${usageReads(fixture, "chat-a")}" }) { settled(vm, fixture, "chat-a", 0) }
        recording("switch") {
            val readsB = usageReads(fixture, "chat-b")
            val toB = sampleWhile(1_500, until = { settled(vm, fixture, "chat-b", readsB) && vm.chat.value.sessionId == "chat-b" }) { vm.selectSession("chat-b") }
            report("switch-to-b", toB, b)
            val readsA = usageReads(fixture, "chat-a")
            val toA = sampleWhile(1_500, until = { settled(vm, fixture, "chat-a", readsA) && vm.chat.value.sessionId == "chat-a" }) { vm.selectSession("chat-a") }
            report("switch-to-a", toA, a)
            assertEquals("frames switching to chat-b with no ring", emptyList<Long>(), toB.filter { it.ring == null }.map { it.ms })
            assertEquals("chat-b ends on its own ring", b, toB.last().ring)
            assertEquals("frames switching back to chat-a with no ring", emptyList<Long>(), toA.filter { it.ring == null }.map { it.ms })
            assertEquals("chat-a ends on its own ring", a, toA.last().ring)
        }
    }

    /** A reply finishing: the ring keeps its value through the turn and moves to Hermes' new figure in place, with no blank frame between. */
    @Test fun aReplyFinishingUpdatesTheRingInPlace() = withFixture { vm, fixture ->
        fixture.usageAnswers["chat-a"] = loadedStats(384_000, 1_000_000)
        fixture.breakdownAnswers["chat-a"] = loadedBreakdown(384_000, 1_000_000)
        compose.runOnIdle { shown.value = true }
        AwaitDiagnostics.await(compose, { "reads=${usageReads(fixture, "chat-a")}" }) { settled(vm, fixture, "chat-a", 0) && vm.data.value[key(vm, "chat-a")]?.has("context_used") == true }
        val before = sentence(38, "384K", "1M"); val after = sentence(45, "450K", "1M")
        recording("reply") {
            val turn = sampleWhile(600) { flow<ChatState>(vm, "_chat").update { it.copy(streamId = "runtime-chat-a") } }
            fixture.usageAnswers["chat-a"] = loadedStats(450_000, 1_000_000)
            fixture.breakdownAnswers["chat-a"] = loadedBreakdown(450_000, 1_000_000)
            val reads = usageReads(fixture, "chat-a")
            val ended = SystemClock.elapsedRealtime()
            val end = sampleWhile(1_000, until = { settled(vm, fixture, "chat-a", reads) }) { flow<ChatState>(vm, "_chat").update { it.copy(streamId = "") } }
            report("turn-running", turn, before)
            report("reply-finished", end, after)
            say("replyToRingMs=${end.firstOrNull { it.ring == after }?.ms ?: -1} settleMs=${SystemClock.elapsedRealtime() - ended}")
            assertTrue("the running turn keeps the known ring: ${turn.map { it.ring }.distinct()}", turn.all { it.ring == before })
            assertEquals("frames after the reply with no ring", emptyList<Long>(), end.filter { it.ring == null }.map { it.ms })
            assertEquals(after, end.last().ring)
        }
    }

    /** A compress changes what the chat holds; Hermes reads nothing until its next turn, so the old share is no longer shown (and not brought back by a read). */
    @Test fun compressingAChatDropsItsReadingUntilHermesReadsAgain() = withFixture(canonical = false) { vm, fixture ->
        // Part 4 (A2): without session authority the open reads nothing from Hermes, so the ring starts from the reading the phone saved.
        saved(vm, fixture, "chat-a", reading(820_000, 1_000_000))
        compose.runOnIdle { shown.value = true }
        AwaitDiagnostics.await(compose, { "ring=${vm.data.value[key(vm, "chat-a")]}" }) { vm.data.value[key(vm, "chat-a")]?.has("context_used") == true && key(vm, "chat-a") !in vm.refreshing.value }
        // Hermes evicts the agent at the compress boundary and counts one more compaction (gateway/session_mutations.py, session_usage.note_compression).
        fixture.usageAnswers["chat-a"] = agentlessStats(compressions = 1)
        fixture.breakdownAnswers["chat-a"] = agentlessBreakdown()
        runBlocking { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.action("/api/session/compress", json("session_id" to "chat-a", "focus_topic" to ""), refresh = false, successNotice = "") }.join() }
        compose.waitForIdle()
        say("afterCompress record=${vm.data.value[key(vm, "chat-a")]?.optInt("context_percent", -1)} saved=${vm.screens.exact(fixture.scope, key(vm, "chat-a"), request("chat-a")) != null}")
        assertNull("the pre-compress share is not shown", compose.onAllNodes(androidx.compose.ui.test.hasTestTag("composer-context")).fetchSemanticsNodes().firstOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription))
        compose.runOnIdle { vm.load(key(vm, "chat-a"), "/api/session/usage", mapOf("session_id" to "chat-a"), quiet = true) }
        pause(300)
        AwaitDiagnostics.await(compose, { "refreshing=${vm.refreshing.value}" }) { key(vm, "chat-a") !in vm.refreshing.value }
        compose.waitForIdle()
        compose.onAllNodes(androidx.compose.ui.test.hasTestTag("composer-context")).fetchSemanticsNodes().let { assertTrue("a read with no agent does not bring the old share back", it.isEmpty()) }
    }

    /** Controls (green on the base too): a refused read keeps the ring; a chat never read shows nothing; a loaded agent's figure replaces the saved one in place. */
    @Test fun aRefusedReadKeepsTheRing() = withFixture { vm, fixture ->
        saved(vm, fixture, "chat-a", reading(384_000, 1_000_000))
        fixture.usageRefusal = 4007 to "session not found"
        val expected = sentence(38, "384K", "1M")
        val frames = sampleWhile(1_500, until = { vm.data.value[key(vm, "chat-a")]?.has("_error") == true && key(vm, "chat-a") !in vm.refreshing.value }) { shown.value = true }
        report("refused-read", frames, expected)
        assertEquals("frames without the known ring", emptyList<Long>(), frames.filter { it.ring != expected }.map { it.ms })
    }

    @Test fun aChatNeverReadShowsNothing() = withFixture { vm, fixture ->
        fixture.usageAnswers["chat-a"] = agentlessStats()
        fixture.breakdownAnswers["chat-a"] = agentlessBreakdown()
        val frames = sampleWhile(1_000, until = { settled(vm, fixture, "chat-a", 0) }) { shown.value = true }
        report("never-read", frames, "")
        captureEveryLook("never-read")
        assertTrue("a chat with no reading shows no ring: ${frames.mapNotNull { it.ring }.distinct()}", frames.all { it.ring == null })
    }

    /** The ring's arc in the theme's accent, counted in pixels (the arc is drawn in colorScheme.primary). */
    @Volatile private var accent: androidx.compose.ui.graphics.Color? = null
    private fun arcPixels(): Int {
        val bitmap = compose.onNodeWithTag("composer-context-ring", useUnmergedTree = true).captureToImage().asAndroidBitmap()
        val target = requireNotNull(accent)
        var count = 0
        for (x in 0 until bitmap.width) for (y in 0 until bitmap.height) {
            val pixel = bitmap.getPixel(x, y)
            val distance = Math.abs(android.graphics.Color.red(pixel) - (target.red * 255).toInt()) + Math.abs(android.graphics.Color.green(pixel) - (target.green * 255).toInt()) +
                Math.abs(android.graphics.Color.blue(pixel) - (target.blue * 255).toInt())
            if (distance < 60) count++
        }
        return count
    }

    /** Owner's reference (29 Nov): a new figure in the same chat moves the ring in place; motion off, it is there at once; another chat's ring never sweeps from this one's. */
    @Test fun aNewFigureSweepsTheRingInPlaceAndMotionOffSnaps() = withFixture { vm, fixture ->
        fixture.usageAnswers["chat-a"] = loadedStats(100_000, 1_000_000)
        fixture.breakdownAnswers["chat-a"] = loadedBreakdown(100_000, 1_000_000)
        saved(vm, fixture, "chat-b", reading(900_000, 1_000_000))
        val priorScale = shell("settings get global animator_duration_scale")
        try {
            // Motion on for the sweep, whatever a class before this one left.
            shell("settings put global animator_duration_scale 1")
            compose.runOnIdle { shown.value = true }
            AwaitDiagnostics.await(compose, { "reads=${usageReads(fixture, "chat-a")}" }) { settled(vm, fixture, "chat-a", 0) && vm.data.value[key(vm, "chat-a")]?.has("context_used") == true }
            compose.waitForIdle()
            val low = arcPixels()
            compose.mainClock.autoAdvance = false
            compose.runOnUiThread { vm.storeData(key(vm, "chat-a"), reading(900_000, 1_000_000)) }
            compose.mainClock.advanceTimeBy(100)
            val mid = arcPixels()
            compose.mainClock.advanceTimeBy(1_000)
            val high = arcPixels()
            // Another chat: its own ring at once, never a sweep from this chat's figure.
            compose.runOnUiThread { vm.storeData(key(vm, "chat-a"), reading(100_000, 1_000_000)) }
            compose.mainClock.advanceTimeBy(1_000)
            // Only the composer's chat moves (the view model keeps chat-a selected, so chat-b's saved figure is not read again): the ring's own reset is what is checked.
            compose.runOnUiThread { flow<ChatState>(vm, "_chat").update { it.copy(sessionId = "chat-b") } }
            compose.mainClock.advanceTimeByFrame(); compose.mainClock.advanceTimeByFrame()
            val switched = arcPixels()
            compose.mainClock.autoAdvance = true
            shell("settings put global animator_duration_scale 0")
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            compose.runOnUiThread { vm.storeData(key(vm, "chat-b"), reading(100_000, 1_000_000)) }
            compose.mainClock.advanceTimeByFrame(); compose.mainClock.advanceTimeByFrame()
            val snapped = arcPixels()
            compose.mainClock.autoAdvance = true
            say("case=sweep arcPixels low=$low mid@100ms=$mid high=$high switchedTo90=$switched motionOff10=$snapped")
            assertTrue("the arc grows with the figure ($low -> $high)", high > low + 100)
            assertTrue("100 ms in, the arc is on its way ($low < $mid < $high)", mid > low + 30 && mid < high - 30)
            assertTrue("another chat's ring is there at once ($switched vs $high)", Math.abs(switched - high) <= 20)
            assertTrue("motion off: the new figure at once ($snapped vs $low)", Math.abs(snapped - low) <= 20)
        } finally {
            compose.mainClock.autoAdvance = true
            shell(if (priorScale == "null" || priorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $priorScale")
        }
    }

    @Test fun aLoadedAgentsFigureReplacesTheSavedOneInPlace() = withFixture { vm, fixture ->
        saved(vm, fixture, "chat-a", reading(384_000, 1_000_000))
        fixture.usageAnswers["chat-a"] = loadedStats(450_000, 1_000_000)
        fixture.breakdownAnswers["chat-a"] = loadedBreakdown(450_000, 1_000_000)
        val before = sentence(38, "384K", "1M"); val after = sentence(45, "450K", "1M")
        val frames = sampleWhile(1_000, until = { settled(vm, fixture, "chat-a", 0) }) { shown.value = true }
        report("loaded-replaces-saved", frames, after)
        captureEveryLook("loaded")
        assertEquals("frames showing neither the saved nor the new figure", emptyList<Long>(), frames.filter { it.ring != before && it.ring != after }.map { it.ms })
        assertEquals(after, frames.last().ring)
    }

    /** Hermes' session.usage frame during a turn (gateway/session_usage.py usage_frame): session.stats' dict beside its status-bar view. */
    private fun usageFrame(used: Long, window: Long) = loadedStats(used, window).put("usage", json("model" to "synthetic-model", "input" to 24_000, "output" to 3_000,
        "context_used" to used, "context_max" to window, "context_percent" to Math.round(used * 100.0 / window).toInt(), "context_source" to "provider_usage",
        "context_estimated" to false))

    /** Part 2, the owner's screenshots on first use after the update: nothing saved and Hermes holds no agent, so the chat opens with no ring. Its first
     *  turn brings the ring from Hermes' own usage frames on the stream already open, while the turn still runs. */
    @Test fun aFirstTurnShowsTheRingFromHermesUsageFramesWhileItRuns() = withFixture(canonical = false) { vm, fixture ->
        fixture.usageAnswers["chat-a"] = agentlessStats()
        fixture.breakdownAnswers["chat-a"] = agentlessBreakdown()
        val opened = sampleWhile(1_500) { shown.value = true }
        report("first-open-no-reading", opened, "")
        assertTrue("nothing known yet, so no ring: ${opened.mapNotNull { it.ring }.distinct()}", opened.all { it.ring == null })
        // Part 4 (A2): without session authority, opening an idle chat asks Hermes nothing for its ring, and never resumes it to count.
        assertEquals("ring reads of an idle chat", 0, usageReads(fixture, "chat-a"))
        assertEquals("resumes made to read the ring: ${fixture.requests.map { it.string("method") }}", 0, ringResumes(fixture.requests))
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        // Sent from the composer's own state, so no keyboard covers the ring in the captures.
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Begin a synthetic turn")); vm.send() }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
        val reads = usageReads(fixture, "chat-a")
        val expected = sentence(22, "220K", "1M")
        val running = sampleWhile(600, until = { vm.data.value[key(vm, "chat-a")]?.has("context_tokens") == true },
            onTestThread = { fixture.emitNativeEvent("session.usage", usageFrame(220_000, 1_000_000)) }) {}
        report("first-turn-frame", running, expected)
        captureEveryLook("first-turn-running")
        assertTrue("the turn still runs", vm.chat.value.streamId.isNotBlank())
        assertEquals("no read was added for it", reads, usageReads(fixture, "chat-a"))
        assertEquals("the ring shows Hermes' figure while the turn runs", expected, running.last().ring)
    }

    /** Part 2: on a switch, the approval shield and the reasoning level are the chats' own at once (the base showed neither for about half a second). */
    @Test fun switchingChatsShowsEachChatsShieldAndReasoningAtOnce() = withFixture { vm, fixture ->
        fun steady(chat: String) = compose.waitUntil(20_000) {
            vm.chat.value.sessionId == chat && vm.chat.value.projectionReady && "picker:approvals" !in vm.refreshing.value && "picker:reasoning" !in vm.refreshing.value
        }
        // Each chat has its own settings, apart from the profile's (Medium, ask for risky ones), so a frame showing the profile's or nothing is visible.
        fixture.sessionReasoning["chat-a"] = "low"
        fixture.sessionReasoning["chat-b"] = "high"
        fixture.sessions.getValue("chat-b").put("model_config", "{\"yolo_mode\": true}").getJSONObject("info").put("yolo", true)
        // A long thread, like the owner's research chats: the chat's saved transcript takes a while to read back on a switch.
        val rows = fixture.sessions.getValue("chat-b").getJSONArray("messages")
        repeat(400) { i -> rows.put(json("role" to if (i % 2 == 0) "user" else "assistant", "row_id" to 1_000 + i,
            "text" to "Synthetic paragraph $i. " + "A long synthetic research note about example sources and their findings. ".repeat(24))) }
        compose.runOnIdle { shown.value = true }
        steady("chat-a")
        // Each chat was open once in this run, so the phone holds its transcript, approvals and reasoning.
        compose.runOnIdle { vm.selectSession("chat-b") }; steady("chat-b"); pause(1_000)
        compose.runOnIdle { vm.selectSession("chat-a") }; steady("chat-a"); pause(1_000)
        val toB = recording("switch-shield") { sampleWhile(1_500, until = { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }) { vm.selectSession("chat-b") } }
        val first = toB.first(); val last = toB.last()
        say("case=switch-shield-reasoning frames=${toB.size} shields=${toB.map { it.shield }.distinct()} chips=${toB.map { it.chip }.distinct()}")
        assertTrue("the two chats look different: ${first.chip}/${first.shield} vs ${last.chip}/${last.shield}", first.chip != last.chip && first.shield != last.shield)
        assertEquals("frames whose shield is neither chat's own", emptyList<Long>(), toB.filter { it.shield != first.shield && it.shield != last.shield || "disabled" in it.shield }.map { it.ms })
        assertEquals("frames whose model and reasoning are neither chat's own", emptyList<Long>(), toB.filter { it.chip != first.chip && it.chip != last.chip }.map { it.ms })
    }

    /**
     * Row 489: the chat is drawn with its level before the phone has read its model's name, and Hermes' row then names that model while the level read
     * is held back. The chip kept its model and lost the level until that read answered. The level the phone holds stays until then, also when the model
     * was changed on the PC meanwhile: the answer replaces it with Hermes' one, with no empty chip between.
     */
    @Test fun theChipKeepsItsLevelWhenHermesRowNamesTheModel() = withFixture { vm, fixture ->
        fun settled() = compose.waitUntil(20_000) { vm.chat.value.projectionReady && "picker:reasoning" !in vm.refreshing.value }
        fixture.sessionReasoning["chat-a"] = "low"
        compose.runOnIdle { shown.value = true }
        settled()
        compose.runOnIdle {
            val unnamed = vm.chat.value.raw.copy().apply { remove("model"); remove("model_provider") }
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = unnamed, sessionReasoningEffort = "low")
        }
        compose.waitForIdle(); settled(); pause(500)
        // Nothing saved answers for the named model, so only the chat's own level can fill the chip.
        runBlocking { vm.screens.remove(fixture.scope, "picker:reasoning",
            screenRequest("/api/reasoning", mapOf("session_id" to "chat-a", "model" to "synthetic-model", "provider" to "fixture"))) }
        compose.onNodeWithTag("composer-model-effort").assert(androidx.compose.ui.test.hasContentDescription("Low", substring = true))
        // Hermes has another level for the chat by now: its model was changed on the PC.
        fixture.sessionReasoning["chat-a"] = "high"
        fixture.holdNextReasoningRead.set(true)
        try {
            val row = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", optString("provider")); put("profile", fixture.scope.profile) }
            runBlocking(kotlinx.coroutines.Dispatchers.Main) { vm.renderSessionForTest(row, fixture.scope.session("chat-a")) }
            compose.waitUntil(20_000) { fixture.reasoningReadHeld.count == 0L }
            compose.waitForIdle()
            assertEquals("synthetic-model", vm.chat.value.raw.optString("model"))
            compose.onNodeWithTag("composer-model-effort").assert(androidx.compose.ui.test.hasContentDescription("Low", substring = true))
            val answered = sampleWhile(300, until = { vm.chat.value.sessionReasoningEffort == "high" }) { fixture.releaseHeldOnly() }
            assertEquals("chips with neither the old level nor Hermes' one", emptyList<List<String>>(), answered.map { it.chip }.filterNot { "Low" in it || "High" in it })
            compose.onNodeWithTag("composer-model-effort").assert(androidx.compose.ui.test.hasContentDescription("High", substring = true))
        } finally { fixture.releaseHeldOnly() }
    }

    /**
     * Part 4 (P2-11): a chat this phone already holds opens from the drawer whole, as in Telegram: its title and its newest rows in the first frame
     * of the selection, already at the end, with no skeleton and no scroll after. The base showed "New conversation" over the skeleton first.
     */
    @Test fun aCachedChatOpensFromTheDrawerWholeInItsFirstFrame() = withFixture { vm, fixture ->
        fun ready(chat: String) = compose.waitUntil(20_000) { vm.chat.value.sessionId == chat && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        val rows = fixture.sessions.getValue("chat-b").getJSONArray("messages")
        repeat(400) { i -> rows.put(json("role" to if (i % 2 == 0) "user" else "assistant", "row_id" to 1_000 + i,
            "text" to "Synthetic paragraph $i. " + "A long synthetic research note about example sources and their findings. ".repeat(24))) }
        compose.runOnIdle { shown.value = true }
        ready("chat-a")
        // Chat B was open once in this run, so the phone holds it.
        compose.runOnIdle { vm.selectSession("chat-b") }; ready("chat-b"); pause(1_000)
        compose.runOnIdle { vm.selectSession("chat-a") }; ready("chat-a"); pause(1_000)
        val left = vm.chat.value.title
        val row = vm.ui.value.sessions.first { it.string("session_id") == "chat-b" }
        val opened = recording("open-cached") { sampleWhile(1_500, until = { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && "chat-b" !in vm.refreshing.value }) { vm.openConversation(row) } }
        val shownB = opened.dropWhile { it.title == plainTitle(left) }
        val title = opened.last().title
        say("case=open-cached frames=${opened.size} titles=${shownB.map { it.title }.distinct()} skeletonMs=${shownB.filter { it.skeleton }.map { it.ms }} " +
            "firstRowMs=${shownB.firstOrNull()?.ms} rows=${shownB.map { it.firstRow }.distinct().take(12)} notAtEndMs=${shownB.filter { it.atEnd != true }.map { it.ms }.take(12)} " +
            "tails=${shownB.map { it.tail }.distinct().take(16)} anchor=${vm.chat.value.anchor}/${vm.chat.value.anchorOffset}/${vm.chat.value.anchorId}")
        assertTrue("chat B came up: $title", title.isNotBlank() && title != plainTitle(left))
        assertEquals("frames with another title than chat B's", emptyList<Long>(), shownB.filter { it.title != title }.map { it.ms })
        assertEquals("frames with the skeleton", emptyList<Long>(), shownB.filter { it.skeleton }.map { it.ms })
        assertEquals("frames not at the end of chat B", emptyList<Long>(), shownB.filter { it.atEnd != true }.map { it.ms })
        assertEquals("the list never moved after the first frame", 1, shownB.map { it.firstRow }.distinct().size)
    }

    /** A turn begun from the box, on screen, before Hermes says what it does. */
    private fun turnBegun(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.runOnIdle { shown.value = true }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Begin a synthetic turn")); vm.send() }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
    }

    /** A turn running Hermes' terminal tool in chat A, the line under it "Run command". */
    private fun toolRunning(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        turnBegun(vm, fixture)
        fixture.emitNativeEvent("tool.start", json("tool_call_id" to "tool-terminal", "name" to "terminal", "context" to ""))
        compose.waitUntil(10_000) { vm.chat.value.status == "Run command" }
    }
    private fun texts(tag: String) = compose.onAllNodes(androidx.compose.ui.test.hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes()
        .flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty().map { text -> text.text } }

    /** Part 4 (P2-4): while a tool runs, the header says what the line under the reply says. The base said "thinking…" over the tool's line. */
    @Test fun theHeaderSaysTheToolTheLineSays() = withFixture(canonical = false) { vm, fixture ->
        toolRunning(vm, fixture)
        val header = texts("chat-header-subtitle"); val line = texts("message-activity-status")
        say("case=header-tool status=${vm.chat.value.status} header=$header line=$line")
        assertEquals("the header says the line's words", line, header)
    }

    /** Row 228: while Hermes still writes a tool's call the header names that tool already, and the tool's start says the same plain name. */
    @Test fun theHeaderNamesTheToolHermesIsPreparingUntilItStarts() = withFixture(canonical = false) { vm, fixture ->
        turnBegun(vm, fixture)
        fun headerSays(words: String) = AwaitDiagnostics.await(compose, { "header=${texts("chat-header-subtitle")} status=${vm.chat.value.status}" }) { texts("chat-header-subtitle") == listOf(words) }
        fixture.emitNativeEvent("tool.generating", json("name" to "terminal"))
        headerSays("Run command")
        fixture.emitNativeEvent("tool.generating", json("name" to "write_file"))
        headerSays("Write a file")
        assertTrue(vm.chat.value.liveTools.none { dev.hermes.android.core.toolIdentity(it) == "tool-write" })
        fixture.emitNativeEvent("tool.start", json("tool_call_id" to "tool-write", "name" to "write_file", "context" to ""))
        AwaitDiagnostics.await(compose, { "tools=${vm.chat.value.liveTools}" }) {
            vm.chat.value.liveTools.any { dev.hermes.android.core.toolIdentity(it) == "tool-write" }
        }
        headerSays("Write a file")
        assertEquals("the header says the line's words", texts("message-activity-status"), texts("chat-header-subtitle"))
    }

    /** Part 4 (P2-5): the running tool's line reads in Arabic, here at 1.3, and the header says the same. The base kept "Using Terminal" in English. */
    @Test fun theToolLineReadsInTheAppsLanguage() = withFixture(canonical = false) { vm, fixture ->
        toolRunning(vm, fixture)
        look.value = Look.ArabicLarge; compose.waitForIdle()
        val line = texts("message-activity-status"); val header = texts("chat-header-subtitle")
        say("case=tool-line-ar line=$line header=$header")
        assertTrue("the line is in Arabic: $line", line.isNotEmpty() && line.none { "Using" in it })
        look.value = Look.Dark; compose.waitForIdle()
        captureEveryLook("tool-running")
        assertTrue("the turn still runs", vm.chat.value.streamId.isNotBlank())
    }

    /**
     * Part 4 (P2-7): at 1.3 text the ring keeps its share beside it when the composer has room, and its spoken label stays whole. The base dropped the number above 1.2.
     * Room is the unfolded phone: since 8915cb22f the model chip's name and level come first, so a folded phone has none left at this text size.
     */
    @Test fun theRingKeepsItsShareAtLargeText() = withFixture(canonical = false) { vm, fixture ->
        // A2: without session authority the open reads nothing from Hermes, so the ring starts from the reading the phone saved.
        saved(vm, fixture, "chat-a", reading(820_000, 1_000_000))
        compose.runOnIdle { shown.value = true }
        AwaitDiagnostics.await(compose, { "ring=${vm.data.value[key(vm, "chat-a")]}" }) { vm.data.value[key(vm, "chat-a")]?.has("context_used") == true && key(vm, "chat-a") !in vm.refreshing.value }
        unfolded.value = true
        for (next in listOf(Look.LargeLight, Look.ArabicLarge)) {
            look.value = next; compose.waitForIdle(); pause(400)
            val shares = compose.onAllNodes(androidx.compose.ui.test.hasTestTag("composer-context-percent"), useUnmergedTree = true).fetchSemanticsNodes()
            val label = compose.onNodeWithTag("composer-context").fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString().orEmpty()
            say("case=large-share look=${next.key} shares=${shares.size} label=$label")
            assertEquals("the share shows beside the ring at ${next.key}", 1, shares.size)
            assertTrue("the ring's label still says the share: $label", label.isNotBlank())
        }
        look.value = Look.Dark; compose.waitForIdle()
        captureEveryLook("large-share")
    }

    /**
     * Part 4 (P2-10): a chat Hermes no longer has (deleted on another client) stops opening from this phone's copy. Hermes' own not-found drops its
     * saved rows and its list row, no error shows, and the list comes back. The base kept the copy, showed an error and kept the row.
     */
    @Test fun aChatDeletedOnHermesLeavesThePhoneQuietly() = withFixture(canonical = false) { vm, fixture ->
        fun ready(chat: String) = compose.waitUntil(20_000) { vm.chat.value.sessionId == chat && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        // The fixture's chats are shared with other tests on this phone, and some leave a box or a send in chat-b; a gone chat holding one rightly stays
        // (on 0a868e0a this case failed only after such runs). This case is about a chat with nothing unsent, so it starts from none.
        runBlocking { listOf("draft", "pending").forEach { app.cache.delete(fixture.scope.session("chat-b"), it) } }
        compose.runOnIdle { shown.value = true }
        ready("chat-a")
        compose.runOnIdle { vm.selectSession("chat-b") }; ready("chat-b"); pause(1_000)
        compose.runOnIdle { vm.selectSession("chat-a") }; ready("chat-a")
        val chatB = fixture.scope.session("chat-b")
        compose.waitUntil(10_000) { runBlocking { app.cache.read(chatB, "session") } != null }
        // Deleted on Hermes from another client: Hermes answers its own "Session not found".
        fixture.sessions.remove("chat-b")
        val opened = android.os.SystemClock.elapsedRealtime()
        val selection = BeaconViewModel::class.java.getDeclaredField("selectionJob").apply { isAccessible = true }
        compose.runOnIdle { vm.selectSession("chat-b") }
        // Wait for chat-b's open itself to end: until it switches, the chat shown is still chat-a, so "not chat-b" alone passed at once and the checks below
        // raced the open (about one run in three on 0a868e0a; the leave itself took under 0.6 s in every run).
        runCatching { compose.waitUntil(30_000) { (selection.get(vm) as? kotlinx.coroutines.Job)?.isActive != true && vm.chat.value.sessionId != "chat-b" } }
        val leftMs = android.os.SystemClock.elapsedRealtime() - opened
        val opening = (selection.get(vm) as? kotlinx.coroutines.Job)?.isActive
        compose.waitForIdle(); pause(500)
        val saved = runBlocking { app.cache.read(chatB, "session") }
        say("case=deleted-on-hermes chat=${vm.chat.value.sessionId} status=${vm.chat.value.status} error=${vm.ui.value.error} list=${vm.ui.value.showSessions} " +
            "listed=${vm.ui.value.sessions.any { it.string("session_id") == "chat-b" }} saved=${saved != null} " +
            // What the quiet leave weighs (nothing unsent in it): the box, the composer, an unsettled send, a send on its way.
            "box=${vm.chat.value.queued.map { "${it.id.take(8)}/${it.state}" }} words=${vm.composer.value.text.length} uncertain=${vm.chat.value.uncertain.take(8)} " +
            "pending=${(BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as Map<*, *>).keys} leftMs=$leftMs opening=$opening ready=${vm.chat.value.projectionReady}")
        assertEquals("no error for a chat that is simply gone", "", vm.ui.value.error)
        assertTrue("the phone left it", vm.chat.value.sessionId != "chat-b")
        assertTrue("the list came back", vm.ui.value.showSessions)
        assertTrue("its row left the list", vm.ui.value.sessions.none { it.string("session_id") == "chat-b" })
        assertNull("its saved rows are gone", saved)
        // Behind the list is the Chat tab's empty chat, as on a start with no chat: closing the list opens the profile's new chat to write in.
        compose.runOnIdle { vm.toggleSessions(false) }
        compose.waitUntil(20_000) { vm.chat.value.sessionId.let { it.isNotBlank() && it != "chat-b" } && vm.chat.value.projectionReady }
        say("case=deleted-on-hermes-after chat=${vm.chat.value.sessionId} canWrite=${vm.canComposeInitialChat()} error=${vm.ui.value.error}")
        assertEquals("", vm.ui.value.error)
    }

    /**
     * REVIEW-DELTA8-129 S5 (Root msg_8dca6cfb5ef2, shape A): the same chat, opened before, whose saved copy the store has since dropped (evicted). Hermes' own
     * not-found still takes P2-10's exit: the list comes back, its row and its selection go, no error. It never stays on screen unselected.
     */
    @Test fun aGoneChatWhoseSavedCopyWasEvictedLeavesThePhoneQuietlyToo() = withFixture(canonical = false) { vm, fixture ->
        fun ready(chat: String) = compose.waitUntil(20_000) { vm.chat.value.sessionId == chat && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        runBlocking { listOf("draft", "pending").forEach { app.cache.delete(fixture.scope.session("chat-b"), it) } }
        compose.runOnIdle { shown.value = true }
        ready("chat-a")
        compose.runOnIdle { vm.selectSession("chat-b") }; ready("chat-b"); pause(1_000)
        compose.runOnIdle { vm.selectSession("chat-a") }; ready("chat-a")
        val chatB = fixture.scope.session("chat-b")
        compose.waitUntil(10_000) { runBlocking { app.cache.read(chatB, "session") } != null }
        runBlocking { app.cache.delete(chatB, "session") }
        fixture.sessions.remove("chat-b")
        val selection = BeaconViewModel::class.java.getDeclaredField("selectionJob").apply { isAccessible = true }
        compose.runOnIdle { vm.selectSession("chat-b") }
        runCatching { compose.waitUntil(30_000) { (selection.get(vm) as? kotlinx.coroutines.Job)?.isActive != true && vm.chat.value.sessionId != "chat-b" } }
        compose.waitForIdle(); pause(500)
        say("case=evicted-gone chat=${vm.chat.value.sessionId} status=${vm.chat.value.status} error=${vm.ui.value.error} list=${vm.ui.value.showSessions} " +
            "selected=${runBlocking { app.cache.read(fixture.scope, "selected-session") }}")
        assertEquals("no error for a chat that is simply gone", "", vm.ui.value.error)
        assertTrue("the phone left it", vm.chat.value.sessionId != "chat-b")
        assertTrue("the list came back", vm.ui.value.showSessions)
        assertTrue("its row left the list", vm.ui.value.sessions.none { it.string("session_id") == "chat-b" })
        assertNotEquals("it is not the saved selection", "chat-b", runBlocking { app.cache.read(fixture.scope, "selected-session") })
    }

    /** Part 2: a typed /compress reaches Hermes' compress as the menu's does, so it drops the reading too. */
    @Test fun aTypedCompressDropsTheReadingToo() = withFixture(canonical = false) { vm, fixture ->
        saved(vm, fixture, "chat-a", reading(820_000, 1_000_000))
        compose.runOnIdle { shown.value = true }
        AwaitDiagnostics.await(compose, { "ring=${vm.data.value[key(vm, "chat-a")]}" }) { vm.data.value[key(vm, "chat-a")]?.has("context_used") == true && key(vm, "chat-a") !in vm.refreshing.value }
        fixture.compressStatus = "compressed"
        fixture.usageAnswers["chat-a"] = agentlessStats(compressions = 1)
        fixture.breakdownAnswers["chat-a"] = agentlessBreakdown()
        compose.runOnIdle { vm.runSlashCommand("compress") }
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.compress" } }
        runCatching { compose.waitUntil(5_000) { vm.data.value[key(vm, "chat-a")] == null } }
        compose.waitForIdle()
        say("afterTypedCompress record=${vm.data.value[key(vm, "chat-a")]?.optInt("context_percent", -1)}")
        assertTrue("the pre-compress share is not shown", compose.onAllNodes(androidx.compose.ui.test.hasTestTag("composer-context")).fetchSemanticsNodes().isEmpty())
    }

    /**
     * Part 4 (A2, Root msg_f65105ce9376): without session authority (Hermes' stock socket: an older plugin, or a gateway it cannot reach) the ring never resumes a
     * chat. Each chat opens with the reading this phone saved, in its first frame and every frame after; once a turn ends, the one read asks the runtime the
     * phone followed, and the new figure replaces the old in place.
     */
    @Test fun withoutAuthorityEachChatShowsItsSavedRingAndNoReadResumesIt() = withFixture(canonical = false) { vm, fixture ->
        saved(vm, fixture, "chat-a", reading(384_000, 1_000_000))
        saved(vm, fixture, "chat-b", reading(120_000, 1_000_000))
        val a = sentence(38, "384K", "1M"); val b = sentence(12, "120K", "1M"); val after = sentence(45, "450K", "1M")
        val opened = sampleWhile(1_000) { shown.value = true }
        report("legacy-open", opened, a)
        assertTrue("the first frame shows the saved ring: ${opened.take(3).map { it.ring }}", opened.firstOrNull()?.ring == a)
        assertEquals("frames without chat-a's ring", emptyList<Long>(), opened.filter { it.ring != a }.map { it.ms })
        val toB = sampleWhile(1_000, until = { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && key(vm, "chat-b") !in vm.refreshing.value }) { vm.selectSession("chat-b") }
        report("legacy-switch-to-b", toB, b)
        assertEquals("frames switching to chat-b with no ring", emptyList<Long>(), toB.filter { it.ring == null }.map { it.ms })
        assertEquals("chat-b ends on its own ring", b, toB.last().ring)
        val toA = sampleWhile(1_000, until = { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && key(vm, "chat-a") !in vm.refreshing.value }) { vm.selectSession("chat-a") }
        report("legacy-switch-to-a", toA, a)
        assertEquals("frames switching back with no ring", emptyList<Long>(), toA.filter { it.ring == null }.map { it.ms })
        assertEquals(a, toA.last().ring)
        val opens = fixture.requests.map { it.string("method") }
        assertEquals("resumes made to read the ring: $opens", 0, ringResumes(fixture.requests))
        assertTrue("the ring asked Hermes about an idle chat: $opens", opens.none { it in setOf("session.usage", "session.stats", "session.context_breakdown") })
        // A turn in chat-a: when it ends, the one read asks the runtime the phone followed.
        fixture.usageAnswers["chat-a"] = loadedStats(450_000, 1_000_000)
        fixture.breakdownAnswers["chat-a"] = loadedBreakdown(450_000, 1_000_000)
        sampleWhile(400) { flow<ChatState>(vm, "_chat").update { it.copy(streamId = "runtime-chat-a") } }
        val mark = fixture.requests.size
        val end = sampleWhile(1_000, until = { usageReads(fixture, "chat-a") > 0 && key(vm, "chat-a") !in vm.refreshing.value }) { flow<ChatState>(vm, "_chat").update { it.copy(streamId = "") } }
        report("legacy-after-turn", end, after)
        val read = fixture.requests.drop(mark)
        say("legacyAfterTurn frames=${read.map { it.string("method") + ":" + it.optJSONObject("params")?.string("session_id").orEmpty() }}")
        assertEquals("frames after the turn with no ring", emptyList<Long>(), end.filter { it.ring == null }.map { it.ms })
        assertEquals(after, end.last().ring)
        assertEquals("the read resumed the chat: ${read.map { it.string("method") }}", 0, ringResumes(read))
        assertEquals("the read asked the followed runtime", listOf("runtime-chat-a"), read.filter { it.string("method") == "session.usage" }.map { it.getJSONObject("params").string("session_id") })
    }

    /** Part 4 (A2): with session authority (the dashboard on the gateway) a chat never read on this phone gets Hermes' figure through session.stats on its stored id, with no resume. */
    @Test fun withAuthorityAChatNeverReadGetsItsRingWithoutAResume() = withFixture { vm, fixture ->
        fixture.usageAnswers["chat-b"] = loadedStats(120_000, 1_000_000)
        fixture.breakdownAnswers["chat-b"] = loadedBreakdown(120_000, 1_000_000)
        compose.runOnIdle { shown.value = true }
        compose.waitForIdle()
        val b = sentence(12, "120K", "1M")
        val mark = fixture.requests.size
        val toB = sampleWhile(1_000, until = { vm.chat.value.sessionId == "chat-b" && settled(vm, fixture, "chat-b", 0) }) { vm.selectSession("chat-b") }
        report("authority-fresh", toB, b)
        val read = fixture.requests.drop(mark)
        say("authorityRead frames=${read.map { it.string("method") + ":" + it.optJSONObject("params")?.string("session_id").orEmpty() }}")
        assertEquals("chat-b ends on Hermes' figure", b, toB.last().ring)
        assertTrue("the ring read used session.stats on the stored chat", read.any { it.string("method") == "session.stats" && it.getJSONObject("params").string("session_id") == "chat-b" })
        assertEquals("resumes made to read the ring: ${read.map { it.string("method") }}", 0, ringResumes(read))
    }
}
