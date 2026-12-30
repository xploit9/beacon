package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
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
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/**
 * fixrev-queue2 (UX-REVIEW-FINAL-129 P0-1): a message leaving the tray, on the REAL paths with motion on: a Steer tap, the box's Send, Retry on
 * a message that was not sent, and the drain when a reply ends. Frame by frame (the test clock paused, real time passing for the view model), a
 * leaving message is never drawn as Not sent, the tray's count never drops while it is still shown, and it is never drawn twice: once the chat
 * shows it as its own bubble (with no ghost in flight), the tray holds no copy of it. Each frame is logged (QD_TRACE) for the record.
 * P1-4: an offline send in the open chat is said once, by its own row. Synthetic words only.
 */
class QueueDepartureUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }
    private fun shell(command: String): String {
        val pfd = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).bufferedReader().use { it.readText().trim() }
    }
    private fun motionOn(block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale 1")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    /** BusyTurnSendUiTest's harness: the fixture Hermes (canonical: it names each turn's admission, so a turn's end is proven), chat-a open. */
    private fun withFixture(canonical: Boolean = true, language: String = "en", fontScale: Float = 1f, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) = motionOn {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = canonical }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val cacheScopes = listOf(scope, fixture.scope.session("chat-b"))
        val cacheKinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a", "live:runtime-chat-b", "live:chat-b")
        val cacheEntries = cacheScopes.flatMap { savedScope -> cacheKinds.map { savedScope to it } } +
            listOf(fixture.scope to OFFLINE_OUTBOX_KIND, fixture.scope to QUEUED_OUTBOX_KIND, fixture.scope to "selected-session")
        val priorCache = runBlocking { cacheEntries.associateWith { (savedScope, kind) -> app.cache.read(savedScope, kind) } }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                cacheEntries.forEach { (savedScope, kind) -> app.cache.delete(savedScope, kind) }
            }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent {
                val density = androidx.compose.ui.platform.LocalDensity.current
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, fontScale),
                    androidx.compose.ui.platform.LocalLayoutDirection provides if (language == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr) {
                    NativeLocalization(language) { BeaconTheme(dark = true) { rendered.value?.let { ChatScreen(it) } } }
                }
            }
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            block(vm, fixture)
        } finally {
            compose.mainClock.autoAdvance = true
            fixture.releasePromptAcknowledgement()
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                cacheScopes.forEach(app.cache::forgetRecentSession)
                cacheEntries.forEach { entry -> priorCache[entry]?.let { app.cache.write(entry.first, entry.second, it, true) } ?: app.cache.delete(entry.first, entry.second) }
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun submits(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("text") }

    @Test fun aTakenQueueRowStaysInHistoryOnReopen() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val alreadyTaken = QueuedMessage("Synthetic taken queue message", id = "taken-box-row", submissionId = "taken-submission")
        val stillWaiting = QueuedMessage("Synthetic waiting queue message", held = "Send when ready.")
        fixture.sessions.getValue(scope.session).getJSONArray("messages").put(json("row_id" to 9001, "role" to "user",
            "text" to alreadyTaken.text, "display_metadata" to json("submission_id" to alreadyTaken.submissionId)))
        runBlocking {
            app.cache.write(scope, "draft", Draft(queued = listOf(alreadyTaken, stillWaiting)).encode(), protected = true)
            app.cache.write(scope, "session", fixture.snapshot(scope.session).apply { remove("runtime_session_id") }.toString())
        }
        val firstBox = kotlinx.coroutines.CompletableDeferred<List<QueuedMessage>>()
        compose.runOnIdle {
            vm.afterRestoredBoxPaintForTest = { if (it == scope) firstBox.complete(queueBoxItems(vm.chat.value.queued)) }
            field(vm, "cachedOwnerScope", fixture.scope)
            field(vm, "client", null)
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState(projectionReady = false)
            vm.selectSession(scope.session, reopen = true)
        }
        val painted = runBlocking { kotlinx.coroutines.withTimeout(15_000) { vm.awaitSelection(); firstBox.await() } }
        assertEquals(listOf(stillWaiting.id), painted.map { it.id })
        val saved = runBlocking { Draft.decodeStored(checkNotNull(app.cache.read(scope, "draft"))) }
        assertEquals(listOf(stillWaiting.id), queueBoxItems(saved.queued).map { it.id })
        compose.onNodeWithText(alreadyTaken.text).assertIsDisplayed()
        assertTrue(submits(fixture).isEmpty())
    }

    @Test fun aNewerChatCopySettlesTheSavedBoxBeforeTheChatOpens() = withFixture { _, fixture ->
        val scope = fixture.scope.session("chat-b")
        val taken = QueuedMessage("Synthetic taken in another chat", submissionId = "copy-submission")
        val waiting = QueuedMessage("Synthetic still waiting", held = "Send when ready.")
        val transcript = fixture.snapshot(scope.session).apply { remove("runtime_session_id") }
        val older = transcript.toString()
        transcript.getJSONArray("messages").put(json("row_id" to 9001, "role" to "user", "text" to taken.text,
            "display_metadata" to json("submission_id" to taken.submissionId)))
        runBlocking {
            val stale = JSONObject(Draft(queued = listOf(taken, waiting)).encode()).put("beacon_transfer_id", "fixture-transfer")
            app.cache.write(scope, "draft", stale.toString(), protected = true)
            app.cache.writeSession(scope, transcript.toString())
            app.cache.writeSession(scope, older)
            val saved = checkNotNull(app.cache.read(scope, "draft"))
            assertEquals("fixture-transfer", JSONObject(saved).string("beacon_transfer_id"))
            val queue = Draft.decodeStored(saved).queued
            assertEquals(listOf(waiting.id), queueBoxItems(queue).map { it.id })
            assertEquals("9001", queue.first { it.id == taken.id }.rowId)
        }
    }

    private fun openWatchedChat(vm: BeaconViewModel) {
        compose.runOnIdle { field(vm, "streamWatchMs", 150L); vm.selectSession("chat-a") }
        val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && (watcher.get(vm) as? kotlinx.coroutines.Job)?.isActive == true }
    }
    /** chat-a's first turn, started from the composer; its admission. */
    private fun startCanonicalTurn(vm: BeaconViewModel, fixture: NativeExperienceFixture): String {
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submits(fixture).size == 1 }
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        return fixture.canonicalAdmissions.keys.single()
    }
    /** The turn ends as Hermes ends one: terminal, its rows saved, its done event carrying the proof (BusyTurnSendUiTest.endCanonicalTurn). */
    private fun endCanonicalTurn(fixture: NativeExperienceFixture, admission: String, status: String = "completed") {
        fixture.sessions.getValue("chat-a").getJSONArray("messages")
            .put(json("id" to 9001, "role" to "user", "text" to "Begin a synthetic turn")).put(json("id" to 9002, "role" to "assistant", "text" to "Synthetic reply"))
        fixture.setCanonicalAdmission(admission, "terminal", status)
        val submission = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params").string("submission_id")
        runCatching {
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "admission_id" to admission, "status" to status,
                "persisted_turn" to json("complete" to true, "submission_id" to submission, "user_row_id" to 9001, "user_row_ids" to org.json.JSONArray(listOf(9001)),
                    "final_assistant_row_id" to 9002, "row_ids" to org.json.JSONArray(listOf(9001, 9002)))))
        }
    }
    /** The turn of the message [words] ends as Hermes ends one: its admission terminal, its rows saved, its done event naming its submission. */
    private fun endTurnOf(fixture: NativeExperienceFixture, words: String, userRow: Int, replyRow: Int) {
        val params = fixture.requests.last { it.string("method") == "prompt.submit" && it.getJSONObject("params").string("text") == words }.getJSONObject("params")
        val admission = fixture.canonicalAdmissions.values.maxBy { it.getInt("sequence") }.string("admission_id")
        fixture.sessions.getValue("chat-a").getJSONArray("messages")
            .put(json("id" to userRow, "role" to "user", "text" to words)).put(json("id" to replyRow, "role" to "assistant", "text" to "Synthetic reply to $words"))
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        runCatching {
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply to $words", "admission_id" to admission, "status" to "completed",
                "persisted_turn" to json("complete" to true, "submission_id" to params.string("submission_id"), "user_row_id" to userRow,
                    "user_row_ids" to org.json.JSONArray(listOf(userRow)), "final_assistant_row_id" to replyRow, "row_ids" to org.json.JSONArray(listOf(userRow, replyRow)))))
        }
    }
    /** Queues [words] from the composer while the turn runs (Queue chosen for busy taps). */
    private fun queueWhileReplying(vm: BeaconViewModel, words: String): QueuedMessage {
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == words && it.state == "queued" } && vm.composer.value.text.isBlank() }
        return vm.chat.value.queued.single { it.text == words }
    }

    /** The screen as drawn now (the clock paused mid-departure), kept under files/queue-design-shots/departures. */
    private fun frame(name: String) {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        java.io.File(app.filesDir, "queue-design-shots/departures").apply { mkdirs() }.resolve("$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun tagged(tag: String) = SemanticsMatcher.expectValue(SemanticsProperties.TestTag, tag)
    private fun tagPrefix(prefix: String) = SemanticsMatcher("TestTag starts with $prefix") { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(prefix) == true }
    private fun count(matcher: SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size

    /**
     * Steps frames from [trigger] until the message [id] has settled in the chat (or 360 frames), checking every frame:
     *  - once it is no longer a proven not-sent message, it is never drawn as Not sent;
     *  - the tray's count is the number of rows it shows, and it names none while it folds away empty;
     *  - once the chat draws it (its saved row, `message-bubble:*` with its words, or its own copy not waiting for a ghost) and no ghost flies, the tray
     *    holds no copy of it; while its ghost flies, the tray holds no copy of it either;
     *  - once its ghost has landed, the tray holds no copy of it, and it never flies again;
     *  - while it is out of the box (on its way), the tray never draws it as a waiting row with its controls (`queue-row`, `queue-remove`).
     */
    private fun watchDeparture(vm: BeaconViewModel, id: String, words: String, label: String, everyFrame: Int = 0, onFrame: (Int) -> Unit = {}, trigger: () -> Unit) {
        val trace = StringBuilder()
        val problems = mutableListOf<String>()
        var ghostSeen = false
        var departingFrame = false
        var landed = false
        var settledFrames = 0
        compose.mainClock.autoAdvance = false
        try {
            trigger()
            for (frame in 0 until 360) {
                onFrame(frame)
                val copy = vm.chat.value.queued.firstOrNull { it.id == id }
                compose.mainClock.advanceTimeByFrame()
                Thread.sleep(16)
                val row = count(tagged("queue-row:$id"))
                val remove = count(tagged("queue-remove:$id"))
                val departing = count(tagged("queue-departing:$id"))
                val notSent = count(tagged("queue-not-sent:$id"))
                val ghost = count(tagged("hand-off-ghost:$id"))
                val queuedBubble = count(tagged("queued-bubble:$id"))
                // fixrev-queue2: the phone's own copy is drawn unless it waits for its ghost (then it is hidden and tagged so).
                val waitingTarget = count(tagged("hand-off-waiting:$id"))
                val savedBubble = count(hasAnyAncestor(tagPrefix("message-bubble:")) and hasText(words))
                val rows = count(tagPrefix("queue-row:")) + count(tagPrefix("queue-departing:"))
                val header = compose.onAllNodes(tagged("queue-header"), useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
                    ?.config?.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull().orEmpty()
                val line = "$label f=$frame state=${copy?.state ?: "-"} inBox=${copy?.inBox()} row=$row remove=$remove departing=$departing notSent=$notSent ghost=$ghost " +
                    "queuedBubble=$queuedBubble waiting=$waitingTarget savedBubble=$savedBubble rows=$rows header='$header'"
                trace.append(line).append('\n')
                android.util.Log.i("QD", "QD_TRACE $line")
                if (departing > 0 && !departingFrame) { departingFrame = true; frame("$label-departing") }
                if (frame < everyFrame) frame("$label-f%02d".format(frame))
                if (ghost > 0 && !ghostSeen) frame("$label-flying")
                if (landed && ghost > 0) problems += "f=$frame it flies again after it landed"
                if (ghost > 0) ghostSeen = true
                if (ghostSeen && ghost == 0) landed = true
                val proven = copy != null && (copy.notSent() || copy.fileNotSent() || copy.waitingForConnection())
                if (notSent > 0 && !proven) problems += "f=$frame drawn as Not sent while on its way"
                if (header.isNotBlank() && header.substringAfterLast(", ", "") != if (rows == 0) "" else "$rows") problems += "f=$frame header '$header' with $rows rows shown"
                val drawnBubble = savedBubble + (queuedBubble - waitingTarget).coerceAtLeast(0)
                if (drawnBubble > 0 && ghost == 0 && (row + departing) > 0) problems += "f=$frame drawn twice: its bubble and a tray copy (row=$row departing=$departing)"
                if (ghost > 0 && (row + departing) > 0) problems += "f=$frame drawn twice: its ghost and a tray copy (row=$row departing=$departing)"
                if (ghost > 0 && savedBubble > 0) problems += "f=$frame drawn twice: its ghost and Hermes' saved row"
                if (landed && (row + departing) > 0) problems += "f=$frame a tray copy after its ghost landed"
                if (copy != null && !copy.inBox() && (row + remove) > 0) problems += "f=$frame on its way but drawn as a waiting row with its controls"
                val settled = (copy == null || !copy.inBox()) && (row + departing) == 0 && ghost == 0 && (savedBubble + queuedBubble) > 0
                settledFrames = if (settled) settledFrames + 1 else 0
                if (settledFrames >= 30) break
            }
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitForIdle()
        java.io.File(app.filesDir, "queue-design-shots/traces").apply { mkdirs() }.resolve("$label.txt").writeText(trace.toString())
        assertTrue("$label: settled in the chat (trace in files/queue-design-shots/traces/$label.txt)\n${trace.lines().takeLast(6).joinToString("\n")}", settledFrames >= 30)
        assertEquals("$label: every frame of the departure is clean\n${trace.lines().takeLast(12).joinToString("\n")}", emptyList<String>(), problems.distinct().take(8))
    }

    /** P0-1, the drain: a message queued behind a reply goes when the reply ends; it leaves the tray once, never as Not sent. */
    @Test fun theDrainAtAReplysEndSendsAQueuedMessageOnceAndNeverAsNotSent() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        compose.runOnIdle { field(vm, "streamSilenceMs", 500L); vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        val admission = startCanonicalTurn(vm, fixture)
        val words = "Then compare hotels near the airport"
        val queued = queueWhileReplying(vm, words)
        // The tray has finished opening (its row has a place to fly from): fixrev-queue2's diagnostic found the drain triggered mid-opening on the paused clock,
        // the row clipped to nothing, so no flight was possible.
        compose.waitForIdle()
        compose.onNodeWithTag("queue-row:${queued.id}").assertIsDisplayed()
        watchDeparture(vm, queued.id, words, "drain", everyFrame = 16) { endCanonicalTurn(fixture, admission) }
        assertEquals("sent once", 1, submits(fixture).count { it == words })
    }

    /**
     * Root msg_3131d7be908c: Stop on a running reply holds the message queued behind it (it goes only on the owner's Send, never by itself). The row
     * and the box both say it waits for the owner, and one tap on its Send sends it, once.
     */
    @Test fun aMessageHeldByStopSaysItWaitsForYouAndGoesOnOneTap() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        val admission = startCanonicalTurn(vm, fixture)
        val words = "Then book the airport hotel"
        val queued = queueWhileReplying(vm, words)
        compose.onNodeWithTag("message-stop").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.interrupt" } }
        endCanonicalTurn(fixture, admission, status = "interrupted")
        compose.waitUntil(15_000) { vm.chat.value.queued.single { it.id == queued.id }.held.isNotBlank() }
        compose.waitForIdle()
        frame("held-after-stop")
        Thread.sleep(3_000); compose.waitForIdle()
        assertEquals("held: it does not go by itself", 0, submits(fixture).count { it == words })
        compose.onNodeWithTag("queue-held:${queued.id}", useUnmergedTree = true).assertTextEquals("Waiting for you")
        val header = compose.onNodeWithTag("queue-header", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].first()
        assertEquals("the box says who it waits for", "Waiting for you, 1", header)
        compose.onNodeWithTag("queue-send:${queued.id}").assertIsDisplayed().performClick()
        compose.waitUntil(15_000) { submits(fixture).count { it == words } == 1 }
        Thread.sleep(1_000); compose.waitForIdle()
        assertEquals("one tap sends it once", 1, submits(fixture).count { it == words })
    }

    /**
     * Owner, 30 Nov (Root msg_47e0ddaa28f5): several messages typed and sent while a reply runs each take their own row, oldest first; when the turn
     * ends each goes once and in order, the next after the reply to the one before (the drain's own rule, which this lane does not change).
     */
    @Test fun severalMessagesQueuedWhileAReplyRunsEachGoOnceInOrder() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        val first = startCanonicalTurn(vm, fixture)
        val words = listOf("First of three follow-ups", "Second of three follow-ups", "Third of three follow-ups")
        val queued = words.map { queueWhileReplying(vm, it) }
        assertEquals("each its own row", 3, queued.map { it.id }.toSet().size)
        assertEquals("in the order typed", words, vm.chat.value.queued.filter { it.state == "queued" }.map { it.text })
        compose.waitForIdle()
        val tops = queued.map { compose.onNodeWithTag("queue-row:${it.id}").getUnclippedBoundsInRoot().top.value }
        assertEquals("the box lists them oldest first: $tops", tops.sorted(), tops)
        frame("three-queued")
        endCanonicalTurn(fixture, first)
        var row = 9003
        words.forEachIndexed { i, text ->
            try { compose.waitUntil(30_000) { text in submits(fixture) } }
            catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
                throw AssertionError("not sent: $text; submits=${submits(fixture)} queued=${vm.chat.value.queued.map { it.text + "/" + it.state }}", e)
            }
            Thread.sleep(1_500); compose.waitForIdle()
            assertEquals("each goes once, in order, after the reply to the one before", listOf("Begin a synthetic turn") + words.take(i + 1), submits(fixture))
            endTurnOf(fixture, text, row, row + 1); row += 2
        }
        Thread.sleep(1_500); compose.waitForIdle()
        assertEquals("nothing twice", listOf("Begin a synthetic turn") + words, submits(fixture))
    }

    /** P0-1, Steer: a Steer tap on a waiting row (live: steerQueued) leaves the tray as the owner's message going, never as Not sent. */
    @Test fun aSteerTapLeavesTheTrayOnceAndNeverAsNotSent() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        fixture.steerStatus = "queued"
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startCanonicalTurn(vm, fixture)
        val keep = queueWhileReplying(vm, "Keep this one waiting")
        val words = "Only direct flights, please"
        val steer = queueWhileReplying(vm, words)
        compose.onNodeWithTag("queue-steer:${steer.id}").assertIsDisplayed()
        // Hermes takes a moment to take a steer (here 20 frames): the message is on its way, sending, all that time (0a868e0a's fixture answers at once).
        fixture.holdSteerAcknowledgement = true
        watchDeparture(vm, steer.id, words, "steer", onFrame = { if (it == 20) fixture.releasePromptAcknowledgement() }) {
            compose.onNodeWithTag("queue-steer:${steer.id}").performClick() }
        assertEquals("steered once", 1, fixture.requests.count { it.string("method") == "session.steer" })
        assertEquals("the other one still waits", "queued", vm.chat.value.queued.single { it.id == keep.id }.state)
    }

    /** P0-1, in Arabic at 1.3: the same Steer departure, right to left and at the largest text the app supports here. */
    @Test fun inArabicAt13ASteerTapLeavesTheTrayOnceAndNeverAsNotSent() = withFixture(language = "ar", fontScale = 1.3f) { vm, fixture ->
        openWatchedChat(vm)
        fixture.steerStatus = "queued"
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startCanonicalTurn(vm, fixture)
        queueWhileReplying(vm, "أبقِ هذه في الانتظار")
        val words = "رحلات مباشرة فقط من فضلك"
        val steer = queueWhileReplying(vm, words)
        compose.onNodeWithTag("queue-steer:${steer.id}").assertIsDisplayed()
        fixture.holdSteerAcknowledgement = true
        watchDeparture(vm, steer.id, words, "steer-ar-large", onFrame = { if (it == 20) fixture.releasePromptAcknowledgement() }) {
            compose.onNodeWithTag("queue-steer:${steer.id}").performClick() }
        assertEquals("steered once", 1, fixture.requests.count { it.string("method") == "session.steer" })
    }

    /** P0-1, Send: the box's Send on an idle chat (the explicit drain) sends its message out of the tray once, never as Not sent. */
    @Test fun theBoxsSendLeavesTheTrayOnceAndNeverAsNotSent() = withFixture(canonical = false) { vm, fixture ->
        // No chat watcher here: its passive drain would send the waiting message before its Send is tapped (the red run's setup timed out on that).
        val words = "Book the window seat"
        val waiting = QueuedMessage(words, createdAt = System.currentTimeMillis() - 30_000)
        // Send drains the saved box (outbox 736146da; checkpointNow keeps the saved queue), so the row is saved first, as the aRetry case does.
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", Draft(queued = listOf(waiting)).encode(), true) }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(waiting)) }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queue-send:${waiting.id}").fetchSemanticsNodes().isNotEmpty() }
        watchDeparture(vm, waiting.id, words, "send") { compose.onNodeWithTag("queue-send:${waiting.id}").performClick() }
        assertEquals("sent once", listOf(words), submits(fixture))
    }

    /**
     * P0-1, Send, when Hermes answers a moment later (here 10 frames): the phone's own copy shows first, then Hermes' saved row takes its place
     * before the ghost flies. From then on the saved row is the message: the tray lets its copy go in the same frame, and nothing flies to the
     * copy that went (g11's Send run drew the tray copy beside the saved row for 5 frames).
     */
    @Test fun aSendWhoseRowHermesSavesAMomentLaterIsNeverDrawnTwice() = withFixture(canonical = false) { vm, fixture ->
        val words = "Book the aisle seat"
        val waiting = QueuedMessage(words, createdAt = System.currentTimeMillis() - 30_000)
        // As above: the Send drains the saved row.
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", Draft(queued = listOf(waiting)).encode(), true) }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(waiting)) }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queue-send:${waiting.id}").fetchSemanticsNodes().isNotEmpty() }
        fixture.holdPromptAcknowledgement = true
        watchDeparture(vm, waiting.id, words, "send-later", onFrame = { if (it == 10) fixture.releasePromptAcknowledgement() }) {
            compose.onNodeWithTag("queue-send:${waiting.id}").performClick() }
        assertEquals("sent once", listOf(words), submits(fixture))
    }

    /** Runs [send] with this phone's storage held from the moment Hermes' saved row of [words] joins the chat: that row alone is the message. */
    private fun drawnOnceWhileStorageWaits(vm: BeaconViewModel, words: String, send: () -> Unit) {
        val storage = ProjectionCache::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as Mutex
        val held = java.util.concurrent.atomic.AtomicBoolean()
        // Unconfined: it asks for the lock inside the update that adds the row, before the send's next write can.
        val hold = CoroutineScope(Dispatchers.Unconfined).launch {
            vm.chat.first { chat -> chat.messages.any { it.role == "user" && it.text == words } }
            storage.withLock { held.set(true); awaitCancellation() }
        }
        try {
            send()
            compose.waitUntil(15_000) { held.get() && count(hasAnyAncestor(tagPrefix("message-bubble:")) and hasText(words)) > 0 }
            compose.waitForIdle()
            assertEquals("Hermes' row, the phone's own copy, the tray", Triple(1, 0, 0), Triple(count(hasAnyAncestor(tagPrefix("message-bubble:")) and hasText(words)),
                count(tagPrefix("queued-bubble:")), count(tagPrefix("queue-row:")) + count(tagPrefix("queue-departing:"))))
        } finally { hold.cancel() }
    }

    @Test fun aSlowPhoneNeverDrawsAMessageSentFromTheBoxTwice() = withFixture(canonical = false) { vm, fixture ->
        val words = "Book the middle seat"
        val waiting = QueuedMessage(words, createdAt = System.currentTimeMillis() - 30_000)
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", Draft(queued = listOf(waiting)).encode(), true) }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(waiting)) }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queue-send:${waiting.id}").fetchSemanticsNodes().isNotEmpty() }
        drawnOnceWhileStorageWaits(vm, words) { compose.onNodeWithTag("queue-send:${waiting.id}").performClick() }
    }

    @Test fun aSlowPhoneNeverDrawsATypedMessageTwice() = withFixture(canonical = false) { vm, _ ->
        val words = "Book the front seat"
        drawnOnceWhileStorageWaits(vm, words) { compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() } }
    }

    /** P0-1, Retry: a message Hermes did not take goes again on Retry; from the tap on it is drawn as going, never as Not sent again. */
    @Test fun aRetryLeavesTheTrayOnceAndIsNotDrawnAsNotSentWhileItGoes() = withFixture { vm, fixture ->
        val words = "Remind me to pack a charger"
        val refused = QueuedMessage(words, state = "settled", outcome = "cancelled", createdAt = System.currentTimeMillis() - 30_000, admissionId = "admission-refused")
        // Saved before the chat opens, as QueueBoxUiTest's Retry does since outbox 736146da (Retry reads the saved row).
        runBlocking { app.cache.write(fixture.scope.session("chat-a"), "draft", Draft(queued = listOf(refused)).encode(), true) }
        openWatchedChat(vm)
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queue-retry:${refused.id}").fetchSemanticsNodes().isNotEmpty() }
        watchDeparture(vm, refused.id, words, "retry") { compose.onNodeWithTag("queue-retry:${refused.id}").performClick() }
        assertEquals("sent once", listOf(words), submits(fixture))
    }

    /**
     * P1-4: a Send with no connection waits in the open chat's tray, and its own row says Offline; the app does not say it a second time
     * ("Not sent yet. It goes when Hermes is back."). The line stays for messages waiting in other chats (LinkAndStreamLossUiTest).
     */
    @Test(timeout = 150_000) fun anOfflineSendInTheOpenChatIsSaidOnceByItsRow() = withFixture { vm, fixture ->
        fixture.holdReady.set(Int.MAX_VALUE)
        // Since steer part 5 (6418f91c) the open chat keeps its socket; the send must open a new one to meet the network that never answers.
        compose.runOnIdle { vm.client?.closeNative() }
        compose.runOnIdle { vm.notice(""); vm.composer(TextFieldValue("Synthetic offline words")); vm.send() }
        compose.waitUntil(45_000) { vm.chat.value.queued.singleOrNull()?.waitingForConnection() == true }
        val waiting = vm.chat.value.queued.single()
        Thread.sleep(1_000); compose.waitForIdle()
        // Hermes answers here and only its live link does not, so the phone is not offline.
        compose.onNodeWithTag("queue-not-sent:${waiting.id}", useUnmergedTree = true).assertTextEquals("Waiting")
        assertNotEquals("its row says it; no second line", OFFLINE_SEND_NOTICE, vm.ui.value.notice)
        fixture.holdReady.set(0)
    }
}
