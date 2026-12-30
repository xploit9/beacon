package dev.hermes.android.ui

import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.*
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.voice.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Coordinator-only synthetic UI checks: no provider, real call, camera, or installation. */
class ReleaseReviewR11UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun selectionJob(vm: BeaconViewModel) =
        BeaconViewModel::class.java.getDeclaredField("selectionJob").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.Job?

    private fun openWatchedChat(vm: BeaconViewModel) {
        compose.runOnIdle { field(vm, "streamWatchMs", 150L); vm.selectSession("chat-a") }
        val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && (watcher.get(vm) as? kotlinx.coroutines.Job)?.isActive == true }
    }

    /** The control actions the app has sent, in order, as Hermes reads them. */
    private fun sentControl(fixture: NativeExperienceFixture) = fixture.requests
        .filter { it.optString("method") == "session.control" }
        .map { it.optJSONObject("params")?.optString("action").orEmpty() }

    private fun withVm(makeClient: (NativeExperienceFixture) -> BeaconClient = { it.client }, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1")
        check(!app.calls.state.value.active && app.calls.service == null)
        val priorPreferences = runBlocking { app.preferences.data.first() }
        val priorOwner = app.calls.ownerScope
        val priorCall = app.calls.state.value
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val fixture = NativeExperienceFixture()
        val client = makeClient(fixture)
        runBlocking { app.auth.persist(client.auth) }
        val kind = "kanban-draft:default"
        val priorDraft = runBlocking { app.cache.read(fixture.scope, kind) }
        runBlocking { app.cache.delete(fixture.scope, kind) }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", client)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                app.calls.ownerScope = fixture.scope
                app.calls.update { CallState() }
                flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner,
                    profile = fixture.scope.profile, chatProfile = fixture.scope.profile, authenticated = true, connected = true, restoringSession = false)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Fixture chat", projectionReady = true,
                    raw = fixture.snapshot("chat-a").apply { remove("runtime_session_id") })
            }
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { store.clear(); client.closeNative(); fixture.client.closeNative(); app.calls.update { priorCall }; app.calls.ownerScope = priorOwner }
            runBlocking {
                app.auth.remove(client.auth.origin)
                app.preferences.updateData { priorPreferences }
                for (id in listOf("chat-a", "chat-b")) app.cache.delete(fixture.scope.session(id), CHAT_PLAN_KIND)
                if (priorDraft == null) app.cache.delete(fixture.scope, kind) else app.cache.write(fixture.scope, kind, priorDraft, true)
            }
        }
    }

    @Test fun goalPauseSendsScopedControlAndKeepsLoop() = withVm { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.controlSnapshots["chat-a"] = json("goal" to json("title" to "Synthetic goal", "status" to "active"),
            "loop" to json("prompt" to "Synthetic loop", "status" to "paused"), "heartbeat" to JSONObject.NULL, "revision" to "one")
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(
                plan = ChatPlan().withControl(fixture.controlSnapshots["chat-a"]))
        }
        compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm, beacon = false) } } }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("goal-pause").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Synthetic loop").assertExists()
        compose.onNodeWithTag("goal-pause").assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.optString("method") == "session.control" && it.optJSONObject("params")?.optString("action") == "goal.pause" } }
        compose.waitUntil(15_000) { vm.chat.value.plan.goal?.optString("status") == "paused" }
        assertEquals("Synthetic loop", vm.chat.value.plan.loop?.optString("prompt"))
        compose.waitUntil(15_000) {
            runBlocking { vm.app.cache.read(fixture.scope.session("chat-a"), CHAT_PLAN_KIND) }
                ?.let(::decodeChatPlan)?.goal?.optString("status") == "paused"
        }
        // Reopening the chat reads the paused goal back and its real Resume control still acts on the same scoped loop.
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && selectionJob(vm)?.isCompleted == true }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.plan.goal?.optString("status") == "paused" && selectionJob(vm)?.isCompleted == true }
        compose.onNodeWithTag("goal-resume").assertIsDisplayed().assertIsEnabled().performClick()
        val resumeSent = runCatching {
            compose.waitUntil(15_000) { fixture.requests.any { it.optString("method") == "session.control" && it.optJSONObject("params")?.optString("action") == "goal.resume" } }
        }.isSuccess
        assertTrue("Resume was not sent: attached=${fixture.client.nativeChatBound("chat-a")}, status=${vm.chat.value.status}, notice=${vm.goalEditor.value.notice}, methods=${fixture.requests.map { it.optString("method") }}", resumeSent)
        compose.waitUntil(15_000) { vm.chat.value.plan.goal?.optString("status") == "active" }
        assertEquals("Synthetic loop", vm.chat.value.plan.loop?.optString("prompt"))
    }

    /**
     * 312: Hermes' own control update brings a goal, a loop and a heartbeat to a chat opened as a person opens one, each with its own
     * card and its own Pause operation, and all three come back from the saved copy.
     */
    @Test fun aLoopAndAHeartbeatEachGetTheirOwnCardAndPause() = withVm { vm, fixture ->
        fixture.canonicalAuthority = true
        compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm, beacon = false) } } }
        openWatchedChat(vm)
        assertNull("A chat Hermes holds no control for shows no card", vm.chat.value.plan.loop)
        // What Hermes has persisted for the chat (tui_gateway/methods_session_control.py:143-164), and the update it publishes after a change
        // (gateway/session_control_actions.py:249). The three modes arrive together, in one frame.
        val snapshot = json(
            "goal" to json("title" to "Tidy the inbox", "status" to "active", "turns_used" to 2, "max_turns" to 12,
                "contract" to json("success" to "Inbox empty", "constraints" to JSONArray()), "subgoals" to JSONArray(), "gates" to JSONArray()),
            "loop" to json("prompt" to "Watch the inbox", "status" to "active", "mode" to "interval", "interval_seconds" to 600,
                "current_delay" to 600, "times" to 0, "until" to JSONObject.NULL, "max_ticks" to 0, "ticks_fired" to 3,
                "created_at" to 0, "last_fired_at" to 0, "next_due_at" to 0, "awaiting_response" to false, "deferred_by_goal" to false),
            "heartbeat" to json("prompt" to "Check the calendar", "status" to "active", "interval_seconds" to 900,
                "created_at" to 0, "last_fired_at" to 0, "fire_count" to 2),
            "revision" to "fixture-312", "updated_at" to 0)
        fixture.controlSnapshots["chat-a"] = snapshot
        // A tool sets them while a reply runs (gateway/local_viewer_events.py:185): the update comes on that reply's own stream.
        fixture.persistTerminalMessages = true; fixture.persistCanonicalUserRows = true
        compose.onNodeWithTag("message-input").performTextInput("Watch the inbox for me")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.activeRuntimeForTest() != null }
        fixture.emitNativeEvent("session.control.update", json("control" to snapshot))
        compose.waitUntil(15_000) {
            vm.chat.value.plan.goal?.optString("status") == "active" && vm.chat.value.plan.loop?.optString("status") == "active" &&
                vm.chat.value.plan.heartbeat?.optString("status") == "active"
        }
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply"))
        compose.waitUntil(20_000) { vm.chat.value.streamId.isBlank() }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat-control-heartbeat").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Watch the inbox").assertExists()
        compose.onNodeWithText("Check the calendar").assertExists()
        compose.onNodeWithTag("chat-control-loop-stop").assertExists()
        compose.onNodeWithTag("chat-control-heartbeat-clear").assertExists()
        assertEquals("No control is sent before he asks for one", emptyList<String>(), sentControl(fixture))
        // The goal's Pause is the goal's, and it names it on the wire.
        compose.onNodeWithTag("goal-pause").assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitUntil(15_000) { sentControl(fixture) == listOf("goal.pause") }
        compose.waitUntil(15_000) { vm.chat.value.plan.goal?.optString("status") == "paused" }
        // The loop's Pause is the loop's: its own card, its own action, and Hermes' answer repaints all three.
        compose.onNodeWithTag("chat-control-loop-pause").assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitUntil(15_000) { sentControl(fixture) == listOf("goal.pause", "loop.pause") }
        compose.waitUntil(15_000) { vm.chat.value.plan.loop?.optString("status") == "paused" }
        assertEquals("Check the calendar", vm.chat.value.plan.heartbeat?.optString("prompt"))
        assertEquals("paused", vm.chat.value.plan.goal?.optString("status"))
        compose.waitUntil(15_000) {
            runBlocking { vm.app.cache.read(fixture.scope.session("chat-a"), CHAT_PLAN_KIND) }?.let(::decodeChatPlan)?.let {
                it.loop?.optString("prompt") == "Watch the inbox" && it.heartbeat?.optString("prompt") == "Check the calendar" &&
                    it.goal?.optString("status") == "paused"
            } == true
        }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && selectionJob(vm)?.isCompleted == true }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.plan.heartbeat != null && selectionJob(vm)?.isCompleted == true }
        compose.onNodeWithTag("chat-control-loop").assertIsDisplayed()
        compose.onNodeWithTag("chat-control-heartbeat").assertIsDisplayed()
        compose.onNodeWithTag("goal-resume").assertIsDisplayed()
        // Back in Beacon a goal that ended meanwhile says so at once; the open chat's own watch looks only half a minute later.
        compose.runOnIdle { vm.foreground(false) }
        fixture.controlSnapshots["chat-a"] = fixture.controlSnapshots.getValue("chat-a").copy().apply { put("revision", "fixture-ended").getJSONObject("goal").put("status", "done") }
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(15_000) { vm.chat.value.plan.goal?.optString("status") == "done" }
    }

    @Suppress("UNCHECKED_CAST")
    private fun pendingSends(vm: BeaconViewModel) =
        BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as MutableMap<String, PendingSend>

    private fun seedUnconfirmed(vm: BeaconViewModel, fixture: NativeExperienceFixture, receipt: PendingSend) {
        val scope = fixture.scope.session("chat-a")
        runBlocking { vm.app.cache.write(scope, "pending", receipt.encode(), protected = true) }
        compose.runOnIdle {
            pendingSends(vm)[scope.key] = receipt
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(uncertain = receipt.id, status = "", queued = emptyList())
        }
    }

    private fun clearUnconfirmed(vm: BeaconViewModel, fixture: NativeExperienceFixture, receipt: PendingSend) {
        val scope = fixture.scope.session("chat-a")
        compose.runOnIdle { pendingSends(vm).remove(scope.key) }
        runBlocking { vm.app.cache.delete(scope, "pending") }
    }

    @Test fun unconfirmedBubbleMenuRemovesWhenResendIsNotSafe() = withVm { vm, fixture ->
        fixture.canonicalAuthority = false
        val scope = fixture.scope.session("chat-a")
        val receipt = PendingSend.create(scope, Draft("Remove this synthetic message", 0, 0, emptyList()))
        seedUnconfirmed(vm, fixture, receipt)
        try {
            compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm, beacon = false) } } }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("queued-bubble:${receipt.id}").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("queued-bubble:${receipt.id}").performTouchInput { longClick() }
            compose.onNodeWithTag("message-copy:${receipt.id}").assertIsDisplayed()
            compose.onNodeWithTag("message-select:${receipt.id}").assertIsDisplayed()
            compose.onAllNodesWithTag("message-resend:${receipt.id}").assertCountEquals(0)
            compose.onNodeWithTag("message-remove:${receipt.id}").assertIsDisplayed().performClick()
            compose.waitUntil(15_000) { vm.chat.value.uncertain.isBlank() && pendingSends(vm)[scope.key] == null }
            assertNull(runBlocking { vm.app.cache.read(scope, "pending") })
        } finally { clearUnconfirmed(vm, fixture, receipt) }
    }

    @Test fun unconfirmedBubbleMenuResendsASafeSendUnderItsOwnIdentity() = withVm { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.receiptsOnlyForAdmissions = true
        val scope = fixture.scope.session("chat-a")
        val receipt = PendingSend.create(scope, Draft("Resend this synthetic message", 0, 0, emptyList()))
        seedUnconfirmed(vm, fixture, receipt)
        try {
            compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm, beacon = false) } } }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("queued-bubble:${receipt.id}").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("queued-bubble:${receipt.id}").performTouchInput { longClick() }
            compose.onNodeWithTag("message-copy:${receipt.id}").assertIsDisplayed()
            compose.onNodeWithTag("message-select:${receipt.id}").assertIsDisplayed()
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-resend:${receipt.id}").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-resend:${receipt.id}").assertIsDisplayed()
            compose.onNodeWithTag("message-remove:${receipt.id}").assertIsDisplayed()
            fun submissions() = fixture.requests.count { it.optString("method") == "prompt.submit" &&
                it.optJSONObject("params")?.optString("submission_id") == receipt.submissionId }
            val before = submissions()
            compose.runOnIdle { vm.resendPendingSend("stale-synthetic-row") }
            compose.waitForIdle()
            assertEquals("a stale row cannot resend the current send", before, submissions())
            compose.onNodeWithTag("message-resend:${receipt.id}").performClick()
            compose.waitUntil(20_000) { submissions() == before + 1 }
            assertEquals(before + 1, submissions())
        } finally { clearUnconfirmed(vm, fixture, receipt) }
    }

    @Test fun unconfirmedBubbleMenuHidesRemoveWhileSendIsStillGoingOut() = withVm { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val receipt = PendingSend.create(scope, Draft("Sending this synthetic message", 0, 0, emptyList()))
        val sending = QueuedMessage("Sending this synthetic message", id = receipt.id, state = "sending", afterRowId = "")
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(
                messages = emptyList(), raw = json("messages" to JSONArray()),
                uncertain = receipt.id, status = "Sending", queued = listOf(sending))
        }
        compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm, beacon = false) } } }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queued-bubble:${receipt.id}").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("queued-bubble:${receipt.id}").performTouchInput { longClick() }
        compose.onNodeWithTag("message-copy:${receipt.id}").assertIsDisplayed()
        compose.onAllNodesWithTag("message-remove:${receipt.id}").assertCountEquals(0)
        compose.onAllNodesWithTag("message-resend:${receipt.id}").assertCountEquals(0)
    }

    @Test fun measureBackgroundReadsForOneMinuteForegroundAndBackground() = withVm { vm, fixture ->
        fixture.canonicalAuthority = true
        fixture.backgroundReadFixture = true
        compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm, beacon = false) } } }
        val methods = setOf("subagent.list", "process.list", "session.active_list")
        compose.waitUntil(30_000) { fixture.requests.any { it.optString("method") == "subagent.list" } }
        // Unfolded the count stands in the title bar.
        compose.waitUntil(30_000) { listOf("chat-activity-strip", "chat-activity-header-count").any { compose.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() } }
        fun snapshot() = fixture.requests.toList().count { it.optString("method") in methods }
        fun detail(from: Int) = fixture.requests.toList().drop(from).filter { it.optString("method") in methods }
            .groupingBy { it.optString("method") }.eachCount().toSortedMap().toString()
        compose.mainClock.autoAdvance = false
        val fgStart = fixture.requests.size
        val fgAt = android.os.SystemClock.elapsedRealtime()
        repeat(60) { android.os.SystemClock.sleep(1_000); compose.mainClock.advanceTimeBy(1_000) }
        val fgElapsed = android.os.SystemClock.elapsedRealtime() - fgAt
        val fgEnd = fixture.requests.size
        val foreground = detail(fgStart)
        val attached = vm.authenticatedScope() == fixture.scope.session("chat-a") && vm.client === fixture.client &&
            vm.ui.value.connected && vm.chat.value.sessionId == "chat-a"
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("bg_read_fixture", "attached=$attached; connected=${vm.ui.value.connected}; session=${vm.chat.value.sessionId}; lifecycle=${compose.activityRule.scenario.state}; methods=${fixture.requests.toList().drop(fgStart).groupingBy { it.optString("method") }.eachCount()}")
        })
        check(attached) { "Synthetic chat detached during foreground measurement" }
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
        val bgStart = fixture.requests.size
        val bgAt = android.os.SystemClock.elapsedRealtime()
        repeat(60) { android.os.SystemClock.sleep(1_000); compose.mainClock.advanceTimeBy(1_000) }
        val bgElapsed = android.os.SystemClock.elapsedRealtime() - bgAt
        val bgEnd = fixture.requests.size
        val background = detail(bgStart)
        val total = snapshot()
        InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
            putString("bg_read_counts", "foreground=$foreground; foreground_ms=$fgElapsed; background=$background; background_ms=$bgElapsed; total=$total; frames=$fgEnd/$bgEnd")
        })
        compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
        compose.mainClock.autoAdvance = true
    }

    @Test fun cameraFlipOnlyAppearsForASharedFlippableCameraAndInvokesItsAction() {
        var call by mutableStateOf(CallState(active = true, state = "listening", cameraSharing = true, cameraCanFlip = true))
        var flips = 0
        compose.setContent { NativeLocalization("en") { BeaconTheme {
            LiveCallSurface(call, CallUiActions({}, {}, { flips++; call = call.copy(cameraRear = true) }, {}, {}, {}),
                motionEnabled = false, onConversation = {}, cameraPreview = {})
        } } }
        compose.onNodeWithTag("beacon-camera-flip").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, flips); assertTrue(call.cameraRear) }
        compose.runOnIdle { call = call.copy(cameraCanFlip = false) }
        compose.onNodeWithTag("beacon-camera-flip").assertDoesNotExist()
        compose.runOnIdle { call = call.copy(cameraCanFlip = true, cameraSharing = false) }
        compose.onNodeWithTag("beacon-camera-flip").assertDoesNotExist()
    }

    @Test fun searchShowsTheHiddenMatchingCallLineAndClearingItRestoresCollapse() {
        var query by mutableStateOf("")
        val lines = (1..6).map { turn -> CallTranscript("call:user:$turn", "user",
            if (turn == 1) "Hidden orchid clue" else "Line $turn", turnId = turn.toString()) }
        compose.setContent { NativeLocalization("en") { BeaconTheme { CallTranscriptRow("call", lines, searchExpanded = query.isNotBlank()) } } }
        compose.onNodeWithText("Hidden orchid clue").assertDoesNotExist()
        compose.runOnIdle { query = "ORCHID" }
        compose.onNodeWithText("Hidden orchid clue").assertIsDisplayed()
        compose.runOnIdle { query = "" }
        compose.onNodeWithText("Hidden orchid clue").assertDoesNotExist()
        compose.onNodeWithTag("call-row-toggle:call").assertExists()
    }

    @Test fun newTask404KeepsItsDraftAndDiscardRemovesTheSavedDraft() {
        val creates = AtomicInteger()
        withVm(makeClient = { fixture -> BeaconClient(fixture.client.auth, null, fixture) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath == "/api/plugins/kanban/tasks" && request.method == "POST") {
                    creates.incrementAndGet()
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(404).message("Fixture")
                        .body("{\"detail\":\"Not Found\"}".toResponseBody("application/json".toMediaType())).build()
                } else chain.proceed(request)
            }
            fixture.configureHttp(builder)
        } }) { vm, _ ->
            compose.setContent { NativeLocalization("en") { BeaconTheme { KanbanScreen(vm) } } }
            compose.waitUntil(5000) { compose.onAllNodes(hasTestTag("kanban-new-task") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("kanban-new-task").assertIsEnabled().performClick()
            compose.waitUntil(5000) { compose.onAllNodesWithTag("kanban-title").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("kanban-title").performTextReplacement("Keep my new task")
            compose.onNodeWithText("Save").performClick()
            compose.waitUntil(5000) { creates.get() == 1 && compose.onAllNodesWithText("Couldn't update this task. Refresh the board and try again.").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("kanban-title").assertTextContains("Keep my new task")
            compose.onNodeWithText("Keep draft").performClick()
            compose.onNodeWithText("Continue saved task draft").assertIsDisplayed().performClick()
            compose.onNodeWithTag("kanban-title").assertTextContains("Keep my new task")
            compose.onNodeWithTag("kanban-discard").performClick()
            compose.onNodeWithText("Continue saved task draft").assertDoesNotExist()
            compose.onNodeWithTag("kanban-title").assertDoesNotExist()
        }
    }

    @Test fun aMissingBoardsDraftOpensAfterLeavingAndReopeningBoard() = withVm { vm, fixture ->
        val kind = "kanban-draft:removed-board"
        runBlocking { app.cache.write(fixture.scope, kind, json("new" to json("id" to "", "key" to "11111111-1111-1111-1111-111111111111",
            "title" to "Words from the missing board")).toString(), protected = true) }
        var opened by mutableStateOf(true)
        try {
            compose.setContent { NativeLocalization("en") { BeaconTheme { if (opened) KanbanScreen(vm) } } }
            val resume = "Continue saved task draft"
            fun continueDraft() {
                compose.waitUntil(10_000) { compose.onAllNodes(hasText(resume) and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(resume).performClick()
                compose.onNodeWithTag("kanban-title").assertTextContains("Words from the missing board")
                compose.onNodeWithText("Choose board").assertIsEnabled()
            }
            continueDraft()
            compose.onNodeWithText("Keep draft").performClick()
            compose.runOnIdle { opened = false }
            compose.waitForIdle()
            compose.runOnIdle { opened = true }
            continueDraft()
            compose.onNodeWithTag("kanban-discard").performClick()
            compose.onNodeWithText(resume).assertDoesNotExist()
        } finally { runBlocking { app.cache.delete(fixture.scope, kind) } }
    }

    @Test fun loadingAnOlderChatPageAddsItsCallWithoutAnOpeningWindowRead() {
        val windows = java.util.concurrent.CopyOnWriteArrayList<String>()
        val before = 1_800_000_100L
        withVm(makeClient = { fixture -> BeaconClient(fixture.client.auth, null, fixture) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val window = request.url.queryParameter("caption_window")
                val page = when {
                    request.url.encodedPath == "/api/sessions/chat-a/messages" && request.url.queryParameter("before_cursor") == "older-cursor" ->
                        json("session_id" to "chat-a", "profile" to fixture.scope.profile, "pagination" to json("has_more" to false),
                            "messages" to JSONArray().put(json("id" to 1, "role" to "user", "content" to "Older written line", "timestamp" to before - 30)))
                    request.url.encodedPath.endsWith("/chat-a/voice-history") && window != null -> {
                        windows += window
                        json("session_id" to "chat-a", "profile" to fixture.scope.profile, "events" to JSONArray().put(json(
                            "call_id" to "old-call", "session_id" to "chat-a", "event_id" to "old-call:user:1", "role" to "user",
                            "text" to "Words from an older call", "caption_at_ms" to (before - 15) * 1000, "duration_s" to 185)))
                    }
                    else -> return@addInterceptor chain.proceed(request)
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .apply { if (window != null) header("X-Beacon-Caption-Window", window) }
                    .body(page.toString().toResponseBody("application/json".toMediaType())).build()
            }
            fixture.configureHttp(builder)
        } }) { vm, _ ->
            compose.runOnIdle {
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", showSessions = false)
                val row = json("id" to 2, "role" to "user", "content" to "Newest written line", "timestamp" to before)
                val chat = vm.chat.value
                flow<ChatState>(vm, "_chat").value = chat.copy(messages = listOf(Message.from(row, 0, "chat-a")),
                    raw = chat.raw.copy().put("stored_session_id", "chat-a").put("messages", JSONArray().put(row))
                        .put("_history_next_cursor", "older-cursor"))
            }
            compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm) } } }
            compose.onNodeWithText("Newest written line").assertIsDisplayed()
            assertTrue(windows.isEmpty())
            compose.runOnIdle { vm.readOlderTranscript({ it }, uiLocaleFor("en", compose.activity.resources.configuration.locales[0])) }
            val list = compose.onNodeWithTag("conversation-transcript")
            compose.waitUntil(10_000) { vm.olderTranscript.value?.loading == false }
            list.performScrollToNode(hasTestTag("call-row-toggle:old-call"))
            compose.onNodeWithTag("call-row-toggle:old-call").performClick()
            compose.onNodeWithText("Words from an older call").assertIsDisplayed()
            assertEquals(listOf("0:${before * 1000}"), windows)
        }
    }

    @Test fun aFailedCaptionReadLeavesOlderWordsAndRetryJoinsAndFindsCallLines() = olderCaptionRetry(withTextPage = true)

    @Test fun backwardScrollRecoversCutCaptionsWithoutAnOlderTextCursor() = olderCaptionRetry(withTextPage = false)

    /** 192 M3: a private call's lines are saved like any other's, and scrolling up brings them. */
    @Test fun backwardScrollRecoversCutCaptionsInAPrivateChat() = olderCaptionRetry(withTextPage = false, privateChat = true)

    private fun olderCaptionRetry(withTextPage: Boolean, privateChat: Boolean = false) {
        val windows = java.util.concurrent.CopyOnWriteArrayList<String>()
        val textReads = AtomicInteger()
        val seam = 1_800_000_100L
        val firstCaption = (seam + 30) * 1000
        fun line(id: String, turn: Int, words: String, at: Long) = json("call_id" to id, "session_id" to "chat-a",
            "event_id" to "$id:user:$turn", "role" to "user", "text" to words, "caption_at_ms" to at, "final" to true)
        val opening = line("crossing", 2, "Opening caption", firstCaption)
        withVm(makeClient = { fixture -> BeaconClient(fixture.client.auth, null, fixture) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                val window = request.url.queryParameter("caption_window")
                var status = 200
                val payload = when {
                    path == "/api/sessions/chat-a/messages" && request.url.queryParameter("before_cursor") == "older-cursor" -> {
                        textReads.incrementAndGet()
                        json("session_id" to "chat-a", "profile" to fixture.scope.profile, "pagination" to json("has_more" to false),
                            "messages" to JSONArray().put(json("id" to 1, "role" to "user", "content" to "Written page arrived", "timestamp" to seam - 60)))
                    }
                    path.endsWith("/chat-a/voice-history") && window != null -> {
                        windows += window
                        if (withTextPage && windows.size == 1) { status = 503; json("detail" to "Unavailable") }
                        else json("session_id" to "chat-a", "profile" to fixture.scope.profile, "truncated" to false,
                            "events" to JSONArray().put(line("failed-call", 1, "Words in the failed call", (seam - 10) * 1000))
                                .put(line("crossing", 1, "Recovered orchid caption", (seam + 10) * 1000)))
                    }
                    else -> return@addInterceptor chain.proceed(request)
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                    .apply { if (window != null && status == 200) header("X-Beacon-Caption-Window", window) }
                    .body(payload.toString().toResponseBody("application/json".toMediaType())).build()
            }
            fixture.configureHttp(builder)
        } }) { vm, fixture ->
            val receipts = json("calls" to JSONArray().put(json("id" to "failed-call", "conversation_id" to "chat-a",
                "direction" to "outgoing", "state" to "failed", "started_at" to seam - 11)), "next" to null)
            fixture.callHistoryResponse = receipts
            compose.runOnIdle {
                vm.screens.set(fixture.scope, CALL_HISTORY_KEY, receipts)
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", showSessions = false)
                val row = json("id" to 2, "role" to "user", "content" to "Newest written line", "timestamp" to seam)
                val chat = vm.chat.value
                flow<ChatState>(vm, "_chat").value = chat.copy(privateChat = privateChat, messages = listOf(Message.from(row, 0, "chat-a")),
                    callMessages = listOf(requireNotNull(CallTranscript.from(opening, "chat-a", "crossing"))),
                    raw = chat.raw.copy().put("stored_session_id", "chat-a").put("messages", JSONArray().put(row))
                        .put("voice_transcripts", JSONArray().put(opening)).put("voice_transcripts_available", true)
                        .put("voice_transcripts_truncated", true).put("_history_next_cursor", if (withTextPage) "older-cursor" else ""))
            }
            compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm) } } }
            compose.onNodeWithText("Newest written line").assertIsDisplayed()
            assertTrue(windows.isEmpty())
            val list = compose.onNodeWithTag("conversation-transcript")
            list.performTouchInput { swipeDown() }
            if (withTextPage) {
                compose.waitUntil(10_000) { compose.onAllNodesWithTag("older-history-status").filter(hasAnyDescendant(hasText("Retry"))).fetchSemanticsNodes().isNotEmpty() }
                list.performScrollToNode(hasText("Written page arrived"))
                compose.onNodeWithText("Written page arrived").assertIsDisplayed()
                list.performScrollToNode(hasTestTag("older-history-status"))
                compose.onNode(hasText("Retry") and hasAnyAncestor(hasTestTag("older-history-status"))).performClick()
            }
            compose.waitUntil(10_000) { windows.size == if (withTextPage) 2 else 1 }
            compose.waitUntil(10_000) { vm.olderTranscript.value?.loading == false }
            assertEquals(List(if (withTextPage) 2 else 1) { "0:$firstCaption" }, windows)
            assertEquals(if (withTextPage) 1 else 0, textReads.get())
            list.performScrollToNode(hasTestTag("call-row-toggle:failed-call"))
            compose.onAllNodesWithTag("call-row-toggle:failed-call").assertCountEquals(1)
            compose.onNodeWithTag("call-row-toggle:failed-call").performClick()
            compose.onNodeWithText("Words in the failed call").assertExists()
            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.onNode(hasSetTextAction() and hasText("Find in chat")).performTextInput("orchid")
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Recovered orchid caption").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("1 of 1").assertExists()
        }
    }

    @Test fun tappingApprovalsInABrowsedChatNeverResumesIt() = withVm { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { NativeApprovalMenu(vm, enabled = true) } } }
        compose.waitUntil(5000) {
            val approvals = vm.data.value["picker:approvals"]
            approvals?.let { it.string("profile_mode") == "manual" && it.optBoolean("session_status_known") && !it.optBoolean("session_bypass") } == true &&
                "picker:approvals" !in vm.refreshing.value
        }
        // The browsed chat shows its own saved choice (not YOLO), never Unknown, and still never resumes.
        compose.onNodeWithContentDescription("Approvals: Ask for risky ones").assertIsDisplayed().performClick()
        compose.onNodeWithTag("approval-ask").assertExists()
        lateinit var read: kotlinx.coroutines.Job
        compose.runOnIdle { read = vm.loadChatApprovals() }
        runBlocking { kotlinx.coroutines.withTimeout(5000) { read.join() } }
        assertTrue(fixture.requests.none { it.string("method") in setOf("session.resume", "session.create", "prompt.submit") })
    }

    @Test fun sourceCopyHidesPrivatePathsAndBranchRetainsTheAttachmentReference() = withVm { vm, fixture ->
        val source = "Please describe this image.\n@image:/workspace/fixture.png"
        val clipboard = app.getSystemService(ClipboardManager::class.java)
        val priorClip = clipboard.primaryClip
        try {
            compose.runOnIdle {
                val row = json("id" to "source-message", "role" to "user", "content" to source)
                val state = vm.chat.value
                fixture.sessions.getValue("chat-a").put("messages", JSONArray().put(row))
                state.raw.put("messages", JSONArray().put(row))
                flow<ChatState>(vm, "_chat").value = state.copy(messages = listOf(Message.from(row, 0, "chat-a")))
            }
            compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm) } } }
            // A hold on the message's file card opens the message menu too, not the file.
            compose.onNodeWithTag("history-attachment-image").performTouchInput { longClick() }
            compose.onNodeWithTag("message-copy:source-message").performClick()
            compose.runOnIdle { assertEquals("Please describe this image.", clipboard.primaryClip?.getItemAt(0)?.text?.toString()) }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:source-message").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("message-bubble:source-message").performTouchInput { longClick() }
            compose.onNodeWithTag("message-actions-more:source-message").performClick()
            compose.onNodeWithText("Branch from here").performClick()
            compose.waitUntil(10000) { fixture.sessions.keys.any { it.startsWith("branch-") } }
            val branched = fixture.sessions.entries.single { it.key.startsWith("branch-") }.value
            assertEquals(source, branched.getJSONArray("messages").getJSONObject(0).string("content"))
        } finally { if (priorClip != null) clipboard.setPrimaryClip(priorClip) else clipboard.clearPrimaryClip() }
    }

    @Test fun leavingAndReenteringChatDoesNotRepeatTheFailedCallRedirect() = withVm { vm, fixture ->
        var shown by mutableStateOf(true)
        compose.runOnIdle { app.calls.update { CallState(callId = "failed-call", failureReason = "Check the API key", conversationScope = fixture.scope.session("chat-b")) } }
        compose.setContent { NativeLocalization("en") { BeaconTheme { if (shown) ChatScreen(vm) else Text("Elsewhere") } } }
        compose.waitUntil(10000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        compose.runOnIdle { shown = false; vm.selectSession("chat-a") }
        compose.waitUntil(10000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        compose.runOnIdle { shown = true }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals("chat-a", vm.chat.value.sessionId) }
    }
}
