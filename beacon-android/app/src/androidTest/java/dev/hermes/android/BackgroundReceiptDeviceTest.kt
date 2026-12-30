package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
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
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.ui.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * Row 232 on a device: the receipt of a background run or a side question says it is still running, can be put away whether or not Hermes ever
 * ends the task (a killed one never does), and gives way to its answer, which survives a process restart. A put-away receipt stays gone through
 * a look already on its way and a late answer frame. An ordinary Stop leaves a pending steer unconfirmed, never a Retry for a message that may
 * have arrived. Row 474: the turn's one Learned card. Synthetic fixture and device UI only; no service, model or network.
 *
 * The cases marked "old app" also run against the saved app from before the fix, so they call only what that app has and judge the screen.
 */
class BackgroundReceiptDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shown = mutableStateOf<BeaconViewModel?>(null)
    private val stores = mutableListOf<ViewModelStore>()
    private val clients = mutableListOf<BeaconClient>()

    private val prompt = "Begin a synthetic turn"
    private val question = "summarise my inbox"
    private val sideQuestion = "which plan is shorter"
    private val sideAnswer = "The synthetic city plan."
    private val answer = "Three synthetic plans, one clear choice."

    @Suppress("UNCHECKED_CAST") private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }
    private fun await(vm: BeaconViewModel, fixture: NativeExperienceFixture, what: String, timeoutMs: Long = 30_000, condition: () -> Boolean) {
        try { compose.waitUntil(timeoutMs, condition) }
        catch (error: Throwable) {
            throw AssertionError("$what: stream=${vm.chat.value.streamId} status=${vm.chat.value.status} words=${vm.composer.value.text} notice=${vm.ui.value.notice} asking=${vm.askingBeside()} " +
                "notes=${vm.chat.value.learningNotes.map { it.id + "/" + it.kind + "/pending=" + it.detail.optBoolean("pending") }} " +
                "box=${vm.chat.value.queued.map { it.kind + "/" + it.state + "/" + it.outcome }} " +
                "requests=${fixture.requests.filterNot { "notifications/events" in it.string("path") }.takeLast(12).map { it.string("method") + " " + it.string("path") }}", error)
        }
    }
    private fun waiting(note: LearningNote) = note.detail.optBoolean("pending")
    private fun drawn(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun says(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun tagged(prefix: String) = compose.onAllNodes(SemanticsMatcher("tag starts with $prefix") {
        it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true
    }, useUnmergedTree = true).fetchSemanticsNodes().size

    /** The row the owner put away stays saved with his decision, and nothing on the screen draws it. */
    private fun assertPutAway(vm: BeaconViewModel, note: LearningNote) {
        compose.onNodeWithTag("side-answer:${note.id}").assertDoesNotExist()
        val saved = vm.chat.value.learningNotes.first { it.id == note.id }
        assertEquals("the decision is saved with the row", "dismissed", noteDecision(saved))
        assertEquals("the heading stays", question, saved.detail.getString("question"))
    }
    private fun awaitPutAway(vm: BeaconViewModel, fixture: NativeExperienceFixture, note: LearningNote) {
        await(vm, fixture, "The row was never put away") { vm.chat.value.learningNotes.any { it.id == note.id && noteDecision(it) == "dismissed" } }
        assertPutAway(vm, note)
    }

    private fun promptSubmits(fixture: NativeExperienceFixture) = fixture.requests.count { it.string("method") == "prompt.submit" }

    /** A held look, a stream frame and the saved copy all land off the test thread: give the phone a moment before asserting absence. */
    private fun settle(ms: Long = 1_000) { Thread.sleep(ms); compose.waitForIdle() }

    private fun withFixture(block: (NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        // Motion follows the phone's "Remove animations" setting; still frames keep the live row deterministic.
        val shell = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shellRun(command: String): String = shell.executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }
        val priorAnimatorScale = shellRun("settings get global animator_duration_scale")
        shellRun("settings put global animator_duration_scale 0")
        val fixture = NativeExperienceFixture()
        runBlocking { app.auth.persist(fixture.client.auth) }
        // An earlier case may have left a saved note or a saved frame for this fixture chat.
        forgetChats(fixture)
        compose.setContent {
            val current = shown.value
            if (current != null) key(current) {
                val settings by current.data.collectAsState()
                val prefs by current.preferences.collectAsState()
                CompositionLocalProvider(LocalBeaconSettings provides (settings["profile-settings"] ?: JSONObject()), LocalAssistantName provides prefs.assistantName) {
                    NativeLocalization("en") { BeaconTheme(dark = true) { NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(current) } } } }
                }
            }
        }
        try { block(fixture) } finally {
            compose.runOnUiThread { stores.forEach { it.clear() }; clients.forEach { it.closeNative() }; fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.preferences.updateData { prior }; app.auth.remove(fixture.scope.origin) }
            shellRun(if (priorAnimatorScale == "null" || priorAnimatorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $priorAnimatorScale")
            forgetChats(fixture)
        }
    }

    private fun forgetChats(fixture: NativeExperienceFixture) = runBlocking {
        listOf("chat-a", "chat-b").forEach { id ->
            listOf("session", "draft", "pending", "running-turn", LEARNING_NOTES_KIND).forEach { app.cache.delete(fixture.scope.session(id), it) }
        }
    }

    /** A view model signed in to the fixture; with [showing] that chat is already open, as in a running app. */
    private fun newViewModel(store: ViewModelStore, fixture: NativeExperienceFixture, client: BeaconClient, showing: String? = null): BeaconViewModel {
        stores += store
        lateinit var vm: BeaconViewModel
        compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
        compose.runOnIdle {
            field(vm, "originGeneration", 100)
            field(vm, "client", client)
            field(vm, "cachedOwnerScope", fixture.scope)
            app.calls.ownerScope = fixture.scope
            flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, profile = fixture.scope.profile, authenticated = true, owner = fixture.scope.owner, tab = "Chat",
                connected = true, restoringSession = false, initialChatReady = true, bootstrap = json("voice" to json("available" to false)), sessions = fixture.sessions.keys.sorted().map(fixture::snapshot))
            if (showing != null) {
                field(vm, "sourceScope", fixture.scope.session(showing))
                val snapshot = fixture.snapshot(showing).apply { remove("runtime_session_id") }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = showing, title = snapshot.string("title"), raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, showing) })
            }
        }
        return vm
    }

    /** The task Hermes' own background session holds: still running without [ended], or ended with the answer it stored (none when null). */
    private fun storeBackgroundRun(fixture: NativeExperienceFixture, ended: Boolean, answer: String? = null) {
        val messages = JSONArray()
        if (answer != null) messages.put(json("role" to "assistant", "display_content" to answer, "content" to answer, "timestamp" to 1_767_225_640.020))
        fixture.sessions[fixture.backgroundTask] = json("session_id" to fixture.backgroundTask, "stored_session_id" to fixture.backgroundTask,
            "info" to json("title" to "Background run", "source" to "background", "started_at" to 1_767_225_600.0, "last_active" to 1_767_225_640.0)
                .apply { if (ended) put("ended_at", 1_767_225_640.0) },
            "messages" to messages, "running" to false)
    }

    /** The process dies: a new view model, a new client, and only what was saved left from the first. */
    private fun restart(store: ViewModelStore, fixture: NativeExperienceFixture): BeaconViewModel {
        compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
        val client = fixture.clientFor(app.auth.read(fixture.scope.origin), app.auth).also(clients::add)
        return newViewModel(ViewModelStore(), fixture, client).also { openChat(it, fixture) }
    }
    private fun openChat(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.runOnIdle { shown.value = vm; vm.selectSession("chat-a", reopen = true) }
        await(vm, fixture, "The saved chat never opened") { vm.chat.value.sessionId == "chat-a" && vm.chat.value.messages.isNotEmpty() }
    }

    /** A running turn in chat-a, so the composer offers its background action. */
    private fun runningTurn(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val before = promptSubmits(fixture)
        // As Hermes: the question is saved under the row number its answer names.
        fixture.persistTerminalMessages = true
        compose.runOnIdle { shown.value = vm; vm.composer(TextFieldValue(prompt)); vm.send() }
        await(vm, fixture, "Prompt not delivered") { promptSubmits(fixture) > before && vm.chat.value.streamId.isNotBlank() }
        fixture.persistTerminalMessages = false
    }

    /** Asks on the side and waits for Hermes to take the question; the app before the fix draws no receipt for it. */
    private fun askOnSide(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.runOnIdle { vm.composer(TextFieldValue(sideQuestion)); vm.askOnSide() }
        await(vm, fixture, "The side question never reached Hermes") {
            fixture.requests.any { it.string("method") == "prompt.btw" } && vm.composer.value.text.isBlank()
        }
    }

    /** A steer Hermes took into the running turn, and the Stop that ended that turn before it was saved. */
    private fun stoppedSteer(vm: BeaconViewModel, fixture: NativeExperienceFixture): QueuedMessage {
        runningTurn(vm, fixture)
        // Hermes takes the guidance into the running turn, as agent/interrupt_control.steer answers.
        fixture.steerStatus = "queued"
        compose.runOnIdle { vm.composer(TextFieldValue("Make it shorter")); vm.steer() }
        await(vm, fixture, "The steer never reached the box") { vm.chat.value.queued.any { it.kind == "steer" && it.openSteer() } }
        val id = vm.chat.value.queued.first { it.kind == "steer" }.id
        compose.runOnIdle { vm.cancel() }
        await(vm, fixture, "Stop never reached Hermes", 15_000) { fixture.requests.any { it.string("method") == "session.interrupt" } }
        fixture.nativeTurnStatus = "idle"
        fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("row_id" to 9002, "role" to "assistant", "text" to "Stopped here", "interrupted" to true))
        fixture.emitNativeEvent("message.complete", json("status" to "interrupted"))
        await(vm, fixture, "The stopped steer was never settled") { vm.chat.value.queued.any { it.id == id && it.unconfirmedSteer() } }
        return vm.chat.value.queued.first { it.id == id }
    }

    private fun askInBackground(vm: BeaconViewModel, fixture: NativeExperienceFixture): LearningNote {
        compose.runOnIdle { vm.composer(TextFieldValue(question)); vm.runInBackground() }
        await(vm, fixture, "The running receipt never appeared") { vm.chat.value.learningNotes.any(::waiting) }
        return vm.chat.value.learningNotes.first(::waiting)
    }

    /** Hermes ends the foreground turn with its saved reply, so the receipt is the only thing the chat still shows as running. */
    private fun endTurn(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.nativeTurnStatus = "idle"
        fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("row_id" to 9001, "role" to "assistant", "text" to "Synthetic reply"))
        fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "status" to "completed"))
        await(vm, fixture, "The foreground turn never ended") { vm.chat.value.streamId.isBlank() }
    }

    /** A task Hermes ended with nothing to show stops saying it runs, keeps its heading, and can be put away. */
    @Test fun aReceiptSaysItRunsAndAClosedTaskSaysSoAndCanBePutAway() = withFixture { fixture ->
        val vm = newViewModel(ViewModelStore(), fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        val receipt = askInBackground(vm, fixture)
        assertEquals("background:${fixture.backgroundTask}", receipt.id)
        // The structure first, so this case's red is the closed task and not the wording (the wording is asserted by its own case below).
        assertTrue("a receipt Hermes accepted is pending", waiting(receipt))
        endTurn(vm, fixture)

        // The task ended unseen, with no stored answer: the receipt must stop saying it runs.
        storeBackgroundRun(fixture, ended = true)
        compose.runOnIdle { vm.foreground(false); vm.foreground(true) }
        await(vm, fixture, "The closed task kept saying it runs") { vm.chat.value.learningNotes.none { it.id == receipt.id && waiting(it) } }
        val closed = vm.chat.value.learningNotes.first { it.id == receipt.id }
        assertEquals("the heading is the words the owner asked", question, closed.text)
        assertEquals("the heading stays", question, closed.detail.getString("question"))
        assertTrue("a closed task says so", closed.detail.optBoolean("failed"))
        compose.onNodeWithTag("side-answer-state:${receipt.id}").assertTextEquals("No answer came back")
        compose.onNodeWithTag("side-answer-dismiss:${receipt.id}").performClick()
        awaitPutAway(vm, fixture, receipt)
    }

    /**
     * Root's ruling on 232: a killed task never gets an ended_at, so a receipt still running is dismissible too. A look already on its way
     * to Hermes when the owner puts the row away must not draw the answer it finds then, and the reopened chat must not have it either.
     */
    @Test fun aStillRunningReceiptCanBePutAwayAndItsOwnLateLookDoesNotBringItBack() = withFixture { fixture ->
        val store = ViewModelStore()
        val vm = newViewModel(store, fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        val receipt = askInBackground(vm, fixture)
        endTurn(vm, fixture)
        storeBackgroundRun(fixture, ended = false)
        assertFalse("Hermes is still running this task", fixture.sessions.getValue(fixture.backgroundTask).getJSONObject("info").has("ended_at"))
        compose.onNodeWithTag("side-answer-state:${receipt.id}").assertTextEquals("Running in background...")

        // The look reaches Hermes before the owner puts the row away, and answers only after he has.
        fixture.holdHistoryFor = fixture.backgroundTask
        compose.runOnIdle { vm.foreground(false); vm.foreground(true) }
        assertTrue("the recovery look never reached Hermes", fixture.historyReadHeld.await(30, java.util.concurrent.TimeUnit.SECONDS))
        compose.onNodeWithTag("side-answer-dismiss:${receipt.id}").performClick()
        awaitPutAway(vm, fixture, receipt)

        // Hermes ends the task with its answer while that look is held: the look now sees ended_at and reads the answer it left.
        storeBackgroundRun(fixture, ended = true, answer = answer)
        fixture.releaseHeldHistory.countDown()
        await(vm, fixture, "The held look never read the stored answer") {
            fixture.requests.any { it.string("method") == "GET" && it.string("path") == "/api/sessions/${fixture.backgroundTask}/messages" }
        }
        settle()
        assertPutAway(vm, receipt)
        assertNotEquals("the answer found later never replaced the row", answer, vm.chat.value.learningNotes.first { it.id == receipt.id }.text)

        // The reopened chat has only what was saved: still nothing.
        val restarted = restart(store, fixture)
        settle()
        assertPutAway(restarted, receipt)
    }

    /** The receipt's own late answer can also arrive as a stream frame: put away mid-reply, it draws nothing, while another task's does. */
    @Test fun aLateAnswerFrameNeverRedrawsAReceiptTheOwnerPutAway() = withFixture { fixture ->
        val vm = newViewModel(ViewModelStore(), fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        val receipt = askInBackground(vm, fixture)
        compose.onNodeWithTag("side-answer-dismiss:${receipt.id}").performClick()
        awaitPutAway(vm, fixture, receipt)

        fixture.emitNativeEvent("background.complete", json("text" to answer, "task_id" to fixture.backgroundTask))
        settle()
        assertPutAway(vm, receipt)
        assertNotEquals("a late answer does not replace the row the owner put away", answer,
            vm.chat.value.learningNotes.first { it.id == receipt.id }.text)
        fixture.emitNativeEvent("background.complete", json("text" to "Another synthetic answer", "task_id" to "bg_232000001"))
        await(vm, fixture, "a live background answer for another task was swallowed") {
            vm.chat.value.learningNotes.any { it.id == "background:bg_232000001" }
        }
    }

    /** The answer Hermes stored replaces the receipt, and reopening the process finds it still there. */
    @Test fun anAnswerReplacesTheReceiptAndSurvivesARestart() = withFixture { fixture ->
        val store = ViewModelStore()
        val vm = newViewModel(store, fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        val receipt = askInBackground(vm, fixture)
        // The pending receipt says it runs in the owner's language, never by reading an English prefix back.
        compose.onNodeWithTag("side-answer-state:${receipt.id}").assertTextEquals("Running in background...")
        endTurn(vm, fixture)
        storeBackgroundRun(fixture, ended = true, answer = answer)
        compose.runOnIdle { vm.foreground(false); vm.foreground(true) }
        await(vm, fixture, "The stored answer never replaced the receipt") {
            vm.chat.value.learningNotes.any { it.id == receipt.id && it.text == answer && !waiting(it) }
        }
        assertEquals("the answer keeps its heading", question, vm.chat.value.learningNotes.first { it.id == receipt.id }.detail.getString("question"))

        // A tap on the receipt that lands as the answer takes its place does not put the answer away unread.
        compose.runOnIdle { vm.dismissBackgroundReceipt(receipt) }
        settle()
        assertTrue("the answer stays on screen", says(answer))

        val restarted = restart(store, fixture)
        await(restarted, fixture, "The saved answer was lost on reopen") { says(answer) }
    }

    /** Old app: a live background answer that names no question keeps the owner's words above it. */
    @Test fun aLiveAnswerWithoutAQuestionKeepsTheOwnersWordsOnScreen() = withFixture { fixture ->
        val vm = newViewModel(ViewModelStore(), fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        askInBackground(vm, fixture)
        await(vm, fixture, "The receipt never showed the question") { says(question) }
        fixture.emitNativeEvent("background.complete", json("text" to answer, "task_id" to fixture.backgroundTask))
        await(vm, fixture, "The live answer never showed") { says(answer) }
        assertTrue("the owner's words stay above the answer", says(question))
    }

    /** Old app: the reply ends before the side answer comes. Hermes keeps that answer only in the chat's event ring, and the app finds it there. */
    @Test fun aSideAnswerThatComesAfterTheReplyEndedIsReadFromTheRing() = withFixture { fixture ->
        fixture.replayNamesWholeRing = true
        val store = ViewModelStore()
        val vm = newViewModel(store, fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        askOnSide(vm, fixture)
        endTurn(vm, fixture)
        fixture.retainNativeEvent(requireNotNull(fixture.activeRuntimeForTest()), "btw.complete",
            json("task_id" to fixture.sideTask, "question" to sideQuestion, "text" to sideAnswer))
        compose.runOnIdle { vm.foreground(false); vm.foreground(true) }
        await(vm, fixture, "The side answer never showed") { says(sideAnswer) }
        assertTrue("the owner's words stay above the answer", says(sideQuestion))
        settle()
        val restarted = restart(store, fixture)
        await(restarted, fixture, "The side answer was lost on reopen") { says(sideAnswer) }
    }

    /** Old app: both answers land while another chat is open, and that reply ends. No look can find them in this fixture, so only the saved copy shows them on return. */
    @Test fun answersThatLandWhileAnotherChatIsOpenAreThereOnReturn() = withFixture { fixture ->
        val vm = newViewModel(ViewModelStore(), fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        askInBackground(vm, fixture)
        askOnSide(vm, fixture)
        val runtime = fixture.activeRuntimeForTest()
        compose.runOnIdle { vm.selectSession("chat-b") }
        await(vm, fixture, "The other chat never opened") { vm.chat.value.sessionId == "chat-b" && vm.chat.value.messages.isNotEmpty() }
        assertEquals("the first chat's reply is still the one Hermes streams", runtime, fixture.activeRuntimeForTest())
        fixture.emitNativeEvent("btw.complete", json("task_id" to fixture.sideTask, "question" to sideQuestion, "text" to sideAnswer))
        fixture.emitNativeEvent("background.complete", json("task_id" to fixture.backgroundTask, "text" to answer))
        endTurn(vm, fixture)
        settle()
        assertFalse("another chat never shows them", says(sideAnswer) || says(answer))
        compose.runOnIdle { vm.selectSession("chat-a") }
        await(vm, fixture, "The background answer was lost while another chat was open") { says(answer) }
        await(vm, fixture, "The side answer was lost while another chat was open") { says(sideAnswer) }
    }

    /**
     * The reply is over and the side answer is not there yet: the card says it runs, and after ten minutes that no answer came, also when the
     * ring cannot be read. An answer that comes later still takes its place.
     */
    @Test fun aWaitingSideQuestionSaysItRunsAndGivesUpAfterTenMinutes() = withFixture { fixture ->
        fixture.replayNamesWholeRing = true
        val vm = newViewModel(ViewModelStore(), fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        askOnSide(vm, fixture)
        endTurn(vm, fixture)
        val id = "btw:${fixture.sideTask}"
        fun look() {
            val reads = fixture.requests.count { it.string("method") == "session.events.since" }
            compose.runOnIdle { vm.foreground(false); vm.foreground(true) }
            await(vm, fixture, "The ring was never read") { fixture.requests.count { it.string("method") == "session.events.since" } > reads }
            settle()
        }
        look()
        compose.onNodeWithTag("side-answer-state:$id").assertTextEquals("Running")
        compose.onNodeWithTag("side-answer-dismiss:$id").assertContentDescriptionEquals("Dismiss: $sideQuestion")
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.let { chat ->
                chat.copy(learningNotes = chat.learningNotes.map { if (it.id == id) it.copy(at = it.at - SIDE_ANSWER_WAIT_MS) else it })
            }
        }
        fixture.replayNamesWholeRing = false
        look()
        compose.onNodeWithTag("side-answer-state:$id").assertTextEquals("No answer came back")
        fixture.replayNamesWholeRing = true
        fixture.retainNativeEvent(requireNotNull(fixture.activeRuntimeForTest()), "btw.complete",
            json("task_id" to fixture.sideTask, "question" to sideQuestion, "text" to sideAnswer))
        look()
        assertTrue("the late answer takes the card's place", says(sideAnswer))
    }

    /**
     * Old app, the owner's own case: he puts the row away while the reply still runs, the app is killed, and neither the reopened chat nor
     * the answer that ends the task draws it again. The second task's answer proves the late frames do reach the reopened chat.
     */
    @Test fun aPutAwayReceiptStaysGoneThroughARestartWhileTheReplyRuns() = withFixture { fixture ->
        val store = ViewModelStore()
        val vm = newViewModel(store, fixture, fixture.client, showing = "chat-a")
        runningTurn(vm, fixture)
        val card = "side-answer:" + askInBackground(vm, fixture).id
        await(vm, fixture, "The receipt was never drawn") { drawn(card) }
        compose.onNodeWithTag(card.replace("side-answer:", "side-answer-dismiss:")).performClick()
        await(vm, fixture, "Dismiss left the card on screen") { !drawn(card) }
        settle()

        val restarted = restart(store, fixture)
        fixture.emitNativeEvent("background.complete", json("text" to answer, "task_id" to fixture.backgroundTask))
        fixture.emitNativeEvent("background.complete", json("text" to "Another synthetic answer", "task_id" to "bg_232000001"))
        await(restarted, fixture, "The late frames never reached the reopened chat") { drawn("side-answer:background:bg_232000001") }
        assertFalse("the answer that ends the task brought the put-away card back", drawn(card))
    }

    /**
     * Old app: a chat the owner reopens while Hermes still works never turns a stopped steer into Not sent with a Retry, and the row Hermes
     * saves afterwards is the one row it becomes.
     */
    @Test fun aReopenedChatNeverCallsAStoppedSteerNotSentWhileHermesStillWorks() = withFixture { fixture ->
        val vm = newViewModel(ViewModelStore(), fixture, fixture.client, showing = "chat-a")
        val steer = stoppedSteer(vm, fixture)

        // Hermes works again and has saved no row for the steer: the reopened chat must not decide what became of it.
        fixture.nativeTurnStatus = "working"
        val reads = fixture.compactedHistoryReads.get()
        openChat(vm, fixture)
        await(vm, fixture, "The reopened chat never read the whole history") { fixture.compactedHistoryReads.get() > reads }
        settle(2_000)
        assertEquals("nothing says the steer was not sent", 0, tagged("queue-not-sent:"))
        assertEquals("no Retry while Hermes works", 0, tagged("queue-retry:"))

        // Hermes saved the row and went idle: the copy becomes that row, drawn once.
        fixture.nativeTurnStatus = "idle"
        fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("row_id" to 9004, "role" to "user", "content" to steer.text))
        openChat(vm, fixture)
        await(vm, fixture, "The saved row never took the steer's copy") {
            vm.chat.value.queued.any { it.id == steer.id && it.state == "sent" && it.rowId == "9004" }
        }
    }

    /** The 30 s look at a stopped steer goes on while this chat's next reply runs, so the row Hermes saved is found before that reply ends. */
    @Test fun aStoppedSteerIsConfirmedWhileTheNextReplyStillRuns() = withFixture { fixture ->
        val vm = newViewModel(ViewModelStore(), fixture, fixture.client)
        openChat(vm, fixture)
        val steer = stoppedSteer(vm, fixture)
        runningTurn(vm, fixture)
        // Hermes ran the leftover steer before his next question, so its row stands in front of that one.
        val rows = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        val asked = rows.getJSONObject(rows.length() - 1)
        assertEquals("the running turn's question is the newest row", "user", asked.optString("role"))
        rows.put(rows.length() - 1, json("row_id" to 9004, "role" to "user", "content" to steer.text)).put(asked)
        await(vm, fixture, "The look never confirmed the steer", 60_000) { vm.chat.value.queued.any { it.id == steer.id && it.rowId == "9004" } }
        assertTrue("the next reply is still running", vm.chat.value.streamId.isNotBlank())
    }

    /** An ordinary Stop settles a pending steer as unconfirmed, never as Not sent with a Retry. */
    @Test fun stopLeavesAPendingSteerUnconfirmedWithoutRetry() = withFixture { fixture ->
        val steer = stoppedSteer(newViewModel(ViewModelStore(), fixture, fixture.client, showing = "chat-a"), fixture)
        assertFalse("a Stop alone never proves the steer did not arrive", steer.notSent())
        assertFalse("nothing offers to send it again", steer.inBox())
    }

    /** A line as 1.2.10 saved it: Hermes' words without their facts. */
    private fun plainSkillLine(id: String, done: String, at: Long) = LearningNote(id, "Skill '${id.first()}' $done", at, "skill")
    private fun saveLines(fixture: NativeExperienceFixture, notes: List<LearningNote>) =
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), LEARNING_NOTES_KIND, encodeLearningNotes(notes), protected = true) }

    /** Taken before the checks, so an old app leaves its picture too. */
    private fun keepShot(name: String) {
        settle()
        val shot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val folder = java.io.File(app.getExternalFilesDir(null), "learned-474").apply { mkdirs() }
        java.io.File(folder, "$name.png").outputStream().use { shot.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        shot.recycle()
    }

    /** Row 474, old app: "Open" on a skill row that 1.2.10 saved opens the Skills page. */
    @Test fun openOnASkillRowSavedBy1210OpensTheSkillsPage() = withFixture { fixture ->
        saveLines(fixture, listOf(plainSkillLine("a1", "patched", System.currentTimeMillis() - 60_000)))
        val vm = newViewModel(ViewModelStore(), fixture, fixture.client)
        openChat(vm, fixture)
        await(vm, fixture, "The Learned card never showed") { drawn("event-card:a1") }
        compose.onNodeWithTag("event-card:a1").performClick()
        keepShot("old-row-open")
        compose.onNodeWithText("Open").performClick()
        await(vm, fixture, "Open did not open the Skills page", 10_000) { vm.ui.value.tab == "More" && vm.ui.value.morePage == "Skills" }
        settle()
        assertEquals("the chat gave way to the page", 0, tagged("learned-card:"))
    }

    /**
     * Row 474, old app: the owner's screenshot with synthetic names, among it lines 1.2.10 saved without their facts. One collapsed Learned card
     * with one row for each skill, no plain line beside it, and the same after a restart.
     */
    @Test fun oneCollapsedLearnedCardHoldsTheTurnAndStaysCollapsedAfterARestart() = withFixture { fixture ->
        var at = System.currentTimeMillis() - 60_000
        fun note(id: String, action: String) = LearningNote(id, "Skill '${id.first()}' $action", ++at, "skill", json("name" to id.take(1), "action" to action))
        fun plain(id: String, done: String) = plainSkillLine(id, done, ++at)
        val notes = buildList {
            add(note("a1", "write_file")); add(plain("a2", "patched"))
            for (i in 1..15) {
                add(if (i == 1) note("b1", "create") else if (i == 5) plain("b5", "written") else note("b$i", if (i % 2 == 0) "write_file" else "patch"))
                if (i == 7) add(note("a3", "patch"))
            }
            add(note("c1", "patch"))
        }
        saveLines(fixture, notes)
        fun assertOneCollapsedCard(vm: BeaconViewModel) {
            await(vm, fixture, "The Learned card never showed") { tagged("learned-card:") > 0 }
            settle()
            assertEquals("one card for the turn", 1, tagged("learned-card:"))
            assertEquals("no plain line beside the card", 0, tagged("learning-line:"))
            assertEquals("one row for each skill", 3, tagged("learned-row:"))
            for ((id, face) in listOf("a1" to "Skill updated · a", "b1" to "New skill · b", "c1" to "Skill updated · c"))
                compose.onNodeWithTag("event-face:$id", useUnmergedTree = true).assertTextEquals(face)
            assertEquals("the rows are closed", 0, compose.onAllNodesWithText("updated 14 times", useUnmergedTree = true).fetchSemanticsNodes().size)
        }
        val store = ViewModelStore()
        val vm = newViewModel(store, fixture, fixture.client)
        openChat(vm, fixture)
        await(vm, fixture, "The Learned card never showed") { tagged("learned-card:") > 0 }
        keepShot("one-learned-card")
        assertOneCollapsedCard(vm)
        compose.onNodeWithTag("event-card:b1").performClick()
        compose.onNodeWithText("updated 14 times", useUnmergedTree = true).assertExists()
        assertOneCollapsedCard(restart(store, fixture))
    }
}
