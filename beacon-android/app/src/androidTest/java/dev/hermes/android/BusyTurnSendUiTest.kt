package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.*
import dev.hermes.android.data.changeBox
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.MoreScreen
import dev.hermes.android.ui.TranscriptScrollProbe
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/** Real chat controls with a synthetic native authority and held acknowledgements. */
class BusyTurnSendUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val showSettings = mutableStateOf(false)
    private val rendered = mutableStateOf<BeaconViewModel?>(null)
    /** Arabic, right to left, at 1.3 text scale (the UX brief's second look). */
    private val arabicLarge = mutableStateOf(false)

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    /**
     * REVIEW-DELTA7-129 NIT 5: the fixed row ids this class seeds as saved rows. A real Hermes never reuses a row id (messages.id is
     * AUTOINCREMENT), so a phone-sent time an earlier run wrote for one of these must not reach this case's rows; the fixture's reset keeps
     * its narrower scope, and this class clears its own ids here.
     */
    private val seededRowIds = listOf(12, 21, 43, 44, 900, 2000, 2001, 9001, 9002, 9102, 970001, 970002, 970011, 970012, 990001)

    private fun withFixture(canonical: Boolean = false, catalogUnavailable: Boolean = false, seed: (NativeExperienceFixture) -> Unit = {},
        savedSignIn: Boolean = false, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = canonical; commandCatalogFailure = catalogUnavailable; seed(this) }
        fixture.clearMessageTimes(seededRowIds)
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val cacheScopes = listOf(scope, fixture.scope.session("chat-b"), fixture.scope.session("chat-c"))
        // live-turn: the turn a chat last painted, which a warm switch reads beside its session; a leftover one made a later reopen follow that turn
        // and skip the receipt proof (the full class failed aSettle, theWaitingRowKeepsItsRunningLine and aReopenedChatSendsItsQueueOnTheSocketItLookedOn).
        val cacheKinds = listOf("pending", "draft", "session", "running-turn", "live-turn", "live:runtime-chat-a", "live:chat-a",
            "live:runtime-chat-b", "live:chat-b", "live:runtime-chat-c", "live:chat-c")
        // The account's outbox list too (CHATQA-121 follow-up 5: a lost answer lists its chat), so no test leaves it to the next.
        val cacheEntries = cacheScopes.flatMap { savedScope -> cacheKinds.map { savedScope to it } } +
            listOf(fixture.scope to OFFLINE_OUTBOX_KIND, fixture.scope to QUEUED_OUTBOX_KIND)
        val priorCache = runBlocking { cacheEntries.associateWith { (savedScope, kind) -> app.cache.read(savedScope, kind) } }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                cacheEntries.forEach { (savedScope, kind) -> app.cache.delete(savedScope, kind) }
            }
            val admission = checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission)
            fixture.client.markAuthPersisted(admission)
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            val installed = if (savedSignIn) fixture.freshClientFor(runBlocking { app.auth.read(fixture.scope.origin) }, app.auth) else fixture.client
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", installed)
                field(vm, "cachedOwnerAdmission", admission)
                field(vm, "profileSwitchClientFactoryForTest", { auth: dev.hermes.android.data.AuthContext -> fixture.freshClientFor(auth, app.auth) })
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent {
                val arabic = arabicLarge.value
                val density = androidx.compose.ui.platform.LocalDensity.current
                androidx.compose.runtime.CompositionLocalProvider(
                    androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, if (arabic) 1.3f else density.fontScale),
                    androidx.compose.ui.platform.LocalLayoutDirection provides if (arabic) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.platform.LocalLayoutDirection.current) {
                    NativeLocalization(if (arabic) "ar" else "en") { BeaconTheme { rendered.value?.let { current -> if (showSettings.value) MoreScreen(current) else ChatScreen(current) } } }
                }
            }
            block(vm, fixture)
        } finally {
            fixture.releasePromptAcknowledgement()
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                cacheEntries.forEach { entry -> priorCache[entry]?.let { app.cache.write(entry.first, entry.second, it, true) } ?: app.cache.delete(entry.first, entry.second) }
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun startTurn(vm: BeaconViewModel, fixture: NativeExperienceFixture, hold: Boolean = false, runtime: String = "runtime-chat-a") {
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdPromptAcknowledgement = hold
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val first = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals(runtime, first.string("session_id"))
        assertEquals("default", first.string("profile"))
        assertEquals("Begin a synthetic turn", first.string("text"))
        if (hold) {
            assertTrue("The first acknowledgement is still held", fixture.holdPromptAcknowledgement)
            fixture.releasePromptAcknowledgement()
        }
        compose.waitUntil(15_000) { vm.chat.value.streamId == runtime && fixture.liveCollectorSubscriptions.get() > 0 }
    }

    private fun awaitCatalogFailure(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.waitUntil(15_000) {
            fixture.requests.any { it.string("method") == "commands.catalog" } &&
                vm.data.value["slash:catalog"]?.string("_error")?.isNotBlank() == true && "slash:catalog" !in vm.refreshing.value
        }
    }

    private fun openWatchedChat(vm: BeaconViewModel, id: String = "chat-a") {
        compose.runOnIdle { field(vm, "streamWatchMs", 150L); vm.selectSession(id) }
        val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == id && vm.chat.value.projectionReady && (watcher.get(vm) as? Job)?.isActive == true }
    }

    /** Enough rows that the transcript is a scrolled list, not one screen. */
    private fun seedLongChat(fixture: NativeExperienceFixture, pairs: Int = 18) {
        val rows = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        repeat(pairs) { i ->
            rows.put(json("role" to "user", "text" to "Seed question $i", "row_id" to 2_000L + i * 2))
            rows.put(json("role" to "assistant", "text" to "Seed answer $i.\n\nA short paragraph with enough height to make the transcript scroll.", "row_id" to 2_001L + i * 2))
        }
    }

    @Test fun aSlowSlashPrefillKeepsTheNextDraft() = withFixture { vm, fixture ->
        fixture.commandDispatchResult = json("type" to "prefill", "message" to "Hermes retry text", "notice" to "Retry command completed")
        fixture.holdCommandAcknowledgement = true
        try {
            compose.runOnIdle {
                vm.composer(TextFieldValue("/retry"))
                vm.runSlashCommand("retry")
            }
            compose.waitUntil(10_000) { fixture.hasHeldAcknowledgement() }
            compose.runOnIdle { vm.composer(TextFieldValue("My next draft")) }
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { vm.ui.value.notice == "Retry command completed" }
            compose.runOnIdle { assertEquals("the next draft survives the prefill", "My next draft", vm.composer.value.text) }
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    @Test fun aSlowSlashSendQueuesOnlyTheFilesAtTheTap() = withFixture { vm, fixture ->
        val typed = "/plan Read this document"
        val first = json("id" to "00000000-0000-4000-8000-000000000031", "name" to "first.txt")
        val next = json("id" to "00000000-0000-4000-8000-000000000032", "name" to "next.txt")
        startTurn(vm, fixture)
        fixture.commandDispatchResult = json("type" to "send", "message" to "Expanded plan")
        fixture.holdCommandAcknowledgement = true
        try {
            compose.runOnIdle {
                vm.storeData("slash:catalog", json("commands" to org.json.JSONArray().put(json("name" to "plan"))))
                vm.composer(TextFieldValue(typed))
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(first)
                vm.runSlashCommand("plan", "Read this document")
            }
            compose.waitUntil(10_000) { fixture.hasHeldAcknowledgement() }
            compose.runOnIdle {
                vm.composer(TextFieldValue("My next draft"))
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(first, next)
            }
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.wire == "Expanded plan" } }
            compose.runOnIdle {
                val row = vm.chat.value.queued.single { it.wire == "Expanded plan" }
                assertEquals("only the tap's file is queued", listOf("first.txt"), row.attachments.map { it.string("name") })
                assertEquals(typed, row.text)
                assertEquals("My next draft", vm.composer.value.text)
                assertEquals(listOf(first, next).map { it.toString() }, vm.attachments.value.map { it.toString() })
                assertEquals(1, submits(fixture))
            }
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    @Test fun aSlashAliasProducesTheFinalCommandsAnswerOnce() = withFixture { vm, fixture ->
        fixture.commandReply = { name ->
            when (name) {
                "summary" -> json("type" to "alias", "target" to "rollup")
                "rollup" -> json("type" to "alias", "target" to "report")
                "report" -> json("type" to "exec", "output" to "Final command answer")
                else -> error("Unexpected command $name")
            }
        }
        compose.runOnIdle {
            vm.composer(TextFieldValue("/summary today"))
            vm.runSlashCommand("summary", "today")
        }
        runCatching { compose.waitUntil(10_000) { vm.ui.value.notice == "Final command answer" } }
        val commands = fixture.requests.filter { it.string("method") == "command.dispatch" }.map { it.getJSONObject("params") }
        assertEquals("the alias runs every command through the final target exactly once", listOf("summary", "rollup", "report"), commands.map { it.string("name") })
        assertTrue(commands.all { it.string("arg") == "today" })
        assertEquals("Final command answer", vm.ui.value.notice)
        assertEquals("", vm.composer.value.text)
    }

    @Test fun aSlashAliasCycleStopsBeforeRepeatingACommand() = withFixture { vm, fixture ->
        fixture.commandReply = { name -> json("type" to "alias", "target" to if (name == "report-a") "/report-b" else "report-a") }
        compose.runOnIdle {
            vm.composer(TextFieldValue("/report-a"))
            vm.runSlashCommand("report-a")
        }
        compose.waitUntil(15_000) { vm.ui.value.notice.contains("This command shortcut doesn't work.") }
        val commands = fixture.requests.filter { it.string("method") == "command.dispatch" }
        assertEquals(listOf("report-a", "report-b"), commands.map { it.getJSONObject("params").string("name") })
        assertEquals("/report-a", vm.composer.value.text)
        assertEquals(0, submits(fixture))
    }

    private fun enqueueThroughComposer(text: String) {
        compose.onNodeWithTag("message-input").performTextInput("/queue $text")
        compose.onNodeWithTag("message-send").performClick()
    }

    private fun submits(fixture: NativeExperienceFixture) = fixture.requests.count { it.string("method") == "prompt.submit" }

    /** The words of a message in the chat transcript itself (not the box row above the composer, not the composer). */
    private fun inTranscript(text: String) = hasText(text) and hasAnyAncestor(hasTestTag("conversation-transcript"))

    /** One of the two ticks a message Hermes has taken shows (grey: Hermes has it; blue: a reply is on its way or follows). */
    private fun hasDeliveredTick() = hasTestTag("send-tick:delivered") or hasTestTag("send-tick:answered")

    /**
     * The return from the background before recovery reattached (owner, 24 Nov 19:08): the stream job and its live collector
     * are gone while the chat still shows the running turn (its runtime id and its tool rows). Nothing here writes Hermes.
     */
    private fun loseTheLiveCollector(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val key = fixture.scope.session("chat-a").key
        @Suppress("UNCHECKED_CAST")
        val streams = BeaconViewModel::class.java.getDeclaredField("streams").apply { isAccessible = true }.get(vm) as MutableMap<String, Job>
        @Suppress("UNCHECKED_CAST")
        val clients = BeaconViewModel::class.java.getDeclaredField("streamClients").apply { isAccessible = true }.get(vm) as MutableMap<String, dev.hermes.android.data.BeaconClient>
        val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }.get(vm) as? Job
        compose.waitUntil(15_000) { clients[key] != null && streams[key]?.isActive == true && vm.chat.value.streamId == "runtime-chat-a" }
        // No watcher may quietly put the collector back before the tap: this is the moment between the return and its reattach.
        runBlocking { watcher?.cancelAndJoin(); streams[key]?.cancelAndJoin() }
        compose.runOnIdle { streams.remove(key); clients.remove(key) }
        compose.waitUntil(10_000) { streams[key] == null && clients[key] == null }
        assertEquals("the chat still shows the running turn", "runtime-chat-a", vm.chat.value.streamId)
    }

    private fun queueCanonicalHead(vm: BeaconViewModel, fixture: NativeExperienceFixture): Pair<String, String> {
        fixture.queueNextCanonicalSubmission.set(true)
        enqueueThroughComposer("First queued input")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.state == "accepted" && it.admissionId.isNotBlank() } == true }
        val first = vm.chat.value.queued.single()
        val submitted = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals("chat-a", submitted.string("session_id")); assertEquals("default", submitted.string("profile"))
        assertEquals(first.submissionId, submitted.string("submission_id")); assertTrue(submitted.optBoolean("queued"))
        assertTrue(fixture.canonicalAdmissions.containsKey(first.admissionId))
        enqueueThroughComposer("Second queued input")
        compose.waitUntil(15_000) { vm.chat.value.queued.size == 2 && vm.composer.value.text.isBlank() }
        return first.id to first.admissionId
    }

    @Test fun terminalCanonicalAdmissionWakesTheNextPhoneMessageWithoutManualReview() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("Newer draft stays here")
        fixture.holdPromptAcknowledgement = true
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.any { it.string("method") == "prompt.receipt" && it.getJSONObject("params").string("admission_id") == admission } }
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
        val receipt = fixture.requests.first { it.string("method") == "prompt.receipt" }.getJSONObject("params")
        assertEquals("chat-a", receipt.string("session_id")); assertEquals("default", receipt.string("profile")); assertEquals(admission, receipt.string("admission_id"))
        val second = fixture.requests.filter { it.string("method") == "prompt.submit" }.last().getJSONObject("params")
        assertEquals("chat-a", second.string("session_id")); assertEquals("default", second.string("profile")); assertEquals("Second queued input", second.string("text"))
        assertEquals("settled", vm.chat.value.queued.single { it.id == firstId }.state)
        assertEquals("Newer draft stays here", vm.composer.value.text)
        assertEquals(0, fixture.liveCollectorSubscriptions.get())
    }

    /**
     * Round 13 (T1 left this case unproven): the reply-end case on the canonical fixture, where Hermes names the admission and the finished turn can be proven.
     * A message typed in Queue mode while a reply runs waits in the box and is not a chat bubble; when the reply ends it is sent by itself, exactly once, and
     * moves from the box into the chat, once, with its ticks.
     */
    @Test fun aMessageQueuedWhileAReplyRunsIsSentOnceByItselfWhenTheReplyEndsAndMovesFromTheBoxIntoTheChat() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        // A quiet stream asks Hermes soon, so the end of the turn is found even if the fixture's done event reaches a socket nobody reads.
        compose.runOnIdle { field(vm, "streamSilenceMs", 500L); vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        // A reply is running: the first message started a turn on Hermes and the chat follows its stream.
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submits(fixture) == 1 }
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        val admission = fixture.canonicalAdmissions.keys.single()
        val head = compose.runOnIdle { vm.chat.value.queued.single { it.admissionId == admission } }

        // 1. Typed in Queue mode while the reply runs: it is in the box and not in the chat.
        compose.onNodeWithText("Queue a message…").assertExists()
        compose.onNodeWithTag("message-input").performTextInput("Newer message while it runs")
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Queue")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Newer message while it runs" && it.state == "queued" } && vm.composer.value.text.isBlank() }
        val id = vm.chat.value.queued.single { it.text == "Newer message while it runs" }.id
        compose.onNodeWithTag("queue-box").assertIsDisplayed()
        compose.onNodeWithTag("queue-text:$id").assertTextEquals("Newer message while it runs")
        compose.onAllNodesWithTag("queued-message:$id").assertCountEquals(0)
        compose.onAllNodes(inTranscript("Newer message while it runs"), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("Newer message while it runs").assertCountEquals(1)
        assertEquals("Hermes has only the first message", 1, submits(fixture))
        // It waits for as long as the reply runs: nothing is sent, and it stays in the box and out of the chat.
        runCatching { compose.waitUntil(2_500) { submits(fixture) > 1 } }
        assertEquals("Nothing is sent while the reply runs", 1, submits(fixture))
        compose.onNodeWithTag("queue-text:$id").assertIsDisplayed()
        compose.onAllNodesWithTag("queued-message:$id").assertCountEquals(0)

        // 2. The reply ends, as Hermes ends one: the turn is terminal and its done event carries the proof (both rows are in the saved history).
        val rows = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        rows.put(json("id" to 9001, "role" to "user", "text" to "Begin a synthetic turn")).put(json("id" to 9002, "role" to "assistant", "text" to "Synthetic reply"))
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        runCatching {
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "admission_id" to admission, "status" to "completed",
                "persisted_turn" to json("complete" to true, "user_row_id" to 9001, "user_row_ids" to org.json.JSONArray(listOf(9001)),
                    "final_assistant_row_id" to 9002, "row_ids" to org.json.JSONArray(listOf(9001, 9002)))))
        }
        compose.waitUntil(30_000) { submits(fixture) == 2 }
        runCatching { compose.waitUntil(3_000) { submits(fixture) > 2 } }
        assertEquals("The queued message was sent by itself, exactly once", 2, submits(fixture))
        val sent = fixture.requests.filter { it.string("method") == "prompt.submit" }.last().getJSONObject("params")
        assertEquals("Newer message while it runs", sent.string("text")); assertEquals("chat-a", sent.string("session_id")); assertEquals("default", sent.string("profile"))
        assertNotEquals("a new submission, not the first message again", head.submissionId, sent.string("submission_id"))

        // 3. The box is empty and the message is in the chat, once, with its ticks.
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queue-box").fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithTag("queue-text:$id").assertCountEquals(0)
        compose.waitUntil(15_000) { vm.chat.value.queued.firstOrNull { it.id == id }?.state in setOf("accepted", "sent", "settled") }
        compose.waitUntil(15_000) { compose.onAllNodes(inTranscript("Newer message while it runs"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(inTranscript("Newer message while it runs"), useUnmergedTree = true).assertCountEquals(1)
        compose.onNode(hasDeliveredTick() and hasAnyAncestor(hasTestTag("queued-message:$id")), useUnmergedTree = true).assertExists()
        assertEquals("still exactly one send after the box emptied", 2, submits(fixture))
    }

    private fun retryAfterIdleWithoutStream(failFirstProbe: Boolean) = withFixture { vm, fixture ->
        fixture.nativeTurnStatus = if (failFirstProbe) "idle" else "working"
        fixture.nativeStatusFailure = failFirstProbe
        openWatchedChat(vm)
        val probesBefore = fixture.nativeStatusProbes.size
        enqueueThroughComposer("Wait for the other client")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "queued" && fixture.nativeStatusProbes.size > probesBefore }
        assertEquals(if (failFirstProbe) "failed" else "working", fixture.nativeStatusProbes[probesBefore])
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        fixture.holdPromptAcknowledgement = true
        fixture.nativeStatusFailure = false
        fixture.nativeTurnStatus = "idle"
        compose.waitUntil(10_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val sent = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals("runtime-chat-a", sent.string("session_id")); assertEquals("default", sent.string("profile")); assertEquals("Wait for the other client", sent.string("text"))
        assertTrue(sent.optBoolean("queued"))
        // fix24b shows a working answer as the running reply: that look owns the chat's one collector. A failed look adopts nothing; the send adds none.
        assertEquals(if (failFirstProbe) 0 else 1, fixture.liveCollectorSubscriptions.get())
    }

    @Test fun externallyBusyConversationRetriesWhenItBecomesIdleWithoutAStreamCallback() = retryAfterIdleWithoutStream(false)
    @Test fun failedIdleProbeRetriesWhenTheSameConversationBecomesReachable() = retryAfterIdleWithoutStream(true)

    @Test fun removedHeadIsNotSentWhenItsHeldIdleProbeReturns() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        fixture.holdActiveListAcknowledgement = true
        val before = fixture.requests.count { it.string("method") == "session.active_list" }
        enqueueThroughComposer("Removed while checking")
        compose.waitUntil(10_000) { vm.chat.value.queued.singleOrNull()?.state == "queued" && fixture.requests.count { it.string("method") == "session.active_list" } > before }
        val first = vm.chat.value.queued.single()
        compose.onNodeWithTag("queue-remove:${first.id}").performClick()
        compose.waitUntil(10_000) { vm.chat.value.queued.isEmpty() }
        enqueueThroughComposer("The replacement message")
        compose.waitUntil(10_000) { vm.chat.value.queued.singleOrNull()?.text == "The replacement message" }
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(10_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val submitted = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("text") }
        assertEquals(listOf("The replacement message"), submitted)
    }

    @Test fun heldIdleProbeCannotSendInTheBackground() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        fixture.holdActiveListAcknowledgement = true
        val before = fixture.requests.count { it.string("method") == "session.active_list" }
        enqueueThroughComposer("Wait for the foreground")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "session.active_list" } > before }
        compose.runOnIdle { vm.foreground(false) }
        fixture.releasePromptAcknowledgement()
        compose.waitForIdle()
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        assertEquals("queued", vm.chat.value.queued.single().state)
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(10_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
    }

    @Test fun heldIdleProbeCannotSendAfterChangingConversations() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        fixture.holdActiveListAcknowledgement = true
        val before = fixture.requests.count { it.string("method") == "session.active_list" }
        enqueueThroughComposer("Keep this in chat A")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "session.active_list" } > before }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        fixture.releasePromptAcknowledgement()
        compose.waitForIdle()
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        val sent = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals("runtime-chat-a", sent.string("session_id")); assertEquals("Keep this in chat A", sent.string("text"))
    }

    /**
     * S1d (R3 review #7): the box's Send takes over a passive drain whose turn look never answers. Within its own bound (EXPLICIT_DRAIN_LOOK_MS) it
     * says it could not reach Hermes, nothing is sent meanwhile, and once the held looks answer the message goes at most once.
     */
    @Test fun theBoxSendTakesOverAHungDrainSaysWhyWithinItsBoundAndSendsAtMostOnce() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        fixture.holdActiveListAcknowledgement = true
        val before = fixture.requests.count { it.string("method") == "session.active_list" }
        enqueueThroughComposer("Wait for my tap")
        compose.waitUntil(10_000) { vm.chat.value.queued.singleOrNull()?.state == "queued" && fixture.requests.count { it.string("method") == "session.active_list" } > before }
        val item = vm.chat.value.queued.single()
        compose.runOnIdle { vm.notice("") }
        val tapped = android.os.SystemClock.elapsedRealtime()
        compose.onNodeWithTag("queue-send:${item.id}").performClick()
        compose.waitUntil(EXPLICIT_DRAIN_LOOK_MS + 5_000) { vm.ui.value.notice == "Reconnect before sending. Your draft is kept." }
        val took = android.os.SystemClock.elapsedRealtime() - tapped
        assertTrue("said within its bound: $took ms", took in (EXPLICIT_DRAIN_LOOK_MS - 1_000)..(EXPLICIT_DRAIN_LOOK_MS + 5_000))
        assertEquals("nothing sent while the look hung", 0, submits(fixture))
        assertEquals("queued", vm.chat.value.queued.single { it.id == item.id }.state)
        // The held looks answer now: the cancelled drain sends nothing, and the message goes at most once.
        fixture.holdActiveListAcknowledgement = false
        fixture.releasePromptAcknowledgement()
        Thread.sleep(3_000); compose.waitForIdle()
        assertTrue("never twice: ${submits(fixture)}", submits(fixture) <= 1)
    }

    /** Whether [c] holds an open native socket (its gateway's current connection). */
    private fun holdsSocket(c: dev.hermes.android.data.BeaconClient): Boolean {
        val native = c.javaClass.getDeclaredField("native").apply { isAccessible = true }.get(c)
        return native.javaClass.getDeclaredField("connection").apply { isAccessible = true }.get(native) != null
    }

    /** The chats a profile-switch test made, in both profiles, must not reopen in a later test (each switch lands on a new chat). */
    private fun forgetSwitchChats(fixture: NativeExperienceFixture, chats: List<String>, coderChats: List<String>) = runBlocking {
        val coder = fixture.scope.copy(profile = "coder")
        for (owner in listOf(fixture.scope, coder)) {
            for (kind in listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "conversation-index", OFFLINE_OUTBOX_KIND)) app.cache.delete(owner, kind)
        }
        for (id in chats) for (kind in listOf("client-created-shell", "session", "draft", "pending")) app.cache.delete(fixture.scope.session(id), kind)
        for (id in coderChats) for (kind in listOf("client-created-shell", "session", "draft", "pending")) app.cache.delete(coder.session(id), kind)
    }

    /**
     * S1d (R3 review #4): a profile switch closes the own client it replaces. A new chat's first send rides that client (the socket that created the
     * chat). Closed under it, its answer was lost and the message stayed unknown even after the owner's Check (A/B on 5578). So a client a send waits
     * on closes only once the answer is in. fixrev-send-129 (1.2.9): that late answer, on the kept socket, settles the send by itself: one prompt.submit,
     * one admission, the row saved and shown once, nothing lost across the switch (not in the box, not back in the draft), and the next message is not refused.
     */
    @Test fun aNewChatsFirstSendInFlightAtAProfileSwitchSettlesFromItsLateAnswerNeverLostNeverTwice() = withFixture(canonical = true, savedSignIn = true) { vm, fixture ->
        val chats = mutableListOf<String>()
        val coderChats = mutableListOf<String>()
        try {
            val words = "Synthetic first words of a new chat"
            fixture.persistTerminalMessages = true; fixture.persistCanonicalUserRows = true
            // A same-text decoy in another chat: only the intended chat's stamped row may count.
            fixture.sessions.getValue("chat-b").getJSONArray("messages").put(json("role" to "user", "text" to words, "row_id" to 970_001, "display_metadata" to json("submission_id" to "decoy-submission")))
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            compose.runOnIdle { vm.newChat() }
            compose.waitUntil(15_000) { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            val chat = vm.chat.value.sessionId
            chats += chat
            val owned = vm.client
            fixture.holdPromptAcknowledgement = true
            compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
            compose.waitUntil(15_000) { submitParams(fixture).size == 1 }
            val submission = submitParams(fixture).single().getString("submission_id")
            compose.waitUntil(5_000) { fixture.canonicalAdmissionsFor(submission) == 1 }
            compose.runOnIdle { vm.switchProfile("coder") }
            compose.waitUntil(30_000) { vm.client?.scope?.profile == "coder" && vm.client !== owned && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            coderChats += vm.chat.value.sessionId
            // The switch kept the replaced client's socket for the send; its answer comes now, late, on it, and then that socket closes.
            assertTrue("kept while the send waits for its answer", holdsSocket(requireNotNull(owned)))
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { !holdsSocket(owned) }
            compose.runOnIdle { vm.switchProfile("default") }
            compose.waitUntil(30_000) { vm.client?.scope?.profile == "default" && vm.chat.value.sessionId == chat && vm.chat.value.projectionReady }
            // The late answer settled it: the reopened chat shows Hermes' row once, holds nothing unconfirmed, and asks nothing again.
            awaitSettled(vm, words, 30_000) { vm.chat.value.messages.count { it.role == "user" && it.text == words } == 1 && vm.chat.value.uncertain.isBlank() }
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("one admission", 1, fixture.canonicalAdmissionsFor(submission))
            val stamped = fixture.userRowsIn(chat, words)
            assertEquals("one row in this chat, stamped with its submission", listOf(submission), stamped.map { it.second })
            assertEquals("the chat shows that row", listOf(stamped.single().first), vm.chat.value.messages.filter { it.role == "user" && it.text == words }.map { it.id })
            assertEquals("one prompt.submit, under its own submission: ${submitParams(fixture).map { it.string("submission_id") }}",
                listOf(submission), submitParams(fixture).map { it.getString("submission_id") })
            assertEquals("shown once", 1, chatTimelineMessages(vm.chat.value.messages, vm.chat.value.queued).count { it.text == words })
            assertTrue("not in the box", vm.chat.value.queued.none { it.text == words && it.inBox() })
            assertEquals("not back in the draft", "", vm.composer.value.text)
            // fixrev-send-129: nothing to tap; the chat settles it by itself (Hermes holds it once), and the next message is not refused for it.
            awaitSettled(vm, words, 30_000) { vm.chat.value.uncertain.isBlank() }
            assertEquals("still one admission", 1, fixture.canonicalAdmissionsFor(submission))
            assertEquals("still one prompt.submit", 1, submitParams(fixture).count { it.getString("submission_id") == submission })
            val next = "Synthetic next words"
            compose.runOnIdle { vm.notice(""); vm.composer(TextFieldValue(next)); vm.send() }
            compose.waitUntil(15_000) { submitParams(fixture).any { it.string("text") == next } || vm.chat.value.queued.any { it.text == next } }
            assertNotEquals("Wait for your last message first.", vm.ui.value.notice)
        } finally { forgetSwitchChats(fixture, chats, coderChats) }
    }

    /**
     * S1d (R3 review #4): a send refused on its own client keeps that client's socket (CHAT-121 follow-up 11: a first prompt sent again needs the
     * socket that made the chat). Replaced while the send waited, nothing would use that socket again: it closes once the refusal is in.
     */
    @Test fun aRefusedFirstSendOnAReplacedClientLetsItsSocketGo() = withFixture(canonical = true, savedSignIn = true) { vm, fixture ->
        val chats = mutableListOf<String>()
        val coderChats = mutableListOf<String>()
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            compose.runOnIdle { vm.newChat() }
            compose.waitUntil(15_000) { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            chats += vm.chat.value.sessionId
            val owned = requireNotNull(vm.client)
            fixture.failNextPrompt = 4002 to "Synthetic refusal"
            fixture.holdPromptAcknowledgement = true
            compose.runOnIdle { vm.composer(TextFieldValue("Synthetic words Hermes refuses")); vm.send() }
            compose.waitUntil(15_000) { submitParams(fixture).size == 1 }
            compose.runOnIdle { vm.switchProfile("coder") }
            compose.waitUntil(30_000) { vm.client?.scope?.profile == "coder" && vm.client !== owned && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
            coderChats += vm.chat.value.sessionId
            assertTrue("kept while the send waits for its answer", holdsSocket(owned))
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { !holdsSocket(owned) }
        } finally { forgetSwitchChats(fixture, chats, coderChats) }
    }

    @Test fun foreignAdmissionReceiptCannotReleaseThePhoneQueue() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        fixture.admissionReceiptRefOverride = "chat-b"
        val before = fixture.requests.count { it.string("method") == "prompt.receipt" }
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.receipt" } >= before + 2 }
        assertEquals("accepted", vm.chat.value.queued.single { it.id == firstId }.state)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        fixture.admissionReceiptRefOverride = null
        fixture.holdPromptAcknowledgement = true
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
    }

    @Test fun foreignProfileReceiptCannotReleaseThePhoneQueue() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        fixture.admissionReceiptProfileOverride = "synthetic-foreign-authority"
        val before = fixture.requests.count { it.string("method") == "prompt.receipt" }
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.receipt" } >= before + 2 }
        assertEquals("accepted", vm.chat.value.queued.single { it.id == firstId }.state)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        fixture.admissionReceiptProfileOverride = null
        fixture.holdPromptAcknowledgement = true
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
    }

    @Test fun foreignAdmissionIdCannotReleaseThePhoneQueue() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        fixture.admissionReceiptIdOverride = "other-admission"
        val before = fixture.requests.count { it.string("method") == "prompt.receipt" }
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.receipt" } >= before + 2 }
        assertEquals("accepted", vm.chat.value.queued.single { it.id == firstId }.state)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        fixture.admissionReceiptIdOverride = null
        fixture.holdPromptAcknowledgement = true
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
    }

    @Test fun missingResumeProfileUsesSessionInfoOnTheReceiptSocket() = withFixture(canonical = true) { vm, fixture ->
        fixture.omitCanonicalResumeProfile = true
        openWatchedChat(vm)
        val (_, admission) = queueCanonicalHead(vm, fixture)
        fixture.holdPromptAcknowledgement = true
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
        val info = fixture.requests.first { it.string("method") == "session.info" }.getJSONObject("params")
        assertEquals("chat-a", info.string("session_id")); assertEquals("default", info.string("profile"))
        val methodsBySocket = fixture.nativeSocketMethods.groupBy({ it.first }, { it.second })
        assertTrue(methodsBySocket.values.any { it.containsAll(listOf("session.resume", "session.info", "prompt.receipt")) })
    }

    @Test fun unavailableAuthorityIdentityLeavesAdmissionUnconfirmed() = withFixture(canonical = true) { vm, fixture ->
        fixture.omitCanonicalResumeProfile = true
        fixture.omitCanonicalInfoProfile = true
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        val before = fixture.requests.count { it.string("method") == "session.info" }
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "session.info" } >= before + 2 }
        assertEquals("accepted", vm.chat.value.queued.single { it.id == firstId }.state)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        fixture.omitCanonicalInfoProfile = false
        fixture.holdPromptAcknowledgement = true
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
    }

    @Test fun definiteModelRefusalWaitsForExplicitRetry() = withFixture { vm, fixture ->
        fixture.nativeTurnStatus = "working"
        openWatchedChat(vm)
        // The refusal's own window is the queue and the row the person sent, never every turn status the app reads meanwhile (a background tick's,
        // an idle chat's, the effort read's): only a look at this chat's turn would be the drain retrying the refusal by itself.
        val before = fixture.nativeTurnLooks.size
        enqueueThroughComposer("Keep this model snapshot")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "queued" && fixture.nativeTurnLooks.size > before }
        val item = vm.chat.value.queued.single()
        fixture.sessions.getValue("chat-a").getJSONObject("info").put("model", "different-synthetic-model")
        fixture.nativeTurnStatus = "idle"
        compose.waitUntil(10_000) { vm.ui.value.notice == "The model changed. Pick this message's model to send it." && vm.chat.value.queued.singleOrNull()?.notSent() == true }
        // steer-129 part 5: no look at the turn follows the refusal. The effort read the new model starts (ChatScreen) lists the inventory too and may land after the
        // notice, now that the refused send needs no new socket; it is not a look, so only the reads that name the chat's runtime count.
        val probes = fixture.nativeTurnLooks.size
        val metadata = fixture.requests.count { it.string("path") == "/api/sessions/chat-a" && it.string("method") == "GET" }
        compose.waitUntil(10_000) { fixture.requests.count { it.string("path") == "/api/sessions/chat-a" && it.string("method") == "GET" } >= metadata + 2 }
        assertEquals("no look at this chat's turn follows the refusal, and the drain never retries it by itself", probes, fixture.nativeTurnLooks.size)
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        fixture.sessions.getValue("chat-a").getJSONObject("info").put("model", item.model)
        fixture.holdPromptAcknowledgement = true
        compose.onNodeWithTag("queue-retry:${item.id}").performClick()
        compose.waitUntil(10_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        assertEquals("Keep this model snapshot", fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params").string("text"))
    }

    @Test fun unknownCanonicalAdmissionNeverReplaysOrReleasesTheQueue() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        val before = fixture.requests.count { it.string("method") == "prompt.receipt" }
        fixture.setCanonicalAdmission(admission, "unknown")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.receipt" } >= before + 2 }
        assertTrue(vm.chat.value.queued.single { it.id == firstId }.state in setOf("accepted", "unknown"))
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertEquals(admission, vm.chat.value.queued.single { it.id == firstId }.admissionId)
    }

    @Test fun startedCanonicalAdmissionFollowsItsStreamAndNativeApproval() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (_, admission) = queueCanonicalHead(vm, fixture)
        fixture.retainNativeServerRequestForReplay("chat-a", "approval", "queue-approval", json("request_id" to "queue-approval", "description" to "Synthetic approval", "choices" to org.json.JSONArray().put("once").put("deny")))
        fixture.setCanonicalAdmission(admission, "started")
        compose.waitUntil(10_000) { fixture.requests.any { it.string("method") == "prompt.receipt" } && vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        compose.waitUntil(10_000) { vm.chat.value.approval?.string("approval_id") == "queue-approval" }
        // A card that has just come up or moved takes no tap for a moment; the coordinate tap is repeated until it goes through.
        CardMoveProbe.answerWhenSettled(compose, "Allow once") { fixture.nativeServerResponses.any { it.string("id") == "queue-approval" } }
        compose.waitUntil(10_000) { fixture.nativeServerResponses.any { it.string("id") == "queue-approval" } }
        assertEquals("once", fixture.nativeServerResponses.single { it.string("id") == "queue-approval" }.getJSONObject("result").string("choice"))
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertEquals("chat-a", vm.chat.value.streamId)
    }

    @Test fun aHeldReceiptCannotReleaseTheQueueWhileTheAppIsBackgrounded() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        fixture.holdReceiptAcknowledgement = true
        val before = fixture.requests.count { it.string("method") == "prompt.receipt" }
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.receipt" } > before }
        compose.runOnIdle { vm.foreground(false) }
        fixture.releasePromptAcknowledgement()
        compose.waitForIdle()
        assertEquals("accepted", vm.chat.value.queued.single { it.id == firstId }.state)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
    }

    @Test fun aHeldReceiptCannotMutateOrSendAfterSwitchingChats() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        fixture.holdReceiptAcknowledgement = true
        val before = fixture.requests.count { it.string("method") == "prompt.receipt" }
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.receipt" } > before }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        val beforeQueue = vm.chat.value.queued.map { it.id to it.state }
        compose.runOnIdle { vm.composer(TextFieldValue("Draft for chat B")) }
        fixture.releasePromptAcknowledgement()
        compose.waitForIdle()
        assertEquals("chat-b", vm.chat.value.sessionId)
        assertEquals("Draft for chat B", vm.composer.value.text)
        assertEquals(beforeQueue, vm.chat.value.queued.map { it.id to it.state })
        assertTrue(vm.chat.value.queued.none { it.id == firstId })
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    @Test fun explicitQueueAppearsInTranscriptWithoutCommandCatalog() = withFixture(catalogUnavailable = true) { vm, fixture ->
        awaitCatalogFailure(vm, fixture)
        startTurn(vm, fixture, hold = true)
        compose.onNodeWithTag("message-input").performTextInput("/queue Explicit next turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.isNotEmpty() || vm.ui.value.notice.isNotBlank() }
        // A queued message waits in the box above the composer; it is not in the transcript until it is sent.
        compose.onNode(hasText("Explicit next turn") and hasAnyAncestor(hasTestTag("queue-box")), useUnmergedTree = true).assertExists()
        compose.onAllNodes(hasText("Explicit next turn") and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag("composer-queue").assertDoesNotExist()
        compose.waitUntil(15_000) { vm.composer.value.text.isBlank() }
        assertEquals("A phone queue does not submit during the running turn", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    /**
     * Owner, 22 Nov: "when writing during a turn there are two useless buttons named send now and stop, remove them". With words typed during a turn the
     * trailing button is the only send control and nothing else offers Stop; it steers or queues as the owner's setting says.
     */
    @Test fun duringATurnWithWordsTypedTheTrailingButtonIsTheOnlySendControl() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        // queue-design-129: the intent chip (tag composer-queue-caption) names the same word and flips Steer/Queue; it is a switch, not a send control.
        fun controls(label: String) = compose.onAllNodes(hasClickAction() and (hasText(label) or hasContentDescription(label)) and !hasTestTag("composer-queue-caption"))
        compose.onNodeWithTag("message-input").performTextInput("Steered words")
        controls("Steer").assertCountEquals(1)
        controls("Stop").assertCountEquals(0)
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Steer").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        compose.waitUntil(15_000) { vm.composer.value.text.isBlank() }
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        compose.onNodeWithTag("message-input").performTextInput("Queued words")
        controls("Queue").assertCountEquals(1)
        controls("Steer").assertCountEquals(0)
        controls("Stop").assertCountEquals(0)
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Queue").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Queued words" && it.kind == "queue" } }
        assertEquals("the queued words wait; only the first went as a steer", 1, fixture.requests.count { it.string("method") == "session.steer" })
    }

    @Test fun defaultSteerShowsTheBubbleBeforeAckAndKeepsLiveOutput() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        fixture.emitNativeEvent("message.delta", json("text" to "Existing live output"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Existing live output" }
        val collectorSocket = fixture.liveCollectorSocketId
        @Suppress("UNCHECKED_CAST")
        val streamClient = compose.runOnIdle {
            (BeaconViewModel::class.java.getDeclaredField("streamClients").apply { isAccessible = true }.get(vm) as Map<String, dev.hermes.android.data.BeaconClient>)[fixture.scope.session("chat-a").key]
        }
        assertNotNull(streamClient)
        assertEquals(fixture.scope, streamClient!!.scope)
        assertNotSame(fixture.client, streamClient)
        fixture.holdSteerAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput("Please be concise")
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Steer")
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Steer").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        val sent = fixture.requests.single { it.string("method") == "session.steer" }.getJSONObject("params")
        assertEquals("runtime-chat-a", sent.string("session_id")); assertEquals("default", sent.string("profile")); assertEquals("Please be concise", sent.string("text"))
        assertEquals("Steer must use the live collector's socket", collectorSocket, fixture.nativeSocketMethods.single { it.second == "session.steer" }.first)
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasText("Please be concise"))
        // A steer is in the chat at once, marked Steer, with one grey tick until Hermes acknowledges it.
        val steerId = vm.chat.value.queued.single().id
        compose.onNode(hasTestTag("steer-marker:$steerId") and hasAnyAncestor(hasTestTag("queued-message:$steerId")), useUnmergedTree = true).assertExists()
        compose.onNode(hasTestTag("send-tick:pending") and hasAnyAncestor(hasTestTag("queued-message:$steerId")), useUnmergedTree = true).assertExists()
        assertEquals("Existing live output", vm.chat.value.liveText)
        assertEquals("runtime-chat-a", vm.chat.value.streamId)
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { vm.chat.value.queued.single().state == "accepted" }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasText("Please be concise"))
        // Hermes has it and Beacon's reply is streaming now, so the two ticks are blue.
        compose.onNode(hasTestTag("send-tick:answered") and hasAnyAncestor(hasTestTag("queued-message:$steerId")), useUnmergedTree = true).assertExists()
        assertEquals("Existing live output", vm.chat.value.liveText)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    /**
     * Owner, 24 Nov 19:08: with the setting on Send now, a message sent mid-turn after leaving and returning showed
     * "Couldn't send it now. It's in the queue." and nothing reached Hermes. The chat still showed the turn; only its live
     * collector was gone, so the steer must bind the turn again instead of returning the words to the box.
     */
    @Test fun aSteerAfterALostLiveCollectorStillReachesTheRunningTurn() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        loseTheLiveCollector(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("Steer through the return")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(20_000) {
            fixture.requests.any { it.string("method") == "session.steer" } ||
                vm.chat.value.queued.any { it.text == "Steer through the return" && it.state == "queued" }
        }
        assertTrue("a live turn steers; the words must not be put in the queue (notice: ${vm.ui.value.notice})",
            fixture.requests.any { it.string("method") == "session.steer" })
        assertEquals("Steer through the return", fixture.requests.single { it.string("method") == "session.steer" }.getJSONObject("params").string("text"))
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "accepted" }
        assertTrue("nothing waits in the box", vm.chat.value.queued.none { it.state == "queued" })
        assertEquals(1, fixture.requests.count { it.string("method") == "session.steer" })
    }

    /** The same return, through the queue box's own Steer action. */
    @Test fun theQueueBoxSteerAfterALostLiveCollectorStillReachesTheRunningTurn() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        startTurn(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("Box steer through the return")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.text == "Box steer through the return" && it.state == "queued" && it.kind == "queue" } == true && vm.composer.value.text.isBlank() }
        val id = vm.chat.value.queued.single().id
        loseTheLiveCollector(vm, fixture)
        compose.onNodeWithTag("queue-steer:$id").performClick()
        compose.waitUntil(20_000) {
            fixture.requests.any { it.string("method") == "session.steer" } ||
                (vm.chat.value.queued.singleOrNull()?.state == "queued" && vm.ui.value.notice == "Couldn't send it now. It's in the queue.")
        }
        assertTrue("the box's Steer must reach Hermes (notice: ${vm.ui.value.notice})",
            fixture.requests.any { it.string("method") == "session.steer" })
        assertEquals("Box steer through the return", fixture.requests.single { it.string("method") == "session.steer" }.getJSONObject("params").string("text"))
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "accepted" }
        assertEquals(1, fixture.requests.count { it.string("method") == "session.steer" })
    }

    /**
     * Owner, 7 Dec: the reply finished while the phone missed its end, so the chat showed Send (no stream), but a tool row left in the
     * live copy still said a reply ran. The tap said "Wait for the current reply first." and never asked Hermes. A finished reply must
     * never block Send: the tap asks at once, clears that stale live copy when Hermes is idle, and sends the queued row on the first tap.
     */
    @Test fun aFinishedReplysLeftoverLiveStepsDoNotRefuseTheQueuedRowsSend() = withFixture { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        startTurn(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Queued behind the finished turn")); vm.queue() }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Queued behind the finished turn" && it.state == "queued" } }
        val id = vm.chat.value.queued.single { it.text == "Queued behind the finished turn" }.id
        loseTheLiveCollector(vm, fixture)
        // Hermes is idle and the reply is saved; its last tool row stayed in the live copy with no stream bound (the end was never heard).
        fixture.nativeTurnStatus = "paused"
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", status = "", liveText = "", liveReasoning = "",
                liveTools = listOf(json("id" to "call-1", "name" to "Search")), liveSealed = emptyList(), liveSealedAt = emptyList(), liveOrdinal = 0)
        }
        compose.waitUntil(10_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.liveTools.isNotEmpty() }
        val before = fixture.requests.count { it.string("method") == "prompt.submit" }
        compose.onNodeWithTag("queue-send:$id").performClick()
        compose.waitUntil(20_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == before + 1 }
        assertEquals("Queued behind the finished turn", fixture.requests.filter { it.string("method") == "prompt.submit" }.last().getJSONObject("params").string("text"))
        compose.waitUntil(10_000) { vm.chat.value.liveTools.isEmpty() }
    }

    /** The same missed end with a message typed into the composer: once Hermes is idle it goes, not into the box with a silent wait. */
    @Test fun aMessageTypedWhenOnlyALocalLiveCopySaysReplyingGoesOnceHermesIsIdle() = withFixture { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        startTurn(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Head queued behind the turn")); vm.queue() }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Head queued behind the turn" && it.state == "queued" } }
        loseTheLiveCollector(vm, fixture)
        // The turn ended while the phone missed its end; a live copy stays with no stream bound, and Hermes' answer names no status.
        fixture.nativeTurnStatus = "paused"
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", status = "", liveText = "Leftover words", liveReasoning = "",
                liveTools = listOf(json("id" to "call-2", "name" to "Search")), liveSealed = emptyList(), liveSealedAt = emptyList(), liveOrdinal = 1)
        }
        compose.waitUntil(10_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.liveText.isNotBlank() }
        // A message typed now waits in the box behind the queued row; it must not vanish there.
        compose.onNodeWithTag("message-input").performTextInput("Typed after the finished turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(10_000) { vm.chat.value.queued.any { it.text == "Typed after the finished turn" } }
        compose.waitUntil(20_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
        assertEquals("Head queued behind the turn", fixture.requests.filter { it.string("method") == "prompt.submit" }.last().getJSONObject("params").string("text"))
        // The typed words are kept in the box behind the head, never dropped when the box was blocked.
        assertTrue("the typed message is still in the box", vm.chat.value.queued.any { it.text == "Typed after the finished turn" && it.state == "queued" })
    }

    /** H2: an idle chat whose look comes back in a shape this build cannot read must not leave a dead Send; Hermes takes the message. */
    @Test fun aQueuedSendGoesWhenHermesAnswersAnIdleChatWithNoStatus() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Idle without a status")); vm.queue() }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Idle without a status" && it.state == "queued" } }
        val id = vm.chat.value.queued.single { it.text == "Idle without a status" }.id
        loseTheLiveCollector(vm, fixture)
        // Hermes is idle, but this gateway's status answer names no status this build knows. There is no leftover live copy.
        fixture.nativeTurnStatus = "paused"
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(streamId = "", status = "") }
        compose.waitUntil(10_000) { vm.chat.value.streamId.isBlank() }
        val before = fixture.requests.count { it.string("method") == "prompt.submit" }
        compose.onNodeWithTag("queue-send:$id").performClick()
        compose.waitUntil(20_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == before + 1 }
        assertEquals("Idle without a status", fixture.requests.filter { it.string("method") == "prompt.submit" }.last().getJSONObject("params").string("text"))
    }

    /**
     * Owner, 25 Nov: after Send, the thinking/working row appeared and bumped the transcript up and down. The list must
     * follow its growing tail one way, never reverse while that row is placed; this measures the real LazyColumn scroll.
     */
    @Test fun aSentMessageDoesNotBounceTheTranscriptWhileTheThinkingRowAppears() = withFixture(seed = { seedLongChat(it) }) { vm, fixture ->
        compose.waitUntil(15_000) { vm.chat.value.projectionReady && vm.chat.value.messages.count { it.role == "user" } >= 18 }
        val list = compose.runOnIdle { TranscriptScrollProbe.state }
        assertNotNull("the transcript state", list)
        compose.waitUntil(15_000) { !list!!.canScrollForward }
        val priorAuto = compose.mainClock.autoAdvance
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { vm.composer(TextFieldValue("Scroll check")); vm.send() }
        val offsets = mutableListOf<Float>()
        val sizes = mutableListOf<Int>()
        var token = 0
        repeat(180) { frame ->
            compose.mainClock.advanceTimeByFrame()
            // The frame clock is manual; give the app's own coroutines and stream a moment too.
            if (frame % 4 == 0) Thread.sleep(2)
            val layout = list!!.layoutInfo
            // The live row keeps its key while it grows; its top is the thinking row's position on screen.
            layout.visibleItemsInfo.firstOrNull { it.key == "live" }?.let { offsets += it.offset.toFloat(); sizes += it.size }
            if (token < 40 && frame % 2 == 0 && vm.chat.value.streamId == "runtime-chat-a" && fixture.liveCollectorSubscriptions.get() > 0) {
                runCatching { fixture.emitNativeEvent("message.delta", json("text" to "word $token ")) }
                token++
            }
        }
        compose.mainClock.autoAdvance = priorAuto
        assertTrue("the send must reach Hermes", fixture.requests.any { it.string("method") == "prompt.submit" })
        assertEquals("the thinking row must follow the send", "runtime-chat-a", vm.chat.value.streamId)
        val steps = offsets.zipWithNext { a, b -> abs(b - a) }
        val maxStep = steps.maxOrNull() ?: 0f
        val bigSteps = steps.count { it > 300f }
        var layout = list!!.layoutInfo
        var tail = layout.visibleItemsInfo.firstOrNull { it.key == "live" }
        var settled = tail != null && tail.offset + tail.size <= layout.viewportEndOffset + 1
        var settleFrames = 0
        while (!settled && settleFrames < 120) {
            compose.mainClock.advanceTimeByFrame(); settleFrames++
            layout = list.layoutInfo
            tail = layout.visibleItemsInfo.firstOrNull { it.key == "live" }
            settled = tail != null && tail.offset + tail.size <= layout.viewportEndOffset + 1
        }
        java.io.File(app.filesDir, "scroll-probe.txt").writeText("offsets=$offsets\nsizes=$sizes\nsteps=$steps\nmaxStep=$maxStep\nbigSteps=$bigSteps\nsettled=$settled\ntokens=$token\n")
        runCatching {
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            java.io.File(app.filesDir, "scroll-capture.png").outputStream().use { out -> bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out) }
        }
        assertTrue("the thinking row did not settle in view: $settled", settled)
        // One 300 px+ step stays: the ack replaces the pending bubble with the sent one and the tail is pinned to the bottom.
        // The follow itself adds no jump: the base has two (that replacement plus its snap), the fixed build must have one.
        assertTrue("transcript had $bigSteps jumps over 300 px while thinking: $steps", bigSteps <= 1)
    }

    /**
     * Owner, 26 Nov (independent review 1.2.4): a chat that composes empty must arm follow when its first row and first streamed
     * words arrive. The v2 effect keyed only on anchorRestored/follow/search ran once against the empty chat and never re-armed,
     * so the reply streamed past the bottom with no follow and no Scroll-to-latest (follow stayed true).
     */
    @Test fun aFreshChatArmsFollowForItsFirstMessageAndStreamingReply() = withFixture(
        seed = { it.sessions.getValue("chat-a").put("messages", org.json.JSONArray()) },
    ) { vm, fixture ->
        compose.waitUntil(15_000) { vm.chat.value.projectionReady && vm.chat.value.messages.isEmpty() && vm.chat.value.liveText.isEmpty() }
        val list = compose.runOnIdle { TranscriptScrollProbe.state }
        assertNotNull("the transcript state", list)
        val widthDp = compose.runOnIdle { with(compose.activity.resources.displayMetrics) { widthPixels / density } }
        assertTrue("this proof runs at phone width, not $widthDp dp", widthDp < 600f)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput("First words in a new chat")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        compose.waitUntil(15_000) { vm.chat.value.streamId == "runtime-chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        // The first user row lands before the reply; the effect has to re-arm on that transition, not on every token.
        compose.waitUntil(15_000) { vm.chat.value.messages.any { it.role == "user" && it.text == "First words in a new chat" } }
        val lines = 40
        repeat(lines) { i -> fixture.emitNativeEvent("message.delta", json("text" to "Streamed line $i with enough words to make the reply taller than the phone.\n\n")) }
        compose.waitUntil(15_000) { vm.chat.value.liveText.contains("Streamed line ${lines - 1}") }
        val followed = runCatching { compose.waitUntil(20_000) { !list!!.canScrollForward && list.canScrollBackward } }.isSuccess
        val atBottom = list!!.layoutInfo
        assertTrue(
            "a fresh chat must follow its first streamed reply (first visible ${list.firstVisibleItemIndex} of ${atBottom.totalItemsCount}, " +
                "canScrollForward=${list.canScrollForward}, canScrollBackward=${list.canScrollBackward})",
            followed,
        )
        val tail = atBottom.visibleItemsInfo.firstOrNull { it.key == "live" }
        assertNotNull("the streamed tail is in view", tail)
        assertTrue("the streamed tail ends at the viewport bottom", tail!!.offset + tail.size <= atBottom.viewportEndOffset + 2)
        // Scrolling up still turns follow off and offers the way back.
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown() }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("scroll-to-latest").performClick()
        compose.waitUntil(15_000) { !list.canScrollForward && compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isEmpty() }
        runCatching {
            val directory = java.io.File(app.filesDir, "scroll-fix-124").apply { mkdirs() }
            java.io.File(directory, "fresh-chat-follow.txt").writeText(
                "widthDp=$widthDp\nitems=${list.layoutInfo.totalItemsCount}\ncanScrollForward=${list.canScrollForward}\n" +
                    "canScrollBackward=${list.canScrollBackward}\nfirstVisible=${list.firstVisibleItemIndex}\ntail=${tail.key}\n",
            )
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            java.io.File(directory, "fresh-chat-follow.png").outputStream().use { out -> bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out) }
        }
    }

    @Test fun queuePrefixRequiresPayloadAndDoesNotCatchANearMatch() = withFixture(catalogUnavailable = true) { vm, fixture ->
        awaitCatalogFailure(vm, fixture)
        startTurn(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("/queue")
        compose.onNodeWithTag("message-send").performClick()
        assertEquals("/queue", vm.composer.value.text)
        assertEquals("Type a message after /queue", vm.ui.value.notice)
        compose.runOnIdle { vm.notice(""); vm.composer(TextFieldValue("/queuefoo")) }
        compose.onNodeWithTag("message-send").performClick()
        assertEquals("/queuefoo", vm.composer.value.text)
        assertTrue(vm.chat.value.queued.isEmpty())
        compose.runOnIdle { vm.notice(""); vm.composer(TextFieldValue("/queue list")) }
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "list" } && vm.composer.value.text.isBlank() }
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    private fun captureShot(name: String) {
        compose.waitForIdle()
        val directory = java.io.File(compose.activity.filesDir, "native-experience/queue-box").apply { mkdirs() }
        val bitmap = requireNotNull(androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        java.io.File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun localPreferenceWorksOfflineAndSurvivesViewModelRecreation() = withFixture { vm, _ ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        assertEquals("steer", vm.preferences.value.busySendAction)
        compose.runOnIdle {
            field(vm, "client", null)
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
            vm.more("Settings")
            showSettings.value = true
        }
        compose.onNodeWithText("If you send while Beacon replies").assertExists()
        // The two choices say what they do (Steer, Queue), so the line that explained them is gone.
        compose.onNodeWithText("Steer changes the reply now. Queue sends it after.").assertDoesNotExist()
        // The page slides in over the chat: let the transition finish and a frame draw before the picture (the first attempt caught the chat underneath).
        compose.waitForIdle(); Thread.sleep(1_000); compose.waitForIdle()
        captureShot("r7-2-setting-hint")
        // Both choices are on screen as segments: Steer starts selected, so Queue is one tap.
        compose.onNodeWithTag("choice-option:While Beacon is replying:steer").assertIsSelected()
        compose.onNodeWithTag("choice-option:While Beacon is replying:queue").performClick()
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        val recreatedStore = ViewModelStore()
        lateinit var recreated: BeaconViewModel
        try {
            compose.runOnUiThread { recreated = ViewModelProvider(recreatedStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.waitUntil(15_000) { recreated.preferences.value.busySendAction == "queue" }
        } finally { compose.runOnUiThread { recreatedStore.clear() } }
    }

    /** fix-ux P1-3 (Root): Hermes' "(empty)" reply placeholder shows no bubble, and the turn still settles where it shows: nothing says it is still working. */
    @Test fun anEmptyReplyPlaceholderShowsNoBubbleAndTheTurnSettles() = withFixture { vm, fixture ->
        fixture.persistTerminalMessages = true
        startTurn(vm, fixture)
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "(empty)", "status" to "completed"))
        compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() }
        compose.waitForIdle()
        for (busy in listOf("Working", "Thinking", "Responding", "Finishing", "thinking…", "typing…", "Waiting for your answer"))
            compose.onAllNodesWithText(busy, substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("(empty)").assertCountEquals(0)
    }

    @Test fun identicalQueuedSendsKeepIdsAndDrainWhileANewerDraftExists() = withFixture { vm, fixture ->
        fixture.persistTerminalMessages = true
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startTurn(vm, fixture)
        repeat(2) {
            compose.onNodeWithTag("message-input").performTextInput("Same follow-up")
            compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Queue").performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.size == it + 1 && vm.composer.value.text.isBlank() }
        }
        val ids = vm.chat.value.queued.map { it.id }
        val firstTime = vm.chat.value.queued.first().createdAt
        assertEquals(2, ids.toSet().size)
        compose.onNodeWithTag("message-input").performTextInput("Same follow-up")
        fixture.holdPromptAcknowledgement = true
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "First reply"))
        // 1.1.34 (93c0090b): a queued follow-up is sent once the finished turn is proven (FinishedTurnTest.aQueuedFollowUpIsSentOnlyOnceTheFinishedTurnIsProven; on the device
        // terminalCanonicalAdmissionWakesTheNextPhoneMessageWithoutManualReview). This legacy gateway names no admission, so nothing can prove the turn: both identical
        // messages stay queued with their ids, the newer draft stays in the composer, and nothing is sent until the chat is opened again.
        compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() }
        runCatching { compose.waitUntil(3_000) { fixture.requests.count { it.string("method") == "prompt.submit" } > 1 } }
        assertEquals("Nothing is sent before the turn is proven", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertEquals("Both identical messages stay queued with their ids", ids, vm.chat.value.queued.filter { it.state == "queued" }.map { it.id })
        assertEquals("The newer draft stays in the composer", "Same follow-up", vm.composer.value.text)
        // Where a held message shows (T1): both identical messages are rows of the queue box above the composer, never chat bubbles, until sent.
        compose.onNodeWithTag("queue-box").assertIsDisplayed()
        ids.forEach { held ->
            compose.onNodeWithTag("queue-text:$held").assertIsDisplayed()
            compose.onAllNodesWithTag("queued-message:$held").assertCountEquals(0)
        }
        compose.onAllNodes(inTranscript("Same follow-up"), useUnmergedTree = true).assertCountEquals(0)
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 2 }
        val next = fixture.requests.filter { it.string("method") == "prompt.submit" }.last().getJSONObject("params")
        assertEquals("Same follow-up", next.string("text")); assertEquals("runtime-chat-a", next.string("session_id")); assertEquals("default", next.string("profile"))
        assertTrue("An idle race must still request the native queue", next.optBoolean("queued"))
        assertEquals("Same follow-up", vm.composer.value.text)
        assertEquals(ids.first(), vm.chat.value.queued.first().id)
        // The server's row is visible before the held ACK, but its identity is not known to this send yet.
        compose.runOnIdle { vm.reconcileSend() }
        compose.waitUntil(15_000) { vm.chat.value.messages.count { it.role == "user" && it.text == "Same follow-up" } == 1 }
        assertTrue(vm.chat.value.uncertain.isNotBlank())
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { vm.chat.value.queued.first().state == "sent" }
        assertEquals(ids.first(), vm.chat.value.queued.first().id)
        assertEquals(1, vm.chat.value.messages.count { it.role == "user" && it.text == "Same follow-up" })
        assertEquals(vm.chat.value.queued.first().rowId, vm.chat.value.messages.single { it.role == "user" && it.text == "Same follow-up" }.id)
        assertEquals("Same follow-up", vm.composer.value.text)
        val saved = runBlocking { requireNotNull(app.cache.read(fixture.scope.session("chat-a"), "draft")) }.let(Draft::decode)
        assertEquals(firstTime, saved.queued.first { it.id == ids.first() }.createdAt)
        assertEquals("synthetic-model", saved.queued.first { it.id == ids.first() }.model)
        assertEquals("Same follow-up", saved.text)
        runCatching { compose.waitUntil(3_000) { fixture.requests.count { it.string("method") == "prompt.submit" } > 2 } }
        assertEquals("Opening the chat again sent the first queued message once", 2, fixture.requests.count { it.string("method") == "prompt.submit" })
        // The sent one left the box and is in the chat once, as its saved row, with its ticks; the second identical message still waits in the box, not in the chat.
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queue-text:${ids.first()}").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("queue-text:${ids[1]}").assertIsDisplayed()
        compose.onAllNodesWithTag("queued-message:${ids[1]}").assertCountEquals(0)
        val sentRow = "message-row:${vm.chat.value.queued.first { it.id == ids.first() }.rowId}"
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag(sentRow))
        compose.onAllNodes(inTranscript("Same follow-up"), useUnmergedTree = true).assertCountEquals(1)
        compose.onNode(hasDeliveredTick() and hasAnyAncestor(hasTestTag(sentRow)), useUnmergedTree = true).assertExists()
    }

    @Test fun queuedBubbleKeepsEditAndRemoveActions() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startTurn(vm, fixture)
        for (text in listOf("Edit this queued text", "Remove this queued text")) {
            compose.onNodeWithTag("message-input").performTextInput(text)
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == text } && vm.composer.value.text.isBlank() }
        }
        val first = vm.chat.value.queued.first().id
        compose.onNodeWithTag("queue-edit:$first").performClick()
        compose.waitUntil(15_000) { vm.composer.value.text == "Edit this queued text" && vm.chat.value.queued.size == 1 }
        compose.runOnIdle { vm.composer(TextFieldValue()) }
        val second = vm.chat.value.queued.single().id
        compose.onNodeWithTag("queue-remove:$second").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.isEmpty() }
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    @Test fun lateSteerReplyCannotChangeAnotherConversationOrReplay() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        fixture.holdSteerAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput("Late guidance")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.composer(TextFieldValue("Draft in the other chat")) }
        val releasedAt = System.nanoTime()
        fixture.releasePromptAcknowledgement()
        val repliedAt = System.nanoTime()
        compose.waitForIdle()
        assertEquals("chat-b", vm.chat.value.sessionId)
        assertEquals("Draft in the other chat", vm.composer.value.text)
        assertTrue(vm.chat.value.queued.isEmpty())
        val tappedAt = System.nanoTime()
        compose.runOnIdle { vm.selectSession("chat-a") }
        reportLine("lateSteer reply at ${repliedAt / 1_000_000} ms (${(repliedAt - releasedAt) / 1_000} us to deliver), re-entry tap at ${tappedAt / 1_000_000} ms; reply before tap=${repliedAt < tappedAt}")
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.queued.any { it.text == "Late guidance" } }
        // The reply arrived before the tap (the timestamps above), so the first frame already says what its saved box says: a steer's 'sending'
        // claim is unknown on open, as the restore settles it. Waiting for a later settle would hide a stale first frame.
        assertEquals("unknown", vm.chat.value.queued.single { it.text == "Late guidance" }.state)
        assertEquals(1, fixture.requests.count { it.string("method") == "session.steer" })
    }

    @Test fun lateSteerReplyCannotCrossARealProfileSwitch() = withFixture(savedSignIn = true) { vm, fixture ->
        // steer-129 part 5: the coder profile starts with no chat saved on this phone, and the test leaves none, as the other switch tests do. Its switch saved the coder
        // chat it opened as that profile's selection; the next run on the same emulator reopened it, this fixture has no such chat, and the chat closed under the test
        // (authenticatedScope null after the release: the full-class failure on emulator-5578).
        forgetSwitchChats(fixture, emptyList(), emptyList())
        try {
            fixture.steerStatus = "queued"
            startTurn(vm, fixture)
            fixture.holdSteerAcknowledgement = true
            compose.onNodeWithTag("message-input").performTextInput("Default profile guidance")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
            compose.runOnIdle { vm.switchProfile("coder") }
            // The coder chat opens a moment after the switch; the late reply is released only once its scope exists.
            compose.waitUntil(30_000) { vm.ui.value.profile == "coder" && vm.client?.scope?.profile == "coder" && vm.authenticatedScope()?.profile == "coder" }
            val currentScope = vm.authenticatedScope()
            fixture.releasePromptAcknowledgement()
            compose.waitForIdle()
            assertEquals("coder", vm.ui.value.profile)
            assertEquals("the coder chat stays open: ${vm.ui.value.newChatError} ${vm.ui.value.error} creates=${fixture.requests.count { it.string("method") == "session.create" }}",
                currentScope, vm.authenticatedScope())
            assertTrue(vm.chat.value.queued.none { it.text == "Default profile guidance" })
            assertEquals(1, fixture.requests.count { it.string("method") == "session.steer" })
        } finally { forgetSwitchChats(fixture, emptyList(), emptyList()) }
    }

    @Test fun lateSteerReplyCannotCrossAnAccountReconnect() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        fixture.holdSteerAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput("First account guidance")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        val replacement = NativeExperienceFixture("synthetic-other-owner")
        // steer-129 part 5: the new account starts with no first-chat state on this phone. A run cut off while its first chat was being made left
        // that chat's attempt behind; the app then shows "Couldn't open the chat" and waits for a tap, so every later run on that emulator failed here.
        fun forgetNewAccountStart() = runBlocking { for (kind in listOf("new-chat-shell", "new-chat-attempt", "initial-draft", "selected-session", "conversation-index")) app.cache.delete(replacement.scope, kind) }
        forgetNewAccountStart()
        try {
            runBlocking { app.auth.persist(replacement.client.auth) }
            compose.runOnIdle {
                field(vm, "profileSwitchClientFactoryForTest", { auth: dev.hermes.android.data.AuthContext -> replacement.freshClientFor(auth, app.auth) })
                vm.connect(replacement.scope.origin)
            }
            compose.waitUntil(30_000) { vm.ui.value.owner == replacement.scope.owner && vm.client?.scope?.owner == replacement.scope.owner }
            // steer-129 (QA 29 Nov, intermittent): the new account opens its own first chat a moment after the reconnect; read the scope once it has.
            runCatching { compose.waitUntil(30_000) { vm.authenticatedScope()?.owner == replacement.scope.owner && !vm.ui.value.newChatOpening && !vm.ui.value.restoringSession } }.onFailure { e ->
                val ui = vm.ui.value
                fun job(name: String) = (BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as? Job)?.isActive
                throw AssertionError("DIAG-1055 scope=${vm.authenticatedScope()} owner=${ui.owner} client=${vm.client?.scope} chat='${vm.chat.value.sessionId}' opening=${ui.newChatOpening} " +
                    "restoring=${ui.restoringSession} loading=${ui.loading} connected=${ui.connected} ready=${ui.initialChatReady} error='${ui.newChatError}' fail='${ui.error}' tab=${ui.tab} " +
                    "compose=${vm.canComposeInitialChat()} selecting=${job("selectionJob")} wizard=${ui.setupWizard} creates=${fixture.requests.count { it.string("method") == "session.create" }}+" +
                    "${replacement.requests.count { it.string("method") == "session.create" }} other=${replacement.requests.map { it.string("method").ifBlank { it.string("path") } }.takeLast(14)}", e)
            }
            val current = vm.authenticatedScope()
            fixture.releasePromptAcknowledgement()
            compose.waitForIdle()
            assertEquals(replacement.scope.owner, vm.ui.value.owner)
            assertEquals(current, vm.authenticatedScope())
            assertTrue(vm.chat.value.queued.none { it.text == "First account guidance" })
            assertEquals(1, fixture.requests.count { it.string("method") == "session.steer" })
        } finally { replacement.client.closeNative(); forgetNewAccountStart() }
    }

    @Test fun definiteLegacySteerRefusalKeepsThePayloadInThePhoneQueue() = withFixture { vm, fixture ->
        fixture.steerStatus = "rejected"
        startTurn(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("Guidance after refusal")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.text == "Guidance after refusal" && it.kind == "queue" && it.state == "queued" } == true }
        assertEquals(1, fixture.requests.count { it.string("method") == "session.steer" })
        assertEquals(fixture.liveCollectorSocketId, fixture.nativeSocketMethods.single { it.second == "session.steer" }.first)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertEquals("runtime-chat-a", vm.chat.value.streamId)
    }

    @Test fun lostSteerAcknowledgementStaysUnknownAndIsNotReplayed() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        fixture.holdSteerAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput("Uncertain guidance")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        fixture.interruptActiveNativeStream()
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "unknown" }
        fixture.nativeTurnStatus = "idle"
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        fixture.releasePromptAcknowledgement()
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.queued.any { it.text == "Uncertain guidance" } }
        assertEquals("unknown", vm.chat.value.queued.single { it.text == "Uncertain guidance" }.state)
        assertEquals(1, fixture.requests.count { it.string("method") == "session.steer" })
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    @Test fun canonicalReceiptRemainsReviewableAfterReopeningTheConversation() = withFixture(canonical = true) { vm, fixture ->
        val item = QueuedMessage("Saved admission", state = "accepted", admissionId = "admission-synthetic")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(item)) }
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(item)) } }
        val recreatedStore = ViewModelStore()
        lateinit var recreated: BeaconViewModel
        try {
            compose.runOnUiThread { recreated = ViewModelProvider(recreatedStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(recreated, "originGeneration", 101); field(recreated, "client", fixture.client); field(recreated, "streamWatchMs", 150L)
                flow<AppState>(recreated, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile, authenticated = true, connected = true, restoringSession = false)
                rendered.value = recreated; recreated.selectSession("chat-a")
            }
            // The queued copy comes back from the saved draft before the chat's history is read, and the transcript list exists only after it is:
            // the screen is waited for, not only the view model, or the first lookup below can find the skeleton.
            compose.waitUntil(15_000) {
                recreated.chat.value.sessionId == "chat-a" && recreated.chat.value.queued.any { it.id == item.id } &&
                    compose.onAllNodesWithTag("conversation-transcript").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("admission-synthetic", recreated.chat.value.queued.single { it.id == item.id }.admissionId)
            fixture.admissionReceiptStatus = "terminal"; fixture.admissionReceiptOutcome = "failed"
            val before = fixture.requests.count { it.string("method") == "prompt.receipt" }
            // fixrev-send-129: nothing to tap; the reopened chat's watch reads the receipt by itself.
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-bubble:${item.id}"))
            compose.waitUntil(15_000) { recreated.chat.value.queued.single { it.id == item.id }.state == "settled" && fixture.requests.count { it.string("method") == "prompt.receipt" } > before }
            val sent = fixture.requests.last { it.string("method") == "prompt.receipt" }.getJSONObject("params")
            assertEquals("chat-a", sent.string("session_id")); assertEquals("default", sent.string("profile")); assertEquals("admission-synthetic", sent.string("admission_id"))
            assertEquals("failed", recreated.chat.value.queued.single { it.id == item.id }.outcome)
            // Hermes started this admission (it only settles a started one as failed), so the message reached the agent: it stays in the chat with
            // two grey ticks (it was never answered: Root's rule, TURN-121), is not offered again, and nothing is sent.
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:${item.id}"))
            compose.onNode(hasTestTag("send-tick:delivered") and hasAnyAncestor(hasTestTag("queued-message:${item.id}")), useUnmergedTree = true).assertExists()
            compose.onAllNodesWithTag("queue-not-sent:${item.id}").assertCountEquals(0)
            compose.onAllNodesWithTag("queue-retry:${item.id}").assertCountEquals(0)
            assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        } finally { compose.runOnUiThread { recreatedStore.clear(); rendered.value = vm } }
    }

    /**
     * fixrev-send-129 part 5 (REREVIEW-FIXES-129 NIT 6): a send saved by Beacon 1.1.32 (no after_row_id, no submission id, no send time) whose answer was
     * lost, and which Hermes did save. The chat keeps it as a copy, and the copy is Hermes' row (the one row with its words saved within two minutes of
     * the tap), so the message shows once. An earlier identical message well before the tap stays as it is.
     */
    @Test fun aSendSavedBy1132ThatHermesHoldsShowsOnce() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Synthetic words from 1.1.32"
        val tap = System.currentTimeMillis() - 60_000
        val old = json("id" to "old-send", "draft" to Draft(words).encode(), "state" to "uncertain", "created_at" to tap, "model" to "", "provider" to "",
            "queued" to false, "row_id" to "", "admission_id" to "").toString()
        val history = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        history.put(json("role" to "user", "text" to words, "row_id" to 970_011, "timestamp" to (tap - 3_600_000) / 1000.0))
        history.put(json("role" to "user", "text" to words, "row_id" to 970_012, "timestamp" to (tap + 3_000) / 1000.0))
        runBlocking { app.cache.write(scope, "pending", old, true) }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.projectionReady && vm.chat.value.uncertain.isBlank() && vm.chat.value.queued.any { it.id == "old-send" } }
        fun shown() = chatTimelineMessages(vm.chat.value.messages, vm.chat.value.queued).filter { it.text == words }.map { it.id }
        awaitSettled(vm, words, 15_000) { shown() == listOf("970011", "970012") }
        val kept = vm.chat.value.queued.single { it.id == "old-send" }
        assertEquals("kept as the copy of its own row", "970012", kept.rowId)
        assertEquals(UNCONFIRMED_OUTCOME, kept.outcome)
        assertNull(runBlocking { app.cache.read(scope, "pending") })
        assertTrue("never sent again", fixture.requests.none { it.string("method") == "prompt.submit" })
        // Opening the chat again reads the paired copy as saved: still once.
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.projectionReady }
        Thread.sleep(1_000); compose.waitForIdle()
        assertEquals(listOf("970011", "970012"), shown())
        assertEquals("970012", runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.queued.orEmpty().single { it.id == "old-send" }.rowId)
    }

    /**
     * fixrev-send-129 (REVIEW-5LANES-129 MUST 1): a legacy send nothing can name (no row, stamp or receipt) is settled by the chat itself once Hermes says
     * the chat is idle: its words stay as a copy with one grey tick, nothing holds the chat, and it is never sent again: not by the next message, not when
     * Hermes answers again, not after a restart.
     */
    @Test fun legacyPendingReceiptCanBeReviewedWithoutLosingItsDraft() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val legacy = json("id" to "legacy-send", "draft" to Draft("Legacy retained text").encode()).toString()
        fun submits() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("text") }
        runBlocking { app.cache.write(scope, "pending", legacy, true) }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.projectionReady && vm.chat.value.uncertain.isBlank() && vm.chat.value.queued.any { it.id == "legacy-send" } }
        val kept = vm.chat.value.queued.single { it.id == "legacy-send" }
        assertEquals("Legacy retained text", kept.text)
        assertEquals("kept, never waiting to go", "settled", kept.state)
        assertEquals(UNCONFIRMED_OUTCOME, kept.outcome)
        assertFalse("not in the box, so no Retry", kept.inBox())
        assertEquals("one grey tick", dev.hermes.android.ui.SendTick.Pending, dev.hermes.android.ui.localSendTick(kept, answered = false))
        assertNull(runBlocking { app.cache.read(scope, "pending") })
        assertTrue(fixture.requests.none { it.string("method") == "prompt.submit" })
        // The next message goes, and only it.
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput("Synthetic next message")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submits().isNotEmpty() }
        hermesAnswersAgain(vm, fixture)
        Thread.sleep(2_000); compose.waitForIdle()
        assertEquals(listOf("Synthetic next message"), submits())
        // A restart (a fresh view model from what is saved) keeps the copy as it is and sends nothing.
        val restartStore = ViewModelStore()
        try {
            lateinit var restarted: BeaconViewModel
            compose.runOnUiThread { restarted = ViewModelProvider(restartStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(restarted, "originGeneration", 100)
                field(restarted, "client", fixture.client)
                flow<AppState>(restarted, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                restarted.selectSession("chat-a")
            }
            compose.waitUntil(15_000) { restarted.chat.value.sessionId == "chat-a" && restarted.chat.value.projectionReady }
            hermesAnswersAgain(restarted, fixture)
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("never sent", listOf("Synthetic next message"), submits())
            assertEquals(kept, restarted.chat.value.queued.single { it.id == "legacy-send" })
            assertTrue(restarted.chat.value.uncertain.isBlank())
        } finally { compose.runOnUiThread { restartStore.clear() } }
    }

    @Test fun aNewerComposerEditSurvivesAQueuedCheckpoint() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        val lock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as Mutex
        runBlocking { lock.lock() }
        try {
            compose.runOnIdle {
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("id" to "attachment-a", "name" to "sample.txt", "mime" to "text/plain",
                    "scope_key" to fixture.scope.session("chat-a").key, "staged_base64" to "c2FtcGxl"))
                vm.composer(TextFieldValue("Original queued text")); vm.queue()
            }
            awaitQueueWrite(vm, fixture)
            assertTrue(vm.chat.value.queued.isEmpty())
            compose.runOnIdle { vm.composer(TextFieldValue("Newer composer text")) }
        } finally { lock.unlock() }
        compose.waitUntil(15_000) { vm.composer.value.text == "Newer composer text" && vm.chat.value.queued.singleOrNull()?.text == "Original queued text" }
        assertEquals("sample.txt", vm.chat.value.queued.single().attachments.single().string("name"))
        assertEquals("synthetic-model", vm.chat.value.queued.single().model)
        assertEquals("fixture", vm.chat.value.queued.single().provider)
        compose.waitUntil(15_000) {
            runBlocking { app.cache.read(fixture.scope.session("chat-a"), "draft")?.let(Draft::decode)?.let { it.text == "Newer composer text" && it.queued.singleOrNull()?.text == "Original queued text" } == true }
        }
    }

    @Test fun oversizedQueueMessageKeepsTheOnlyDraftAndAttachments() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        val tooLarge = json("id" to "synthetic", "name" to "large.txt", "mime" to "text/plain", "scope_key" to fixture.scope.session("chat-a").key,
            "staged_base64" to "A".repeat(17 * 1024 * 1024))
        compose.runOnIdle { vm.composer(TextFieldValue("Keep this draft")); flow<List<JSONObject>>(vm, "_attachments").value = listOf(tooLarge); vm.queue() }
        compose.waitUntil(30_000) { vm.ui.value.notice == "Too large to send." && vm.chat.value.queued.isEmpty() }
        assertEquals("Keep this draft", vm.composer.value.text)
        assertEquals("large.txt", vm.attachments.value.single().string("name"))
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    /** CHATQA-121 follow-up 3: a chat Hermes runs a reply in, which this phone never sent (the outbox, another device, a schedule), seeded with the person's row only. */
    private fun holdReplyFromElsewhere(fixture: NativeExperienceFixture, id: String = "chat-held") {
        fixture.addProfileConversation(fixture.scope.profile, id, "Held reply")
        fixture.nativeTurnStatus = "working"
        fixture.holdUnseenTurn(id)
    }
    private fun forgetHeldChat(fixture: NativeExperienceFixture, id: String = "chat-held") {
        fixture.unseenTurns.clear()
        val held = fixture.scope.session(id)
        val runtime = fixture.unseenRuntime(id)
        runBlocking { listOf("session", "draft", "pending", "running-turn", "selected-session", "live:$id", "live:$runtime").forEach { app.cache.delete(held, it) } }
    }
    private fun methodCount(fixture: NativeExperienceFixture, method: String) = fixture.requests.count { it.string("method") == method }

    /** A restart: the running view model stops where it is (the frame it waits for never arrives) and a fresh one opens [chat] from what is saved. */
    private fun restarted(old: BeaconViewModel, fixture: NativeExperienceFixture, chat: String, block: (BeaconViewModel) -> Unit) {
        compose.runOnUiThread { old.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        val store = ViewModelStore()
        try {
            lateinit var next: BeaconViewModel
            compose.runOnUiThread { next = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(next, "originGeneration", 100)
                field(next, "client", fixture.client)
                flow<AppState>(next, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = true, restoringSession = false)
                next.selectSession(chat)
            }
            compose.waitUntil(20_000) { next.chat.value.sessionId == chat && next.chat.value.projectionReady }
            block(next)
        } finally { compose.runOnUiThread { store.clear() } }
    }

    /**
     * CHATQA-121 follow-up 3: opening a chat while Hermes runs a reply this phone never sent shows it in progress with Stop at once, keeps it so while
     * Hermes holds the turn silent (a rate-limited model) across several quiet windows, then follows its stream. Opening it sends nothing.
     */
    @Test fun aChatOpenedWhileAReplyFromElsewhereRunsShowsItInProgressAndFollowsIt() = withFixture(canonical = true) { vm, fixture ->
        try {
            holdReplyFromElsewhere(fixture)
            field(vm, "streamSilenceMs", 1_000L)
            val submits = methodCount(fixture, "prompt.submit")
            val subscriptions = fixture.streamSubscriptions.get()
            compose.runOnIdle { vm.selectSession("chat-held") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-held" && vm.chat.value.projectionReady && vm.chat.value.streamId == "chat-held" }
            compose.onNodeWithTag("message-stop").assertIsDisplayed().assertIsEnabled()
            // Admitted, no stream for a while: still in progress after several quiet windows.
            Thread.sleep(4_000); compose.waitForIdle()
            assertEquals("chat-held", vm.chat.value.streamId)
            compose.onNodeWithTag("message-stop").assertIsDisplayed()
            // Then it streams.
            compose.waitUntil(15_000) { fixture.streamSubscriptions.get() > subscriptions }
            fixture.emitNativeEvent("message.delta", json("text" to "Words from the held reply"))
            compose.waitUntil(15_000) { vm.chat.value.liveText.contains("Words from the held reply") }
            fixture.persistTerminalMessages = true
            fixture.nativeTurnStatus = "idle"
            fixture.emitNativeEvent("message.complete", json("text" to "Words from the held reply, done."))
            compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text.contains("Words from the held reply, done.") } }
            assertEquals("Opening the chat sent nothing", submits, methodCount(fixture, "prompt.submit"))
        } finally { forgetHeldChat(fixture) }
    }

    /** CHATQA-121 follow-up 3: Stop on that reply interrupts its runtime (an older gateway), and nothing is sent. */
    @Test fun stopOnAReplyFromElsewhereInterruptsItsRuntime() = withFixture { vm, fixture ->
        try {
            holdReplyFromElsewhere(fixture)
            val runtime = fixture.unseenRuntime("chat-held")
            compose.runOnIdle { vm.selectSession("chat-held") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-held" && vm.chat.value.streamId == runtime }
            compose.onNodeWithTag("message-stop").assertIsDisplayed().performClick()
            compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.interrupt" } }
            assertEquals(listOf(runtime), fixture.requests.filter { it.string("method") == "session.interrupt" }.map { it.getJSONObject("params").string("session_id") })
            assertEquals("Nothing sent", 0, methodCount(fixture, "prompt.submit"))
            assertTrue("No error: ${vm.ui.value.error}", vm.ui.value.error.isBlank())
        } finally { fixture.nativeTurnStatus = "idle"; forgetHeldChat(fixture) }
    }

    /** CHATQA-121 follow-up 3: on a Hermes with session authority, Stop on that reply interrupts its running generation and Hermes confirms it. */
    @Test fun stopOnACanonicalReplyFromElsewhereInterruptsItsGeneration() = withFixture(canonical = true) { vm, fixture ->
        try {
            holdReplyFromElsewhere(fixture)
            compose.runOnIdle { vm.selectSession("chat-held") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-held" && vm.chat.value.streamId == "chat-held" }
            compose.onNodeWithTag("message-stop").assertIsDisplayed().performClick()
            compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.interrupt" } }
            val interrupt = fixture.requests.single { it.string("method") == "session.interrupt" }.getJSONObject("params")
            assertEquals("chat-held", interrupt.string("session_id"))
            assertEquals(7, interrupt.optInt("execution_generation", -1))
            Thread.sleep(1_000); compose.waitForIdle()
            assertTrue("Hermes confirmed the stop: ${vm.ui.value.error}", vm.ui.value.error.isBlank())
            assertEquals("Nothing sent", 0, methodCount(fixture, "prompt.submit"))
        } finally { fixture.nativeTurnStatus = "idle"; forgetHeldChat(fixture) }
    }

    /** CHATQA-121 follow-up 3: an open chat that ends on a reply is never asked about; when another device starts a turn in it, Hermes saves the person's row and the chat follows the reply. */
    @Test fun anOpenChatFollowsAReplyAnotherDeviceStartsInIt() = withFixture(canonical = true) { vm, fixture ->
        try {
            field(vm, "streamWatchMs", 300L)
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.chat.value.streamId.isBlank() }
            Thread.sleep(1_000); compose.waitForIdle()
            val looks = methodCount(fixture, "session.active_list")
            Thread.sleep(1_500); compose.waitForIdle()
            assertEquals("An idle chat that ends on a reply is not asked about", looks, methodCount(fixture, "session.active_list"))
            val subscriptions = fixture.streamSubscriptions.get()
            fixture.nativeTurnStatus = "working"
            fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "user", "text" to "Sent from another device", "row_id" to 12))
            fixture.holdUnseenTurn("chat-a")
            compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" }
            compose.onNodeWithTag("message-stop").assertIsDisplayed()
            compose.waitUntil(15_000) { fixture.streamSubscriptions.get() > subscriptions }
            fixture.emitNativeEvent("message.delta", json("text" to "Answer to the other device"))
            compose.waitUntil(15_000) { vm.chat.value.liveText.contains("Answer to the other device") }
            assertEquals("Nothing sent", 0, methodCount(fixture, "prompt.submit"))
        } finally { fixture.nativeTurnStatus = "idle"; fixture.unseenTurns.clear() }
    }

    /** CHATQA-121 follow-up 3: a chat whose history stops inside a turn while Hermes runs nothing there shows no reply in progress; the look only lists, it never resumes. */
    @Test fun aChatWhoseHistoryStopsInsideATurnShowsNothingWhileHermesIsIdle() = withFixture(canonical = true) { vm, fixture ->
        try {
            fixture.addProfileConversation(fixture.scope.profile, "chat-held", "Held reply")
            val looks = methodCount(fixture, "session.active_list")
            val resumes = methodCount(fixture, "session.resume")
            compose.runOnIdle { vm.selectSession("chat-held") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-held" && vm.chat.value.projectionReady && methodCount(fixture, "session.active_list") > looks }
            Thread.sleep(1_500); compose.waitForIdle()
            assertTrue(vm.chat.value.streamId.isBlank())
            compose.onNodeWithTag("message-stop").assertDoesNotExist()
            assertEquals("Browsing never resumes", resumes, methodCount(fixture, "session.resume"))
            assertEquals("Nothing sent", 0, methodCount(fixture, "prompt.submit"))
        } finally { forgetHeldChat(fixture) }
    }

    /**
     * CHATQA-121 follow-up 4: the network drops while a send's answer is on its way (Hermes took it and keeps the person's row; the phone never hears
     * back). fixrev-send-129: nothing names it on this Hermes, so once Hermes says the chat is idle the chat keeps its copy by itself, and the copy is
     * Hermes' own row by its words: the message shows once, nothing saved can bring a second copy back, nothing sends it again, and reopening the chat
     * brings nothing back.
     */
    @Test fun anUnconfirmedSendSettlesByItselfAndIsNeverSentAgain() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Words lost on the way"
        fun shown() = chatTimelineMessages(vm.chat.value.messages, vm.chat.value.queued).count { it.text == words }
        fun hermesRows() = vm.chat.value.messages.count { it.role == "user" && it.text == words }
        fun submits() = fixture.requests.count { it.string("method") == "prompt.submit" }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.persistTerminalMessages = true
        fixture.holdPromptAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submits() == 1 }
        fixture.dropHeldAcknowledgements()
        fixture.nativeTurnStatus = "idle"
        // Nothing to tap: the chat settles it, and the message is Hermes' row, shown once.
        awaitSettled(vm, words, 45_000) { vm.chat.value.uncertain.isBlank() && hermesRows() == 1 && shown() == 1 }
        compose.onNodeWithTag("unconfirmed-bubble").assertDoesNotExist()
        assertNull("the saved send record", runBlocking { app.cache.read(scope, "pending") })
        assertEquals("nothing in the box", 0, runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode)?.queued.orEmpty() }.count { it.text == words && it.inBox() })
        // Nothing sends it, and opening the chat again (its saved records read again) brings nothing back.
        Thread.sleep(3_000); compose.waitForIdle()
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && hermesRows() == 1 }
        Thread.sleep(2_000); compose.waitForIdle()
        assertTrue("no unconfirmed send came back", vm.chat.value.uncertain.isBlank())
        assertEquals("no second copy came back", 1, shown())
        assertEquals("never sent again", 1, submits())
        // Hermes kept it: its own row shows it, once.
        assertEquals(1, hermesRows())
        compose.onNodeWithTag("unconfirmed-bubble").assertDoesNotExist()
    }

    /**
     * CHATQA-121 follow-up 4: the same for a message the box sent; its copy is saved in the chat's draft (where TURN's hold also lives). fixrev-send-129:
     * once Hermes says the chat is idle that copy is kept as it is (one grey tick, out of the box), nothing else is saved for it, and reopening the chat
     * neither brings back an unconfirmed send nor sends it again.
     */
    @Test fun anUnconfirmedSendFromTheBoxIsKeptAndNeverSentAgain() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Box words lost on the way"
        fun copies() = vm.chat.value.queued.count { it.text == words }
        fun saved() = runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode)?.queued.orEmpty() }.filter { it.text == words }
        fun submits() = fixture.requests.count { it.string("method") == "prompt.submit" }
        fun kept() = vm.chat.value.queued.singleOrNull { it.text == words }?.takeIf { it.state == "settled" && it.outcome == UNCONFIRMED_OUTCOME }
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        startTurn(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Queue").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == words && it.state == "queued" } }
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "First reply"))
        compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() }
        // The box sends it once the chat is opened again (this gateway proves the finished turn only then), and the network drops on the way back.
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { submits() == 2 }
        fixture.dropHeldAcknowledgements()
        fixture.nativeTurnStatus = "idle"
        // Nothing to tap: once its turn is over the chat keeps the copy by itself.
        awaitSettled(vm, words, 45_000) { kept() != null && vm.chat.value.uncertain.isBlank() }
        val id = kept()!!.id
        assertEquals("one copy", 1, copies())
        assertEquals("the kept copy is saved, out of the box", listOf(false), saved().map { it.inBox() })
        assertNull("the saved send record", runBlocking { app.cache.read(scope, "pending") })
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-message:$id"))
        compose.onNode(hasTestTag("send-tick:pending") and hasAnyAncestor(hasTestTag("queued-message:$id")), useUnmergedTree = true).assertExists()
        Thread.sleep(2_000); compose.waitForIdle()
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        Thread.sleep(2_000); compose.waitForIdle()
        assertTrue("no unconfirmed send came back", vm.chat.value.uncertain.isBlank())
        assertEquals("the copy came back as it was", id, kept()?.id)
        assertEquals("one copy", 1, copies())
        assertEquals("never sent again", 2, submits())
    }

    /**
     * fixrev-send-129 part 3 (REREVIEW-FIXES-129 MUST 1, case A): a photo send whose staging fails after the owner left its chat never reached Hermes.
     * Reopened, the chat holds nothing unconfirmed: the message is in the box once (never also as an unconfirmed bubble), and its Send sends it once,
     * with its photo, under the row's own submission.
     */
    @Test fun aSendWhoseStagingFailsAfterItsChatWasLeftComesBackOnceAndGoesOnce() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Synthetic photo left while staging"
        val photo = json("id" to java.util.UUID.randomUUID().toString(), "name" to "synthetic.png", "mime" to "image/png", "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdStagingAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.runOnIdle { flow<List<JSONObject>>(vm, "_attachments").value = listOf(photo) }
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "image.attach_bytes" } && runBlocking { app.cache.read(scope, "pending") } != null }
        val sent = PendingSend.decode(scope, requireNotNull(runBlocking { app.cache.read(scope, "pending") }))
        // The owner leaves the chat while the photo stages; then the staging fails (the connection drops under it).
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        fixture.holdStagingAcknowledgement = false
        fixture.dropHeldAcknowledgements()
        Thread.sleep(2_000); compose.waitForIdle()
        val seen = java.util.concurrent.CopyOnWriteArrayList<ChatState>()
        val recorder = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { vm.chat.collect { seen += it } }
        try {
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            awaitSettled(vm, words, 15_000) { submitParams(fixture).isNotEmpty() || vm.chat.value.queued.count { it.id == sent.id && it.inBox() } == 1 }
            Thread.sleep(2_000); compose.waitForIdle()
            // The row's Send sends it: a photo whose upload broke waits for the owner (AttachmentStalled is never sent again by itself).
            vm.chat.value.queued.firstOrNull { it.text == words && it.inBox() }?.let { row -> compose.runOnIdle { vm.retryQueued(row.id) } }
            awaitSettled(vm, words, 20_000) { submitParams(fixture).isNotEmpty() }
            Thread.sleep(3_000); compose.waitForIdle()
        } finally { recorder.cancel() }
        val opened = seen.filter { it.sessionId == "chat-a" }
        assertTrue("never held as unconfirmed", opened.none { it.uncertain == sent.id && it.status != "Sending" })
        assertTrue("never two box rows", opened.all { state -> queueBoxItems(state.queued).count { it.text == words } <= 1 })
        assertEquals("exactly one later submit", 1, submitParams(fixture).size)
        assertEquals(words, submitParams(fixture).single().string("text"))
        assertEquals("under its row's submission", vm.chat.value.queued.single { it.id == sent.id }.submissionId, submitParams(fixture).single().string("submission_id"))
        assertEquals("with its photo", 1, submitParams(fixture).single().optJSONArray("attachments")?.length())
        assertTrue(vm.chat.value.uncertain.isBlank() || vm.chat.value.status == "Sending")
    }

    /**
     * fixrev-send-129 part 3 (REREVIEW-FIXES-129 MUST 1, case B): the outbox sends a closed chat's waiting photo; the owner opens that chat while the photo
     * stages (the open restores the send's record), and then the staging fails. The open chat holds nothing unconfirmed: the message waits in the box
     * once, and its Send sends it once.
     */
    @Test fun anOutboxSendWhoseStagingFailsWhileItsChatOpensComesBackOnceAndGoesOnce() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Synthetic outbox photo"
        val photo = json("id" to java.util.UUID.randomUUID().toString(), "name" to "synthetic.png", "mime" to "image/png", "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
        val waiting = QueuedMessage(words, listOf(photo), state = "queued", outcome = OFFLINE_OUTCOME, afterRowId = "", sentAt = System.currentTimeMillis())
        try {
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(waiting)) }
            runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(waiting)) }; app.cache.write(fixture.scope, OFFLINE_OUTBOX_KIND, org.json.JSONArray(listOf("chat-a")).toString(), true) }
            // fixrev-send-129 part 4: held before the switch, whose own outbox drain can already stage chat-a's photo.
            fixture.holdStagingAcknowledgement = true
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.drainOfflineOutbox() }
            compose.waitUntil(20_000) { fixture.requests.any { it.string("method") == "image.attach_bytes" } && runBlocking { app.cache.read(scope, "pending") } != null }
            // The owner opens the chat while its outbox send stages; then the staging fails.
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            fixture.holdStagingAcknowledgement = false
            fixture.dropHeldAcknowledgements()
            awaitSettled(vm, words, 15_000) { vm.chat.value.uncertain.isBlank() && vm.chat.value.queued.count { it.id == waiting.id && it.inBox() } == 1 }
            Thread.sleep(2_000); compose.waitForIdle()
            assertTrue("still nothing unconfirmed", vm.chat.value.uncertain.isBlank())
            assertEquals("one box row", 1, queueBoxItems(vm.chat.value.queued).count { it.text == words })
            assertTrue("nothing written yet", submitParams(fixture).isEmpty())
            // The row's Send sends it (a photo whose upload broke waits for the owner).
            compose.runOnIdle { vm.retryQueued(waiting.id) }
            awaitSettled(vm, words, 20_000) { submitParams(fixture).isNotEmpty() }
            Thread.sleep(3_000); compose.waitForIdle()
            assertEquals("exactly one later submit", 1, submitParams(fixture).size)
            assertEquals(words, submitParams(fixture).single().string("text"))
            assertEquals("under its row's submission", vm.chat.value.queued.single { it.id == waiting.id }.submissionId, submitParams(fixture).single().string("submission_id"))
            assertEquals("with its photo", 1, submitParams(fixture).single().optJSONArray("attachments")?.length())
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    /**
     * fixrev-send-129 part 4 (REVIEW-DELTA2-129 finding 4): the chat is opened again while its photo send stages, and the restore stops right after it
     * read the send's record. The send then saves its route, writes its prompt and loses the answer. The open finishes from the record as it is
     * now: the send is never put back in the box, and it is never written a second time.
     */
    @Test fun aRestoreHeldAfterItsReadNeverBoxesAWrittenSend_canonical() = restoreHeldAfterItsReadNeverBoxesAWrittenSend(canonical = true)
    @Test fun aRestoreHeldAfterItsReadNeverBoxesAWrittenSend_legacy() = restoreHeldAfterItsReadNeverBoxesAWrittenSend(canonical = false)

    private fun restoreHeldAfterItsReadNeverBoxesAWrittenSend(canonical: Boolean) = withFixture(canonical = canonical) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Synthetic words written while a reopen waited"
        val photo = json("id" to java.util.UUID.randomUUID().toString(), "name" to "synthetic.png", "mime" to "image/png", "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
        fun stored() = runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it) }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.persistTerminalMessages = true; fixture.persistCanonicalUserRows = true; fixture.answerLegacyImageAttach = true
        fixture.holdStagingAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.runOnIdle { flow<List<JSONObject>>(vm, "_attachments").value = listOf(photo) }
        compose.onNodeWithTag("message-send").performClick()
        awaitSettled(vm, words, 15_000) {
            fixture.requests.any { it.string("method") in setOf("image.attach_bytes", "image.attach") } && stored() != null &&
                runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.text?.isEmpty() == true
        }
        val sent = requireNotNull(stored())
        assertEquals(SEND_PREPARING, sent.state)
        // The chat is opened again while the photo stages; its restore is held right after it read the send's record (still preparing).
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val armed = java.util.concurrent.atomic.AtomicBoolean(true)
        vm.restoreReadGateForTest = { held -> if (held == scope && armed.getAndSet(false)) { entered.complete(Unit); release.await() } }
        val seen = java.util.concurrent.CopyOnWriteArrayList<ChatState>()
        val recorder = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { vm.chat.collect { seen += it } }
        try {
            compose.runOnIdle { vm.selectSession("chat-a") }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { entered.await() } }
            // The send writes its prompt now and its answer is lost.
            fixture.holdStagingAcknowledgement = false
            fixture.holdPromptAcknowledgement = true
            fixture.releaseHeldOnly()
            awaitSettled(vm, words, 15_000) { submitParams(fixture).size == 1 }
            fixture.dropHeldAcknowledgements()
            awaitSettled(vm, words, 20_000) { sent.submissionId !in sendsBeforeWrite && stored()?.state != SEND_PREPARING }
            release.complete(Unit)
            awaitSettled(vm, words, 15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            fixture.nativeTurnStatus = "idle"
            Thread.sleep(4_000); compose.waitForIdle()
            hermesAnswersAgain(vm, fixture)
            Thread.sleep(3_000); compose.waitForIdle()
            recorder.cancel()
            assertTrue("never in the box, at any moment", seen.none { state -> queueBoxItems(state.queued).any { it.text == words } })
            assertTrue("never saved back in the box", runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.queued.orEmpty().none { it.text == words && it.inBox() })
            assertTrue("only its own words", submitParams(fixture).all { it.string("text") == words })
            if (canonical) {
                // The canonical wire names the submission: every write is this one, and Hermes holds it once.
                assertTrue("only under its own submission", submitParams(fixture).all { it.getString("submission_id") == sent.submissionId })
                assertEquals("Hermes holds it once", 1, fixture.canonicalAdmissionsFor(sent.submissionId))
            } else assertEquals("written once (the legacy wire carries no submission id)", 1, submitParams(fixture).size)
        } finally { recorder.cancel(); release.complete(Unit); vm.restoreReadGateForTest = null }
    }

    /**
     * fixrev-send-129 part 4 (REVIEW-DELTA2-129 finding 7): the open chat drains a queued photo, the owner switches chats while it stages, and the upload
     * breaks (AttachmentStalled). The row waits as Not sent (Upload failed), as it does when the owner stays: nothing sends it again by itself, neither
     * Hermes answering again nor reopening the chat; the owner's Send sends it once.
     */
    @Test fun aQueuedPhotoWhoseUploadBreaksAfterAChatSwitchWaitsForTheOwnersSend() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Synthetic queued photo cut after a switch"
        val photo = json("id" to java.util.UUID.randomUUID().toString(), "name" to "synthetic.png", "mime" to "image/png", "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
        val row = QueuedMessage(words, listOf(photo), state = "queued", afterRowId = "", sentAt = System.currentTimeMillis())
        fun savedRow() = runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.queued.orEmpty().firstOrNull { it.id == row.id }
        fun stagings() = fixture.requests.count { it.string("method") == "image.attach_bytes" }
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(row)) }
            runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(row)) } }
            fixture.holdStagingAcknowledgement = true
            compose.runOnIdle { vm.retryQueued(row.id) }
            compose.waitUntil(20_000) { stagings() == 1 }
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            fixture.holdStagingAcknowledgement = false
            fixture.dropHeldAcknowledgements()
            compose.waitUntil(15_000) { savedRow()?.fileNotSent() == true }
            // Nothing sends it by itself: Hermes answering again, or opening the chat again.
            hermesAnswersAgain(vm, fixture)
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            Thread.sleep(4_000); compose.waitForIdle()
            assertEquals("staged once, never again by itself", 1, stagings())
            assertTrue("never written by itself", submitParams(fixture).isEmpty())
            assertTrue("Not sent (Upload failed) in the box", vm.chat.value.queued.single { it.id == row.id }.fileNotSent())
            // The owner's Send sends it once.
            compose.runOnIdle { vm.retryQueued(row.id) }
            awaitSettled(vm, words, 20_000) { submitParams(fixture).isNotEmpty() }
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("once", 1, submitParams(fixture).size)
            assertEquals(words, submitParams(fixture).single().string("text"))
            assertEquals("with its photo", 1, submitParams(fixture).single().optJSONArray("attachments")?.length())
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    /** fixrev-send-129: waits for the chat to settle [words] by itself; a timeout says what the chat held for them (the bare timeout says nothing). */
    private fun awaitSettled(vm: BeaconViewModel, words: String, ms: Long, done: () -> Boolean) {
        try { compose.waitUntil(ms, done) } catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            val chat = vm.chat.value
            @Suppress("UNCHECKED_CAST")
            val pending = BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }.get(vm) as Map<String, PendingSend>
            throw AssertionError("not settled: uncertain=${chat.uncertain} status=${chat.status} stream=${chat.streamId} notice=${vm.ui.value.notice} " +
                "copies=${chat.queued.filter { it.text == words }.map { "${it.state}/${it.outcome}/${it.rowId}/${it.afterRowId}" }} " +
                "rows=${chat.messages.filter { it.text == words }.map { "${it.role}:${it.id}" }} pending=${pending.values.map { "${it.state}/${it.rowId}/${it.admissionId}" }}", e)
        }
    }

    /** CHATQA-121 follow-up 5: Hermes answers again after it was out of reach (the reach check's banner comes and goes), as when the connection comes back. */
    private fun hermesAnswersAgain(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val unreachable = BeaconViewModel::class.java.getDeclaredField("hermesWasUnreachable").apply { isAccessible = true }
        // Any answer from Hermes clears the mark, so it is set again until the app has seen it.
        compose.waitUntil(10_000) {
            dev.hermes.android.data.HermesReach.failed(fixture.scope.origin, java.net.ConnectException("Synthetic: Hermes out of reach"))
            unreachable.getBoolean(vm)
        }
        dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
        compose.waitUntil(10_000) { !unreachable.getBoolean(vm) }
    }
    private fun submitParams(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }

    /**
     * Owner, 8 Dec, on the Honor: "/plan Check these documents ..." with a photo staged said "Check the command, then run it" and "Wait for the reply
     * and attachments first.", and never reached the agent. Hermes answers `/plan` with a `send` whose `message` is the turn (`_prompt_builtin`,
     * tui_gateway/methods_tools.py:646-656): the phone now takes it as this chat's next message, and its bubble says `/plan Check these documents`,
     * never the expanded prompt (Hermes desktop: use-prompt-actions/slash.ts:471-520, queue-if-busy.ts).
     *
     * 1. Nothing running: the command's message reaches Hermes as the turn. 2. A reply running, a photo staged: it waits in the box with Hermes'
     * message and the photo, and nothing is sent. (The photo's own staging needs the real relay; the row carries it here, and the end of such a
     * turn is the class's case above, aMessageQueuedWhileAReplyRuns..., with H5's two known-flaky waits.)
     */
    @Test fun aPlanCommandGoesOutAsItsOwnTurnOrWaitsInTheBoxWithItsPhoto() = withFixture { vm, fixture ->
        val typed = "/plan Check these documents"
        val built = "Write a markdown implementation plan for: check these documents. Read every attachment first and change nothing."
        fixture.extraCommands = listOf("/plan" to "Write a markdown implementation plan")
        fixture.commandDispatchResult = json("type" to "send", "message" to built)
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            runBlocking { vm.loadSlashCatalog(force = true).join() }
            compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "plan" } == true }

            // 1. Nothing is running: the command's own message is the turn Hermes receives.
            compose.waitUntil(15_000) { vm.composer.value.text.isBlank() }
            compose.onNodeWithTag("message-input").performTextInput(typed)
            // It reads as the message it is: the box says Send, never "Run command", and no command list sits under it.
            compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Send")
            compose.onAllNodesWithText("Run command").assertCountEquals(0)
            compose.onAllNodesWithTag("slash-suggestions").assertCountEquals(0)
            compose.onNodeWithTag("message-send").performClick()
            runCatching { compose.waitUntil(20_000) { submits(fixture) == 1 } }
            assertEquals("the command's turn reached Hermes: notice='${vm.ui.value.notice}' error='${vm.ui.value.error}' " +
                "methods=${fixture.requests.map { it.string("method") }} queued=${vm.chat.value.queued.map { it.text }} " +
                "composer='${vm.composer.value.text}'", 1, submits(fixture))
            assertTrue("the command ran once", fixture.requests.any {
                it.string("method") == "command.dispatch" && it.getJSONObject("params").string("name") == "plan"
            })
            val first = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
            assertEquals("Hermes receives its own message, not the words of the command", built, first.string("text"))
            // The chat shows the command as the owner typed it, never the expanded prompt.
            compose.waitUntil(15_000) { compose.onAllNodes(inTranscript(typed), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodes(inTranscript(typed), useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodes(hasText("Write a markdown implementation plan", substring = true), useUnmergedTree = true).assertCountEquals(0)

            // 2. A reply running with a photo staged: the same command waits, with the same message and the photo, and nothing is sent. The turn
            // above is the reply that runs; it left the chat busy.
            compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && vm.composer.value.text.isBlank() }
            compose.runOnIdle {
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("id" to "00000000-0000-4000-8000-000000000021", "name" to "documents.pdf",
                    "mime" to "application/pdf", "scope_key" to fixture.scope.session("chat-a").key, "staged_base64" to "JVBERi0xLjQK"))
            }
            compose.onNodeWithTag("message-input").performTextInput(typed)
            compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Queue")
            compose.onAllNodesWithText("Run command").assertCountEquals(0)
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == typed && it.state == "queued" } && vm.composer.value.text.isBlank() }
            val row = vm.chat.value.queued.single { it.text == typed }
            assertEquals("the waiting turn carries Hermes' message, the bubble the command as typed", built, row.wire)
            assertEquals("its photo waits with it", "documents.pdf", row.attachments.single().string("name"))
            assertTrue("the photo left the composer", vm.attachments.value.isEmpty())
            compose.onNodeWithTag("queue-text:${row.id}").assertTextEquals(typed)
            compose.onAllNodesWithTag("queued-message:${row.id}").assertCountEquals(0)
            assertEquals("Hermes has only the turn already running", 1, submits(fixture))
            runCatching { compose.waitUntil(2_500) { submits(fixture) > 1 } }
            assertEquals("nothing goes while the reply runs", 1, submits(fixture))
        } finally {
            // Leave nothing waiting behind the open turn: a row that survives this test is what a later case's one-row count trips over.
            compose.runOnIdle { vm.chat.value.queued.filter { it.text == typed }.forEach { vm.removeQueued(it.id) } }
            runCatching { compose.waitUntil(10_000) { vm.chat.value.queued.none { it.text == typed } } }
            fixture.extraCommands = emptyList(); fixture.commandDispatchResult = null
        }
    }

    /** The submit's payload as Hermes digests it (the runtime handle aside). */
    private fun payload(params: JSONObject) = params.copy().apply { remove("session_id") }.toString()

    /**
     * Owner 17:07 (S1): Send with a photo while the chat's model believes the app is not in front, one of the conditions that stop send() before any
     * request. It used to vanish while the composer, which still held it, showed it again with no word (the owner's video, frame by frame); now it waits
     * in the box as Not sent with its words and photo, the composer is empty, nothing reached Hermes, and the chat says so. Back in front (onStart,
     * which a relaunch used to skip: ForegroundAfterRelaunchDeviceTest), it goes by itself, once, with its photo.
     */
    @Test fun aPhotoSendStoppedBeforeHermesWaitsInTheBoxAsNotSentNeverBackInTheDraft() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic long request with a photo"
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.runOnIdle {
            flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("id" to "00000000-0000-4000-8000-000000000007", "name" to "Photo.png", "mime" to "image/png",
                "scope_key" to fixture.scope.session("chat-a").key, "staged_base64" to "iVBORw0KGgo="))
        }
        compose.onNodeWithTag("message-input").performTextInput(words)
        try {
            compose.runOnIdle { vm.foreground(false) }
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == words } }
            val row = vm.chat.value.queued.single { it.text == words }
            assertTrue("Not sent", queueBoxSaysNotSent(row) && row.waitingForConnection())
            assertEquals("its photo stays with it", "Photo.png", row.attachments.single().string("name"))
            assertEquals("never back in the draft", "", vm.composer.value.text)
            assertTrue(vm.attachments.value.isEmpty())
            compose.waitUntil(15_000) { vm.chat.value.uncertain.isBlank() && vm.ui.value.notice.isNotBlank() }
            assertEquals("Couldn't send it now. It's in the queue.", vm.ui.value.notice)
            assertEquals("never back in the draft once the send let go", "", vm.composer.value.text)
            assertEquals("nothing reached Hermes", 0, submitParams(fixture).size)
            // In front again (the activity's onStart): the copy in the box goes by itself, once, with its photo, and no tap.
            compose.runOnIdle { vm.foreground(true) }
            compose.waitUntil(20_000) { submitParams(fixture).size == 1 }
            compose.waitUntil(15_000) { vm.chat.value.queued.none { it.text == words && it.inBox() } }
            assertEquals("its photo went with it", 1, fixture.requests.count { it.string("method") == "image.attach_bytes" })
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("sent once", 1, submitParams(fixture).size)
            assertEquals("", vm.composer.value.text)
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    /**
     * CHATQA-121 follow-up 5: Hermes admitted the send, and the socket dropped before its answer came back. The saved user row appears after the repeat
     * so the test exercises replay of the original submission ID and staged payload. Beacon follows the existing admission and shows the reply once.
     */
    @Test fun aSendWhoseAnswerWasLostIsAskedAgainAndFollowsTheAdmissionHermesHolds() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words whose answer was lost"
        fun stagings() = fixture.requests.count { it.string("method") == "image.attach_bytes" }
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            fixture.persistTerminalMessages = true
            fixture.holdPromptAcknowledgement = true
            compose.runOnIdle {
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("id" to "00000000-0000-4000-8000-000000000005", "name" to "photo.png", "mime" to "image/png",
                    "scope_key" to fixture.scope.session("chat-a").key, "staged_base64" to "iVBORw0KGgo="))
            }
            compose.onNodeWithTag("message-input").performTextInput(words)
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { submitParams(fixture).size == 1 && fixture.hasHeldAcknowledgement() }
            val first = submitParams(fixture).single()
            val submission = first.getString("submission_id")
            assertEquals("Hermes took it", 1, fixture.canonicalAdmissionsFor(submission))
            val scope = fixture.scope.session("chat-a")
            val admission = fixture.canonicalAdmissions.keys.single()
            assertEquals("started", fixture.canonicalAdmissions.getValue(admission).string("status"))
            assertTrue("history is still waiting for the user row", fixture.userRowsIn(scope.session, words).isEmpty())
            fixture.dropHeldAcknowledgements()
            // Only the socket dropped, so Hermes answers at once: asked again, under the same identity and payload, with the staged image's path.
            compose.waitUntil(20_000) { submitParams(fixture).size == 2 }
            val second = submitParams(fixture)[1]
            assertEquals(submission, second.getString("submission_id"))
            assertEquals("the same payload", payload(first), payload(second))
            assertEquals("the staged image is sent again, never staged again", 1, stagings())
            fixture.persistCanonicalUserRow(admission)
            compose.waitUntil(20_000) { vm.chat.value.uncertain.isBlank() && vm.chat.value.streamId.isNotBlank() }
            // The stream the app follows is subscribed a moment after the bubble settles.
            compose.waitUntil(15_000) { fixture.activeRuntimeForTest() != null }
            fixture.nativeTurnStatus = "idle"
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply"))
            compose.waitUntil(20_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.role == "assistant" && it.text == "Synthetic reply" } }
            compose.waitUntil(15_000) { vm.chat.value.messages.count { it.role == "user" && it.text == words } == 1 }
            assertEquals("one admission", 1, fixture.canonicalAdmissionsFor(submission))
            assertEquals("one row with the original submission ID", submission, fixture.userRowsIn(scope.session, words).single().second)
            assertNull("no saved send record", runBlocking { app.cache.read(fixture.scope.session("chat-a"), "pending") })
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("asked once", 2, submitParams(fixture).size)
            compose.onNodeWithTag("unconfirmed-bubble").assertDoesNotExist()
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    /**
     * CHATQA-121 follow-up 5, the demo case: the network dropped as the send went, before Hermes read it (no admission, no row). When Hermes answers
     * again it is asked once more under the same identity: Hermes admits it once, the reply comes, and Hermes keeps one admission and one row.
     */
    @Test fun aSendHermesNeverGotIsAskedAgainAndGoesExactlyOnce() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words dropped before they left"
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            fixture.persistTerminalMessages = true; fixture.persistCanonicalUserRows = true
            fixture.dropNextPromptUnread = true
            compose.onNodeWithTag("message-input").performTextInput(words)
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(20_000) { fixture.unreadPrompts.get() == 1 && submitParams(fixture).size == 1 }
            val submission = submitParams(fixture).single().getString("submission_id")
            compose.waitUntil(20_000) { vm.chat.value.uncertain.isBlank() && vm.chat.value.streamId.isNotBlank() }
            // The stream the app follows is subscribed a moment after the bubble settles.
            compose.waitUntil(15_000) { fixture.activeRuntimeForTest() != null }
            fixture.nativeTurnStatus = "idle"
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply to the dropped words"))
            compose.waitUntil(20_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.role == "assistant" && it.text == "Synthetic reply to the dropped words" } }
            compose.waitUntil(15_000) { vm.chat.value.messages.count { it.role == "user" && it.text == words } == 1 }
            assertEquals("one admission", 1, fixture.canonicalAdmissionsFor(submission))
            assertEquals("one row", 1, fixture.userRows(words))
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("Hermes got it once", 1, submitParams(fixture).size)
            compose.onNodeWithTag("unconfirmed-bubble").assertDoesNotExist()
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    /**
     * CHATQA-121 follow-up 5: the turn finished while the send's answer was lost (Hermes ran it and wrote its reply). Asked again, Hermes answers with
     * the finished admission ("terminal"): the bubble is confirmed, the reply shows, and the message shows once.
     */
    @Test fun aSendWhoseTurnFinishedWhileItsAnswerWasLostShowsItsReply() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words whose turn finished meanwhile"
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            fixture.persistTerminalMessages = true; fixture.persistCanonicalUserRows = true
            fixture.holdPromptAcknowledgement = true
            compose.onNodeWithTag("message-input").performTextInput(words)
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { submitParams(fixture).size == 1 }
            val submission = submitParams(fixture).single().getString("submission_id")
            // Hermes runs the turn to its end and writes the reply while the answer is on its way.
            val admission = fixture.canonicalAdmissions.keys.single()
            fixture.setCanonicalAdmission(admission, "terminal", "completed")
            fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "assistant", "text" to "Synthetic finished reply", "row_id" to 990_001))
            fixture.dropHeldAcknowledgements()
            compose.waitUntil(20_000) { submitParams(fixture).size == 2 }
            compose.waitUntil(20_000) { vm.chat.value.uncertain.isBlank() && vm.chat.value.messages.any { it.role == "assistant" && it.text == "Synthetic finished reply" } }
            compose.waitUntil(15_000) { vm.chat.value.messages.count { it.role == "user" && it.text == words } == 1 }
            assertEquals("one admission", 1, fixture.canonicalAdmissionsFor(submission))
            assertEquals("one row", 1, fixture.userRows(words))
            assertNull("no saved send record", runBlocking { app.cache.read(fixture.scope.session("chat-a"), "pending") })
            Thread.sleep(2_000); compose.waitForIdle()
            compose.onNodeWithTag("unconfirmed-bubble").assertDoesNotExist()
            compose.waitUntil(10_000) { compose.onAllNodesWithText(words).fetchSemanticsNodes().size == 1 }
            assertEquals("asked once", 2, submitParams(fixture).size)
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }



    /**
     * fixrev-send-129: a canonical send whose answer is lost twice (the first send and the ask). Its record is saved while it is unconfirmed; Hermes keeps
     * its row under the submission stamp, so the chat settles it by itself: the words show once, from Hermes' row. Returns the submission id.
     */
    private fun loseTwiceAndSettle(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String, rows: Int = 1): String {
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.persistTerminalMessages = true; fixture.persistCanonicalUserRows = true
        fixture.holdPromptAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submitParams(fixture).size == 1 }
        fixture.dropHeldAcknowledgements(keepHolding = true)
        compose.waitUntil(20_000) { submitParams(fixture).size == 2 }
        assertNotNull("the unconfirmed send is saved", runBlocking { app.cache.read(fixture.scope.session("chat-a"), "pending") })
        fixture.dropHeldAcknowledgements()
        awaitSettled(vm, words, 30_000) { vm.chat.value.uncertain.isBlank() && vm.chat.value.messages.count { it.role == "user" && it.text == words } == rows }
        return submitParams(fixture).first().getString("submission_id")
    }

    /**
     * CHATQA-121 follow-up 5, fixrev-send-129 (1.2.9): a send whose answer and whose one ask's answer are both lost. Hermes holds it under its stamp, so
     * the chat settles it from that row without waiting for Hermes to answer again; Hermes answering again then asks nothing, and the turn's reply
     * follows. One submission (the send and its one ask, under one id), one admission, one row, and no saved send record.
     */
    @Test fun anAskLostAgainIsSettledByItsStampedRowAndItsReplyFollows() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words lost twice"
        val scope = fixture.scope.session("chat-a")
        try {
            // An earlier message with the same words and another stamp: the copy must settle on its own stamped row, never on this one.
            fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("role" to "user", "text" to words, "row_id" to 970_002, "display_metadata" to json("submission_id" to "decoy-submission")))
            // App data outlives a reinstall: a receipt an earlier run left on this device must not answer for the decoy.
            runBlocking { app.cache.delete(scope, "message-time:user:970002") }
            val before = System.currentTimeMillis()
            val submission = loseTwiceAndSettle(vm, fixture, words, rows = 2)
            assertEquals("the send and its one ask", 2, submitParams(fixture).size)
            val stamped = fixture.userRowsIn("chat-a", words).filter { it.second == submission }
            assertEquals("one row stamped with its submission", 1, stamped.size)
            // REVIEW-DELTA3-129 SHOULD 8: the row the send settled on is the one its sent time is written for; the decoy never gets one.
            fun sentTime(row: String) = runBlocking { app.cache.read(scope, "message-time:user:$row") }?.toLongOrNull()
            fun written(row: String) = sentTime(row)?.let { it >= before } == true
            compose.waitUntil(10_000) { written(stamped.single().first) || written("970002") }
            assertNull("the decoy is not the send's row", sentTime("970002"))
            assertTrue("its own row holds its tap time", requireNotNull(sentTime(stamped.single().first)) in before..System.currentTimeMillis())
            assertEquals("the chat shows the decoy and its own row, nothing else", setOf("970002", stamped.single().first),
                chatTimelineMessages(vm.chat.value.messages, vm.chat.value.queued).filter { it.text == words }.map { it.id }.toSet())
            assertTrue("under its own submission", submitParams(fixture).all { it.getString("submission_id") == submission })
            assertNull("no saved send record once settled", runBlocking { app.cache.read(fixture.scope.session("chat-a"), "pending") })
            compose.onNodeWithTag("unconfirmed-bubble").assertDoesNotExist()
            hermesAnswersAgain(vm, fixture)
            Thread.sleep(3_000); compose.waitForIdle()
            assertEquals("Hermes answering again asks nothing", 2, submitParams(fixture).size)
            // The turn Hermes runs for it is followed live on the screen that is open (no reselect): its words stream in, then its end.
            compose.waitUntil(20_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveRoutedToCollector() }
            fixture.emitNativeEvent("message.delta", json("text" to "Synthetic reply after two drops"))
            compose.waitUntil(15_000) { vm.chat.value.liveText.contains("Synthetic reply after two drops") }
            fixture.nativeTurnStatus = "idle"
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply after two drops"))
            compose.waitUntil(20_000) { vm.chat.value.messages.any { it.role == "assistant" && it.text == "Synthetic reply after two drops" } }
            assertEquals("one admission", 1, fixture.canonicalAdmissionsFor(submission))
            assertEquals("its own row, once", listOf(stamped.single().first), fixture.userRowsIn("chat-a", words).filter { it.second == submission }.map { it.first })
            assertEquals("shown once beside the decoy", 2, chatTimelineMessages(vm.chat.value.messages, vm.chat.value.queued).count { it.text == words })
            assertEquals("never asked again", 2, submitParams(fixture).size)
            assertTrue(vm.chat.value.uncertain.isBlank())
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    /** CHATQA-121 follow-up 5, fixrev-send-129: a send lost twice settles by itself from Hermes' stamped row and is never asked again, however often Hermes answers again. */
    @Test fun aSendLostTwiceSettlesByItselfAndIsNeverAskedAgain() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words removed after two drops"
        try {
            val submission = loseTwiceAndSettle(vm, fixture, words)
            assertEquals("asked once, never a third time", 2, submitParams(fixture).size)
            hermesAnswersAgain(vm, fixture)
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            Thread.sleep(3_000); compose.waitForIdle()
            assertEquals("never asked again", 2, submitParams(fixture).size)
            assertTrue("always under its own id", submitParams(fixture).all { it.getString("submission_id") == submission })
            assertEquals("one admission", 1, fixture.canonicalAdmissionsFor(submission))
            assertEquals("one row", 1, fixture.userRows(words))
            assertTrue(vm.chat.value.uncertain.isBlank())
            compose.waitUntil(15_000) { vm.chat.value.messages.count { it.role == "user" && it.text == words } == 1 }
            fixture.nativeTurnStatus = "idle"
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    /**
     * Chat join (Root msg_22371a4afdad, rules19), fixrev-send-129: once the lost send settles (by Hermes' stamped row), nothing saved
     * can bring the copy back: no send record, and a run marker only for its own reply. The restart is a fresh view model on the same phone: it starts
     * from the saved state only, and Hermes answering again asks nothing.
     */
    @Test fun aSettledSendLeavesNoRecordAndIsNeverAskedAgainAfterARestart() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words removed before a restart"
        val chat = fixture.scope.session("chat-a")
        val restartStore = ViewModelStore()
        try {
            val submission = loseTwiceAndSettle(vm, fixture, words)
            assertEquals(2, submitParams(fixture).size)
            // Settled: nothing saved can bring the copy back.
            assertNull("no saved send record once it settled", runBlocking { app.cache.read(chat, "pending") })
            assertTrue("a run marker names only its own reply", runBlocking { app.cache.read(chat, "running-turn") }.let { it == null || it == submission })
            lateinit var restarted: BeaconViewModel
            compose.runOnUiThread { restarted = ViewModelProvider(restartStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(restarted, "originGeneration", 100)
                field(restarted, "client", fixture.client)
                flow<AppState>(restarted, "_ui").value = AppState(origin = chat.origin, owner = chat.owner, profile = chat.profile, authenticated = true, connected = true, restoringSession = false)
                restarted.selectSession("chat-a")
            }
            compose.waitUntil(15_000) { restarted.chat.value.sessionId == "chat-a" && restarted.chat.value.projectionReady }
            hermesAnswersAgain(restarted, fixture)
            Thread.sleep(3_000); compose.waitForIdle()
            assertEquals("never asked again after the restart", 2, submitParams(fixture).size)
            assertEquals("one admission", 1, fixture.canonicalAdmissionsFor(submission))
            assertTrue("the restarted chat holds no unconfirmed send", restarted.chat.value.uncertain.isBlank())
            fixture.nativeTurnStatus = "idle"
        } finally {
            compose.runOnUiThread { restartStore.clear() }
            runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) }
        }
    }

    /** CHATQA-121 follow-up 5: Hermes holds another payload under the submission id (admission_conflict): its own row shows, and nothing is sent again. */
    @Test fun hermesHoldingAnotherPayloadShowsItsRowAndSendsNothing() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words Hermes holds otherwise"
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            fixture.persistTerminalMessages = true; fixture.persistCanonicalUserRows = true
            fixture.holdPromptAcknowledgement = true
            compose.onNodeWithTag("message-input").performTextInput(words)
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { submitParams(fixture).size == 1 }
            fixture.holdOtherPayloadUnder(submitParams(fixture).single().getString("submission_id"))
            fixture.dropHeldAcknowledgements()
            compose.waitUntil(20_000) { submitParams(fixture).size == 2 }
            compose.waitUntil(20_000) { vm.chat.value.uncertain.isBlank() && vm.chat.value.messages.count { it.role == "user" && it.text == words } == 1 }
            assertNull("no saved send record", runBlocking { app.cache.read(fixture.scope.session("chat-a"), "pending") })
            fixture.nativeTurnStatus = "idle"
            hermesAnswersAgain(vm, fixture)
            Thread.sleep(3_000); compose.waitForIdle()
            assertEquals("never sent again", 2, submitParams(fixture).size)
            assertEquals(1, fixture.userRows(words))
            compose.onNodeWithTag("unconfirmed-bubble").assertDoesNotExist()
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    /**
     * CHATQA-121 follow-up 5: a Hermes without session authority is never asked again. fixrev-send-129: nothing names the send there, so once the chat is
     * idle its copy is kept by itself, and is Hermes' row by its words: shown once, never asked again, and nothing offers to send it again.
     */
    @Test fun aHermesWithoutSessionAuthorityIsNeverAskedAgain() = withFixture { vm, fixture ->
        val words = "Synthetic words on a legacy Hermes"
        try {
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            fixture.persistTerminalMessages = true
            fixture.holdPromptAcknowledgement = true
            compose.onNodeWithTag("message-input").performTextInput(words)
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { submitParams(fixture).size == 1 }
            fixture.dropHeldAcknowledgements()
            fixture.nativeTurnStatus = "idle"
            compose.waitUntil(20_000) { vm.chat.value.uncertain.isBlank() && vm.chat.value.messages.count { it.role == "user" && it.text == words } == 1 }
            hermesAnswersAgain(vm, fixture)
            Thread.sleep(3_000); compose.waitForIdle()
            assertEquals("never asked again", 1, submitParams(fixture).size)
            assertEquals("shown once", 1, chatTimelineMessages(vm.chat.value.messages, vm.chat.value.queued).count { it.text == words })
            compose.onNodeWithTag("unconfirmed-bubble").assertDoesNotExist()
            assertTrue("nothing offers to send it again", vm.chat.value.queued.none { it.text == words && (it.inBox() || it.notSent()) })
        } finally { runBlocking { app.cache.delete(fixture.scope, OFFLINE_OUTBOX_KIND) } }
    }

    private fun submittedTexts(fixture: NativeExperienceFixture): List<Pair<String, String>> =
        fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").let { p -> p.string("session_id") to p.string("text") } }

    /** CHATQA-121 P2-1: a profile switch that fails after it bumped the sign-in generation keeps the chat open; its reply must keep coming. */
    @Test fun aFailedProfileSwitchKeepsTheRunningReplyComing() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        val collectors = fixture.liveCollectorSubscriptions.get()
        compose.runOnIdle { vm.switchProfile("no-such-profile") }
        compose.waitUntil(15_000) { vm.ui.value.error.isNotBlank() }
        assertEquals("the chat stays the one open", "chat-a", vm.chat.value.sessionId)
        // The stricter fence muted the old stream job; the chat follows its reply again on a new subscription.
        compose.waitUntil(20_000) { fixture.liveCollectorSubscriptions.get() > collectors }
        fixture.emitNativeEvent("message.delta", json("text" to "Words after the failed switch"))
        compose.waitUntil(15_000) { vm.chat.value.liveText.contains("Words after the failed switch") }
    }

    /** CHATQA-121 P2-1: the switch fails because Hermes is out of reach; once Hermes answers again the chat follows its reply again. */
    @Test fun aProfileSwitchThatCannotReachHermesKeepsTheReplyComingOnceHermesAnswers() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        val collectors = fixture.liveCollectorSubscriptions.get()
        fixture.refuseConnection = true
        try {
            compose.runOnIdle { vm.switchProfile("coder") }
            compose.waitUntil(15_000) { vm.ui.value.error.isNotBlank() }
            assertEquals("chat-a", vm.chat.value.sessionId)
        } finally { fixture.refuseConnection = false }
        // Hermes answers again (the reach check gets through): the reply is followed on a new subscription.
        try {
            compose.waitUntil(45_000) { fixture.liveCollectorSubscriptions.get() > collectors }
            fixture.emitNativeEvent("message.delta", json("text" to "Words once Hermes answered"))
            compose.waitUntil(15_000) { vm.chat.value.liveText.contains("Words once Hermes answered") }
        } finally { dev.hermes.android.data.HermesReach.answered(fixture.scope.origin) }
    }

    /** CHATQA-121 P2-2: an app started offline has no client; Send still works, the message waits as "Not sent" and goes once when Hermes is back. */
    @Test fun withNoConnectionSendQueuesAsNotSentAndGoesOnceWhenHermesIsBack() = withFixture { vm, fixture ->
        val owner = fixture.scope
        try {
            compose.runOnIdle { field(vm, "client", null); field(vm, "cachedOwnerScope", owner); flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false) }
            compose.onNodeWithTag("message-input").performTextInput("Running late, start without me")
            compose.onNodeWithTag("message-send").assertIsEnabled().performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Running late, start without me" && it.waitingForConnection() } }
            assertEquals("", vm.composer.value.text)
            // H1b P2-14: the row says why (queue-design-129, Root msg_79062e2ac91f: just "Offline"; it goes by itself, so no Retry).
            compose.onNodeWithText("Offline", useUnmergedTree = true).assertExists()
            assertTrue(submittedTexts(fixture).isEmpty())
            compose.runOnIdle { field(vm, "client", fixture.client); field(vm, "cachedOwnerScope", null); flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true) }
            compose.runOnIdle { vm.drainOfflineOutbox() }
            compose.waitUntil(20_000) { submittedTexts(fixture).size == 1 }
            assertEquals("runtime-chat-a" to "Running late, start without me", submittedTexts(fixture).single())
            Thread.sleep(1_500); compose.waitForIdle()
            assertEquals("sent once", 1, submittedTexts(fixture).size)
        } finally { runBlocking { app.cache.delete(owner, OFFLINE_OUTBOX_KIND) } }
    }

    /**
     * CHATQA-121 P2-3: when Hermes is back, a chat that is not open sends its waiting messages too, each once and in order, the next only
     * once the reply to the one before is over. (The open chat's own queue is withNoConnectionSendQueuesAsNotSentAndGoesOnceWhenHermesIsBack;
     * an open and a closed chat together are checked on the demo.)
     */
    @Test fun aChatThatIsNotOpenSendsItsWaitingMessagesOnceInOrderWhenHermesIsBack() = withFixture { vm, fixture ->
        val owner = fixture.scope
        val chatB = owner.session("chat-b")
        val first = QueuedMessage("First for the reading list", id = "offline-b-1", state = "queued", outcome = OFFLINE_OUTCOME, submissionId = "offline-b-1")
        val second = QueuedMessage("Second for the reading list", id = "offline-b-2", state = "queued", outcome = OFFLINE_OUTCOME, submissionId = "offline-b-2")
        try {
            // chat-b was left while offline: only its saved draft and the outbox hold its two messages.
            runBlocking {
                app.cache.write(chatB, "draft", Draft(queued = listOf(first, second)).encode(), true)
                app.cache.write(owner, OFFLINE_OUTBOX_KIND, org.json.JSONArray().put("chat-b").toString(), true)
            }
            compose.runOnIdle { vm.drainOfflineOutbox() }
            fun report(): String {
                val savedB = runBlocking { app.cache.read(chatB, "draft")?.let(Draft::decode) }
                return "submitted=${submittedTexts(fixture)} chatB=${savedB?.queued?.map { it.state + "/" + it.outcome }} outbox=${runBlocking { app.cache.read(owner, OFFLINE_OUTBOX_KIND) }} " +
                    "notice=${vm.ui.value.notice} error=${vm.ui.value.error} methods=${fixture.requests.takeLast(14).map { it.string("method") }}"
            }
            try { compose.waitUntil(30_000) { submittedTexts(fixture).size == 1 } }
            catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError(report(), timeout) }
            // The second waits while the first one's reply runs.
            Thread.sleep(4_000); compose.waitForIdle()
            assertEquals("the second waits for the reply to the first", 1, submittedTexts(fixture).size)
            fixture.nativeTurnStatus = "idle"
            runCatching { fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "status" to "completed")) }
            try { compose.waitUntil(30_000) { submittedTexts(fixture).size == 2 } }
            catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError(report(), timeout) }
            assertEquals(listOf("runtime-chat-b" to "First for the reading list", "runtime-chat-b" to "Second for the reading list"), submittedTexts(fixture))
            Thread.sleep(1_500); compose.waitForIdle()
            assertEquals("each once", 2, submittedTexts(fixture).size)
            assertEquals("the open chat sent nothing of chat-b's", "chat-a", vm.chat.value.sessionId)
            val savedB = runBlocking { app.cache.read(chatB, "draft")?.let(Draft::decode) }
            assertEquals("Hermes has both: they left chat-b's box", emptyList<String>(), savedB?.queued?.map { it.text })
            assertFalse("chat-b has nothing left waiting", runBlocking { app.cache.read(owner, OFFLINE_OUTBOX_KIND) }.orEmpty().contains("chat-b"))
            // Opening chat-b later shows no waiting row and sends nothing again.
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            Thread.sleep(2_000); compose.waitForIdle()
            assertTrue(vm.chat.value.queued.none { it.text in setOf("First for the reading list", "Second for the reading list") })
            assertEquals("nothing sent twice", 2, submittedTexts(fixture).size)
        } finally { runBlocking { app.cache.delete(owner, OFFLINE_OUTBOX_KIND) } }
    }
    // steer-129 (owner, 29 Nov: "sometimes it gets stuck just because the chat is mid turn"; Root msg_9209d5ab476b): a Steer or Queue tap is never refused
    // because a send is on its way or a card is up, a steer never waits on a session read, and a queued message goes as soon as its turn ends. Nothing goes twice.

    /** The canonical first turn of chat-a, started from the composer; its admission. */
    private fun startCanonicalTurn(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String = "Begin a synthetic turn"): String {
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submits(fixture) == 1 }
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        return fixture.canonicalAdmissions.keys.single()
    }

    /** The turn ends as Hermes ends one: terminal, its rows saved, and its done event carrying the proof. */
    private fun endCanonicalTurn(fixture: NativeExperienceFixture, admission: String, words: String = "Begin a synthetic turn") {
        fixture.sessions.getValue("chat-a").getJSONArray("messages")
            .put(json("id" to 9001, "role" to "user", "text" to words)).put(json("id" to 9002, "role" to "assistant", "text" to "Synthetic reply"))
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        // As Hermes' done event does, its persisted_turn names the turn's submission, so the phone proves the turn from it at once.
        val submission = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params").string("submission_id")
        runCatching {
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "admission_id" to admission, "status" to "completed",
                "persisted_turn" to json("complete" to true, "submission_id" to submission, "user_row_id" to 9001, "user_row_ids" to org.json.JSONArray(listOf(9001)),
                    "final_assistant_row_id" to 9002, "row_ids" to org.json.JSONArray(listOf(9001, 9002)))))
        }
    }

    private fun submittedText(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("text") }

    private fun savedOfflineRows(fixture: NativeExperienceFixture, state: String = "queued"): List<QueuedMessage> {
        val first = QueuedMessage("First synthetic outbox entry", state = state, outcome = OFFLINE_OUTCOME)
        val second = QueuedMessage("Second synthetic outbox entry", createdAt = first.createdAt + 1, outcome = OFFLINE_OUTCOME)
        val scope = fixture.scope.session("chat-b")
        runBlocking {
            app.cache.write(scope, "draft", Draft(queued = listOf(first, second)).encode(), true)
            app.cache.write(fixture.scope, OFFLINE_OUTBOX_KIND, org.json.JSONArray(listOf(scope.session)).toString(), true)
        }
        return listOf(first, second)
    }

    private fun queuedAckThenCancellation(offline: Boolean) = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val first = QueuedMessage("Admission Hermes can cancel before starting", outcome = if (offline) OFFLINE_OUTCOME else "")
        val second = QueuedMessage("Next waiting row", createdAt = first.createdAt + 1, outcome = first.outcome)
        fixture.persistCanonicalUserRows = true
        fixture.queueNextCanonicalSubmission.set(true)
        fixture.holdPromptAcknowledgement = true
        runBlocking {
            app.cache.write(scope, "draft", Draft(queued = listOf(first, second)).encode(), true)
            app.cache.write(fixture.scope, if (offline) OFFLINE_OUTBOX_KIND else QUEUED_OUTBOX_KIND,
                org.json.JSONArray(listOf(scope.session)).toString(), true)
        }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { fixture.canonicalAdmissions.size == 1 }
        // The chat looked idle before the write. A different turn now owns it, and holds this admission in Hermes' queue.
        fixture.nativeTurnStatus = "working"
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) {
            fixture.canonicalAdmissions.isNotEmpty() &&
                runBlocking { app.cache.read(scope, "message-time:submission:${first.submissionId}") != null }
        }
        val id = fixture.canonicalAdmissions.keys.single()
        assertEquals("queued", fixture.canonicalAdmissions.getValue(id).string("status"))
        assertTrue(fixture.userRowsIn(scope.session, first.text).isEmpty())
        val recoverableAfterAck = savedDraftOf(fixture, scope.session)?.queued.orEmpty().any { it.submissionId == first.submissionId }
        val receiptAfterAck = runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it) }
        compose.waitUntil(15_000) { fixture.activeRuntimeForTest() == "chat-b" && fixture.liveCollectorSubscriptions.get() > 0 }
        fixture.setCanonicalAdmission(id, "terminal", "cancelled")
        fixture.emitNativeEvent("message.complete", json("status" to "completed"))
        compose.waitUntil(15_000) { submittedText(fixture).contains(second.text) }
        val saved = savedDraftOf(fixture, scope.session)
        assertTrue("the queued acknowledgement must leave the words recoverable", recoverableAfterAck)
        assertEquals(id, receiptAfterAck?.admissionId)
        assertEquals(first.submissionId, receiptAfterAck?.submissionId)
        assertEquals(first.submissionId, saved?.queued?.singleOrNull { it.notSent() }?.submissionId)
        assertEquals(listOf(first.text, second.text), submittedText(fixture))
    }

    @Test fun aClosedQueuedAcknowledgementCanStillBecomeNotSent() = queuedAckThenCancellation(offline = false)
    @Test fun anOfflineQueuedAcknowledgementCanStillBecomeNotSent() = queuedAckThenCancellation(offline = true)

    @Test fun stopKeepsTheFollowUpHeldWhenItsInterruptArrivesAfterNavigation() = withFixture(canonical = true) { vm, fixture ->
        fixture.persistCanonicalUserRows = true
        val words = "Wait for my Send after Stop"
        val admission = queueBehindATurnInA(vm, fixture, words)
        val scope = fixture.scope.session("chat-a")
        val first = vm.chat.value.queued.single { it.text == words }
        compose.runOnIdle { vm.cancel() }
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.interrupt" } }
        // The server has not delivered the interrupt frame yet. Leave before it reaches A's view model.
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        val beforeInterrupt = savedDraftOf(fixture, scope.session)?.queued?.single { it.id == first.id }?.held
        fixture.setCanonicalAdmission(admission, "terminal", "interrupted")
        val user = fixture.userRowsIn(scope.session, "Begin a synthetic turn").single()
        fixture.sessions.getValue(scope.session).getJSONArray("messages").put(json("row_id" to 9002,
            "role" to "assistant", "text" to "Synthetic interrupted reply", "interrupted" to true))
        fixture.emitNativeEvent("message.complete", json("status" to "interrupted", "admission_id" to admission,
            "persisted_turn" to json("complete" to true, "submission_id" to user.second, "user_row_id" to user.first.toLong(),
                "user_row_ids" to org.json.JSONArray(listOf(user.first.toLong())), "final_assistant_row_id" to 9002,
                "row_ids" to org.json.JSONArray(listOf(user.first.toLong(), 9002)))))
        runCatching { compose.waitUntil(3_000) { submittedText(fixture).contains(words) } }
        assertFalse("Stop never releases a follow-up automatically", submittedText(fixture).contains(words))
        assertEquals("the hold survives navigation before the interrupt arrives", TURN_STOPPED, beforeInterrupt)
        assertEquals(TURN_STOPPED, savedDraftOf(fixture, scope.session)?.queued?.single { it.id == first.id }?.held)
        compose.runOnIdle { vm.selectSession(scope.session) }
        runBlocking { vm.awaitSelection() }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == scope.session && vm.chat.value.projectionReady && vm.chat.value.streamId.isBlank() }
        compose.runOnIdle { vm.retryQueued(first.id) }
        try { compose.waitUntil(15_000) { submittedText(fixture).count { it == words } == 1 } }
        catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            val state = vm.chat.value
            val box = savedDraftOf(fixture, scope.session)?.queued?.map { "${it.kind}/${it.state}/${it.held}" }
            throw AssertionError("Explicit Send in A left box=$box, visible=${state.queued.map { it.state }}, stream=${state.streamId}, uncertain=${state.uncertain.isNotBlank()}, notice=${vm.ui.value.notice}", timeout)
        }
    }

    /**
     * REVIEW-DELTA5-129 SHOULD 1: a closed send whose queued answer names neither an admission nor a user row used to match no disposition, so the row and
     * its receipt were deleted while the words were still unproven. The answer keeps both (the row as admitted with an empty admission) and the words stay
     * recoverable for the build that can still read Hermes.
     */
    @Test fun aClosedQueuedAnswerNamingNoAdmissionKeepsItsRow() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val first = QueuedMessage("Admission Hermes can cancel before starting", outcome = "")
        val second = QueuedMessage("Next waiting row", createdAt = first.createdAt + 1)
        fixture.persistCanonicalUserRows = true
        fixture.queueNextCanonicalSubmission.set(true)
        fixture.holdPromptAcknowledgement = true
        // The shape this test is about: the queued answer names neither the admission nor the row.
        fixture.namelessSubmitAnswer.set(true)
        runBlocking {
            app.cache.write(scope, "draft", Draft(queued = listOf(first, second)).encode(), true)
            app.cache.write(fixture.scope, QUEUED_OUTBOX_KIND, org.json.JSONArray(listOf(scope.session)).toString(), true)
        }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { fixture.requests.count { it.string("method") == "prompt.submit" } == 1 }
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.queued.orEmpty().any { it.submissionId == first.submissionId } == true }
        compose.waitForIdle()
        val saved = savedDraftOf(fixture, scope.session)
        val receipt = runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it) }
        assertTrue("the unnamed acknowledgement must keep the words", saved?.queued.orEmpty().any { it.submissionId == first.submissionId })
        assertEquals("the receipt stays with the row", first.submissionId, receipt?.submissionId)
        assertEquals("an answer naming no admission leaves no admission on the receipt", "", receipt?.admissionId.orEmpty())
        assertTrue("the words stay in the box",
            saved?.queued?.singleOrNull { it.submissionId == first.submissionId }?.state in setOf("accepted", "unknown", "queued"))
        assertEquals("nothing else is sent while Hermes holds no turn this chat can name", 1, submittedText(fixture).size)
    }


    /**
     * REVIEW-DELTA5-129 SHOULD 4: the Stop hold is saved before the interrupt, so it survives the restart; when the chat opens again, the admission that turn
     * ran under is settled (no accepted row outlives a turn that no longer runs), the held follow-up still waits for its own tap, and one Send sends it
     * exactly once. The state is seeded as Stop leaves it on disk, so the case does not depend on a live cancel landing in time.
     */
    @Test fun aStopWhoseFrameNeverArrivedSettlesWhenTheChatOpensAgain() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val admission = "admission-99"
        val held = QueuedMessage("Wait for my Send after the restart", state = "queued", held = TURN_STOPPED, createdAt = 1L)
        val interrupted = QueuedMessage("The turn the owner stopped", state = "accepted", admissionId = admission, createdAt = 2L)
        runBlocking {
            app.cache.write(scope, "draft", Draft(queued = listOf(interrupted, held)).encode(), true)
            app.cache.write(scope, STOP_MARKER, admission, true)
        }
        restarted(vm, fixture, "chat-a") { next ->
            // REVIEW-DELTA6-129 NIT 3: the opened chat settles the stopped admission from its saved Stop, and the marker goes with it. Both are
            // waited for together: a helper that reorders the delete and the box change must not leave this case asserting the marker first.
            compose.waitUntil(15_000) {
                runBlocking { app.cache.read(scope, STOP_MARKER) == null } &&
                    savedDraftOf(fixture, scope.session)?.queued.orEmpty().none { it.admissionId == admission && it.state in setOf("accepted", "unknown") }
            }
            val after = savedDraftOf(fixture, scope.session)
            assertTrue("no accepted row outlives the turn it was accepted by",
                after?.queued.orEmpty().none { it.admissionId == admission && it.state in setOf("accepted", "unknown") })
            val copy = after?.queued?.singleOrNull { it.id == held.id }
            assertEquals("the hold survives the restart", TURN_STOPPED, copy?.held)
            assertEquals("the held message still waits for its own tap", "queued", copy?.state)
            assertEquals("nothing is sent by itself", 0, submittedText(fixture).count { it == held.text })
            compose.runOnIdle { next.retryQueued(held.id) }
            compose.waitUntil(15_000) { submittedText(fixture).count { it == held.text } == 1 }
            Thread.sleep(1_500); compose.waitForIdle()
            assertEquals("one Send sends the held message exactly once", 1, submittedText(fixture).count { it == held.text })
        }


    }


    @Test fun aHistoricalFailureDoesNotBlockAnOfflineRowCreatedAfterIt() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val failureAt = System.currentTimeMillis() - 60_000
        fixture.sessions.getValue(scope.session).getJSONArray("messages")
            .put(json("role" to "assistant", "row_id" to 900, "display_kind" to "failed_turn", "timestamp" to failureAt / 1000.0,
                "display_metadata" to json("error_surface" to json("layer" to "provider", "code" to "context_overflow", "retryable" to false))))
        val row = savedOfflineRows(fixture).first()
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { submittedText(fixture).contains(row.text) }
        assertEquals("chat-a", vm.chat.value.sessionId)
    }

    @Test fun upgradeIndexesAnOldBusyDraftWithoutOpeningThatChat() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val row = QueuedMessage("Busy draft saved before the upgrade")
        runBlocking {
            app.cache.write(scope, "draft", Draft(queued = listOf(row)).encode(), true)
            app.cache.write(fixture.scope, "conversation-index", json("sessions" to org.json.JSONArray(listOf(
                json("session_id" to scope.session, "title" to "Old chat"),
            ))).toString())
        }
        try {
            compose.runOnIdle { vm.drainOfflineOutbox() }
            compose.waitUntil(15_000) { submittedText(fixture).contains(row.text) }
            assertEquals("chat-a", vm.chat.value.sessionId)
        } finally {
            runBlocking { app.cache.delete(fixture.scope, "conversation-index") }
        }
    }

    /**
     * REVIEW-DELTA5-129 SHOULD 2: the upgrade indexed only the chats a saved list or one of the four pointers named, so a busy draft for a hidden chat
     * (or one whose index never landed) waited until the owner opened that chat. The transcript and the profile row this phone saved name it, so that
     * draft is indexed without the chat ever being opened and its words go.
     */
    @Test fun upgradeIndexesAWaitingDraftForAChatNoIndexNames() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val row = QueuedMessage("Waiting in a chat nothing lists")
        runBlocking {
            app.cache.write(scope, "draft", Draft(queued = listOf(row)).encode(), true)
            app.cache.write(scope, "session", json("messages" to org.json.JSONArray(listOf(json("role" to "user", "text" to "An older message",
                "session_id" to scope.session)))).toString())
            val previews = json("rows" to JSONObject().put(fixture.scope.profile + ":" + scope.session, json("s" to 1L, "p" to "An older message")))
            app.cache.write(fixture.scope, "chat-glances", previews.toString(), true)
            app.cache.write(fixture.scope, "conversation-index", json("sessions" to org.json.JSONArray(listOf(json("session_id" to "chat-a")))).toString())
        }
        try {
            compose.runOnIdle { vm.drainOfflineOutbox() }
            compose.waitUntil(15_000) { submittedText(fixture).contains(row.text) }
            assertEquals("chat-a", vm.chat.value.sessionId)
        } finally {
            runBlocking {
                app.cache.delete(fixture.scope, "conversation-index"); app.cache.delete(fixture.scope, "chat-glances"); app.cache.delete(scope, "session")
            }
        }
    }


    @Test fun closedLegacyRecoveryRetainsTheBoundaryFromItsPendingReceipt() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val row = savedOfflineRows(fixture, "sending").first()
        val send = PendingSend.create(scope, Draft(row.text), row).copy(state = "legacy", afterRowId = "20")
        runBlocking { app.cache.write(scope, "pending", send.encode(), true) }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) {
            savedDraftOf(fixture, scope.session)?.queued?.singleOrNull { it.submissionId == row.submissionId }?.outcome == UNCONFIRMED_OUTCOME
        }
        val kept = requireNotNull(savedDraftOf(fixture, scope.session)?.queued?.singleOrNull { it.submissionId == row.submissionId })
        assertEquals("20", kept.afterRowId)
        assertFalse(submittedText(fixture).contains(row.text))
    }

    @Test fun twoModelsWithTheSameSavedHeadCanOnlySubmitItOnce() = withFixture(canonical = true) { vm, fixture ->
        val rows = savedOfflineRows(fixture)
        val scope = fixture.scope.session("chat-b")
        val store = ViewModelStore()
        val otherClient = fixture.freshClientFor(fixture.client.auth)
        val other = compose.runOnUiThread {
            ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java].also {
                field(it, "client", otherClient)
                field(it, "sourceScope", fixture.scope.session("chat-a"))
            }
        }
        try {
            fixture.holdSnapshotReads = true
            fixture.holdPromptOf = "runtime-chat-b"
            compose.runOnIdle {
                val savedDrafts = BeaconViewModel::class.java.getDeclaredField("drafts").apply { isAccessible = true }
                for (model in listOf(vm, other)) {
                    @Suppress("UNCHECKED_CAST")
                    (savedDrafts.get(model) as MutableMap<String, Draft>)[scope.key] = Draft(queued = rows)
                    model.drainOfflineOutbox()
                }
            }
            compose.waitUntil(15_000) { fixture.requests.count { it.string("method") == "session.resume" } >= 4 }
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { submittedText(fixture).contains(rows[0].text) }
            Thread.sleep(1_000)
            assertEquals("one actual post even with the answer held", listOf(rows[0].text), submittedText(fixture))
        } finally {
            fixture.holdPromptOf = null
            fixture.releasePromptAcknowledgement()
            compose.runOnUiThread { store.clear(); otherClient.closeNative() }
        }
    }

    @Test fun aClosedOfflineLookReleasedWhileAwayCannotWriteWithKeepConnectedOff() = withFixture(canonical = true) { vm, fixture ->
        val first = savedOfflineRows(fixture).first()
        fixture.holdSnapshotReads = true
        try {
            compose.runOnIdle { vm.drainOfflineOutbox() }
            compose.waitUntil(15_000) { fixture.requests.count { it.string("method") == "session.resume" } >= 2 }
            assertFalse(dev.hermes.android.push.KeepConnectedService.isEnabledFor(app, fixture.scope))
            compose.runOnIdle { vm.foreground(false) }
            fixture.releasePromptAcknowledgement()
            Thread.sleep(2_000)
            assertTrue(submittedText(fixture).isEmpty())
            val saved = runBlocking { app.cache.read(fixture.scope.session("chat-b"), "draft")?.let(Draft::decode) }
            assertEquals(first.submissionId, saved?.queued?.firstOrNull()?.submissionId)
        } finally { fixture.releasePromptAcknowledgement() }
    }

    @Test fun aClosedHistoryReadCannotSendThroughAReplacedProfileClient() = withFixture(canonical = true) { vm, fixture ->
        val first = savedOfflineRows(fixture).first()
        val scope = fixture.scope.session("chat-b")
        val other = fixture.freshClientFor(fixture.client.auth.copy(profile = "coder"))
        fixture.holdHistoryFor = scope.session
        try {
            compose.runOnIdle { vm.drainOfflineOutbox() }
            assertTrue("the old client already captured its history read", fixture.historyReadHeld.await(8, java.util.concurrent.TimeUnit.SECONDS))
            compose.runOnIdle {
                field(vm, "client", other)
                field(vm, "originGeneration", 101)
            }
            fixture.releaseHeldHistory.countDown()
            Thread.sleep(1_200)
            assertTrue(submittedText(fixture).isEmpty())
            val saved = runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode) }
            assertEquals(first.submissionId, saved?.queued?.firstOrNull()?.submissionId)
            assertNull(runBlocking { app.cache.read(scope, "pending") })
        } finally {
            fixture.releaseHeldHistory.countDown()
            compose.runOnIdle { field(vm, "client", fixture.client) }
            other.closeNative()
        }
    }

    @Test fun anOpenQueueClaimIsReturnedIfStagingFinishesWhileAwayWithKeepConnectedOff() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val photo = json("id" to java.util.UUID.randomUUID().toString(), "name" to "synthetic.png", "mime" to "image/png",
            "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
        val row = QueuedMessage("Synthetic photo waits for the visible chat", attachments = listOf(photo))
        fun pending() = runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it) }
        fun savedRow() = runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decode)?.queued?.singleOrNull()
        fixture.holdStagingAcknowledgement = true
        try {
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(row)) }
            runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(row)) } }
            compose.runOnIdle { vm.retryQueued(row.id) }
            compose.waitUntil(20_000) { fixture.requests.any { it.string("method") == "image.attach_bytes" } }
            assertEquals("preparing", pending()?.state)
            assertEquals(row.submissionId, pending()?.submissionId)
            assertFalse(dev.hermes.android.push.KeepConnectedService.isEnabledFor(app, fixture.scope))
            compose.runOnIdle { vm.foreground(false) }
            fixture.holdStagingAcknowledgement = false
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { pending() == null && savedRow()?.state == "queued" }
            assertEquals(row.submissionId, savedRow()?.submissionId)
            assertTrue(submitParams(fixture).isEmpty())
            compose.runOnIdle { field(vm, "foreground", true); vm.drainOfflineOutbox() }
            compose.waitUntil(15_000) { submitParams(fixture).size == 1 }
            assertEquals(row.submissionId, submitParams(fixture).single().string("submission_id"))
        } finally {
            fixture.holdStagingAcknowledgement = false
            fixture.releasePromptAcknowledgement()
        }
    }

    @Test fun selectingCAfterAHeldBRestoreKeepsAllThreeDraftsInTheirOwnChats() = withFixture(canonical = true, seed = {
        it.addProfileConversation("default", "chat-c", "Synthetic third chat")
    }) { vm, fixture ->
        val a = fixture.scope.session("chat-a")
        val b = fixture.scope.session("chat-b")
        val c = fixture.scope.session("chat-c")
        val bRow = QueuedMessage("Synthetic row for B", held = "Synthetic hold")
        val savedB = Draft("Synthetic draft B", queued = listOf(bRow))
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        runBlocking {
            app.cache.write(b, "draft", savedB.encode(), true)
            app.cache.write(c, "draft", Draft("Synthetic draft C").encode(), true)
        }
        vm.restoreReadGateForTest = { scope -> if (scope == b && entered.complete(Unit)) release.await() }
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Synthetic draft A")); vm.selectSession(b.session) }
            compose.waitUntil(15_000) { entered.isCompleted }
            compose.runOnIdle {
                assertEquals(b.session, vm.chat.value.sessionId)
                assertFalse(vm.composer.value.text == "Synthetic draft A")
                vm.selectSession(c.session)
            }
            release.complete(Unit)
            compose.waitUntil(15_000) { vm.chat.value.sessionId == c.session && vm.chat.value.projectionReady }
            assertEquals("Synthetic draft C", vm.composer.value.text)
            assertEquals(savedB.encode(), runBlocking { app.cache.read(b, "draft") })
            assertEquals("Synthetic draft A", runBlocking { app.cache.read(a, "draft") }?.let(Draft::decode)?.text)
        } finally {
            release.complete(Unit)
            vm.restoreReadGateForTest = null
        }
    }

    @Test fun aColdClosedChatRecoversItsPreparingClaimBeforeSendingBothRows() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val (first, second) = savedOfflineRows(fixture, "sending")
        val record = PendingSend.create(scope, Draft(first.text), first).copy(state = "preparing")
        runBlocking { app.cache.write(scope, "pending", record.encode(), true) }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { submittedText(fixture) == listOf(first.text) && fixture.canonicalAdmissions.isNotEmpty() }
        fixture.setCanonicalAdmission(fixture.canonicalAdmissions.keys.single(), "terminal", "completed")
        runCatching { fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "status" to "completed")) }
        compose.waitUntil(15_000) { submittedText(fixture) == listOf(first.text, second.text) }
        val ids = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("submission_id") }
        assertEquals(listOf(first.submissionId, second.submissionId), ids)
        assertEquals("chat-a", vm.chat.value.sessionId)
    }

    @Test fun aClosedClaimMissingItsFirstReceiptCanContinueUnderTheSavedId() = withFixture(canonical = true) { vm, fixture ->
        val first = savedOfflineRows(fixture, "sending").first()
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { submittedText(fixture) == listOf(first.text) }
        val sent = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals(first.submissionId, sent.string("submission_id"))
    }

    @Test fun aClosedClaimMissingItsLastReceiptRetiresAnAlreadySavedRowBeforeContinuing() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val (first, second) = savedOfflineRows(fixture, "sending")
        fixture.sessions.getValue(scope.session).getJSONArray("messages").put(json(
            "row_id" to 43, "role" to "user", "text" to first.text, "display_metadata" to json("submission_id" to first.submissionId),
        )).put(json("row_id" to 44, "role" to "assistant", "text" to "Delivered before the process stopped"))
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { submittedText(fixture) == listOf(second.text) }
        assertEquals(listOf("43" to first.submissionId), fixture.userRowsIn(scope.session, first.text))
    }

    @Test fun recordlessClosedRecoveryReleasesTheDeliveredRowsStagedFile() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val first = savedOfflineRows(fixture, "sending").first()
        val fileId = java.util.UUID.randomUUID().toString()
        val source = java.io.File.createTempFile("outbox-recovered-", ".pdf", app.cacheDir).apply { writeBytes(ByteArray(1024)) }
        val kept = dev.hermes.android.data.ChatAttachmentStore.adopt(source, fileId)
        val attached = first.copy(attachments = listOf(json("id" to fileId, "name" to "synthetic.pdf", "staged_file" to true)))
        try {
            runBlocking { app.cache.write(scope, "draft", Draft(queued = listOf(attached)).encode(), true) }
            fixture.sessions.getValue(scope.session).getJSONArray("messages").put(json(
                "row_id" to 43, "role" to "user", "text" to first.text, "display_metadata" to json("submission_id" to first.submissionId),
            ))
            compose.runOnIdle { vm.drainOfflineOutbox() }
            compose.waitUntil(15_000) { savedDraftOf(fixture, scope.session)?.queued.orEmpty().none { it.id == first.id } }
            compose.waitUntil(3_000) { !kept.exists() }
            assertFalse(submittedText(fixture).contains(first.text))
        } finally { kept.delete(); source.delete() }
    }

    @Test fun aCancelledClosedAdmissionKeepsItsWordsAndLetsTheNextRowGo() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val (first, second) = savedOfflineRows(fixture, "sending")
        val record = PendingSend.create(scope, Draft(first.text), first).copy(state = "canonical")
        fixture.persistCanonicalUserRows = true
        fixture.queueNextCanonicalSubmission.set(true)
        runBlocking {
            // Hermes has a queued admission but never claimed or persisted a user row for it. The phone lost the first answer.
            fixture.client.post("/api/chat/start", askAgainBody(scope, record))
            fixture.setCanonicalAdmission(fixture.canonicalAdmissions.keys.single(), "terminal", "cancelled")
            app.cache.write(scope, "pending", record.encode(), true)
            app.cache.write(scope, "draft", Draft(queued = listOf(first, second)).encode(), true)
        }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { submittedText(fixture).contains(second.text) }
        val saved = runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode) }
        assertEquals(first.submissionId, saved?.queued?.singleOrNull { it.notSent() }?.submissionId)
        assertTrue(fixture.userRowsIn("chat-b", first.text).isEmpty())
    }

    @Test fun aLateClosedAnswerCannotRemoveARetryWithANewSubmissionId() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val (first, second) = savedOfflineRows(fixture)
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { submittedText(fixture) == listOf(first.text) }
        val retry = first.heldAgain().copy(held = "Synthetic user hold")
        runBlocking { app.cache.write(scope, "draft", Draft(queued = listOf(retry, second)).encode(), true) }
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { runBlocking { app.cache.read(scope, "pending") == null } }
        compose.waitForIdle()
        val saved = runBlocking { app.cache.read(scope, "draft")?.let(Draft::decode) }
        assertEquals(listOf(retry.submissionId, second.submissionId), saved?.queued?.map { it.submissionId })
        assertEquals(listOf(first.text), submittedText(fixture))
    }

    @Test fun aClosedAcceptedMessageReleasesItsStagedFileAfterSavingTheReceipt() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        fixture.persistCanonicalUserRows = true
        val fileId = java.util.UUID.randomUUID().toString()
        val source = java.io.File.createTempFile("outbox-fixture-", ".pdf", app.cacheDir).apply { writeBytes(ByteArray(64 * 1024)) }
        val kept = dev.hermes.android.data.ChatAttachmentStore.adopt(source, fileId)
        val attachment = json("id" to fileId, "name" to "synthetic.pdf", "mime" to "application/pdf", "size" to 64 * 1024,
            "staged_file" to true, "scope_key" to scope.key)
        val item = QueuedMessage("Synthetic file from the closed chat", attachments = listOf(attachment), state = "sending", outcome = OFFLINE_OUTCOME)
        val receiptKind = pendingAttachmentsKind(item.submissionId)
        val send = PendingSend.create(scope, Draft(item.text, attachments = item.attachments), item).copy(state = "canonical",
            staged = org.json.JSONArray(listOf(json("ref_text" to "@file:synthetic.pdf"))).toString())
        try {
            runBlocking {
                // The gateway already staged the file and admitted the message. The phone kept the payload because its answer was lost.
                fixture.client.post("/api/chat/start", askAgainBody(scope, send))
                app.cache.write(scope, "draft", Draft(queued = listOf(item)).encode(), true)
                app.cache.write(scope, "pending", send.encode(), true)
                app.cache.write(fixture.scope, OFFLINE_OUTBOX_KIND, org.json.JSONArray(listOf(scope.session)).toString(), true)
            }
            assertTrue(kept.isFile)
            assertEquals(1, submitParams(fixture).size)
            compose.runOnIdle { vm.drainOfflineOutbox() }
            compose.waitUntil(30_000) { submitParams(fixture).size == 2 }
            compose.waitUntil(15_000) { !kept.exists() }
            assertTrue(submitParams(fixture).all { it.string("submission_id") == item.submissionId })
            assertEquals(1, fixture.canonicalAdmissionsFor(item.submissionId))
            val saved = runBlocking { app.cache.read(scope, receiptKind) }
            assertTrue("the sent attachment receipt is durable", saved.orEmpty().contains(fileId))
            assertNull(runBlocking { app.cache.read(scope, "pending") })
        } finally {
            kept.delete()
            source.delete()
            runBlocking { app.cache.delete(scope, receiptKind) }
        }
    }

    @Test fun openingAChatReadsPendingEvenWhenItsInitialSnapshotWasEmpty() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val first = savedOfflineRows(fixture, "sending").first()
        val entered = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val record = PendingSend.create(scope, Draft(first.text), first).copy(state = "legacy", rowId = "9999999")
        vm.restoreReadGateForTest = { restoring ->
            if (restoring == scope && entered.complete(Unit)) release.await()
        }
        try {
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { entered.isCompleted }
            runBlocking { app.cache.write(scope, "pending", record.encode(), true) }
            release.complete(Unit)
            compose.waitUntil(15_000) { vm.chat.value.sessionId == scope.session && vm.chat.value.projectionReady }
            assertEquals("the current pending key is restored", first.text, vm.pendingSendText())
        } finally {
            release.complete(Unit)
            vm.restoreReadGateForTest = null
        }
    }

    private fun recoverReplacement(archived: Boolean = false, changedHead: Boolean = false, editing: Boolean = true) =
        withFixture(canonical = true) { vm, fixture ->
            val scope = fixture.scope.session("chat-b")
            val words = "Synthetic replacement across a restart"
            val record = PendingSend.create(scope, Draft(words)).copy(state = "preparing")
            val raw = JSONObject(record.encode()).put("replacement_rewind", json("target" to 20, "tail" to 20, "editing" to editing))
            val rows = fixture.sessions.getValue(scope.session).getJSONArray("messages")
            if (archived) rows.getJSONObject(0).put("archived", true)
            if (changedHead) rows.put(json("row_id" to 21, "role" to "assistant", "text" to "A different saved head"))
            runBlocking { app.cache.write(scope, "pending", raw.toString(), true) }
            compose.runOnIdle { vm.selectSession(scope.session) }
            compose.waitUntil(20_000) {
                vm.chat.value.sessionId == scope.session && vm.chat.value.projectionReady && runBlocking { app.cache.read(scope, "pending") == null }
            }
            if (archived || changedHead) {
                assertEquals(words, vm.chat.value.queued.single { it.submissionId == record.submissionId && it.notSent() }.text)
                assertEquals("", vm.composer.value.text)
            } else {
                assertFalse(vm.chat.value.queued.any { it.submissionId == record.submissionId })
                assertEquals(if (editing) words else "", vm.composer.value.text)
            }
            assertTrue("recovery does not itself write a prompt", submittedText(fixture).isEmpty())
        }

    @Test fun anUnchangedRewindRestoresTheEditToTheComposer() = recoverReplacement()
    @Test fun anUnchangedTryAgainLeavesTheOriginalReply() = recoverReplacement(editing = false)
    @Test fun anArchivedTargetKeepsTheReplacementForRetry() = recoverReplacement(archived = true)
    @Test fun anAmbiguousRewindKeepsTheReplacementForRetry() = recoverReplacement(changedHead = true)

    @Test fun aConfirmedReplacementUsesItsOwnDraftAfterTheOwnerTypesInAnotherChat() = withFixture(canonical = true) { vm, fixture ->
        fixture.persistCanonicalUserRows = true
        val scope = fixture.scope.session("chat-a")
        val words = Draft("Synthetic replacement for chat A")
        val rewind = ReplacementRewind(targetRowId = 10, tailRowId = 11, editing = true)
        val carrier = runBlocking(kotlinx.coroutines.Dispatchers.Main) { requireNotNull(vm.prepareReplacementSend(scope, words, rewind)) }
        val prepared = runBlocking { PendingSend.decode(scope, requireNotNull(app.cache.read(scope, "pending"))) }
        assertEquals(carrier.submissionId, prepared.submissionId)
        assertEquals("preparing", prepared.state)
        assertEquals(rewind, prepared.replacement)

        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.composer(TextFieldValue("A different draft belongs to B")) }
        fixture.sessions.getValue(scope.session).put("messages", org.json.JSONArray())
        compose.runOnIdle { vm.send(words, carrier) }
        compose.waitUntil(15_000) { submittedText(fixture) == listOf(words.text) && fixture.userRowsIn(scope.session, words.text).isNotEmpty() }
        val sent = fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertEquals(carrier.submissionId, sent.string("submission_id"))
        assertEquals(carrier.submissionId, fixture.userRowsIn(scope.session, words.text).single().second)
        assertEquals("A different draft belongs to B", vm.composer.value.text)
        assertEquals("chat-b", vm.chat.value.sessionId)
    }

    /** On the demo a tap right after Send was refused 10 of 10 times over 7 s ("Check that your last message arrived first."). */
    @Test fun aTapWhileTheFirstMessageIsOnItsWayWaitsInTheBoxAndGoesAfterIt() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.runOnIdle { field(vm, "streamSilenceMs", 500L) }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded && vm.preferences.value.busySendAction == "steer" }
        fixture.holdPromptAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submits(fixture) == 1 && vm.composer.value.text.isBlank() }
        // Hermes has not answered the first one yet. The composer's Send is the button's own handler: its enabled look while a send is on its way is queue-design-129's.
        compose.onNodeWithTag("message-input").performTextInput("Second while the first is on its way")
        compose.runOnIdle { vm.send() }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Second while the first is on its way" } || vm.ui.value.notice.isNotBlank() }
        val second = vm.chat.value.queued.singleOrNull { it.text == "Second while the first is on its way" }
        assertNotNull("the tap waits in the box (notice: '${vm.ui.value.notice}')", second)
        assertEquals("queued", second!!.state); assertEquals("never a steer while the first is on its way", "queue", second.kind)
        assertEquals("only the first went", 1, submits(fixture))
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        runCatching { compose.waitUntil(2_000) { submits(fixture) > 1 } }
        assertEquals("it waits while the first one's reply runs", 1, submits(fixture))
        assertEquals(0, fixture.requests.count { it.string("method") == "session.steer" })
        endCanonicalTurn(fixture, fixture.canonicalAdmissions.keys.single())
        compose.waitUntil(30_000) { submits(fixture) == 2 }
        runCatching { compose.waitUntil(3_000) { submits(fixture) > 2 } }
        assertEquals("in order, once each", listOf("Begin a synthetic turn", "Second while the first is on its way"), submittedText(fixture))
    }

    /** Root: past an approval card a steer still goes into the running turn, and the card stays up for its answer. */
    @Test fun aSteerWithAnApprovalCardUpGoesIntoTheTurnAndTheCardStays() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        val card = json("approval_id" to "steer129-approval", "description" to "Synthetic step", "command" to "synthetic step", "choices" to org.json.JSONArray(listOf("once", "deny")))
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = card) }
        compose.onNodeWithTag("message-input").performTextInput("Steer past the card")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } || vm.ui.value.notice.isNotBlank() }
        assertEquals("the steer went (notice: '${vm.ui.value.notice}')", 1, fixture.requests.count { it.string("method") == "session.steer" })
        assertEquals("Steer past the card", fixture.requests.single { it.string("method") == "session.steer" }.getJSONObject("params").string("text"))
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.state == "accepted" }
        assertEquals("the card still waits for its answer", "steer129-approval", vm.chat.value.approval?.string("approval_id"))
    }

    /** Root: behind a question card a steer would sit unseen, so the tap waits in the box; the card stays. */
    @Test fun aSteerTapWithAQuestionCardUpWaitsInTheBoxAndTheCardStays() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        val card = json("clarify_id" to "steer129-question", "question" to "Which colour?", "choices" to org.json.JSONArray(listOf("Amber", "Blue")))
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = card) }
        compose.onNodeWithTag("message-input").performTextInput("Wait behind the question")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Wait behind the question" } || vm.ui.value.notice.isNotBlank() }
        val item = vm.chat.value.queued.singleOrNull { it.text == "Wait behind the question" }
        assertNotNull("the tap waits in the box (notice: '${vm.ui.value.notice}')", item)
        assertEquals("queued", item!!.state); assertEquals("queue", item.kind)
        assertEquals(0, fixture.requests.count { it.string("method") == "session.steer" })
        assertEquals("the question still waits for its answer", "steer129-question", vm.chat.value.clarification?.string("clarify_id"))
    }

    /** Root: Queue with an approval card up waits in the box. */
    @Test fun aQueueTapWithAnApprovalCardUpWaitsInTheBox() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        startTurn(vm, fixture)
        val card = json("approval_id" to "steer129-approval-q", "description" to "Synthetic step", "command" to "synthetic step", "choices" to org.json.JSONArray(listOf("once", "deny")))
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = card) }
        compose.onNodeWithTag("message-input").performTextInput("Queued past the card")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Queued past the card" } || vm.ui.value.notice.isNotBlank() }
        assertEquals("the tap waits in the box (notice: '${vm.ui.value.notice}')", "queued", vm.chat.value.queued.singleOrNull { it.text == "Queued past the card" }?.state)
        assertEquals(1, submits(fixture))
        assertEquals("steer129-approval-q", vm.chat.value.approval?.string("approval_id"))
    }

    /** On the demo 6.4-7.6 s of session.resume came before a 15 ms steer: a steer goes on the generation the running turn's own frames carry. */
    @Test fun aCanonicalSteerGoesOutWithoutReadingTheSessionFirst() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        fixture.steerStatus = "queued"
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "Synthetic live words"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Synthetic live words" }
        val before = fixture.requests.size
        compose.onNodeWithTag("message-input").performTextInput("Steer on the stamp")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } || vm.ui.value.notice.isNotBlank() }
        val after = fixture.requests.toList().drop(before).map { it.string("method") }
        assertTrue("the steer went (notice: '${vm.ui.value.notice}')", "session.steer" in after)
        assertEquals("nothing is read before the steer: $after", 0, after.take(after.indexOf("session.steer")).count { it == "session.resume" })
        assertEquals(7, fixture.requests.single { it.string("method") == "session.steer" }.getJSONObject("params").optInt("execution_generation", -1))
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull { it.text == "Steer on the stamp" }?.state == "accepted" }
    }

    /**
     * On the demo a queued message went 21-69 s after its turn ended: the end read Hermes' cards twice and then looked at the turn again, each a socket
     * and two session reads. Those reads are held here: the queued message must not wait for them.
     */
    @Test fun aQueuedMessageGoesWhenItsTurnEndsWithoutWaitingForCardOrTurnReads() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.runOnIdle { field(vm, "streamSilenceMs", 500L); vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        val admission = startCanonicalTurn(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("Queued for after the turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Queued for after the turn" && it.state == "queued" } }
        fixture.holdSnapshotReads = true
        endCanonicalTurn(fixture, admission)
        runCatching { compose.waitUntil(15_000) { submits(fixture) == 2 } }
        assertEquals("the queued message went without waiting for any held read: " + fixture.requests.toList().takeLast(30).map { it.string("method").ifBlank { it.string("path") } +
            (if (it.optJSONObject("params")?.optBoolean("omit_messages") == true) "(omit)" else "") }, 2, submits(fixture))
        runCatching { compose.waitUntil(3_000) { submits(fixture) > 2 } }
        assertEquals(listOf("Begin a synthetic turn", "Queued for after the turn"), submittedText(fixture))
    }

    // steer-129 part 3 (Root msg_3b80808a13a5; REVIEW-DELTA2-129 findings 1, 5, 6, 9): in 1.2.9 a queued message goes only from its own chat while
    // that chat is open and the app in front. The closed-chat drain comes back in 1.2.10 with one atomic claim.

    /** A canonical turn runs in chat A with [words] queued behind it from the composer; returns its admission. */
    private fun queueBehindATurnInA(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String): String {
        openWatchedChat(vm)
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == words && it.state == "queued" } && vm.composer.value.text.isBlank() }
        return admission
    }

    @Test fun aQueueLeftInAnotherChatGoesOnceWhileThatChatIsClosed() = withFixture(canonical = true) { vm, fixture ->
        fixture.persistCanonicalUserRows = true
        val admission = queueBehindATurnInA(vm, fixture, "Queued in A")
        val scope = fixture.scope.session("chat-a")
        val savedId = vm.chat.value.queued.single { it.text == "Queued in A" }.submissionId
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        val ended = android.os.SystemClock.elapsedRealtime()
        endCanonicalTurn(fixture, admission)
        compose.waitUntil(15_000) { submits(fixture) >= 2 }
        val took = android.os.SystemClock.elapsedRealtime() - ended
        assertEquals("chat-b", vm.chat.value.sessionId)
        val sent = fixture.requests.filter { it.string("method") == "prompt.submit" }.last().getJSONObject("params")
        assertEquals(savedId, sent.string("submission_id"))
        assertTrue(sent.string("session_id") in setOf(scope.session, "runtime-${scope.session}"))
        compose.waitUntil(15_000) { runBlocking { app.cache.read(scope, "pending") == null } }
        assertEquals(savedId, fixture.userRowsIn(scope.session, "Queued in A").single().second)
        assertEquals(listOf("Begin a synthetic turn", "Queued in A"), submittedText(fixture))
        val waits = BeaconViewModel::class.java.getDeclaredField("outboxWaiters").apply { isAccessible = true }
        compose.runOnIdle { assertFalse((waits.get(vm) as Map<*, *>).containsKey(scope.key)) }
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("steer129", "closed-end-to-submit=$took") })
    }

    @Test fun aKeepConnectedPreferenceWithoutTheServiceDoesNotPermitAnAwayPost() = withFixture(canonical = true) { vm, fixture ->
        val keep = dev.hermes.android.push.KeepConnectedService.lifecycleContext(app).getSharedPreferences(dev.hermes.android.push.KeepConnectedService.PREFS, android.content.Context.MODE_PRIVATE)
        val prior = keep.all.toMap()
        try {
            keep.edit().putBoolean(dev.hermes.android.push.KeepConnectedService.KEY_ENABLED, true).putString(dev.hermes.android.push.KeepConnectedService.KEY_ORIGIN, fixture.scope.origin)
                .putString(dev.hermes.android.push.KeepConnectedService.KEY_OWNER, fixture.scope.owner).putString(dev.hermes.android.push.KeepConnectedService.KEY_NATIVE_PROVIDER, fixture.scope.nativeProvider).commit()
            val admission = queueBehindATurnInA(vm, fixture, "Queued before leaving")
            val active = requireNotNull(vm.client)
            assertTrue(active.nativeChatBound("chat-a"))
            compose.runOnIdle { vm.foreground(false) }
            val keptDuringPause = active.nativeChatBound("chat-a")
            endCanonicalTurn(fixture, admission)
            runCatching { compose.waitUntil(8_000) { submits(fixture) > 1 } }
            assertEquals("a preference alone does not hold the process", 1, submits(fixture))
            compose.runOnIdle { vm.foreground(true) }
            runCatching { compose.waitUntil(15_000) { submits(fixture) >= 2 } }
            runCatching { compose.waitUntil(3_000) { submits(fixture) > 2 } }
            assertEquals("once, on return", listOf("Begin a synthetic turn", "Queued before leaving"), submittedText(fixture))
            assertTrue("a short stay in the background keeps the open chat's socket bound", keptDuringPause)
        } finally {
            keep.edit().clear().apply { prior.forEach { (k, v) -> when (v) { is Boolean -> putBoolean(k, v); is String -> putString(k, v); is Long -> putLong(k, v); is Int -> putInt(k, v) } } }.commit()
        }
    }

    /**
     * steer-129 part 6: a short stay in the background keeps the open chat's own socket, bound. On the return that socket answers Hermes' ping
     * before anything else, the look reads the turn once on it (no new binding), and the queued message goes on it (live, the return to the same
     * chat took about twelve seconds of new sockets and resumes before it posted).
     */
    @Test fun aReturnWithinTheGraceSendsTheQueueOnTheKeptSocketAfterOneRead() = withFixture(canonical = true) { vm, fixture ->
        val admission = queueBehindATurnInA(vm, fixture, "Queued before leaving")
        compose.runOnIdle { vm.foreground(false) }
        endCanonicalTurn(fixture, admission)
        val sockets = fixture.socketsOpened
        val from = fixture.nativeSocketMethods.size
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(15_000) { "Queued before leaving" in submittedText(fixture) }
        val calls = upToSubmit(fixture, from)
        val socket = calls.last().first
        reportLine("p6 return socket=$socket opened=${fixture.socketsOpened - sockets} calls=$calls")
        assertTrue("the post goes on the socket kept through the stay away: $calls", socket <= sockets)
        assertTrue("that socket is checked first and read once: $calls", calls.filter { it.first == socket }.let { mine -> mine.first().second == "ping" && mine.count { it.second == "session.resume" } == 1 })
        assertEquals("once", listOf("Begin a synthetic turn", "Queued before leaving"), submittedText(fixture))
    }

    /**
     * steer-129 part 6: Android may freeze the app in the background, and then its own timer never ends the grace. The job ends it: the kept
     * socket closes, and the return still sends the queued message once.
     */
    @Test fun theGraceEndsByItsJobWhenTheAppsTimerCannotRun() = withFixture(canonical = true) { vm, fixture ->
        val admission = queueBehindATurnInA(vm, fixture, "Queued before leaving")
        val active = requireNotNull(vm.client)
        compose.runOnIdle { vm.foreground(false) }
        assertTrue("kept during the grace", active.nativeChatBound("chat-a"))
        compose.runOnIdle { dev.hermes.android.push.BackgroundKeepJob.end(requireNotNull(vm.backgroundKeepJobForTest)) }
        compose.waitUntil(5_000) { !active.nativeChatBound("chat-a") }
        endCanonicalTurn(fixture, admission)
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(15_000) { "Queued before leaving" in submittedText(fixture) }
        runCatching { compose.waitUntil(3_000) { submits(fixture) > 2 } }
        assertEquals("once, on return", listOf("Begin a synthetic turn", "Queued before leaving"), submittedText(fixture))
    }

    /**
     * REVIEW-DELTA8-129 S1: the activity went away with chat A kept, and the assist overlay (another model in this process) shows chat B in front.
     * A's own last request ending on A's socket must not close it because B is the chat in front: each model's socket follows its own chat.
     */
    @Test fun anotherModelsChatInFrontLeavesThisModelsGraceAlone() = withFixture(canonical = true) { vm, fixture ->
        val admission = queueBehindATurnInA(vm, fixture, "Queued before leaving")
        val active = requireNotNull(vm.client)
        compose.runOnIdle { vm.foreground(false) }
        assertTrue("kept during the grace", active.nativeChatBound("chat-a"))
        val prior = dev.hermes.android.push.ShownChat.scope
        val keptAfterRead = try {
            // What the overlay's model publishes when it shows B in front.
            dev.hermes.android.push.ShownChat.scope = fixture.scope.session("chat-b")
            runBlocking { active.get("/api/session", mapOf("session_id" to "chat-a")) }
            active.nativeChatBound("chat-a")
        } finally { dev.hermes.android.push.ShownChat.scope = prior }
        endCanonicalTurn(fixture, admission)
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(15_000) { "Queued before leaving" in submittedText(fixture) }
        assertTrue("A's socket stays through A's grace while B is in front", keptAfterRead)
    }

    /**
     * steer-129 part 6: the app comes back to another chat than the one it left on (a notice opens A while B was on screen). Opening A ends the
     * grace for B at once, as without it: B's kept socket closes before the return and carries nothing of it, so A's socket opens at once
     * (live, the kept socket took the return's first reads and A's socket opened only after its look, half a second to three later).
     */
    @Test fun aReturnToAnotherChatClosesTheSocketKeptForTheFirstAtOnce() = withFixture(canonical = true) { vm, fixture ->
        queuedBehindAReplyThatEndsWhileAway(vm, fixture, "Waiting in A")
        val active = requireNotNull(vm.client)
        compose.runOnIdle { vm.foreground(false) }
        val sockets = fixture.socketsOpened
        val from = fixture.nativeSocketMethods.size
        var boundAfterOpen = true
        compose.runOnIdle { vm.selectSession("chat-a"); boundAfterOpen = active.nativeChatBound("chat-b"); vm.foreground(true) }
        assertFalse("opening A lets go of B's socket at once", boundAfterOpen)
        compose.waitUntil(10_000) { "Waiting in A" in submittedText(fixture) }
        val calls = upToSubmit(fixture, from)
        reportLine("p6 other-chat calls=$calls")
        assertTrue("nothing of the return goes on a socket from before it: $calls", calls.none { it.first <= sockets })
        runCatching { compose.waitUntil(3_000) { submits(fixture) > 2 } }
        assertEquals("the reopen sends it once", listOf("Begin a synthetic turn", "Waiting in A"), submittedText(fixture))
    }

    @Test fun bothRowsOfAClosedChatGoWhileKeepConnectedHoldsTheProcess() = withFixture(canonical = true) { vm, fixture ->
        val keep = dev.hermes.android.push.KeepConnectedService
        val priorFactory = keep.clientFactoryForTest
        check(!keep.isEnabled(app)) { "Run the Keep connected delivery test in the isolated fixture" }
        val owner = fixture.scope
        val auth = fixture.client.auth.copy(bearer = dev.hermes.android.data.NativeBearerRecord(
            "synthetic-access", "synthetic-refresh", System.currentTimeMillis() + 3_600_000,
            owner.origin, owner.owner, owner.profile, owner.nativeProvider,
        ))
        runBlocking { app.auth.write(auth) }
        keep.clientFactoryForTest = { auth, store -> fixture.clientFor(auth, store) }
        try {
            compose.runOnIdle { keep.setEnabled(app, auth, true) }
            compose.waitUntil(15_000) { keep.isHoldingProcessFor(app, fixture.scope) }
            val original = queueBehindATurnInA(vm, fixture, "First kept outbox message")
            compose.runOnIdle { vm.composer(TextFieldValue("Second kept outbox message")); vm.queue() }
            compose.waitUntil(15_000) { vm.chat.value.queued.count { it.waitsBehindTurn() } == 2 && vm.composer.value.text.isEmpty() }
            val ids = vm.chat.value.queued.filter { it.waitsBehindTurn() }.map { it.submissionId }
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.foreground(false) }
            endCanonicalTurn(fixture, original)
            compose.waitUntil(15_000) { submits(fixture) == 2 && fixture.canonicalAdmissions.size == 2 }
            val first = fixture.canonicalAdmissions.keys.single { it != original }
            fixture.setCanonicalAdmission(first, "terminal", "completed")
            runCatching { fixture.emitNativeEvent("message.complete", json("text" to "First kept reply", "status" to "completed")) }
            compose.waitUntil(15_000) { submits(fixture) == 3 }
            assertEquals("chat-b", vm.chat.value.sessionId)
            val submittedIds = fixture.requests.filter { it.string("method") == "prompt.submit" }.drop(1)
                .map { it.getJSONObject("params").string("submission_id") }
            assertEquals(ids, submittedIds)
            assertTrue(keep.isHoldingProcessFor(app, fixture.scope))
        } finally {
            compose.runOnIdle { keep.setEnabled(app, null, false) }
            compose.waitUntil(10_000) { !keep.isHoldingProcessFor(app, fixture.scope) }
            keep.clientFactoryForTest = priorFactory
        }
    }

    // steer-129 part 3 (review MUST 2): one composer revision is one message. A first send waits for its held acknowledgement.

    /** The first send goes out and its acknowledgement is held: the chat is "Sending" and the composer is clear. */
    private fun sendWithHeldAcknowledgement(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdPromptAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        compose.waitUntil(15_000) { vm.chat.value.status == "Sending" && vm.composer.value.text.isBlank() }
    }

    /** Two taps on one draft while the first queue save is still suspended: one row, under one submission id, never two. */
    @Test fun twoTapsOnOneWaitingDraftQueueItOnceUnderOneId() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        sendWithHeldAcknowledgement(vm, fixture)
        // Both taps run in one main-thread turn, so the second comes while the first is suspended on the queue save.
        compose.runOnIdle { vm.composer(TextFieldValue("Second while the first is held")); vm.send(); vm.send() }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Second while the first is held" } }
        runCatching { compose.waitUntil(2_000) { vm.chat.value.queued.count { it.text == "Second while the first is held" } > 1 } }
        val rows = vm.chat.value.queued.filter { it.text == "Second while the first is held" }
        assertEquals("one row: ${vm.chat.value.queued.map { it.text + "/" + it.state }}", 1, rows.size)
        assertTrue("and the composer cleared", vm.composer.value.text.isBlank())
        // A later edit is a new draft: its tap goes.
        compose.runOnIdle { vm.composer(TextFieldValue("Third, typed after")); vm.send() }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Third, typed after" } }
        val later = vm.chat.value.queued.filter { it.text != "Begin a synthetic turn" }
        assertEquals(listOf("Second while the first is held", "Third, typed after"), later.map { it.text })
        assertEquals("each under its own id", 2, later.map { it.submissionId }.distinct().size)
        fixture.releasePromptAcknowledgement()
    }

    /** The same words typed again after a send are a new message: the field shows them and the tap queues them, under a new id. */
    @Test fun theSameWordsTypedAgainAfterASendAreANewMessage() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        sendWithHeldAcknowledgement(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.waitUntil(15_000) { vm.composer.value.text == "Begin a synthetic turn" }
        assertFalse("the field shows the new words, not the send's", vm.heldBySend())
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Begin a synthetic turn" && it.kind == "queue" && it.state == "queued" } }
        val first = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params").string("submission_id")
        assertNotEquals("its own id", first, vm.chat.value.queued.single { it.text == "Begin a synthetic turn" && it.state == "queued" }.submissionId)
        fixture.releasePromptAcknowledgement()
    }
    // steer-129 part 4 (REVIEW-DELTA3-129): each case holds the suspension point the review names. app.cache's own lock holds every cache write.

    private fun cacheLock() = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as Mutex
    private fun awaitQueueWrite(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val savingQueue = vm.javaClass.getDeclaredField("savingQueue").apply { isAccessible = true }
        val key = fixture.scope.session("chat-a").key
        compose.waitUntil(15_000) { compose.runOnUiThread { key in (savingQueue.get(vm) as Set<*>) } }
    }
    private fun savedDraftOf(fixture: NativeExperienceFixture, chat: String) = runBlocking { app.cache.read(fixture.scope.session(chat), "draft")?.let(Draft::decode) }
    private fun steersSent(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "session.steer" }
    /** A render of the chat, as far as the turn's end can tell: the history revision moves on the main thread (renderSession's ++chatHistoryRevision). */
    private fun anotherRender(vm: BeaconViewModel) = compose.runOnUiThread {
        BeaconViewModel::class.java.getDeclaredField("chatHistoryRevision").apply { isAccessible = true }.let { it.setLong(vm, it.getLong(vm) + 1) }
    }

    /**
     * MUST 1: the first send's pending record is still being written (the cache held), so the field shows empty while it still holds the sent words.
     * [input] supplies the same words again in one action: they are a new message, so they show and their tap queues them.
     */
    private fun identicalInputWhileTheFirstSaveIsHeld(words: String, input: (BeaconViewModel) -> Unit) = withFixture { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val lock = cacheLock()
        runBlocking { lock.lock() }
        try {
            compose.runOnIdle { vm.composer(TextFieldValue(words)); vm.send() }
            compose.waitUntil(15_000) { vm.heldBySend() }
            compose.runOnIdle { input(vm) }
            assertEquals(words, vm.composer.value.text)
            assertFalse("the same words, given again, are a new message: the field shows them", vm.heldBySend())
            compose.runOnIdle { vm.send() }
            awaitQueueWrite(vm, fixture)
            assertTrue("The second message is still being saved", vm.chat.value.queued.none { it.text == words })
        } finally { lock.unlock() }
        compose.waitUntil(15_000) {
            fixture.requests.any { it.string("method") == "prompt.submit" } &&
                vm.chat.value.queued.any { it.text == words && it.kind == "queue" }
        }
        assertEquals("the second one waits as its own message", 1, vm.chat.value.queued.count { it.text == words && it.kind == "queue" })
    }

    @Test fun anIdenticalPasteWhileTheFirstSaveIsHeldIsANewMessage() =
        identicalInputWhileTheFirstSaveIsHeld("yes") { it.composer(TextFieldValue("yes", androidx.compose.ui.text.TextRange(3))) }

    @Test fun anIdenticalDictationWhileTheFirstSaveIsHeldIsANewMessage() = identicalInputWhileTheFirstSaveIsHeld("yes") { it.dictated("yes") }

    @Test fun anIdenticalShareWhileTheFirstSaveIsHeldIsANewMessage() = identicalInputWhileTheFirstSaveIsHeld("yes") { vm ->
        val merged = dev.hermes.android.share.mergeSharedDraft(vm.composerBase(), "yes")
        vm.composer(TextFieldValue(merged, androidx.compose.ui.text.TextRange(merged.length)))
    }

    @Test fun aQuoteThatRebuildsTheSameDraftWhileTheFirstSaveIsHeldIsANewMessage() =
        identicalInputWhileTheFirstSaveIsHeld(dev.hermes.android.ui.quotedDraft(dev.hermes.android.ui.quoteExcerpt("Which slot?"), "")) { it.quoteInReply("Which slot?") }

    /** MUST 2: a cursor move (an IME selection update) between two Queue taps, while the first queue save is held, is no new draft: one row. */
    @Test fun aCursorMoveBetweenTwoQueueTapsKeepsOneRowAndStillClears() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        val lock = cacheLock()
        runBlocking { lock.lock() }
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Queued once")); vm.send() }
            awaitQueueWrite(vm, fixture)
            val repeat = compose.runOnIdle { vm.composer(TextFieldValue("Queued once", androidx.compose.ui.text.TextRange(0))); vm.send() }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { repeat.join() } }
            assertTrue("The first row is still waiting for its save", vm.chat.value.queued.none { it.text == "Queued once" })
        } finally { lock.unlock() }
        compose.waitUntil(15_000) { vm.composer.value.text.isBlank() }
        assertEquals(1, vm.chat.value.queued.count { it.text == "Queued once" })
    }

    /**
     * H8 sibling: a Send with no connection puts its words in the box as "Not sent", so they leave the composer for the row. The two are separate
     * writes, and a sample of either flow must never find the words in neither place: the row is drawn first, as a Queue tap's row is.
     */
    @Test fun aNotSentSendDrawsItsRowBeforeTheComposerEmpties() = withFixture { vm, fixture ->
        val words = "Not sent once"
        val sampling = java.util.concurrent.atomic.AtomicBoolean(false)
        val sampled = java.util.concurrent.atomic.AtomicInteger()
        val gaps = java.util.concurrent.CopyOnWriteArrayList<String>()
        fun sample(flow: String) {
            if (!sampling.get()) return
            sampled.incrementAndGet()
            if (vm.composer.value.text.isBlank() && vm.chat.value.queued.none { it.text == words })
                gaps += "$flow: composer='${vm.composer.value.text}' box=${vm.chat.value.queued.map { it.text }}"
        }
        // Unconfined, so each write of either flow resumes its sampler on the write's own thread, in the order the writes happen.
        val scout = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined)
        val watching = listOf(scout.launch { vm.composer.collect { sample("composer") } }, scout.launch { vm.chat.collect { sample("chat") } })
        try {
            compose.runOnIdle {
                field(vm, "cachedOwnerScope", fixture.scope)
                field(vm, "client", null)
                flow<TextFieldValue>(vm, "_composer").value = TextFieldValue(words)
            }
            val sent = compose.runOnIdle { sampling.set(true); vm.send() }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { sent.join() } }
            assertEquals("the words left the composer", "", vm.composer.value.text)
            assertEquals("and wait in the box once", 1, vm.chat.value.queued.count { it.text == words })
            assertTrue("the sampler watched the writes: ${sampled.get()} samples", sampled.get() >= 2)
            assertTrue("a not-sent message is never in neither place: $gaps", gaps.isEmpty())
            assertTrue("nothing reached Hermes", fixture.requests.none { it.string("method") == "prompt.submit" })
        } finally {
            sampling.set(false)
            watching.forEach { it.cancel() }
        }
    }

    /**
     * MUST 3: the app leaves and comes back, so the chat's stream attaches again on a fresh cursor that has heard no frame. Meanwhile A ended and B
     * started in the same chat (no frame of either reached this phone), and Hermes refuses A's generation. The steer was for A: nothing goes into B.
     */
    @Test fun aSteerAfterAReattachIntoAnotherTurnStaysInTheBox() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        fixture.steerStatus = "queued"
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "Words of A"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Words of A" }
        compose.runOnIdle { vm.foreground(false) }
        fixture.canonicalAdmissions.getValue(admission).put("status", "terminal").put("outcome", "completed")
        fixture.executingAdmission = null
        fixture.canonicalRunning = "admission-b" to 8
        fixture.staleSteerGeneration = 7
        fixture.nativeTurnStatus = "working"
        val attaches = fixture.liveCollectorSubscriptions.get()
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(15_000) { fixture.liveCollectorSubscriptions.get() > attaches && vm.chat.value.streamId.isNotBlank() }
        compose.runOnIdle { vm.composer(TextFieldValue("Steer meant for A")); vm.send() }
        runCatching { compose.waitUntil(8_000) { vm.chat.value.queued.any { it.text == "Steer meant for A" && it.kind == "queue" && it.state == "queued" } || steersSent(fixture).any { it.getJSONObject("params").optInt("execution_generation") == 8 } } }
        assertEquals("nothing goes into B: ${steersSent(fixture)}", 0, steersSent(fixture).count { it.getJSONObject("params").optInt("execution_generation") == 8 })
        assertEquals("queue" to "queued", vm.chat.value.queued.firstOrNull { it.text == "Steer meant for A" }?.let { it.kind to it.state })
    }

    /** MUST 3: the steer is tapped in A; while its row is saved, A ends and B's first frame reaches the stream. Nothing goes into B. */
    @Test fun aSteerTappedInAWhileBsFirstFrameArrivesStaysInTheBox() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        fixture.steerStatus = "queued"
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "Words of A"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Words of A" }
        val lock = cacheLock()
        runBlocking { lock.lock() }
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Steer meant for A")); vm.send() }
            awaitQueueWrite(vm, fixture)
            assertTrue(vm.chat.value.queued.none { it.text == "Steer meant for A" })
            fixture.setCanonicalAdmission(admission, "terminal", "completed")
            fixture.canonicalAdmissions["admission-b"] = fixture.canonicalAdmissions.getValue(admission).copy()
                .put("admission_id", "admission-b").put("status", "started").put("execution_generation", 8)
            fixture.executingGeneration = 8
            fixture.executingAdmission = "admission-b"
            fixture.nativeTurnStatus = "working"
            fixture.emitNativeEvent("message.start", JSONObject())
        } finally { lock.unlock() }
        runCatching { compose.waitUntil(5_000) { steersSent(fixture).isNotEmpty() } }
        assertEquals("nothing goes into B: ${steersSent(fixture)}", 0, steersSent(fixture).count { it.getJSONObject("params").optInt("execution_generation") == 8 })
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Steer meant for A" && it.kind == "queue" && it.state == "queued" } }
    }

    /** MUST 4: A's stamp is refused (A ended, B runs) and the snapshot read after it is held; meanwhile B opens. The steer goes back to A's own box. */
    @Test fun aSteerRefusedWhileAnotherChatOpensGoesBackToItsOwnBox() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        fixture.steerStatus = "queued"
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "Words of A"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Words of A" }
        fixture.staleSteerGeneration = 7
        fixture.canonicalRunning = "admission-b" to 8
        fixture.holdSnapshotReads = true
        val reads = fixture.requests.count { it.string("method") == "session.resume" }
        compose.runOnIdle { vm.composer(TextFieldValue("Steer refused for A")); vm.send() }
        compose.waitUntil(15_000) { steersSent(fixture).isNotEmpty() && fixture.requests.count { it.string("method") == "session.resume" } > reads }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        val submits = submits(fixture)
        fixture.releasePromptAcknowledgement()
        runCatching { compose.waitUntil(15_000) { savedDraftOf(fixture, "chat-a")?.queued?.any { it.text == "Steer refused for A" && it.kind == "queue" && it.state == "queued" } == true } }
        val row = savedDraftOf(fixture, "chat-a")?.queued?.firstOrNull { it.text == "Steer refused for A" }
        assertEquals("A's own box holds it again (saved: ${row?.kind}/${row?.state})", "queue" to "queued", row?.kind to row?.state)
        assertEquals("one steer, refused before delivery", 1, steersSent(fixture).size)
        runCatching { compose.waitUntil(2_000) { submits(fixture) > submits } }
        assertEquals("nothing drains into B", submits, submits(fixture))
    }

    @Test fun aLateRefusedSteerWakesItsClosedChatAfterTheTerminalFrame() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val scope = fixture.scope.session("chat-a")
        val words = "Late handback wakes A"
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "A is working"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "A is working" }
        fixture.staleSteerGeneration = 7
        fixture.holdSteerAcknowledgement = true
        @Suppress("UNCHECKED_CAST")
        val collectors = BeaconViewModel::class.java.getDeclaredField("streamClients").apply { isAccessible = true }.get(vm)
            as MutableMap<String, dev.hermes.android.data.BeaconClient>
        // Give the steer its own connection, so A's completion closes the collector without dropping the actual refusal.
        val collector = compose.runOnIdle {
            requireNotNull(collectors.remove(scope.key)).also { vm.composer(TextFieldValue(words)); vm.send() }
        }
        try {
            compose.waitUntil(15_000) { fixture.nativeSocketMethods.any { it.second == "REFUSED session.steer" } }
        } finally {
            compose.runOnIdle { collectors.putIfAbsent(scope.key, collector) }
        }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        fixture.canonicalRunning = null
        endCanonicalTurn(fixture, admission)
        val listing = compose.runOnIdle { vm.drainOfflineOutbox(openQueue = false) }
        runBlocking { listing?.join() }
        assertFalse(runBlocking { app.cache.read(fixture.scope, QUEUED_OUTBOX_KIND)?.contains("chat-a") == true })
        assertFalse(submittedText(fixture).contains(words))
        fixture.releasePromptAcknowledgement()
        try {
            compose.waitUntil(15_000) {
                submittedText(fixture).contains(words) || savedDraftOf(fixture, scope.session)?.queued?.any {
                    it.text == words && it.kind == "queue" && it.state == "queued"
                } == true
            }
            compose.waitUntil(15_000) { submittedText(fixture).contains(words) }
        }
        catch (timeout: androidx.compose.ui.test.ComposeTimeoutException) {
            val box = savedDraftOf(fixture, "chat-a")?.queued?.map { "${it.text}:${it.kind}/${it.state}/${it.outcome}" }
            val last = fixture.requests.takeLast(25).map { it.string("method") + "/" + it.optJSONObject("params")?.string("session_id") }
            throw AssertionError("Refused steer in A left box=$box, wire=$last, sockets=${fixture.nativeSocketMethods.takeLast(28)}", timeout)
        }
        val sent = submitParams(fixture).single { it.string("text") == words }
        assertTrue(sent.string("session_id") in setOf("chat-a", "runtime-chat-a"))
        assertEquals("chat-b", vm.chat.value.sessionId)
    }

    /** MUST 4: the steer's row is being saved (the cache held) when B is opened, so the steer is never sent: it goes back to A's own box. */
    @Test fun aSteerWhoseChatIsLeftDuringItsSaveGoesBackToItsOwnBox() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        fixture.steerStatus = "queued"
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "Words of A"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Words of A" }
        val lock = cacheLock()
        runBlocking { lock.lock() }
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Steer left during its save")); vm.send() }
            awaitQueueWrite(vm, fixture)
            assertTrue("A steer waiting for its save is not drawn", vm.chat.value.queued.none { it.text == "Steer left during its save" })
            compose.runOnIdle { vm.selectSession("chat-b") }
        } finally { lock.unlock() }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        runCatching { compose.waitUntil(15_000) { savedDraftOf(fixture, "chat-a")?.queued?.any { it.text == "Steer left during its save" && it.kind == "queue" && it.state == "queued" } == true } }
        val row = savedDraftOf(fixture, "chat-a")?.queued?.firstOrNull { it.text == "Steer left during its save" }
        assertEquals("A's own box holds it again (saved: ${row?.kind}/${row?.state})", "queue" to "queued", row?.kind to row?.state)
        assertEquals("never sent", emptyList<JSONObject>(), steersSent(fixture))
    }

    /**
     * MUST 5: Hermes hands a late steer back (`pending_steer`), but the first read of A's receipt never answers in time, so the steer may have arrived
     * (one grey tick, no Retry). Once A's receipt can be read again, the chat's next open asks it: the handback comes back to the box, as one row.
     */
    @Test fun aSteerHandedBackBehindAnUnreadableReceiptComesBackToTheBoxOnce() = withFixture(canonical = true) { vm, fixture ->
        fixture.sessions.getValue("chat-a").getJSONObject("info").put("source", "cli")
        openWatchedChat(vm)
        fixture.steerStatus = "queued"
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "Words of A"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Words of A" }
        compose.runOnIdle { vm.composer(TextFieldValue("Hand this back")); vm.send() }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Hand this back" && it.state == "accepted" } }
        fixture.canonicalAdmissions.getValue(admission).put("result", json("pending_steer" to "Hand this back"))
        val gate = java.util.concurrent.CountDownLatch(1)
        fixture.receiptGate = gate
        endCanonicalTurn(fixture, admission)
        compose.waitUntil(20_000) { vm.chat.value.queued.any { it.text == "Hand this back" && it.state == "settled" && it.outcome == UNCONFIRMED_OUTCOME } }
        assertFalse("may have arrived: never Retry", vm.chat.value.queued.single { it.text == "Hand this back" }.notSent())
        fixture.receiptGate = null
        gate.countDown()
        repeat(2) {
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
            runCatching { compose.waitUntil(8_000) { vm.chat.value.queued.any { it.text == "Hand this back" && it.kind == "queue" && it.state == "queued" } || submits(fixture) > 1 } }
        }
        // The handed-back row waits in the box, or has gone as the chat's next message once A's turn was over: one of the two, once.
        val waiting = vm.chat.value.queued.count { it.text == "Hand this back" && it.inBox() }
        val sent = fixture.requests.count { it.string("method") == "prompt.submit" && it.getJSONObject("params").string("text") == "Hand this back" }
        assertEquals("handed back once, as one row (waiting $waiting, sent $sent)", 1, waiting + sent)
    }

    /**
     * SHOULD 6: the turn's end proves it by its receipt (no persisted_turn in the done event), and another render lands while that lookup is held.
     * The turn and card looks are held too, so only the end itself can send the queued message.
     */
    @Test fun aRenderDuringTheEndsProofStillSendsTheQueue() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        compose.onNodeWithTag("message-input").performTextInput("Queued past a held proof")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Queued past a held proof" && it.state == "queued" } }
        fixture.holdSnapshotReads = true
        val gate = java.util.concurrent.CountDownLatch(1)
        fixture.receiptGate = gate
        fixture.sessions.getValue("chat-a").getJSONArray("messages")
            .put(json("id" to 9001, "role" to "user", "text" to "Begin a synthetic turn")).put(json("id" to 9002, "role" to "assistant", "text" to "Synthetic reply"))
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        // As Hermes' settled receipt does, it names the saved turn: the end proves the turn by this receipt.
        val submission = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params").string("submission_id")
        fixture.canonicalAdmissions.getValue(admission).put("result", json("persisted_turn" to json("complete" to true, "submission_id" to submission, "user_row_id" to 9001,
            "user_row_ids" to org.json.JSONArray(listOf(9001)), "final_assistant_row_id" to 9002, "row_ids" to org.json.JSONArray(listOf(9001, 9002)))))
        runCatching { fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "admission_id" to admission, "status" to "completed")) }
        compose.waitUntil(15_000) { fixture.receiptsHeld.get() > 0 }
        anotherRender(vm)
        fixture.receiptGate = null
        gate.countDown()
        runCatching { compose.waitUntil(8_000) { submits(fixture) >= 2 } }
        assertEquals("the end sends it, render or not", listOf("Begin a synthetic turn", "Queued past a held proof"), submittedText(fixture))
    }

    /** SHOULD 6: a render lands during each of the end's first three history reads (looks held): the end still proves the turn and sends the queue. */
    @Test fun threeRendersAcrossTheEndsReadsStillSendTheQueue() = withFixture(canonical = true) { vm, fixture ->
        fixture.persistCanonicalUserRows = true
        openWatchedChat(vm)
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        // The first send's own row (stamped with its submission) pairs with its copy, so nothing else reads the chat after the end.
        compose.waitUntil(15_000) { vm.chat.value.queued.none { it.state == "accepted" && it.rowId.isBlank() } && vm.chat.value.uncertain.isBlank() }
        compose.onNodeWithTag("message-input").performTextInput("Queued past three renders")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Queued past three renders" && it.state == "queued" } }
        fixture.holdSnapshotReads = true
        val messages = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        val userRow = (0 until messages.length()).map { messages.getJSONObject(it) }.last { it.string("role") == "user" }.opt("row_id")
        messages.put(json("row_id" to 9102, "role" to "assistant", "text" to "Synthetic reply"))
        val submission = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params").string("submission_id")
        val renders = java.util.concurrent.atomic.AtomicInteger()
        fixture.onHistoryRead = { if (renders.incrementAndGet() <= 3) anotherRender(vm) }
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        runCatching {
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "admission_id" to admission, "status" to "completed",
                "persisted_turn" to json("complete" to true, "submission_id" to submission, "user_row_id" to userRow, "user_row_ids" to org.json.JSONArray(listOf(userRow)),
                    "final_assistant_row_id" to 9102, "row_ids" to org.json.JSONArray(listOf(userRow, 9102)))))
        }
        runCatching { compose.waitUntil(10_000) { submits(fixture) >= 2 } }
        fixture.onHistoryRead = null
        assertTrue("three renders landed: ${renders.get()}", renders.get() >= 3)
        assertEquals("the end sends it", listOf("Begin a synthetic turn", "Queued past three renders"), submittedText(fixture))
    }

    // ---- steer-129 part 4, Section S (UX review P1-2) ----

    /** The composer's look in one line: the Queue chip, the Send button, and whether the field's placeholder says Sending. */
    private fun composerLook(english: Boolean): String {
        val chip = compose.onAllNodesWithTag("composer-queue-caption", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        val send = compose.onAllNodesWithTag("message-send").fetchSemanticsNodes().isNotEmpty()
        val sendingWord = english && compose.onAllNodes(hasText("Sending", substring = true) and hasAnyAncestor(hasTestTag("message-input")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        return "chip=$chip send=$send sendingWord=$sendingWord"
    }

    /**
     * P1-2: an ordinary Send in an idle chat whose acknowledgement is held. The field holds the words and shows none, so the composer looks as an empty one
     * does the whole time: no Queue chip, the voice button, the usual placeholder, sampled every 100 ms. Typing then shows the chip at once, and that tap
     * queues behind the send still on its way (steer-129's rule).
     */
    private fun heldSendLeavesTheComposerStill(english: Boolean, shot: String) = withFixture { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val scale = android.provider.Settings.Global.getFloat(app.contentResolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("steer129", "p1-2 animatorScale=$scale look=$shot") })
        fixture.holdPromptAcknowledgement = true
        // The send's pending save is held (the cache lock): the window in which the field holds the sent words and shows none.
        val lock = cacheLock()
        runBlocking { lock.lock() }
        try {
            compose.onNodeWithTag("message-input").performTextInput("Hello from a held send")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { vm.heldBySend() }
            assertTrue("the send is held", compose.runOnIdle { vm.heldBySend() })
            // The one crossfade any cleared field makes (Send back to voice), then the samples.
            runCatching { compose.waitUntil(2_000) { compose.onAllNodesWithTag("message-send").fetchSemanticsNodes().isEmpty() } }
            val held = buildList { repeat(12) { add(composerLook(english)); Thread.sleep(100) } }
            captureShot(shot)
            assertTrue("still held through the samples", compose.runOnIdle { vm.heldBySend() })
            assertEquals("while the send is held the composer stays still: $held", setOf("chip=false send=false sendingWord=false"), held.toSet())
            compose.onNodeWithTag("chat-call-beacon").assertIsNotEnabled()
            compose.onNodeWithTag("message-input").performTextInput("Next words")
            compose.waitUntil(3_000) { compose.onAllNodesWithTag("composer-queue-caption", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        } finally { lock.unlock() }
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(10_000) { vm.chat.value.queued.any { it.text == "Next words" && it.kind == "queue" && it.state == "queued" } }
        assertEquals("one send went", 1, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    @Test fun anOrdinarySendLeavesTheEmptyComposerStill() = heldSendLeavesTheComposerStill(english = true, shot = "p1-2-held-en")

    @Test fun anOrdinarySendLeavesTheEmptyComposerStillInArabicAtLargeText() {
        arabicLarge.value = true
        try { heldSendLeavesTheComposerStill(english = false, shot = "p1-2-held-ar13") } finally { arabicLarge.value = false }
    }

    // ---- steer-129 part 4, Section S (UX review P0-2) ----

    /**
     * A's reply runs with [words] queued behind it; B is opened and A's reply ends meanwhile (Hermes' receipt names the saved turn). The chat
     * watcher's next tick is held, so only the reopen itself can send the queue. Returns the waiting row's id.
     */
    private fun queuedBehindAReplyThatEndsWhileAway(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String): String {
        openWatchedChat(vm)
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "Words of A"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Words of A" }
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == words && it.state == "queued" } }
        val id = vm.chat.value.queued.first { it.text == words }.id
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        // steer-129 part 5, as live: B is a new chat, whose create bound the chat's own socket to B.
        runBlocking { requireNotNull(vm.client).nativeSession("chat-b") }
        fixture.sessions.getValue("chat-a").getJSONArray("messages")
            // As live (both demo runs): nothing at the reopen pairs the first send's copy with its saved row, so it is still the accepted head that only
            // its receipt settles. Here its saved words differ from the copy's; the receipt names the row.
            .put(json("id" to 9001, "role" to "user", "text" to "Begin a synthetic turn, as Hermes saved it")).put(json("id" to 9002, "role" to "assistant", "text" to "Synthetic reply"))
        val submission = fixture.requests.first { it.string("method") == "prompt.submit" }.getJSONObject("params").string("submission_id")
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        fixture.canonicalAdmissions.getValue(admission).put("result", json("persisted_turn" to json("complete" to true, "submission_id" to submission, "user_row_id" to 9001,
            "user_row_ids" to org.json.JSONArray(listOf(9001)), "final_assistant_row_id" to 9002, "row_ids" to org.json.JSONArray(listOf(9001, 9002)))))
        fixture.executingAdmission = null
        // Both demo runs reopened A with no display ids (trace: disp=false), so nothing named the ended turn: A's saved copy is read without them.
        runBlocking {
            val a = fixture.scope.session("chat-a")
            // A leftover paint record (the first send's live turn) makes the reopen follow that frame instead of asking about its marked run;
            // an earlier test in the full class left one, and the reopen then skipped the receipt proof these tests hold.
            app.cache.delete(a, "live-turn")
            (app.cache.recentSession(a) ?: app.cache.read(a, "session"))?.let { saved ->
                // steer-129 part 5: and, as live, A opens with no reply shown: its marked run is what is asked about (the run-marker look).
                app.cache.writeSession(a, JSONObject(saved).apply { remove("_display_submission_id"); remove("_display_admission_id"); remove("active_stream_id") }.toString())
            }
            assertNotNull("A's run is marked", app.cache.read(a, "running-turn"))
        }
        compose.runOnIdle { field(vm, "streamWatchMs", 600_000L) }
        return id
    }

    /** P0-2: A is opened again after its reply ended: the reopen proves the turn by its own send's receipt and the queue goes, not on a later tick. */
    @Test fun aQueuedMessageGoesSoonAfterItsChatIsOpenedAgain() = withFixture(canonical = true) { vm, fixture ->
        queuedBehindAReplyThatEndsWhileAway(vm, fixture, "Waiting in A")
        val opened = android.os.SystemClock.elapsedRealtime()
        compose.runOnIdle { vm.selectSession("chat-a") }
        runCatching { compose.waitUntil(10_000) { "Waiting in A" in submittedText(fixture) } }
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("steer129", "p0-2 reopenToSubmitMs=${android.os.SystemClock.elapsedRealtime() - opened}") })
        assertEquals("the reopen sends it", listOf("Begin a synthetic turn", "Waiting in A"), submittedText(fixture))
    }

    private fun withWaitingRowMotion(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command))
            .bufferedReader().use { it.readText().trim() }
        val setting = "animator_duration_scale"
        val prior = shell("settings get global $setting")
        try {
            shell("settings put global $setting 1")
            val scale = shell("settings get global $setting")
            check(scale.toFloatOrNull() == 1f) { "The running line requires animations, animator scale is $scale" }
            reportLine("waiting-row animatorScale=$scale prior=$prior")
            withFixture(canonical = true, block = block)
        } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global $setting" else "settings put global $setting $prior")
            val restored = shell("settings get global $setting")
            check(restored == prior) { "Animator scale before the test was $prior, restored to $restored" }
        }
    }

    /** P0-2: while the reopened chat asks Hermes whether A's reply ended (the look held), the waiting row shows its running line, then it goes. */
    @Test fun theWaitingRowShowsItsRunningLineWhileTheReopenedChatLooks() = withWaitingRowMotion { vm, fixture ->
        val drain = holdClosedOutbox(vm, "chat-a")
        val id = queuedBehindAReplyThatEndsWhileAway(vm, fixture, "Waiting in A")
        // steer-129 part 7: since Part 5 the reopen's look is one session.resume of A, the first on its socket, which holdSnapshotReads (later
        // resumes only) never held, so the row's line raced the send. The look itself is held now.
        fixture.holdNextResumeOf = "chat-a"
        try {
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            compose.onNodeWithTag("queue-looking:$id", useUnmergedTree = true).assertIsDisplayed()
            compose.onNodeWithTag("queue-remove:$id").assertIsDisplayed()
            captureShot("p0-2-reopen-look")
        } finally { fixture.releasePromptAcknowledgement(); drain.complete(Unit); vm.closedOutboxGateForTest = null }
        compose.waitUntil(10_000) { "Waiting in A" in submittedText(fixture) }
        assertEquals("sent once", 1, submittedText(fixture).count { it == "Waiting in A" })
    }

    // ---- steer-129 part 5: the running line through the end's proof, and one socket from the reopen to the send ----

    private fun reportLine(line: String) = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("steer129", line) })

    /**
     * fix24h: chat-a is not the chat on screen, so its own outbox drain settles the waiting row as soon as its reply ends, before a reopen can look
     * (736146da: a queued message goes even from a closed chat). Holds that drain for [session] until the returned deferred is completed.
     */
    private fun holdClosedOutbox(vm: BeaconViewModel, session: String): kotlinx.coroutines.CompletableDeferred<Unit> {
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        val armed = java.util.concurrent.atomic.AtomicBoolean(true)
        vm.closedOutboxGateForTest = { scope -> if (scope.session == session && armed.getAndSet(false)) release.await() }
        return release
    }

    /** The sockets and methods from [from] in [NativeExperienceFixture.nativeSocketMethods] up to and including the first prompt.submit (Hermes' event pushes left out). */
    private fun upToSubmit(fixture: NativeExperienceFixture, from: Int) = fixture.nativeSocketMethods.drop(from).filter { it.first > 0 }
        .let { calls -> calls.take(calls.indexOfFirst { it.second == "prompt.submit" } + 1) }

    /**
     * The live defect: the reopened chat's look finds A's reply ended, and the end then proves it by the first send's receipt (held here). The
     * waiting row keeps its running line until the drain decides; it went off when the look ended.
     */
    @Test fun theWaitingRowKeepsItsRunningLineUntilTheEndHasProvenTheTurn() = withWaitingRowMotion { vm, fixture ->
        val drain = holdClosedOutbox(vm, "chat-a")
        val id = queuedBehindAReplyThatEndsWhileAway(vm, fixture, "Waiting in A")
        val gate = java.util.concurrent.CountDownLatch(1)
        fixture.receiptGateFor = fixture.canonicalAdmissions.keys.first()
        fixture.receiptGate = gate
        val line = compose.onNodeWithTag("queue-looking:$id", useUnmergedTree = true)
        try {
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { fixture.receiptsHeld.get() > 0 }
            // Wait until the reopen has handed off to the stream before checking the line during its held proof.
            runBlocking { kotlinx.coroutines.withTimeout(10_000) { vm.awaitSelection() } }
            line.assertIsDisplayed()
        } finally { fixture.receiptGate = null; fixture.receiptGateFor = null; gate.countDown(); drain.complete(Unit); vm.closedOutboxGateForTest = null }
        compose.waitUntil(10_000) { "Waiting in A" in submittedText(fixture) }
        line.assertDoesNotExist()
        assertEquals("sent once", 1, submittedText(fixture).count { it == "Waiting in A" })
    }

    /**
     * Speed: from the reopen to the queued message's submit, the chat's own socket carries the look, the end's proof and the send. It closed when B
     * left the screen, so A opens it once. Live this took five new sockets and four resumes for that path; here it takes one socket and one resume.
     */
    @Test fun aReopenedChatSendsItsQueueOnTheSocketItLookedOn() = withFixture(canonical = true) { vm, fixture ->
        val drain = holdClosedOutbox(vm, "chat-a")
        queuedBehindAReplyThatEndsWhileAway(vm, fixture, "Waiting in A")
        val sockets = fixture.socketsOpened
        val from = fixture.nativeSocketMethods.size
        try {
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(10_000) { "Waiting in A" in submittedText(fixture) }
        } finally { drain.complete(Unit); vm.closedOutboxGateForTest = null }
        val calls = upToSubmit(fixture, from)
        // The queue's own path: the look's resume, the end's proof and the send (other open-time reads keep their own sockets).
        val look = calls.first { it.second == "session.resume" }.first
        val proof = calls.first { it.second == "prompt.receipt" }.first
        val sent = calls.last().first
        reportLine("p5 reopen look=$look proof=$proof send=$sent opened=${fixture.socketsOpened - sockets} calls=$calls")
        assertTrue("the look runs on the chat's own socket, which still views A: $calls", look in fixture.viewersOf("chat-a") && requireNotNull(vm.client).nativeChatBound("chat-a"))
        assertEquals("the end proves the turn on the look's socket: $calls", look, proof)
        assertEquals("the queued message goes on the look's socket: $calls", look, sent)
        assertEquals("one resume on that socket: $calls", 1, calls.count { it.first == look && it.second == "session.resume" })
        assertEquals("sent once", 1, submittedText(fixture).count { it == "Waiting in A" })
    }

    /**
     * Root msg_a6a1ef3f9c2a (1): while the end proves the turn on the chat's own socket (its receipt held), two other requests run on that client:
     * the chat's reasoning read (an RPC on the socket) and a history read through the same call path a model pick takes, whose end would close
     * the socket without the reopen's hold. (The canonical fixture has no model mutation: its session.mutate is rewind only.) Both finish, the
     * socket is never closed or bound elsewhere, and the queued message goes once on it.
     */
    @Test fun aSettleOnTheChatsOwnSocketSurvivesOtherCallsAndKeepsItsBinding() = withFixture(canonical = true) { vm, fixture ->
        val drain = holdClosedOutbox(vm, "chat-a")
        queuedBehindAReplyThatEndsWhileAway(vm, fixture, "Waiting in A")
        val sockets = fixture.socketsOpened
        val from = fixture.nativeSocketMethods.size
        val main = requireNotNull(vm.client)
        val gate = java.util.concurrent.CountDownLatch(1)
        fixture.receiptGateFor = fixture.canonicalAdmissions.keys.first()
        fixture.receiptGate = gate
        try {
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { fixture.receiptsHeld.get() > 0 }
            val reasoning = runCatching { runBlocking { kotlinx.coroutines.withTimeout(10_000) { main.nativeRpc("config.get", json("key" to "reasoning", "session_id" to "chat-a")) } } }
            val history = runCatching { runBlocking { kotlinx.coroutines.withTimeout(10_000) { main.get("/api/session", mapOf("session_id" to "chat-a")) } } }
            assertTrue("the reasoning read finishes: ${reasoning.exceptionOrNull()}", reasoning.isSuccess)
            assertTrue("the history read finishes: ${history.exceptionOrNull()}", history.isSuccess)
            assertTrue("the chat's own socket is still bound to A after them", main.nativeChatBound("chat-a"))
        } finally { fixture.receiptGate = null; fixture.receiptGateFor = null; gate.countDown(); drain.complete(Unit); vm.closedOutboxGateForTest = null }
        compose.waitUntil(10_000) { "Waiting in A" in submittedText(fixture) }
        val calls = upToSubmit(fixture, from)
        val proof = calls.first { it.second == "prompt.receipt" }.first
        val sent = calls.last().first
        reportLine("p5 settle+calls proof=$proof send=$sent closed=${fixture.closedSockets} calls=$calls")
        assertTrue("the end proves the turn on the chat's own socket, which still views A: $calls", proof in fixture.viewersOf("chat-a") && main.nativeChatBound("chat-a"))
        assertEquals("the send goes on the socket the end proved on: $calls", proof, sent)
        assertEquals("sent once", 1, submittedText(fixture).count { it == "Waiting in A" })
    }

    /** Root msg_a6a1ef3f9c2a (3): A -> B -> A while the end's proof is held. The queued message goes exactly once, in A. */
    @Test fun anAToBToASwitchDuringTheSettleSendsTheQueueOnceInA() = withFixture(canonical = true) { vm, fixture ->
        queuedBehindAReplyThatEndsWhileAway(vm, fixture, "Waiting in A")
        val gate = java.util.concurrent.CountDownLatch(1)
        fixture.receiptGate = gate
        try {
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { fixture.receiptsHeld.get() > 0 }
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            compose.runOnIdle { vm.selectSession("chat-a") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady }
        } finally { fixture.receiptGate = null; gate.countDown() }
        compose.waitUntil(15_000) { "Waiting in A" in submittedText(fixture) }
        runCatching { compose.waitUntil(3_000) { submittedText(fixture).count { it == "Waiting in A" } > 1 } }
        assertEquals("sent once", 1, submittedText(fixture).count { it == "Waiting in A" })
        val submit = fixture.requests.last { it.string("method") == "prompt.submit" }.getJSONObject("params")
        assertTrue("in A: $submit", submit.string("session_id").endsWith("chat-a"))
        assertEquals("nothing is left waiting in A", emptyList<String>(), vm.chat.value.queued.filter { it.text == "Waiting in A" && it.state == "queued" }.map { it.state })
    }

    // ---- steer-129 part 5 (b): the chat's own socket stays open, bound, while its chat is on screen ----

    /**
     * The open chat sends [first]; [next] is queued while its reply runs; the reply then ends as Hermes ends one. Returns the first send's socket,
     * how many sockets were open when the reply ended, and the native calls from that end to the queued message's submit.
     */
    private fun replyEndsWithOneQueued(vm: BeaconViewModel, fixture: NativeExperienceFixture, chat: String, first: String = "Begin a synthetic turn",
        next: String = "Newer message while it runs"): Triple<Int, Int, List<Pair<Int, String>>> {
        compose.runOnIdle { field(vm, "streamSilenceMs", 500L); vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        val admitted = fixture.canonicalAdmissions.keys.toSet()
        compose.onNodeWithTag("message-input").performTextInput(first)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { first in submittedText(fixture) }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
        val admission = (fixture.canonicalAdmissions.keys - admitted).single()
        val firstSocket = fixture.nativeSocketMethods.last { it.second == "prompt.submit" }.first
        val submission = fixture.requests.last { it.string("method") == "prompt.submit" }.getJSONObject("params").string("submission_id")
        compose.onNodeWithTag("message-input").performTextInput(next)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == next && it.state == "queued" } }
        requireNotNull(fixture.sessions[chat]) { "the fixture holds $chat" }.getJSONArray("messages")
            .put(json("id" to 9001, "role" to "user", "text" to first)).put(json("id" to 9002, "role" to "assistant", "text" to "Synthetic reply"))
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        val sockets = fixture.socketsOpened
        val from = fixture.nativeSocketMethods.size
        // As Hermes' done event does, its persisted_turn names the turn's submission, so the end proves the turn from it with no receipt read.
        runCatching {
            fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "admission_id" to admission, "status" to "completed",
                "persisted_turn" to json("complete" to true, "submission_id" to submission, "user_row_id" to 9001, "user_row_ids" to org.json.JSONArray(listOf(9001)),
                    "final_assistant_row_id" to 9002, "row_ids" to org.json.JSONArray(listOf(9001, 9002)))))
        }
        compose.waitUntil(30_000) { next in submittedText(fixture) }
        return Triple(firstSocket, sockets, upToSubmit(fixture, from))
    }

    private fun assertQueuedSendReusedTheSocket(fixture: NativeExperienceFixture, firstSocket: Int, sockets: Int, calls: List<Pair<Int, String>>) {
        val opened = calls.map { it.first }.distinct().filter { it > sockets }
        reportLine("p5b end-to-post firstSocket=$firstSocket new=$opened resumes=${calls.count { it.second == "session.resume" }} calls=$calls")
        // Other reads at the end (the stream's own proof and reads) keep their own sockets; the send's socket is the first send's, never reconnected.
        assertEquals("the queued message goes on the socket the first send went on, with no reconnect: $calls", firstSocket, calls.last().first)
        assertEquals("that socket resumes nothing between the reply's end and the queued send: $calls", 0, calls.count { it.first == firstSocket && it.second == "session.resume" })
        assertEquals("both sent once, in order", listOf("Begin a synthetic turn", "Newer message while it runs"), submittedText(fixture).takeLast(2))
        assertEquals("the queued one once", 1, submittedText(fixture).count { it == "Newer message while it runs" })
    }

    /** A chat the phone made: its own socket made it and sent its first message; the queued message goes on that socket, with no reconnect or resume. */
    @Test fun aQueuedMessageInAChatThePhoneMadeGoesOnItsOwnSocketWhenTheReplyEnds() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.runOnIdle { vm.newChat() }
        compose.waitUntil(15_000) { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val chat = vm.chat.value.sessionId
        val (firstSocket, sockets, calls) = replyEndsWithOneQueued(vm, fixture, chat)
        assertQueuedSendReusedTheSocket(fixture, firstSocket, sockets, calls)
    }

    /**
     * Root msg_77a94d1c1eeb (1): a chat opened from History while idle sends on its own socket (it binds the chat there), and the message queued
     * behind it goes on that socket too, with no socket or resume of its own; both once, in order.
     */
    @Test fun aChatOpenedFromHistorySendsOnItsOwnSocketAndItsQueuedNextGoesThereTooInOrder() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val before = fixture.socketsOpened
        val from = fixture.nativeSocketMethods.size
        val (firstSocket, sockets, calls) = replyEndsWithOneQueued(vm, fixture, "chat-a")
        val toFirst = fixture.nativeSocketMethods.drop(from).filter { it.first > 0 }.let { all -> all.take(all.indexOfFirst { it.second == "prompt.submit" } + 1) }
        reportLine("p5b history first send sockets-before=$before calls=$toFirst")
        assertTrue("the chat's own socket holds the chat after its first send", requireNotNull(vm.client).nativeChatBound("chat-a"))
        assertTrue("the first send binds the chat with one resume at most: $toFirst", toFirst.count { it.second == "session.resume" } <= 1)
        assertQueuedSendReusedTheSocket(fixture, firstSocket, sockets, calls)
    }

    /** Root msg_77a94d1c1eeb (1): while the chat's own socket views another chat, a send takes a socket of its own and leaves that one alone. */
    @Test fun aSendWhileTheChatsOwnSocketViewsAnotherChatGoesOnASocketOfItsOwn() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        runBlocking { requireNotNull(vm.client).nativeSession("chat-b") }
        val elsewhere = fixture.viewersOf("chat-b").last()
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { "Begin a synthetic turn" in submittedText(fixture) }
        val submit = fixture.nativeSocketMethods.last { it.second == "prompt.submit" }.first
        reportLine("p5b bound-elsewhere main=$elsewhere submit=$submit")
        assertNotEquals("the send does not take the socket that views chat B", elsewhere, submit)
        assertEquals("sent once", 1, submittedText(fixture).count { it == "Begin a synthetic turn" })
        assertEquals("in A", "chat-a", fixture.requests.last { it.string("method") == "prompt.submit" }.getJSONObject("params").string("session_id"))
    }

    /**
     * Hermes asks every socket that views the chat (events.fanout), so the kept socket gets a copy of each question too. The card shows once and
     * takes one answer, and a secret question the screen's reader shows posts no "a question waits" notice; one for a chat nobody reads does.
     */
    @Test fun aQuestionTheKeptSocketAlsoGetsShowsOnceTakesOneAnswerAndPostsNoNotice() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.runOnIdle { field(vm, "streamSilenceMs", 500L) }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { "Begin a synthetic turn" in submittedText(fixture) }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
        val kept = fixture.nativeSocketMethods.last { it.second == "prompt.submit" }.first
        assertTrue("the chat's own socket views the chat while its reply runs", requireNotNull(vm.client).nativeChatBound("chat-a") && kept !in fixture.closedSockets)
        val payload = json("request_id" to "p5-question", "description" to "Synthetic approval", "choices" to org.json.JSONArray().put("once").put("deny"))
        fixture.emitNativeServerRequest("approval", "p5-question", payload)
        fixture.deliverTo(kept, json("jsonrpc" to "2.0", "id" to "p5-question", "method" to "approval", "params" to payload.copy().put("session_id", "chat-a")))
        compose.waitUntil(10_000) { vm.chat.value.approval?.string("approval_id") == "p5-question" }
        CardMoveProbe.answerWhenSettled(compose, "Allow once") { fixture.nativeServerResponses.any { it.string("id") == "p5-question" } }
        runCatching { compose.waitUntil(2_000) { fixture.nativeServerResponses.count { it.string("id") == "p5-question" } > 1 } }
        assertEquals("one answer", 1, fixture.nativeServerResponses.count { it.string("id") == "p5-question" })
        compose.waitUntil(10_000) { vm.chat.value.approval == null }
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        val before = dev.hermes.android.data.NativeGateway.secureAwaiting
        dev.hermes.android.data.NativeGateway.secureAwaiting = { _, method -> notices += method }
        try {
            fixture.deliverTo(kept, json("jsonrpc" to "2.0", "id" to "p5-secret", "method" to "secret", "params" to json("session_id" to "chat-a", "prompt" to "Synthetic secret")))
            Thread.sleep(300)
            assertEquals("no notice for a question the screen's reader shows", emptyList<String>(), notices.toList())
            fixture.deliverTo(kept, json("jsonrpc" to "2.0", "id" to "p5-secret-z", "method" to "secret", "params" to json("session_id" to "chat-z", "prompt" to "Synthetic secret")))
            compose.waitUntil(5_000) { notices.isNotEmpty() }
            assertEquals("a notice for one nobody reads", listOf("secret"), notices.toList())
        } finally { dev.hermes.android.data.NativeGateway.secureAwaiting = before }
    }

    /** Root msg_06a2dcdc77f7 (1): a reopened chat whose turn waits on an approval shows the card (timed here) and takes one answer. */
    @Test fun aReopenedChatWhoseTurnWaitsOnAnApprovalShowsItAndTakesOneAnswer() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.runOnIdle { field(vm, "streamSilenceMs", 500L) }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { "Begin a synthetic turn" in submittedText(fixture) }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        // While A is away, its turn asks first and waits on the answer.
        fixture.canonicalOpenPrompts += json("kind" to "approval", "prompt_id" to "p5-waiting", "execution_generation" to 7, "description" to "Synthetic write",
            "command" to "<synthetic write>", "choices" to org.json.JSONArray(listOf("once", "deny")))
        val at = android.os.SystemClock.elapsedRealtime()
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(20_000) { vm.chat.value.sessionId == "chat-a" && vm.chat.value.approval?.string("approval_id") == "p5-waiting" }
        reportLine("p5b reopen approval appears ms=${android.os.SystemClock.elapsedRealtime() - at}")
        compose.onNodeWithText("Allow once").performScrollTo()
        CardMoveProbe.waitToSettle(compose, "Allow once")
        CardMoveProbe.answerWhenSettled(compose, "Allow once") { fixture.respondedPrompts.any { it.first == "p5-waiting" } }
        assertEquals(listOf("p5-waiting" to "once"), fixture.respondedPrompts.toList())
    }
}
