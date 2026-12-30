package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.*
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeComponent
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.GATEWAY_RESTART_ACTION
import dev.hermes.android.data.NativeServerActionRun
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.LearnedCard
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.LocalBeaconSettings
import dev.hermes.android.ui.NativeBackupActions
import dev.hermes.android.ui.NativeHealthChecks
import dev.hermes.android.ui.NativeMemoryScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeServerActionsState
import dev.hermes.android.ui.NativeServerSettings
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class SettingsTrustB3UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    private fun memoryState(content: String, revision: String = "rev1") =
        NativeMemoryState("memory-scope", documents = listOf(NativeMemoryDocument("memory", content, revision, true, 2200)))

    private fun learningClient(): BeaconClient = BeaconClient(
        AuthContext("https://learning.synthetic.example", emptyList(), owner = "synthetic-learning-owner", nativeProvider = "basic"), null,
    ) { builder ->
        builder.addInterceptor { chain ->
            val request = chain.request()
            val body = if (request.url.encodedPath == "/api/learning/graph") json(
                "nodes" to JSONArray()
                    .put(json("id" to "deploy", "label" to "Deploy", "kind" to "skill", "category" to "ops", "useCount" to 2, "timestamp" to 1_766_000_000.0))
                    .put(json("id" to "other", "label" to "Other", "kind" to "skill", "category" to "ops", "useCount" to 1, "timestamp" to 1_766_000_000.0))
                    .put(json("id" to "outside", "label" to "Outside", "kind" to "skill", "category" to "ops", "useCount" to 1, "timestamp" to 1_766_000_000.0)),
            ) else json("unexpected" to request.url.toString())
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                .body(body.toString().toResponseBody("application/json".toMediaType())).build()
        }
    }

    @Test fun findMatchScrollsToTheMessageWithoutTheHiddenLearningItem() {
        val target = Scope("https://synthetic.example", "synthetic-owner", "default", nativeProvider = "hermes-dashboard").session("find-scroll-fixture")
        val rows = JSONArray()
        (0 until 40).forEach { index ->
            rows.put(json("row_id" to "row-$index", "role" to if (index % 2 == 0) "user" else "assistant",
                "content" to if (index == 12) "Synthetic orchid target" else "Synthetic history line $index", "timestamp" to 1_764_000_000.0 + index))
        }
        val raw = json("session_id" to target.session, "profile" to target.profile, "messages" to rows)
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", null)
                field(vm, "sourceScope", target)
                flow<AppState>(vm, "_ui").value = AppState(origin = target.origin, authenticated = true, owner = target.owner,
                    profile = target.profile, chatProfile = target.profile, tab = "Chat", connected = false, restoringSession = false)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = target.session, title = "Find scroll",
                    raw = raw, messages = raw.rows("messages").mapIndexed { i, row -> Message.from(row, i, target.session) }, projectionReady = true)
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme {
                    CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) { ChatScreen(vm) }
                } }
            }
            compose.waitForIdle()
            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.onNodeWithTag("find-in-conversation").performTextInput("orchid")
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-row:row-12", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            val match = compose.onNodeWithTag("message-row:row-12", useUnmergedTree = true)
            match.assertIsDisplayed()
            val transcriptTop = compose.onNodeWithTag("conversation-transcript").fetchSemanticsNode().boundsInRoot.top
            val matchTop = match.fetchSemanticsNode().boundsInRoot.top
            val limit = 48f * compose.activity.resources.displayMetrics.density
            assertTrue("Find lands on the match, not one row above (transcript=$transcriptTop match=$matchTop)", matchTop - transcriptTop <= limit)
        } finally {
            compose.runOnUiThread { store.clear(); app.calls.ownerScope = null }
            kotlinx.coroutines.runBlocking { app.cache.delete(target, "session"); app.cache.delete(target, "draft") }
        }
    }

    @Test fun logsLevelChipUpdatesTheSelectedHermesLevel() {
        val levels = mutableListOf<String>()
        var state by mutableStateOf(NativeServerState(logFile = "errors", logs = listOf(
            "2026-12-18 10:00:00,000 INFO gateway: info line",
            "2026-12-18 10:01:00,000 WARNING gateway: warning line",
        )))
        compose.setContent {
            NativeLocalization("en") { BeaconTheme {
                NativeServerSettings("Logs", state, {}, {}, {}, {}, onLogLevel = { level ->
                    levels += level
                    state = state.copy(logLevel = level)
                })
            } }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("server-log-level:warning").performClick()
        compose.runOnIdle {
            assertEquals(listOf("WARNING"), levels)
            assertEquals("WARNING", state.logLevel)
        }
        compose.onNodeWithTag("server-log-level:warning").assertIsSelected()
        compose.onNodeWithTag("server-log-level:all").performClick()
        compose.runOnIdle {
            assertEquals(listOf("WARNING", ""), levels)
            assertEquals("", state.logLevel)
        }
        compose.onNodeWithTag("server-log-level:all").assertIsSelected()
    }

    @Test fun learnedCardOpensOnlyItsChatsLearningView() {
        val origin = "https://learning.synthetic.example"
        val owner = "synthetic-learning-owner"
        val target = Scope(origin, owner, "default", nativeProvider = "basic").session("learned-chat")
        val client = learningClient()
        val note = LearningNote("skill-note", "Skill updated", 1_764_000_000_000, "skill", json("action" to "create", "name" to "deploy"))
        val earlier = LearningNote("skill-earlier", "Skill updated", 1_764_000_000_000, "skill", json("action" to "patch", "name" to "other"))
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", client)
                field(vm, "sourceScope", target)
                flow<AppState>(vm, "_ui").value = AppState(origin = origin, authenticated = true, owner = owner,
                    profile = "default", chatProfile = "default", tab = "Chat", connected = true, restoringSession = false)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = target.session, learningNotes = listOf(earlier, note))
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme { LearnedCard(listOf(note), vm, target, live = false) } }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("learned-learning-open").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("chat-learning-sheet").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-node:deploy").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-node:deploy").assertIsDisplayed()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("learning-node:other").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("learning-node:other").assertIsDisplayed()
            assertEquals("the graph's other skill stays out", 0, compose.onAllNodesWithTag("learning-node:outside").fetchSemanticsNodes().size)
        } finally {
            compose.runOnUiThread { store.clear(); app.calls.ownerScope = null }
            kotlinx.coroutines.runBlocking { app.cache.delete(client.scope, "screens") }
        }
    }

    @Test fun learnedCardHidesOpenWhenNoNoteNamesAGraphNode() {
        val target = Scope("https://learning.synthetic.example", "synthetic-learning-owner", "default", nativeProvider = "basic").session("learned-hidden")
        val removal = LearningNote("removal", "Skill removed", 1_764_000_000_000, "skill", json("action" to "delete", "name" to "old-deploy"))
        val staged = LearningNote("staged", "Memory tidy-up", 1_764_000_000_000, "memory", json("target" to "memory", "pending_id" to "p1", "action" to "add", "content" to "Staged memory"))
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme { LearnedCard(listOf(removal, staged), vm, target, live = false) } }
            }
            compose.waitForIdle()
            assertEquals(1, compose.onAllNodesWithTag("learned-card:removal").fetchSemanticsNodes().size)
            assertEquals("no learnable note means no Open", 0, compose.onAllNodesWithTag("learned-learning-open").fetchSemanticsNodes().size)
            compose.onNodeWithTag("event-card:removal").performClick()
            compose.onNodeWithTag("event-preview:removal", useUnmergedTree = true).assertExists()
            compose.onNodeWithText("Open").assertDoesNotExist()
        } finally {
            compose.runOnUiThread { store.clear(); app.calls.ownerScope = null }
        }
    }

    @Test fun healthGatewayRestartPollsStatusShowsRestartingAndReloadsOnDone() = restartFromServer(plugin = false)

    /** 509: the same row through a plugin that can tell when the new gateway answers: a job holds it with a way past, and it ends Done. */
    @Test fun healthGatewayRestartThroughThePluginGoesPastAHeldJob() = restartFromServer(plugin = true)

    private fun shot(name: String) {
        compose.waitForIdle()
        android.os.SystemClock.sleep(600) // the frame before can still be the one on the panel
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val dir = java.io.File(instrumentation.targetContext.getExternalFilesDir(null), "restart-509").apply { mkdirs() }
        instrumentation.uiAutomation.takeScreenshot().let { image ->
            java.io.File(dir, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun restartFromServer(plugin: Boolean) {
        val origin = "https://gateway.synthetic.example"
        val owner = "synthetic-gateway-owner"
        val target = Scope(origin, owner, "default", nativeProvider = "basic").session("health-chat")
        val posts = java.util.concurrent.atomic.AtomicInteger()
        val statusReads = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        val old = listOf("=== gateway-restart started 09:59 ===", "Old restart output")
        val working = listOf("=== gateway-restart started 10:00 ===", "Restarting gateway...")
        val done = working + "Gateway restart completed."
        val client = BeaconClient(
            AuthContext(origin, emptyList(), owner = owner, nativeProvider = "basic"), null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val gatewayRestart = request.method == "POST" && request.url.encodedPath == "/api/gateway/restart"
                val statusGet = request.method == "GET" && request.url.encodedPath == "/api/actions/gateway-restart/status"
                val path = request.url.encodedPath
                val body = when {
                    plugin && path == "/api/plugins/beacon/mobile/plugin/version" ->
                        json("running" to "1.2.11", "installed" to "1.2.11", "restart_profile" to "default")
                    // A scheduled job holds the first ask; the forced one starts.
                    plugin && path == "/api/plugins/beacon/admin/plugin/restart" ->
                        if (posts.incrementAndGet() == 1) json("restart_started" to false, "restart_error_code" to "cron_running")
                        else json("restart_started" to true, "restart_pid" to 9)
                    plugin && path == "/api/plugins/beacon/admin/plugin/restart/status" ->
                        if (statusReads.incrementAndGet() < 3) json("pid" to 9, "running" to true)
                        else { release.await(5, java.util.concurrent.TimeUnit.SECONDS); json("pid" to 9, "completed" to true) }
                    plugin && path == "/api/status" -> json("gateway_running" to true, "gateway_state" to "running")
                    gatewayRestart -> {
                        posts.incrementAndGet()
                        json("ok" to true, "pid" to 9, "name" to "gateway-restart")
                    }
                    statusGet -> when (statusReads.incrementAndGet()) {
                        1 -> json("name" to "gateway-restart", "pid" to 9, "running" to false, "exit_code" to 0, "lines" to JSONArray(old))
                        2 -> json("name" to "gateway-restart", "pid" to 9, "running" to true, "exit_code" to JSONObject.NULL, "lines" to JSONArray(working))
                        else -> {
                            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            json("name" to "gateway-restart", "pid" to 9, "running" to false, "exit_code" to 0, "lines" to JSONArray(done))
                        }
                    }
                    else -> json("ok" to true)
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", client)
                field(vm, "sourceScope", target)
                flow<AppState>(vm, "_ui").value = AppState(origin = origin, authenticated = true, owner = owner,
                    profile = "default", chatProfile = "default", tab = "Server", connected = true, restoringSession = false)
            }
            val reloads = java.util.concurrent.atomic.AtomicInteger()
            val state = NativeServerState(
                asked = true, overall = "degraded", gatewayState = "startup_failed", gatewayRunning = false,
                components = listOf(NativeComponent("gateway", "degraded", "startup_failed")),
            )
            compose.setContent {
                NativeLocalization("en") { BeaconTheme {
                    val scope = rememberCoroutineScope()
                    val actions = remember { NativeServerActionsState(scope) }
                    NativeHealthChecks(vm, state, actions) { reloads.incrementAndGet() }
                } }
            }
            compose.waitForIdle()
            compose.onNodeWithTag("server-health-restart").performClick()
            if (plugin) {
                val line = "Hermes is busy. Restarting stops what it's doing."
                compose.waitUntil(10_000) { compose.onAllNodesWithText(line, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Restart").assertIsDisplayed()
                shot("server-restart-held")
                compose.onNodeWithTag("server-health-restart-retry").performClick()
            }
            compose.waitUntil(10_000) { posts.get() == (if (plugin) 2 else 1) && statusReads.get() >= 2 }
            compose.waitForIdle()
            assertEquals(0, reloads.get())
            assertTrue("Restarting… shows while the restart action runs", compose.onAllNodesWithText("Restarting…", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            release.countDown()
            compose.waitUntil(5_000) { reloads.get() == 1 }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(if (plugin) 2 else 1, posts.get())
                assertEquals(3, statusReads.get())
                assertEquals(1, reloads.get())
            }
            assertTrue("Done shows after the restart exits", compose.onAllNodesWithText("Done", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        } finally {
            release.countDown()
            compose.runOnUiThread { store.clear(); app.calls.ownerScope = null }
            kotlinx.coroutines.runBlocking { app.cache.delete(client.scope, "screens") }
        }
    }

    @Test fun timedOutGatewayRestartSaysDidntComeBackAndTryAgainRestartsIt() {
        val origin = "https://gateway.synthetic.example"
        val owner = "synthetic-gateway-owner"
        val target = Scope(origin, owner, "default", nativeProvider = "basic").session("health-chat")
        val posts = java.util.concurrent.atomic.AtomicInteger()
        val statusReads = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        val working = listOf("=== gateway-restart started 10:00 ===", "Restarting gateway...")
        val done = working + "Gateway restart completed."
        val client = BeaconClient(
            AuthContext(origin, emptyList(), owner = owner, nativeProvider = "basic"), null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val gatewayRestart = request.method == "POST" && request.url.encodedPath == "/api/gateway/restart"
                val statusGet = request.method == "GET" && request.url.encodedPath == "/api/actions/gateway-restart/status"
                val body = when {
                    gatewayRestart -> {
                        posts.incrementAndGet()
                        json("ok" to true, "pid" to 9, "name" to "gateway-restart")
                    }
                    statusGet -> when (statusReads.incrementAndGet()) {
                        1 -> json("name" to "gateway-restart", "pid" to 9, "running" to false, "lines" to JSONArray())
                        2 -> json("name" to "gateway-restart", "pid" to 9, "running" to true, "exit_code" to JSONObject.NULL, "lines" to JSONArray(working))
                        else -> {
                            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                            json("name" to "gateway-restart", "pid" to 9, "running" to false, "exit_code" to 0, "lines" to JSONArray(done))
                        }
                    }
                    else -> json("ok" to true)
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        lateinit var actions: NativeServerActionsState
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", client)
                field(vm, "sourceScope", target)
                flow<AppState>(vm, "_ui").value = AppState(origin = origin, authenticated = true, owner = owner,
                    profile = "default", chatProfile = "default", tab = "Server", connected = true, restoringSession = false)
            }
            val reloads = java.util.concurrent.atomic.AtomicInteger()
            val state = NativeServerState(
                asked = true, overall = "degraded", gatewayState = "startup_failed", gatewayRunning = false,
                components = listOf(NativeComponent("gateway", "degraded", "startup_failed")),
            )
            compose.setContent {
                NativeLocalization("en") { BeaconTheme {
                    val scope = rememberCoroutineScope()
                    val held = remember { NativeServerActionsState(scope).also { actions = it } }
                    NativeHealthChecks(vm, state, held) { reloads.incrementAndGet() }
                } }
            }
            compose.waitForIdle()
            compose.runOnIdle {
                actions.gateway = NativeServerActionRun(
                    name = GATEWAY_RESTART_ACTION, busy = false, running = false,
                    error = "Didn't come back", timedOut = true,
                )
            }
            compose.waitForIdle()
            assertTrue("the timeout line shows", compose.onAllNodesWithText("Didn't come back", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("server-health-restart-retry").assertIsDisplayed().performClick()
            compose.waitUntil(5_000) { posts.get() == 1 && statusReads.get() >= 2 }
            compose.waitForIdle()
            assertTrue("Try again runs the restart", compose.onAllNodesWithText("Restarting…", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            release.countDown()
            compose.waitUntil(5_000) { reloads.get() == 1 }
            compose.waitForIdle()
            compose.runOnIdle {
                assertEquals(1, posts.get())
                assertEquals(3, statusReads.get())
                assertEquals(1, reloads.get())
            }
            assertTrue("the retried restart finishes", compose.onAllNodesWithText("Done", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        } finally {
            release.countDown()
            compose.runOnUiThread { store.clear(); app.calls.ownerScope = null }
            kotlinx.coroutines.runBlocking { app.cache.delete(client.scope, "screens") }
        }
    }

    @Test fun memoryUndoHidesWhenNewerNotesArriveOrThePageIsReadOnly() {
        var readOnly by mutableStateOf(false)
        var state by mutableStateOf(memoryState("Prefers quiet places\n§\nSecond note"))
        fun edit(target: String) {
            state = state.copy(editing = target, draft = state.documents.firstOrNull { it.target == target }?.content.orEmpty())
        }
        fun draft(value: String) { state = state.copy(draft = value) }
        fun save() {
            val draft = state.draft
            state = state.copy(documents = state.documents.map { if (it.target == state.editing) it.copy(content = draft) else it }, editing = "", draft = "")
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme {
                    NativeMemoryScreen(state, onEdit = ::edit, onDraft = ::draft, onSave = ::save,
                        onCancel = { state = state.copy(editing = "", draft = "") }, readOnly = readOnly)
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("memory-note-delete-1").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("Prefers quiet places\n", state.documents.single().content)
        compose.onNodeWithTag("memory-page").performScrollToNode(hasTestTag("memory-note-undo"))
        assertEquals(1, compose.onAllNodesWithTag("memory-note-undo").fetchSemanticsNodes().size)
        compose.runOnIdle { readOnly = true }
        compose.waitForIdle()
        assertEquals("read-only offline copy hides Undo", 0, compose.onAllNodesWithTag("memory-note-undo").fetchSemanticsNodes().size)
        compose.runOnIdle {
            readOnly = false
            state = state.copy(documents = listOf(NativeMemoryDocument("memory", "Prefers quiet places\n§\nNew from Hermes", "rev2", true, 2200)))
        }
        compose.waitForIdle()
        assertEquals("newer notes hide Undo", 0, compose.onAllNodesWithTag("memory-note-undo").fetchSemanticsNodes().size)
        assertEquals("newer notes stay in place", "Prefers quiet places\n§\nNew from Hermes", state.documents.single().content)
    }

    @Test fun memoryUndoStaysAfterSameNotesReloadWithCrlfAndRestoresTheDeletedNote() {
        var state by mutableStateOf(memoryState("Prefers quiet places\n§\nSecond note"))
        fun edit(target: String) {
            state = state.copy(editing = target, draft = state.documents.firstOrNull { it.target == target }?.content.orEmpty())
        }
        fun draft(value: String) { state = state.copy(draft = value) }
        fun save() {
            val draft = state.draft
            state = state.copy(documents = state.documents.map { if (it.target == state.editing) it.copy(content = draft) else it }, editing = "", draft = "")
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme {
                    NativeMemoryScreen(state, onEdit = ::edit, onDraft = ::draft, onSave = ::save,
                        onCancel = { state = state.copy(editing = "", draft = "") })
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("memory-note-delete-1").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("Prefers quiet places\n", state.documents.single().content)
        compose.runOnIdle {
            state = state.copy(documents = listOf(NativeMemoryDocument("memory", "Prefers quiet places\r\n", "rev2", true, 2200)))
        }
        compose.waitForIdle()
        compose.onNodeWithTag("memory-page").performScrollToNode(hasTestTag("memory-note-undo"))
        assertEquals("a CRLF reload with the same notes keeps Undo", 1, compose.onAllNodesWithTag("memory-note-undo").fetchSemanticsNodes().size)
        compose.onNodeWithTag("memory-note-undo").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals("Prefers quiet places\n§\nSecond note", state.documents.single().content)
        assertEquals(0, compose.onAllNodesWithTag("memory-note-undo").fetchSemanticsNodes().size)
    }

    /** Hermes asks before it drops a gone folder's versions, the phone cannot answer, and nothing is freed: said in one line, after one question. */
    @Test fun freeUpSpaceAsksFirstAndAnAbortedPruneIsOneSentenceNotHermesPrompt() {
        val origin = "https://prune.synthetic.example"
        val target = Scope(origin, "synthetic-prune-owner", "default", nativeProvider = "basic").session("backups-chat")
        val posts = java.util.concurrent.atomic.AtomicInteger()
        val output = JSONArray(listOf("=== checkpoints-prune started 2026-12-24 12:00:00 ===",  // Hermes writes it first; only what follows is read
            "This will permanently delete 1 orphan checkpoint project(s) whose workdir is not currently reachable:",
            "  C:/synthetic/gone  (3 commit(s))", "Delete these orphan projects? [y/N]: Aborted."))
        val client = BeaconClient(AuthContext(origin, emptyList(), owner = "synthetic-prune-owner", nativeProvider = "basic"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                val body = when {
                    request.method == "POST" && path == "/api/ops/checkpoints/prune" -> {
                        posts.incrementAndGet()
                        json("ok" to true, "pid" to 9, "name" to "checkpoints-prune")
                    }
                    path == "/api/actions/checkpoints-prune/status" ->
                        if (posts.get() == 0) json("name" to "checkpoints-prune", "running" to false, "exit_code" to JSONObject.NULL, "pid" to JSONObject.NULL, "lines" to JSONArray())
                        else json("name" to "checkpoints-prune", "pid" to 9, "running" to false, "exit_code" to 1, "lines" to output)
                    else -> json("ok" to true)
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", client)
                field(vm, "sourceScope", target)
                flow<AppState>(vm, "_ui").value = AppState(origin = origin, authenticated = true, owner = "synthetic-prune-owner",
                    profile = "default", chatProfile = "default", tab = "Server", connected = true, restoringSession = false)
            }
            compose.setContent {
                NativeLocalization("en") { BeaconTheme {
                    val scope = rememberCoroutineScope()
                    val actions = remember { NativeServerActionsState(scope) }
                    Column(Modifier.verticalScroll(rememberScrollState())) { NativeBackupActions(vm, actions) {} }
                } }
            }
            compose.onNodeWithTag("server-backup-prune").performClick()
            compose.onNodeWithTag("server-backup-prune-confirm").assertIsDisplayed()
            assertEquals("nothing is freed before he says so", 0, posts.get())
            compose.onNodeWithTag("server-backup-prune-confirm").performClick()
            val said = "Nothing was freed. A saved project folder can't be found."
            compose.waitUntil(10_000) { compose.onAllNodesWithText(said, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(1, posts.get())
            compose.onAllNodesWithText("Delete these orphan projects?", substring = true, useUnmergedTree = true).assertCountEquals(0)
        } finally {
            compose.runOnUiThread { store.clear(); app.calls.ownerScope = null }
            kotlinx.coroutines.runBlocking { app.cache.delete(client.scope, "screens") }
        }
    }
}
