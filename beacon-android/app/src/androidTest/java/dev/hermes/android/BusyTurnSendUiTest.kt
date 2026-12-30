package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.getOrNull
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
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
     * REVIEW-DELTA7-129 NIT 5: the fixed row ids this class seeds as saved rows, and the low ones the fixture counts up from in every case. A real Hermes never reuses a row id (messages.id is
     * AUTOINCREMENT), so a phone-sent time an earlier run wrote for one of these must not reach this case's rows; the fixture's reset keeps
     * its narrower scope, and this class clears its own ids here.
     */
    private val seededRowIds = (1..60) + listOf(900, 2000, 2001, 9001, 9002, 9102, 970001, 970002, 970011, 970012, 990001)

    private fun withFixture(canonical: Boolean = false, catalogUnavailable: Boolean = false, seed: (NativeExperienceFixture) -> Unit = {},
        savedSignIn: Boolean = false, withHistory: Boolean = false, beaconPage: Boolean = false, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture().apply { canonicalAuthority = canonical; commandCatalogFailure = catalogUnavailable; seed(this) }
        fixture.clearMessageTimes(seededRowIds)
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val cacheScopes = listOf(scope, fixture.scope.session("chat-b"), fixture.scope.session("chat-c"))
        // live-turn: the turn a chat last painted, which a warm switch reads beside its session; a leftover one made a later reopen follow that turn
        // and skip the receipt proof (the full class failed aSettle, theWaitingRowKeepsItsRunningLine and aReopenedChatSendsItsQueueOnTheSocketItLookedOn).
        val cacheKinds = listOf("pending", "draft", "session", LEARNING_NOTES_KIND, "running-turn", "live-turn", "live:runtime-chat-a", "live:chat-a",
            "live:runtime-chat-b", "live:chat-b", "live:runtime-chat-c", "live:chat-c", STOP_MARKER)
        // The account's outbox list too (CHATQA-121 follow-up 5: a lost answer lists its chat), so no test leaves it to the next.
        val cacheEntries = cacheScopes.flatMap { savedScope -> cacheKinds.map { savedScope to it } } +
            // And the assistant's own chat: another class can leave chat-b there, and opening it then goes to the Beacon tab, where nothing of chat-a is sent.
            listOf(OFFLINE_OUTBOX_KIND, QUEUED_OUTBOX_KIND, "beacon-session").map { fixture.scope to it }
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
                    NativeLocalization(if (arabic) "ar" else "en") { BeaconTheme { rendered.value?.let { current ->
                        if (showSettings.value) MoreScreen(current)
                        else if (withHistory && current.ui.collectAsState().value.showSessions) dev.hermes.android.ui.SessionList(current)
                        else ChatScreen(current, beacon = beaconPage && current.ui.collectAsState().value.tab == "Beacon")
                    } } }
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

    private fun openWatchedChat(vm: BeaconViewModel, id: String = "chat-a", fastWatch: Boolean = true) {
        compose.runOnIdle { if (fastWatch) field(vm, "streamWatchMs", 150L); vm.selectSession(id) }
        val watcher = BeaconViewModel::class.java.getDeclaredField("sessionWatch").apply { isAccessible = true }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == id && vm.chat.value.projectionReady && (watcher.get(vm) as? Job)?.isActive == true }
    }

    private fun openDesktopPausedChat(vm: BeaconViewModel, fixture: NativeExperienceFixture, ownRow: Boolean, held: String = "",
        waiting: List<QueuedMessage> = emptyList()): Pair<QueuedMessage, String> {
        val row = QueuedMessage(if (ownRow) "An accepted phone message" else "A waiting phone message", state = "queued", held = held)
        val admission = fixture.holdDesktopQueue("chat-a", if (ownRow) row.text else "A waiting desktop message", if (ownRow) row.submissionId else "desktop-input")
        val saved = if (ownRow) row.copy(state = "accepted", admissionId = admission, admissionStatus = "queued") else row
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(saved) + waiting) } }
        compose.runOnIdle { field(vm, "streamWatchMs", 150L) }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("history-row:chat-a")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-row:chat-a").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.id == saved.id } && fixture.resumedSessionIds().contains("chat-a") }
        return saved to admission
    }

    @Test fun resumeOnThePhoneStartsTheAdmissionDesktopHeld() = withFixture(canonical = true, withHistory = true) { vm, fixture ->
        val (_, admission) = openDesktopPausedChat(vm, fixture, ownRow = true)
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("queue-resume")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("queue-header", useUnmergedTree = true).assertContentDescriptionEquals("Paused")
        assertEquals("queued", fixture.canonicalAdmissions.getValue(admission).string("status"))
        compose.onNodeWithTag("queue-resume").performClick()
        compose.waitUntil(15_000) { fixture.canonicalAdmissions.getValue(admission).string("status") == "started" }
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("queue-resume")).fetchSemanticsNodes().isEmpty() }
        assertEquals("chat-a", fixture.requests.single { it.string("method") == "prompt.resume_queue" }.getJSONObject("params").string("session_id"))
        assertEquals(0, submits(fixture))
    }

    @Test fun resumeOnThePhoneAlsoSendsWhatTheSameStopHeld() = withFixture(canonical = true, withHistory = true) { vm, fixture ->
        val (row, admission) = openDesktopPausedChat(vm, fixture, ownRow = false, held = TURN_STOPPED)
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("queue-resume")).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, submits(fixture))
        compose.onNodeWithTag("queue-resume").performClick()
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        fixture.endOwnTurn("chat-a", "A waiting desktop message", "The held message finished", admission)
        compose.waitUntil(15_000) { submits(fixture) == 1 }
        assertEquals(listOf(row.text), submittedText(fixture))
    }

    @Test fun theAnswerAfterAStopOnTheComputerStandsOnceUnderItsOwnQuestion() = stopThenOutside()
    @Test fun theOutsideAnswerStillHasItsOwnPlaceAfterLeavingTheChat() = stopThenOutside(away = true)
    @Test fun aColdChatNeverRevivesTheStoppedSubmissionFromAnOldCopy() = stopThenOutside(cold = true)
    @Test fun equalShortWordsFromTwoTurnsKeepTheStoppedReplyAndItsCard() = stopThenOutside(sameWords = true)

    private fun stopThenOutside(away: Boolean = false, cold: Boolean = false, sameWords: Boolean = false) =
        withFixture(canonical = true, withHistory = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
            val scope = fixture.scope.session("chat-a")
            val question = "Then say only pear"
            val answer = "Only pear"
            openWatchedChat(vm, fastWatch = false)
            val stopped = startCanonicalTurn(vm, fixture)
            val generation = fixture.executingGeneration
            val submission = submitParams(fixture).single().string("submission_id")
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.submissionId == submission && it.rowId.isNotBlank() } }
            val oldRow = fixture.userRowsIn(scope.session, "Begin a synthetic turn").single().first
            val reads = methodCount(fixture, "prompt.receipt")
            if (sameWords) {
                fixture.emitNativeEvent("message.delta", json("text" to answer))
                fixture.emitNativeEvent("tool.start", json("tool_id" to "unsaved-card", "name" to "terminal"))
                compose.waitUntil(15_000) { vm.chat.value.liveTools.any { it.string("tool_id") == "unsaved-card" } }
            }
            fixture.saveRow(scope.session, json("role" to "assistant", "text" to "", "display_kind" to "hidden", "finish_reason" to "interrupted"))
            if (away) { compose.runOnIdle { vm.selectSession("chat-b") }; runBlocking { vm.awaitSelection() } }
            fixture.interruptCanonicalTurn(scope.session, stopped)
            // The new desktop turn starts before any receipt watch can report the stopped admission.
            val next = fixture.holdDesktopQueue(scope.session, question, "desktop-input")
            fixture.startCanonicalTurn(next)
            fixture.holdUnseenTurn(scope.session)
            assertTrue(fixture.executingGeneration > generation)
            compose.waitUntil(15_000) { savedDraftOf(fixture, scope.session)?.queued?.any { it.submissionId == submission && it.state == "settled" && it.outcome == "interrupted" } == true }
            if (!away) assertEquals(reads, methodCount(fixture, "prompt.receipt"))
            if (away) { compose.runOnIdle { vm.selectSession(scope.session) }; runBlocking { vm.awaitSelection() } }
            compose.waitUntil(15_000) { vm.chat.value.messages.any { it.text == question } }
            compose.waitUntil(15_000) { vm.chat.value.streamId == scope.session && fixture.liveFollowersOf(scope.session).isNotEmpty() }
            fixture.emitNativeEvent("message.delta", json("text" to answer))
            compose.waitUntil(15_000) { vm.chat.value.liveText == answer }
            if (sameWords) fixture.endOwnTurn(scope.session, question, answer, next)
            else {
                fixture.emitNativeEvent("message.complete", json("admission_id" to next, "status" to "completed", "text" to answer))
                fixture.setCanonicalAdmission(next, "terminal", "completed")
            }
            compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.liveText.isBlank() }
            val kept = vm.chat.value.raw.rows("_unconfirmed_replies").filter { it.string("text") == answer }
            assertEquals("the stopped and outside answers each have their own place", 1, kept.size)
            if (sameWords) {
                assertEquals(oldRow, kept.single().string("_history_user_row_id"))
                assertEquals("unsaved-card", kept.single().rows("live_tools").single().string("tool_id"))
                assertEquals(1, vm.chat.value.messages.count { it.role == "assistant" && it.text == answer })
            } else {
                assertNotEquals(oldRow, kept.single().string("_history_user_row_id"))
                assertEquals("", kept.single().string("submission_id"))
            }
            if (cold) {
                compose.waitUntil(15_000) { runBlocking {
                    app.cache.read(scope, "session")?.let { JSONObject(it).string("_display_submission_id").isBlank() } == true &&
                        app.cache.read(scope, "live-turn") == null
                } }
                restarted(vm, fixture, scope.session, offline = true) { restored ->
                    assertEquals("", restored.chat.value.raw.string("_display_submission_id"))
                    assertNull(restored.chat.value.acknowledgedPrompt)
                }
            }
        }

    @Test fun aJoinedPhoneSendReleasesItsNameBeforeTheNextDesktopAnswer() =
        withFixture(canonical = true, seed = { it.listsHeldMessages = true }) { vm, fixture ->
            fixture.queueNextCanonicalSubmission.set(true)
            fixture.holdPromptAcknowledgement = true
            compose.onNodeWithTag("message-input").performTextInput("Phone member of batch")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { fixture.canonicalAdmissions.size == 1 && fixture.hasHeldAcknowledgement() }
            val member = fixture.canonicalAdmissions.keys.single()
            val head = fixture.holdDesktopQueue("chat-a", "Desktop head of batch", "batch-head")
            fixture.claimJoinedTurn(head, member)
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { vm.chat.value.raw.opt("_display_turn_generation") is Number }
            assertEquals(member, vm.chat.value.raw.string("_display_admission_id"))
            fixture.endOwnTurn("chat-a", "Desktop head of batch", "Joined answer", head)
            // The end's read paints the answer a moment before the end itself lets go of the name.
            compose.waitUntil(15_000) { vm.chat.value.messages.any { it.text == "Joined answer" } && vm.chat.value.raw.string("_display_submission_id").isBlank() }
            nextDesktopAnswer(vm, fixture)
        }

    @Test fun aPhoneEndMissedWithoutKeepConnectedReleasesItsNameOnReturn() =
        withFixture(canonical = true, savedSignIn = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
            val admission = startCanonicalTurn(vm, fixture)
            compose.waitUntil(15_000) { vm.chat.value.raw.opt("_display_turn_generation") is Number }
            compose.runOnIdle { vm.foreground(false) }
            compose.waitUntil(15_000) { fixture.liveFollowersOf("chat-a").isEmpty() }
            fixture.endOwnTurn("chat-a", "Begin a synthetic turn", "Answered while away", admission)
            compose.runOnIdle { vm.foreground(true) }
            compose.waitUntil(20_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "Answered while away" } }
            // The return's read paints the answer a moment before the end itself lets go of the name.
            compose.waitUntil(5_000) { vm.chat.value.raw.string("_display_submission_id").isBlank() }
            nextDesktopAnswer(vm, fixture)
        }

    @Test fun aDesktopQuestionInTheEndReadStreamsBeforeOldPromptReads() = nextQuestionAtEnd(true)
    @Test fun anOrdinarySavedEndDoesNotLookForAnotherReply() = nextQuestionAtEnd(false)
    @Test fun unchangedHistoryRetriesAMissedDesktopSuccessor() = nextQuestionAtEnd(true, missFirst = true)

    private fun nextQuestionAtEnd(nextQuestion: Boolean, missFirst: Boolean = false) = withFixture(canonical = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
        compose.runOnIdle { field(vm, "streamWatchMs", if (missFirst) 500L else 600_000L) }
        openWatchedChat(vm, fastWatch = false)
        val first = startCanonicalTurn(vm, fixture)
        val collectors = fixture.liveCollectorSubscriptions.get()
        val inventory = fixture.historyInventoryReads.get()
        val question = "Desktop asks while History is being read"
        fixture.holdMessagesOf = "chat-a"
        fixture.holdSnapshotReads = true
        try {
            fixture.endOwnTurn("chat-a", "Begin a synthetic turn", "First saved answer", first)
            compose.waitUntil(15_000) { fixture.messagesHeld.count == 0L }
            if (nextQuestion) {
                val next = fixture.holdDesktopQueue("chat-a", question, "late-desktop")
                fixture.startCanonicalTurn(next)
                fixture.holdUnseenTurn("chat-a")
                if (missFirst) {
                    fixture.legacyInventory = JSONArray()
                    fixture.holdActiveListAcknowledgement = true
                }
            }
            fixture.releaseMessages.countDown()
            compose.waitUntil(10_000) { fixture.hasHeldAcknowledgement() }
            if (missFirst) {
                compose.waitUntil(10_000) { fixture.historyInventoryReads.get() > inventory && fixture.hasHeldAcknowledgement() }
                assertEquals(collectors, fixture.liveCollectorSubscriptions.get())
                fixture.releaseCreateAcknowledgement()
                fixture.legacyInventory = null
            }
            if (nextQuestion) {
                compose.waitUntil(15_000) { vm.chat.value.messages.any { it.text == question } && fixture.liveCollectorSubscriptions.get() > collectors }
                fixture.emitNativeEvent("message.delta", json("text" to "Live words of the next answer"))
                compose.waitUntil(7_000) { vm.chat.value.liveText == "Live words of the next answer" }
                assertEquals(collectors + 1, fixture.liveCollectorSubscriptions.get())
                if (missFirst) assertTrue(fixture.historyInventoryReads.get() >= inventory + 2)
                else assertEquals(inventory + 1, fixture.historyInventoryReads.get())
            } else {
                compose.waitUntil(15_000) { vm.chat.value.messages.any { it.text == "First saved answer" } && vm.chat.value.streamId.isBlank() }
                fixture.releaseCreateAcknowledgement()
                compose.waitUntil(10_000) { fixture.liveFollowersOf("chat-a").isEmpty() }
                assertEquals(inventory, fixture.historyInventoryReads.get())
            }
        } finally { fixture.releaseMessages.countDown(); fixture.releaseCreateAcknowledgement() }
    }

    /** Finding 46: a turn the computer began while Hermes was out of reach is followed with the read of the return; the chat's watch sees no change after it. */
    @Test(timeout = 120_000) fun aTurnBegunElsewhereIsFollowedAsSoonAsHermesAnswersAgain() = withFixture(canonical = true) { vm, fixture ->
        compose.runOnIdle { field(vm, "streamWatchMs", 60_000L) }
        openWatchedChat(vm, fastWatch = false)
        val collectors = fixture.liveCollectorSubscriptions.get()
        val question = "Desktop asks while the phone is offline"
        fixture.persistCanonicalUserRows = true
        fixture.startCanonicalTurn(fixture.holdDesktopQueue("chat-a", question, "offline-desktop"))
        fixture.holdUnseenTurn("chat-a")
        hermesAnswersAgain(vm, fixture)
        compose.waitUntil(15_000) { vm.chat.value.messages.any { it.text == question } }
        compose.waitUntil(10_000) { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > collectors }
        fixture.emitNativeEvent("message.delta", json("text" to "Live words of the answer"))
        compose.waitUntil(7_000) { vm.chat.value.liveText == "Live words of the answer" }
    }

    private fun nextDesktopAnswer(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val question = "A later desktop question"
        val reply = "Only its own answer"
        val next = fixture.holdDesktopQueue("chat-a", question, "next-desktop")
        fixture.persistCanonicalUserRows = true
        fixture.startCanonicalTurn(next)
        fixture.holdUnseenTurn("chat-a")
        compose.runOnIdle { assertTrue(vm.attachStreamForTest(fixture.client.detached(), fixture.scope.session("chat-a"), "chat-a", 60_000L)) }
        compose.waitUntil(15_000) { fixture.liveFollowersOf("chat-a").isNotEmpty() }
        fixture.endOwnTurn("chat-a", question, reply, next)
        compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == reply } }
        val shown = vm.chat.value
        assertEquals(reply, shown.messages.dropWhile { it.text != question }.drop(1).first().text)
        assertEquals(1, shown.messages.count { it.text == reply } + shown.raw.rows(UNCONFIRMED_REPLIES).count { it.string("text") == reply })
    }

    @Test fun anUnreadOutsideQuestionDoesNotMoveItsAnswerUnderTheNextQuestion() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val outside = fixture.holdDesktopQueue(scope.session, "Unread question", "unread-desktop")
        fixture.startCanonicalTurn(outside)
        fixture.holdUnseenTurn(scope.session)
        compose.runOnIdle { assertTrue(vm.attachStreamForTest(fixture.client.detached(), scope, scope.session, 60_000L)) }
        compose.waitUntil(15_000) { fixture.liveFollowersOf(scope.session).isNotEmpty() }
        val orphan = "Answer whose question was not read"
        val end = fixture.retainNativeEvent(scope.session, "message.complete", json("admission_id" to outside, "status" to "completed", "outcome" to "completed", "text" to orphan))
        fixture.setCanonicalAdmission(outside, "terminal", "completed")
        fixture.liveFollowersOf(scope.session).forEach { fixture.deliverTo(it, json("method" to "event", "params" to end)) }
        compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.raw.rows(UNCONFIRMED_REPLIES).any { it.string("text") == orphan } }
        fixture.saveRow(scope.session, json("role" to "user", "text" to "Unrelated question", "timestamp" to System.currentTimeMillis() + 60_000L))
        fixture.saveRow(scope.session, json("role" to "assistant", "text" to "Unrelated answer", "timestamp" to System.currentTimeMillis() + 61_000L))
        compose.runOnIdle { vm.selectSession(scope.session) }
        compose.waitUntil(15_000) { vm.chat.value.messages.any { it.text == "Unrelated answer" } }
        val state = vm.chat.value
        val kept = state.raw.rows(UNCONFIRMED_REPLIES).single { it.string("text") == orphan }
        val placed = dev.hermes.android.ui.placeKeptReplies(state.messages, listOf(Message.from(kept, 0, scope.session) to keptTurnPrompt(kept, state.raw.rows("messages"))))
        assertTrue(placed.indexOfFirst { it.text == orphan } in 0 until placed.indexOfFirst { it.text == "Unrelated question" })
        assertEquals("the kept answer bears the admission from the event envelope", outside, kept.string("admission_id"))
    }

    private suspend fun writeCopy(vm: BeaconViewModel, fixture: NativeExperienceFixture, target: dev.hermes.android.data.ChatCopyTarget) {
        val writer = BeaconViewModel::class.java.getDeclaredMethod("writeChatCopy", dev.hermes.android.core.Scope::class.java,
            dev.hermes.android.data.ChatCopyTarget::class.java, kotlin.coroutines.Continuation::class.java).apply { isAccessible = true }
        kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn<Unit> { cont -> writer.invoke(vm, fixture.scope, target, cont) }
    }

    @Test fun aSchedulesFirstPostIsSavedUnlessItsChatIsAPrivateOneOfAnotherPhone() = withFixture(canonical = true) { vm, fixture ->
        // New ids each time: a copy an earlier run left on the phone proves nothing.
        val run = System.nanoTime()
        val mine = "chat-mine-$run"; val theirs = "chat-theirs-$run"; val unknown = "chat-unknown-$run"
        for (id in listOf(mine, theirs, unknown)) {
            fixture.addListedChat(id, id, 1.0)
            fixture.sessions.getValue(id).getJSONArray("messages").put(json("row_id" to 990010, "role" to "user", "content" to "Tide post of $id"))
        }
        fixture.pluginPrivateChats += theirs
        fun written(id: String) = runBlocking { app.cache.updatedAt(fixture.scope.session(id), "session") }
        fun saved(id: String) = runBlocking { app.cache.read(fixture.scope.session(id), "session") }
        fun post(id: String) = runBlocking(kotlinx.coroutines.Dispatchers.Main) {
            writeCopy(vm, fixture, dev.hermes.android.data.ChatCopyTarget(fixture.scope.profile, id, first = true))
        }
        val none = written("chat-never-$run")
        post(mine)
        assertTrue("an ordinary chat's first post is saved", saved(mine)?.contains("Tide post of $mine") == true)
        post(theirs)
        assertEquals("nothing of the other phone's private chat is saved", none, written(theirs))
        fixture.pluginMarksBusy = true
        post(unknown)
        assertEquals("nothing is saved while Hermes cannot say whether the chat is private", none, written(unknown))
    }

    @Test fun anOlderBackgroundCopyCannotPaintOverTheOpenHistory() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val prior = fixture.snapshot(scope.session)
        runBlocking { app.cache.writeSession(scope, prior.toString()) }
        fixture.sessions.getValue(scope.session).getJSONArray("messages").put(json("row_id" to 990001, "role" to "assistant", "content" to "Older background answer"))
        val latest = prior.copy().apply { getJSONArray("messages").put(json("row_id" to 990002, "role" to "assistant", "content" to "Newer open answer")) }
        fixture.holdMessagesOf = scope.session
        val started = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            writeCopy(vm, fixture, dev.hermes.android.data.ChatCopyTarget(scope.profile, scope.session))
        }
        try {
            assertTrue("the old background read is waiting", fixture.messagesHeld.await(8, java.util.concurrent.TimeUnit.SECONDS))
            runBlocking(kotlinx.coroutines.Dispatchers.Main) { vm.renderSessionForTest(latest, scope) }
        } finally { fixture.releaseMessages.countDown(); fixture.holdMessagesOf = null }
        runBlocking { kotlinx.coroutines.withTimeout(10_000) { started.join() } }
        assertTrue("the background write was accepted", runBlocking { app.cache.read(scope, "session") }?.contains("Older background answer") == true)
        assertEquals("Newer open answer", vm.chat.value.messages.last().text)
    }

    @Test fun theWinningAwayHistoryKeepsTheTailBeforeDroppingItsCheckpoint() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val admission = startCanonicalTurn(vm, fixture)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.emitNativeEvent("message.delta", json("text" to "Tail only on the phone"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Tail only on the phone" && vm.chat.value.raw.has("_display_turn_generation") }
        val held = vm.chat.value.raw.copy()
        assertTrue("the winning copy names the ending send", held.string("_display_submission_id").isNotBlank())
        val next = "A newer saved row"
        held.getJSONArray("messages").put(json("row_id" to 990001, "role" to "user", "content" to next))
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        fixture.holdHistoryFor = scope.session
        val end = fixture.retainNativeEvent(scope.session, "message.complete", json("status" to "complete", "text" to "Tail only on the phone"))
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        fixture.liveFollowersOf(scope.session).forEach { fixture.deliverTo(it, json("method" to "event", "params" to end)) }
        try {
            assertTrue("the away end is waiting for History", fixture.historyReadHeld.await(8, java.util.concurrent.TimeUnit.SECONDS))
            runBlocking { app.cache.writeSession(scope, held.toString()) }
        } finally { fixture.releaseHeldHistory.countDown() }
        fun saved() = runBlocking { app.cache.read(scope, "session") }?.let(::JSONObject) ?: JSONObject()
        compose.waitUntil(15_000) { saved().string("_display_submission_id").isBlank() }
        assertEquals(next, saved().rows("messages").last().string("content"))
        assertEquals("Tail only on the phone", saved().rows(UNCONFIRMED_REPLIES).single().string("text"))
    }

    @Test fun aColdChatReadsTheFinishedCopyInPlaceOfThePreEndCheckpoint() =
        withFixture(canonical = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
            val scope = fixture.scope.session("chat-a")
            val admission = startCanonicalTurn(vm, fixture)
            compose.waitUntil(15_000) { vm.chat.value.raw.opt("_display_turn_generation") is Number }
            val old = vm.chat.value.raw
            val submission = old.string("_display_submission_id")
            runBlocking {
                app.cache.writeSession(scope, old.toString())
                app.cache.write(scope, "live-turn", json("stream_id" to scope.session, "submission_id" to submission).toString())
            }
            fixture.endOwnTurn(scope.session, "Begin a synthetic turn", "Saved before the cold open", admission)
            compose.waitUntil(15_000) {
                runBlocking { app.cache.read(scope, "session")?.contains("Saved before the cold open") == true }
            }
            val saved = runBlocking { JSONObject(requireNotNull(app.cache.read(scope, "session"))) }
            assertEquals("the persisted end itself has no display ID", "", saved.string("_display_submission_id"))
            assertNull(runBlocking { app.cache.read(scope, "live:${scope.session}") })
            restarted(vm, fixture, scope.session, offline = true) { restored ->
                assertEquals("", restored.chat.value.raw.string("_display_submission_id"))
                assertNull(restored.chat.value.acknowledgedPrompt)
            }
        }

    /** Live, 28 Dec: after a Stop a new message joined the box behind the held one and stayed there. */
    @Test fun aNewMessageAfterAStopGoesAtOnceAndTheHeldOneWaits() = withFixture(canonical = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
        val admission = queueBehindATurnInA(vm, fixture, "Wait for my Send")
        compose.runOnIdle { vm.cancel() }
        compose.waitUntil(15_000) { methodCount(fixture, "session.interrupt") == 1 }
        fixture.interruptCanonicalTurn("chat-a", admission)
        fun held() = vm.chat.value.queued.single { it.text == "Wait for my Send" }.held
        compose.waitUntil(15_000) { !vm.chat.value.replyRunning() && held() == TURN_STOPPED }
        compose.onNodeWithTag("message-input").performTextInput("Say only green")
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Send").performClick()
        compose.waitUntil(15_000) { submittedText(fixture).last() == "Say only green" && vm.chat.value.streamId == "chat-a" && fixture.executingAdmission != null }
        enqueueThroughComposer("Then say blue")
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Then say blue" } }
        fixture.endOwnTurn("chat-a", "Say only green", "Green")
        compose.waitUntil(15_000) { submittedText(fixture).last() == "Then say blue" }
        assertEquals("the held one never goes by itself", listOf("Begin a synthetic turn", "Say only green", "Then say blue"), submittedText(fixture))
        assertEquals(TURN_STOPPED, held())
    }

    /** Live, 28 Dec: Send right after the Stop tried to steer the reply that was ending, and "Couldn't send it now" stayed there after the words had gone. */
    @Test fun sendRightAfterHisStopSteersNothingAndGoesOnceTheReplyHasEnded() = withFixture(canonical = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
        compose.runOnIdle { vm.setBusySendAction("steer") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "steer" && vm.preferences.value.busySendLoaded }
        val admission = startCanonicalTurn(vm, fixture, "Begin a synthetic turn")
        compose.onNodeWithTag("message-stop").performClick()
        compose.onNodeWithTag("message-input").performTextInput("Say only kite")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Say only kite" && it.kind == "queue" && it.state == "queued" } }
        fixture.interruptCanonicalTurn("chat-a", admission)
        compose.waitUntil(15_000) { submittedText(fixture).last() == "Say only kite" }
        assertEquals("nothing steers a reply he stopped", 0, methodCount(fixture, "session.steer"))
        assertEquals("nothing is said about it", "", vm.ui.value.notice)
    }

    /** Live, 28 Dec: words queued right after the Stop, before the reply had ended, were held with the ones he had stopped. */
    @Test fun whatHeQueuesAfterHisStopGoesOnceTheReplyHasEnded() = withFixture(canonical = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
        val admission = queueBehindATurnInA(vm, fixture, "Wait for my Send")
        compose.runOnIdle { vm.cancel() }
        compose.waitUntil(15_000) { methodCount(fixture, "session.interrupt") == 1 }
        enqueueThroughComposer("Say only pink")
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Say only pink" } }
        fixture.interruptCanonicalTurn("chat-a", admission)
        compose.waitUntil(15_000) { submittedText(fixture).last() == "Say only pink" }
        assertEquals("the stopped one waits", listOf("Begin a synthetic turn", "Say only pink"), submittedText(fixture))
        assertEquals(TURN_STOPPED, vm.chat.value.queued.single { it.text == "Wait for my Send" }.held)
    }

    @Test fun aWaitingRowsSendReleasesItsUsageHoldAfterResumingAnAcceptedMessage() = withFixture(canonical = true, withHistory = true) { vm, fixture ->
        val waiting = QueuedMessage("Send the usage-held words", held = "Usage limit", createdAt = System.currentTimeMillis() + 1_000L)
        val (accepted, admission) = openDesktopPausedChat(vm, fixture, ownRow = true, waiting = listOf(waiting))
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("queue-send:${waiting.id}")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("queue-send:${waiting.id}").performClick()
        compose.waitUntil(15_000) { fixture.executingAdmission == admission && vm.chat.value.streamId == "chat-a" }
        assertEquals("", vm.chat.value.queued.single { it.id == waiting.id }.held)
        fixture.endOwnTurn("chat-a", accepted.text, "First reply", admission)
        compose.waitUntil(15_000) { submits(fixture) == 1 }
        assertEquals(waiting.submissionId, submitParams(fixture).single().string("submission_id"))
    }

    /** Live on a slow line, 27 Dec: the reply was over before the look after the send; "Thinking" went and the answer came 16 s later. */
    @Test fun aReplyOverBeforeTheFirstLookStandsWhenTheWaitEnds() = withFixture(canonical = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
        openWatchedChat(vm, fastWatch = false)
        fixture.holdPromptAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput("One word about rime")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
        val admission = fixture.canonicalAdmissions.keys.single()
        fixture.startCanonicalTurn(admission)
        fixture.endOwnTurn("chat-a", "One word about rime", "Frost", admission)
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { vm.chat.value.let { it.uncertain.isBlank() && it.streamId.isBlank() && it.status.isBlank() } }
        compose.waitForIdle()
        compose.onNode(inTranscript("Frost")).assertIsDisplayed()
    }

    @Test fun anIdleAcceptedReplyAndTheNextSendDoNotWaitForItsReceipt() = withFixture(canonical = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
        openWatchedChat(vm, fastWatch = false)
        fixture.holdPromptAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput("Report the tide")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
        val admission = fixture.canonicalAdmissions.keys.single()
        compose.onNodeWithTag("message-input").performTextInput("Report the wind")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Report the wind" && it.state == "queued" } }
        val gate = java.util.concurrent.CountDownLatch(1)
        fixture.receiptGateFor = admission
        fixture.receiptGate = gate
        try {
            fixture.startCanonicalTurn(admission)
            fixture.endOwnTurn("chat-a", "Report the tide", "The tide is low.", admission)
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) {
                fixture.receiptsHeld.get() > 0 || submitParams(fixture).any { it.string("text") == "Report the wind" }
            }
            assertEquals("the accepted, saved turn needs no receipt before paint or dispatch", 0, fixture.receiptsHeld.get())
            compose.onNode(inTranscript("The tide is low.")).assertIsDisplayed()
            assertEquals(listOf("Report the tide", "Report the wind"), submitParams(fixture).map { it.string("text") })
        } finally { fixture.receiptGate = null; fixture.receiptGateFor = null; gate.countDown() }
    }

    @Test fun replayOfAnOlderEndDoesNotEndTheRunningPhoneTurn() = withFixture(canonical = true, seed = { it.persistCanonicalUserRows = true }) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val earlier = fixture.holdDesktopQueue(scope.session, "Older question", "desktop-before")
        fixture.startCanonicalTurn(earlier)
        fixture.retainNativeEvent(scope.session, "message.delta", json("text" to "Older answer"))
        fixture.retainNativeEvent(scope.session, "message.complete", json("status" to "completed", "admission_id" to earlier, "text" to "Older answer"))
        fixture.setCanonicalAdmission(earlier, "terminal", "completed")
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submits(fixture) == 1 && vm.chat.value.streamId == scope.session && fixture.liveFollowersOf(scope.session).isNotEmpty() }
        val current = requireNotNull(fixture.executingAdmission)
        val submission = submitParams(fixture).single().string("submission_id")
        val subscriptions = fixture.liveCollectorSubscriptions.get()
        val follower = fixture.client.detached()
        @Suppress("UNCHECKED_CAST") val live = BeaconViewModel::class.java.getDeclaredField("liveFrames").apply { isAccessible = true }.get(vm) as MutableMap<String, JSONObject>
        compose.runOnIdle {
            live["${scope.key}:${scope.session}"] = json("cursor" to "${scope.session}:synthetic:0", "submission_id" to submission)
            assertTrue(vm.attachStreamForTest(follower, scope, scope.session, 60_000L, current))
        }
        compose.waitUntil(15_000) { fixture.liveCollectorSubscriptions.get() > subscriptions }
        fixture.emitNativeEvent("message.delta", json("text" to "Current answer"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Current answer" }
        assertEquals(submission, vm.chat.value.raw.string("_display_submission_id"))
        assertEquals(scope.session, vm.chat.value.streamId)
        fixture.endOwnTurn(scope.session, "Begin a synthetic turn", "Current answer", current)
        compose.waitUntil(15_000) { vm.chat.value.messages.any { it.role == "assistant" && it.text == "Current answer" } }
    }

    @Test fun twoSendsDuringTheQueueLookGoOnOnceItFindsThePause() = withFixture(canonical = true, withHistory = true) { vm, fixture ->
        fixture.saveRowsAfterTheChat()
        fixture.holdNextResumeOf = "chat-a"
        val (row, admission) = openDesktopPausedChat(vm, fixture, ownRow = false)
        compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
        val looks = fixture.resumedSessionIds().size
        compose.onNodeWithTag("message-input").performTextInput("Sent during the look")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.size == 2 }
        compose.onNodeWithTag("message-input").performTextInput("Sent right after it")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.size == 3 }
        compose.waitForIdle()
        assertEquals(looks, fixture.resumedSessionIds().size)
        fixture.holdNextResumeOf = "chat-a"
        fixture.releaseCreateAcknowledgement()
        compose.waitUntil(15_000) { fixture.resumedSessionIds().size > looks && fixture.hasHeldAcknowledgement() }
        compose.waitForIdle()
        assertEquals("only one replacement look", looks + 1, fixture.resumedSessionIds().size)
        val expected = vm.chat.value.queued.map { it.text to it.submissionId }
        assertEquals(listOf(row.text, "Sent during the look", "Sent right after it"), expected.map { it.first })
        fixture.releaseCreateAcknowledgement()
        compose.waitUntil(15_000) { fixture.executingAdmission == admission && vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        compose.waitUntil(15_000) { submits(fixture) == 1 }
        fixture.endOwnTurn("chat-a", "A waiting desktop message", "The held message finished", admission)
        // Hermes itself starts the message it already holds.
        fixture.startCanonicalTurn(fixture.canonicalAdmissions.values.single { it.string("status") == "queued" }.string("admission_id"))
        for ((index, send) in expected.withIndex()) {
            compose.waitUntil(15_000) { submits(fixture) > index && vm.chat.value.raw.string("_display_submission_id") == send.second &&
                vm.chat.value.streamId == "chat-a" && fixture.executingAdmission != null }
            fixture.endOwnTurn("chat-a", send.first, "Delivered reply $index")
            compose.waitUntil(15_000) { vm.chat.value.messages.any { it.role == "assistant" && it.text == "Delivered reply $index" } }
        }
        assertEquals(expected, submitParams(fixture).map { it.string("text") to it.string("submission_id") })
        assertEquals(3, expected.map { it.second }.distinct().size)
        assertEquals("his first message lifts the pause itself", 0, fixture.requests.count { it.string("method") == "prompt.resume_queue" })
    }

    @Test fun composerSendResumesTheAcceptedAdmissionBeforeSendingNewWords() = withFixture(canonical = true, withHistory = true) { vm, fixture ->
        val (row, admission) = openDesktopPausedChat(vm, fixture, ownRow = true)
        // The test taps Send even on a build that never draws Paused, so a dead Send fails here too.
        compose.onNodeWithTag("message-input").performTextInput("Send after the held message")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.canonicalAdmissions.getValue(admission).string("status") == "started" }
        compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        fixture.endOwnTurn("chat-a", row.text, "The held message finished", admission)
        compose.waitUntil(15_000) { submits(fixture) == 1 }
        val controls = fixture.requests.filter { it.string("method") in setOf("prompt.resume_queue", "prompt.submit") }
        assertEquals(listOf("prompt.resume_queue", "prompt.submit"), controls.map { it.string("method") })
        assertEquals("Send after the held message", controls.last().getJSONObject("params").string("text"))
    }

    @Test fun aPhoneOnlyWaitingRowStaysPutUntilItsSendIsTapped() = withFixture(canonical = true, withHistory = true) { vm, fixture ->
        val (row, admission) = openDesktopPausedChat(vm, fixture, ownRow = false)
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("queue-resume")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("queue-header", useUnmergedTree = true).assertContentDescriptionEquals("Paused, 1")
        assertEquals(0, submits(fixture))
        assertEquals("queued", fixture.canonicalAdmissions.getValue(admission).string("status"))
        compose.onNodeWithTag("queue-send:${row.id}").performClick()
        compose.waitUntil(15_000) { fixture.canonicalAdmissions.getValue(admission).string("status") == "started" && submits(fixture) == 1 }
        assertEquals(row.text, fixture.requests.single { it.string("method") == "prompt.submit" }.getJSONObject("params").string("text"))
        assertTrue(fixture.requests.none { it.string("method") == "prompt.resume_queue" })
    }

    /** Enough rows that the transcript is a scrolled list, not one screen. */
    private fun seedLongChat(fixture: NativeExperienceFixture, pairs: Int = 18) {
        val rows = fixture.sessions.getValue("chat-a").getJSONArray("messages")
        repeat(pairs) { i ->
            rows.put(json("role" to "user", "text" to "Seed question $i", "row_id" to 2_000L + i * 2))
            rows.put(json("role" to "assistant", "text" to "Seed answer $i.\n\nA short paragraph with enough height to make the transcript scroll.", "row_id" to 2_001L + i * 2))
        }
    }

    @Test fun goalAppearsBeforeCreationAndKeepsOneBubble() = firstSeconds(goal = true)
    @Test fun refusedGoalReturnsToTheBox() = firstSeconds(goal = true, refused = true)
    @Test fun firstSendThinksThroughCreationAndReceipt() = firstSeconds()

    @Test fun firstSendKeepsANewDraftThatStartsWithTheSentWords() = withFixture(canonical = true) { vm, fixture ->
        fixture.holdCreateAcknowledgement = true
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-action:New conversation").performClick()
        compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() && vm.newChatComing() }
        val editor = compose.onNodeWithTag("message-input")
        editor.performTextInput("ok")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.heldBySend() }
        editor.performTextInput("okay then")
        fixture.releaseCreateAcknowledgement()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        assertEquals("okay then", vm.composer.value.text)
    }
    @Test fun oldChatThinksThroughReceipt() = firstSeconds(fresh = false)

    private fun firstSeconds(fresh: Boolean = true, goal: Boolean = false, refused: Boolean = false) =
        withFixture(canonical = true, seed = { it.extraCommands = listOf("/goal" to "Set a goal") }) { vm, fixture ->
            val body = "Say only green"
            val typed = if (goal) "/goal $body" else body
            val editor = compose.onNodeWithTag("message-input")
            fun inBox() = editor.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded && vm.data.value["slash:catalog"] != null }
            if (fresh) {
                fixture.holdCreateAcknowledgement = true
                compose.onNodeWithContentDescription("Chat actions").performClick()
                compose.onNodeWithTag("conversation-action:New conversation").performClick()
                compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() && vm.newChatComing() }
                compose.onNodeWithTag("private-chat-toggle").assertExists()
                compose.onNodeWithTag("composer-destination").assertExists()
            } else openWatchedChat(vm, fastWatch = false) // The quick watcher would find the held turn by itself.
            fixture.holdCommandAcknowledgement = goal
            fixture.commandDispatchResult = if (refused) json("type" to "exec", "output" to "Synthetic refusal")
                else json("type" to "send", "message" to body, "display" to typed)
            fixture.holdPromptAcknowledgement = true
            editor.performTextInput(typed)
            compose.waitUntil(10_000) { vm.composer.value.text == typed && compose.onAllNodesWithTag("message-send").fetchSemanticsNodes().isNotEmpty() }
            val clock = compose.mainClock
            clock.autoAdvance = false
            try {
                fun frame() {
                    clock.advanceTimeByFrame()
                    compose.onAllNodesWithTag("message-activity-status", true).assertCountEquals(1)[0].assertTextEquals("Thinking")
                    compose.onNodeWithTag("transcript-status").assertDoesNotExist()
                    compose.onNodeWithTag("private-chat-toggle").assertDoesNotExist()
                    compose.onNodeWithTag("composer-destination").assertDoesNotExist()
                    assertEquals("", inBox())
                }
                fun through(ready: () -> Boolean) {
                    compose.waitUntil(20_000) { frame(); ready() }
                }
                compose.onNodeWithTag("message-send").performClick()
                frame()
                compose.onAllNodesWithText(typed, useUnmergedTree = true).assertCountEquals(1)
                if (fresh) {
                    fixture.holdCreateAcknowledgement = false
                    fixture.releaseHeldOnly()
                }
                if (goal) {
                    through { fixture.hasHeldAcknowledgement() && fixture.requests.any { it.string("method") in setOf("slash.exec", "command.dispatch") } }
                    compose.onAllNodes(inTranscript(typed), true).assertCountEquals(1)
                    fixture.holdCommandAcknowledgement = false
                    fixture.releaseHeldOnly()
                }
                if (refused) {
                    clock.autoAdvance = true
                    compose.waitUntil(15_000) { vm.chat.value.uncertain.isBlank() && inBox().endsWith(body) }
                    assertEquals(typed, vm.composer.value.text)
                    compose.onAllNodes(inTranscript(typed), true).assertCountEquals(0)
                    compose.onNodeWithTag("live-status").assertDoesNotExist()
                    compose.onNodeWithTag("private-chat-toggle").assertExists()
                    assertEquals(0, submits(fixture))
                } else {
                    through { fixture.hasHeldAcknowledgement() && submits(fixture) == 1 }
                    // Hold the follower before it can read the first stream event, after Hermes has given the receipt.
                    fixture.holdNextResumeOf = vm.chat.value.sessionId
                    fixture.holdPromptAcknowledgement = false
                    fixture.releaseHeldOnly()
                    through { fixture.hasHeldAcknowledgement() && vm.chat.value.queued.any { it.state == "accepted" } }
                    repeat(3) { frame() }
                    compose.onNodeWithTag("message-stop").assertDoesNotExist()
                    compose.onNodeWithTag("chat-header-subtitle", useUnmergedTree = true).assertTextEquals("thinking…")
                    fixture.releaseHeldOnly()
                    through { vm.chat.value.streamId.isNotBlank() && fixture.liveCollectorSubscriptions.get() > 0 }
                    frame()
                    compose.onNodeWithTag("message-stop").assertExists()
                    compose.onAllNodes(inTranscript(body), true).assertCountEquals(1)
                    if (goal) compose.onAllNodes(inTranscript(typed), true).assertCountEquals(0)
                    assertEquals(1, submits(fixture))
                    fixture.emitNativeEvent("message.delta", json("text" to "Green"))
                    // The frame that brings the first word may already say Responding.
                    compose.waitUntil(15_000) { clock.advanceTimeByFrame(); vm.chat.value.liveText.isNotBlank() }
                    clock.autoAdvance = true
                    compose.onNodeWithText("Green").assertIsDisplayed()
                }
            } finally {
                clock.autoAdvance = true
                fixture.holdCommandAcknowledgement = false
                fixture.holdNextResumeOf = null
                fixture.releaseCreateAcknowledgement()
                if (fresh) forgetSwitchChats(fixture, fixture.sessions.keys.filter { it.startsWith("new-") }, emptyList())
            }
        }

    @Test fun beaconKeepsItsSkeletonWhileTheDestinationSettingsAreRead() = withFixture(canonical = true, savedSignIn = true, beaconPage = true) { vm, fixture ->
        runBlocking { app.preferences.edit { it[stringPreferencesKey("assistant_profile")] = "coder" } }
        compose.runOnIdle { vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) } }
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        app.cache.readKindsForTest = { scope, kinds ->
            if (scope == fixture.scope.copy(profile = "coder") && "phone-editors" in kinds) {
                entered.countDown(); check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        try {
            compose.runOnIdle { vm.tab("Beacon") }
            compose.waitUntil(15_000) { entered.count == 0L }
            compose.mainClock.advanceTimeBy(1_200)
            compose.onNodeWithTag("chat-skeleton").assertIsDisplayed()
            compose.onNodeWithText("Retry").assertDoesNotExist()
        } finally { app.cache.readKindsForTest = null; release.countDown() }
        try { compose.waitUntil(20_000) { !vm.ui.value.beaconOpening && vm.isBeaconConversation() } }
        catch (e: androidx.compose.ui.test.ComposeTimeoutException) {
            throw AssertionError("opening=${vm.ui.value.beaconOpening} error=${vm.ui.value.beaconError} profile=${vm.ui.value.profile} tab=${vm.ui.value.tab} chat=${vm.chat.value.sessionId} " +
                "last asked: " + fixture.requests.takeLast(12).joinToString { "${it.optString("method")} ${it.optString("path")}" }, e)
        }
    }

    @Test fun aLoopReportClearsTheCommandWithoutPostingIt() = printedCommand("/loop 10m check mail")
    @Test fun aConfirmedLoopShowsItsCardNotTheReport() = loopCommandCase("1m say pear", "↻ Loop set (every 1m): say pear\nRuns twice.", card = true)
    @Test fun aLoopStatusStillShowsItsReport() = loopCommandCase("status", "↻ Loop (active): say pear\nNext run soon.")
    @Test fun aLoopUsageErrorStillShowsItsReport() = loopCommandCase("help", "Usage: /loop [interval] <prompt>\nPick an interval.")
    @Test fun firstLoopRunStreamsInAnEmptyChat() = loopCommandCase("1m say pear", "↻ Loop set (every 1m): say pear\nRuns twice.", card = true, live = true, empty = true)
    @Test fun firstLoopRunStreamsInAnExistingChatWithoutFlashingTheMarker() = loopCommandCase("1m say pear", "↻ Loop set (every 1m): say pear\nRuns twice.", card = true, live = true)
    @Test fun aDelayedLoopReceiptCannotArmALookAfterLeavingAndReturning() =
        loopCommandCase("1m say pear", "↻ Loop set (every 1m): say pear\nRuns twice.", card = true, leaveDuringReceipt = true)
    @Test fun aLoopCanStreamTheSecondRunAfterALateControlUpdate() =
        loopCommandCase("1m say pear", "↻ Loop set (every 1m): say pear\nRuns twice.", card = true, live = true, secondRun = true)

    @Test fun anErrorEndRefreshesTheLoopCardAndArmsItsNextLook() =
        loopCommandCase("1m say pear", "↻ Loop set (every 1m): say pear\nRuns twice.", card = true, live = true, secondRun = true, errorEnd = true)

    private fun loopCommandCase(argument: String, output: String, card: Boolean = false, live: Boolean = false, empty: Boolean = false,
        leaveDuringReceipt: Boolean = false, secondRun: Boolean = false, errorEnd: Boolean = false) =
        withFixture(canonical = true) { vm, fixture ->
            if (empty) compose.runOnIdle { vm.newChat() } else openWatchedChat(vm, fastWatch = false)
            compose.waitUntil(15_000) { vm.chat.value.sessionId.isNotBlank() && (!empty || vm.chat.value.sessionId != "chat-a" && vm.chat.value.messages.isEmpty()) }
            val id = vm.chat.value.sessionId
            val inventoryBefore = fixture.historyInventoryReads.get()
            fixture.controlSnapshots[id] = json("revision" to "loop-fixture", "loop" to json("status" to "active", "prompt" to "say pear",
                "next_due_at" to (System.currentTimeMillis() / 1000.0 + if (live) 0 else 60), "ticks_fired" to 0,
                "interval_seconds" to 120, "times" to 2, "until" to "When pears are ripe"))
            fixture.commandDispatchResult = json("type" to "exec", "output" to output)
            compose.waitUntil(15_000) { vm.data.value["slash:catalog"] != null && "slash:catalog" !in vm.refreshing.value }
            compose.runOnIdle { vm.storeData("slash:catalog", json("commands" to org.json.JSONArray().put(json("name" to "loop")))) }
            fixture.holdCommandAcknowledgement = leaveDuringReceipt
            compose.onNodeWithTag("message-input").performTextInput("/loop $argument")
            compose.onNodeWithTag("message-send").performClick()
            val commandSocket = { fixture.nativeSocketMethods.last { it.second == "slash.exec" }.first }
            if (leaveDuringReceipt) {
                compose.waitUntil(10_000) { fixture.hasHeldAcknowledgement() }
                compose.runOnIdle { vm.tab("More") }
                compose.waitForIdle()
                compose.runOnIdle { vm.backFromSettings() }
                compose.waitForIdle()
                fixture.controlSnapshots.getValue(id).getJSONObject("loop").put("next_due_at", System.currentTimeMillis() / 1000.0)
                fixture.holdCommandAcknowledgement = false
                fixture.releaseCreateAcknowledgement()
            }
            compose.waitUntil(10_000) { vm.composer.value.text.isEmpty() }
            if (!card) {
                compose.onNodeWithTag("command-report").assertIsDisplayed()
                assertEquals(0, methodCount(fixture, "session.control.read"))
            } else {
                compose.onNodeWithTag("chat-control-loop").assertIsDisplayed()
                if (!live && !leaveDuringReceipt) {
                    compose.onNodeWithText("Every 2 minutes · Repeats: 2").assertExists()
                    compose.onNodeWithText("When pears are ripe").assertExists()
                }
                compose.onNodeWithTag("command-report").assertDoesNotExist()
                assertEquals(1, methodCount(fixture, "session.control.read"))
            }
            if (leaveDuringReceipt) {
                val socket = commandSocket()
                compose.waitUntil(5_000) { socket in fixture.closedSockets || fixture.nativeSocketMethods.any { it.first == socket && it.second == "session.events.since" } }
                assertFalse(fixture.nativeSocketMethods.any { it.first == socket && it.second == "session.events.since" })
                assertEquals(inventoryBefore, fixture.historyInventoryReads.get())
            }
            if (live) {
                val socket = commandSocket()
                fixture.nativeTurnStatus = "working"
                // To the socket that sent the command: the fixture's last used one may be a page read's, and Hermes tells every socket on the chat.
                fixture.deliverTo(socket, json("method" to "event", "params" to fixture.retainNativeEvent(id, "message.start", JSONObject())))
                compose.waitUntil(7_000) { vm.chat.value.streamId == id && fixture.liveCollectorSubscriptions.get() > 0 }
                assertTrue(fixture.nativeSocketMethods.any { it.first == socket && it.second == "session.events.since" })
                compose.onNodeWithTag("message-stop").assertIsDisplayed()
                compose.onNodeWithText("Loop · run 1", useUnmergedTree = true).assertDoesNotExist()
                compose.onNodeWithText("Thinking", useUnmergedTree = true).assertExists()
                fixture.emitNativeEvent("message.delta", json("text" to if (secondRun) "pear" else "pear\nLOOP_COM"))
                compose.waitUntil(7_000) { vm.chat.value.liveText.contains("pear") }
                compose.onNodeWithText("pear", useUnmergedTree = true).assertExists()
                if (!secondRun) {
                    compose.onNodeWithText("LOOP_COM", substring = true, useUnmergedTree = true).assertDoesNotExist()
                    fixture.emitNativeEvent("message.delta", json("text" to "PLETE"))
                    compose.waitUntil(7_000) { vm.chat.value.liveText.contains("LOOP_COMPLETE") }
                    compose.onNodeWithText("LOOP_COMPLETE", substring = true, useUnmergedTree = true).assertDoesNotExist()
                }
                fixture.persistTerminalMessages = true
                fixture.nativeTurnStatus = "idle"
                if (secondRun) fixture.emitNativeEvent("session.control.update", json("control" to fixture.controlSnapshots.getValue(id).copy().apply {
                    put("revision", "loop-running")
                    getJSONObject("loop").put("awaiting_response", true).put("ticks_fired", 1)
                }.also { fixture.controlSnapshots[id] = it }))
                fixture.emitNativeEvent("message.complete", if (errorEnd) json("status" to "error", "error" to "Synthetic provider error")
                    else json("text" to if (secondRun) "pear" else "pear\nLOOP_COMPLETE"))
                if (secondRun) {
                    fixture.controlSnapshots[id] = fixture.controlSnapshots.getValue(id).copy().apply {
                        put("revision", "loop-rescheduled")
                        getJSONObject("loop").put("awaiting_response", false).put("next_due_at", System.currentTimeMillis() / 1000.0 + 2)
                    }
                    compose.waitUntil(7_000) { vm.chat.value.plan.controlRevision == "loop-rescheduled" }
                    assertEquals("one control read for the end, besides the command receipt", 2, methodCount(fixture, "session.control.read"))
                    fixture.nativeTurnStatus = "working"
                    fixture.holdUnseenTurn(id)
                    val collectors = fixture.liveCollectorSubscriptions.get()
                    compose.waitUntil(12_000) { fixture.liveCollectorSubscriptions.get() > collectors }
                    fixture.emitNativeEvent("message.delta", json("text" to "The second loop answer"))
                    compose.waitUntil(7_000) { vm.chat.value.liveText.contains("The second loop answer") }
                } else {
                    compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() && vm.chat.value.messages.any { it.text == "pear" } }
                    compose.onNodeWithText("LOOP_COMPLETE", substring = true, useUnmergedTree = true).assertDoesNotExist()
                }
            }
        }
    @Test fun goalPauseRunsDuringAReplyWithoutPostingIt() = printedCommand("/goal pause", busy = true)
    @Test fun globalPauseEngagesDuringAReplyWithoutPostingIt() = printedCommand("/pause maintenance", busy = true)
    @Test fun aSkillRefusalLeavesTheCommandFileAndQuoteInTheBox() = printedCommand("/outline chapter", skill = true)
    @Test fun aLateSkillRefusalKeepsTheFileAndQuoteWithTheNextDraft() = printedCommand("/outline chapter", skill = true, lateEdit = true)
    @Test fun aBusyNewGoalReportKeepsItsInvocation() = printedCommand("/goal Write an outline", busy = true, refusedGoal = true)

    @Test fun undoingTheOnlyTurnOnTheComputerTakesItsAnswerOffTheOpenPage() = undoneElsewhere(away = false)
    @Test fun undoingTheOnlyTurnWhileBeaconWasAwayTakesItsAnswerOffThePage() = undoneElsewhere(away = true)

    private fun undoneElsewhere(away: Boolean) = withFixture(canonical = true) { vm, fixture ->
        val chat = fixture.sessions.getValue("chat-a")
        chat.put("messages", JSONArray())
        openWatchedChat(vm)
        val question = "Which jacket?"
        val reply = "The green one, it is raining."
        val admission = startCanonicalTurn(vm, fixture, question)
        fixture.startCanonicalTurn(admission, live = true)
        fixture.endOwnTurn("chat-a", question, reply, admission)
        val asked = compose.onAllNodesWithText(question, substring = true)
        val answer = compose.onAllNodesWithText(reply, substring = true)
        compose.waitUntil(15_000) {
            vm.chat.value.streamId.isBlank() && vm.chat.value.queued.any { it.admissionId == admission && it.rowId.isNotBlank() } &&
                asked.fetchSemanticsNodes().isNotEmpty() && answer.fetchSemanticsNodes().isNotEmpty()
        }
        if (away) compose.runOnIdle { vm.foreground(false) }
        chat.put("messages", JSONArray())
        if (away) compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(20_000) {
            answer.fetchSemanticsNodes().isEmpty() && asked.fetchSemanticsNodes().isEmpty() && vm.chat.value.queued.none { it.admissionId == admission }
        }
        compose.waitUntil(10_000) { savedDraftOf(fixture, "chat-a")?.queued.orEmpty().none { it.admissionId == admission } }
        openWatchedChat(vm, "chat-b")
        val reopened = java.util.concurrent.CopyOnWriteArrayList<ChatState>()
        val observation = vm.viewModelScope.launch(Dispatchers.Main.immediate, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            vm.chat.collect { if (it.sessionId == "chat-a") reopened += it }
        }
        try {
            openWatchedChat(vm, "chat-a")
            runBlocking { withTimeout(10_000) { vm.awaitSelection() } }
            assertTrue("the reopened chat was observed", reopened.isNotEmpty())
            assertFalse("the undone words never return on reopen", reopened.any { state ->
                state.queued.any { it.admissionId == admission } || state.messages.any { it.text == question || it.text == reply }
            })
            asked.assertCountEquals(0)
            answer.assertCountEquals(0)
        } finally { observation.cancel() }
    }

    @Test fun aBusyLoopScheduleKeepsItsDraftWithoutDispatch() = withFixture(canonical = true, seed = {
        it.extraCommands = listOf("/loop" to "Repeat on a schedule")
    }) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "loop" } == true }
        startTurn(vm, fixture, runtime = "chat-a")
        compose.onNodeWithTag("message-input").performTextInput("/loop 10m check mail")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.ui.value.notice == "Wait for the reply and attachments first." }
        assertEquals("/loop 10m check mail", vm.composer.value.text)
        assertTrue(fixture.requests.none { it.string("method") == "slash.exec" })
    }

    @Test fun aConfirmedCommandClearsOnlyItsOriginalChatsDraft() = commandReportAfterLeaving(replaced = false)
    @Test fun anIdenticallyRetypedCommandSurvivesALateReportAfterLeaving() = commandReportAfterLeaving(replaced = true)

    private fun commandReportAfterLeaving(replaced: Boolean) = withFixture(canonical = true, seed = {
        it.extraCommands = listOf("/loop" to "Repeat on a schedule")
    }) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "loop" } == true }
        fixture.commandDispatchResult = json("type" to "exec", "output" to "Schedule updated")
        fixture.holdCommandAcknowledgement = true
        val invocation = "/loop 10m check mail"
        compose.onNodeWithTag("message-input").performTextInput(invocation)
        compose.onNodeWithTag("message-send").performClick()
        try {
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            if (replaced) compose.runOnIdle {
                vm.composer(TextFieldValue("A different draft"))
                vm.composer(TextFieldValue(invocation))
            }
            openWatchedChat(vm, "chat-b")
            compose.onNodeWithTag("message-input").performTextReplacement("Draft in another chat")
            fixture.releaseHeldOnly()
            val slashInputs = BeaconViewModel::class.java.getDeclaredField("slashInputs").apply { isAccessible = true }
            compose.waitUntil(15_000) {
                compose.runOnUiThread { (slashInputs.get(vm) as Map<*, *>).isEmpty() }
            }
            assertEquals(if (replaced) invocation else "", savedDraftOf(fixture, "chat-a")?.text)
            assertEquals("Draft in another chat", vm.composer.value.text)
            assertNotEquals("Schedule updated", vm.ui.value.notice)
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    @Test fun aPausedQueuedGoalResumeIsRetiredWithoutNotSent() = withFixture(canonical = true, seed = {
        it.extraCommands = listOf("/goal" to "Set a goal")
    }) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "goal" } == true }
        startTurn(vm, fixture, runtime = "chat-a")
        val first = fixture.latestCanonicalAdmission()
        fixture.commandDispatchResult = json("type" to "send", "message" to "Continue the outline", "display" to "/goal resume", "goal_resume" to "synthetic-resume")
        val (quote, photo) = quoteWithPhoto(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("/goal resume")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.goalResume == "synthetic-resume" && it.state == "queued" } }
        val row = vm.chat.value.queued.single { it.goalResume == "synthetic-resume" }
        assertEquals("Continue the outline", row.wire)
        assertEquals("/goal resume", row.text)
        assertFalse(row.sentAsGoal)
        assertTrue(row.attachments.isEmpty())
        compose.waitUntil(15_000) { vm.composer.value.text == quote && vm.attachments.value == listOf(photo) }
        assertEquals("synthetic-resume", savedDraftOf(fixture, "chat-a")?.queued?.single { it.id == row.id }?.goalResume)
        fixture.commandDispatchResult = json("type" to "exec", "output" to "Goal paused")
        compose.onNodeWithTag("message-input").performTextInput("/goal pause")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.ui.value.notice == "Goal paused" }
        fixture.queueNextCanonicalSubmission.set(true)
        endCanonicalTurn(fixture, first)
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.id == row.id && it.admissionId.isNotEmpty() } }
        assertEquals("synthetic-resume", submitParams(fixture).last().string("goal_resume"))
        fixture.setCanonicalAdmission(fixture.latestCanonicalAdmission(), "terminal", "cancelled")
        compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == row.id } }
        compose.onNodeWithTag("queue-not-sent:${row.id}").assertDoesNotExist()
        assertTrue(vm.chat.value.messages.none { it.text == "Continue the outline" })
        assertEquals(photo.string("id"), savedDraftOf(fixture, "chat-a")?.attachments?.single()?.string("id"))
    }

    @Test fun goalBarResumeKeepsItsTokenWithoutTheKickoffBadge() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        startTurn(vm, fixture, runtime = "chat-a")
        fixture.rollbackRpc = { method, params ->
            if (method == "session.control" && params.string("action") == "goal.resume")
                json("control" to json("goal" to json("status" to "active")), "goal_resume" to "bar-resume",
                    "dispatch" to json("type" to "send", "message" to "Continue the outline", "display" to "/goal resume"))
            else null
        }
        compose.runOnIdle { vm.controlGoal(fixture.scope.session("chat-a"), "resume") }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.goalResume == "bar-resume" } }
        val row = requireNotNull(savedDraftOf(fixture, "chat-a")).queued.single { it.goalResume == "bar-resume" }
        assertFalse(row.sentAsGoal)
        assertEquals("Continue the outline", row.wire)
    }

    @Test fun aTypedGoalClearRetiresTheKickoffAfterLeavingItsChat() = withFixture(canonical = true, seed = {
        it.extraCommands = listOf("/goal" to "Set a goal")
    }) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "goal" } == true }
        startTurn(vm, fixture, runtime = "chat-a")
        fixture.commandDispatchResult = json("type" to "send", "message" to "Start the outline", "display" to "/goal Outline")
        compose.runOnIdle {
            vm.composer(TextFieldValue("/goal Outline"))
            vm.runSlashCommand("goal", "Outline")
        }
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.sentAsGoal && it.wire == "Start the outline" } }
        val kickoff = vm.chat.value.queued.single { it.sentAsGoal }
        fixture.rollbackRpc = { method, params ->
            if (method == "session.control" && params.string("action") == "goal.clear")
                json("control" to json("goal" to JSONObject.NULL), "dispatch" to json("type" to "exec", "output" to "Goal cleared."))
            else null
        }
        fixture.holdGoalControlAcknowledgement = true
        try {
            compose.runOnIdle {
                vm.composer(TextFieldValue("/goal stop"))
                vm.runSlashCommand("goal", "stop")
            }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            openWatchedChat(vm, "chat-b")
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { savedDraftOf(fixture, "chat-a")?.queued.orEmpty().none { it.id == kickoff.id } }
            assertEquals(1, submits(fixture))
        } finally {
            fixture.holdGoalControlAcknowledgement = false
            fixture.releasePromptAcknowledgement()
        }
    }

    private fun withHeldGoalReceipts(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) =
        withFixture(canonical = true, seed = { it.extraCommands = listOf("/goal" to "Set a goal") }) { vm, fixture ->
            openWatchedChat(vm)
            compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "goal" } == true }
            startTurn(vm, fixture, runtime = "chat-a")
            fixture.rollbackRpc = { method, params ->
                if (method == "session.control" && params.string("action") == "goal.clear")
                    json("control" to json("goal" to JSONObject.NULL), "dispatch" to json("type" to "exec", "output" to "Goal cleared."))
                else null
            }
            block(vm, fixture)
        }

    @Test fun aNewerKickoffSurvivesALateClearReceipt() = withHeldGoalReceipts { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val cleared = java.util.concurrent.atomic.AtomicBoolean()
        fixture.holdGoalControlAcknowledgement = true
        try {
            compose.runOnIdle { vm.controlGoal(scope, "clear") { cleared.set(it) } }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            fixture.commandDispatchResult = json("type" to "send", "message" to "Start the new goal", "display" to "/goal New")
            compose.runOnIdle { vm.composer(TextFieldValue("/goal New")); vm.runSlashCommand("goal", "New") }
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.wire == "Start the new goal" } }
            val kickoff = vm.chat.value.queued.single { it.wire == "Start the new goal" }
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { cleared.get() }
            assertTrue(vm.chat.value.queued.any { it.id == kickoff.id })
            assertTrue(requireNotNull(savedDraftOf(fixture, "chat-a")).queued.any { it.id == kickoff.id })
        } finally {
            fixture.holdGoalControlAcknowledgement = false
            fixture.releasePromptAcknowledgement()
        }
    }

    @Test fun anOlderKickoffReceiptCannotQueueAfterAClear() = withHeldGoalReceipts { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val cleared = java.util.concurrent.atomic.AtomicBoolean()
        val command = "${scope.key}|/api/commands/exec"
        fixture.commandDispatchResult = json("type" to "send", "message" to "Start the old goal", "display" to "/goal Old")
        fixture.holdCommandAcknowledgement = true
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("/goal Old")); vm.runSlashCommand("goal", "Old") }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() && command in vm.conversationPending.value }
            compose.runOnIdle { vm.controlGoal(scope, "clear") { cleared.set(it) } }
            compose.waitUntil(15_000) { cleared.get() }
            openWatchedChat(vm, "chat-b")
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { command !in vm.conversationPending.value }
            assertTrue(requireNotNull(savedDraftOf(fixture, "chat-a")).queued.none { it.wire == "Start the old goal" })
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releasePromptAcknowledgement()
        }
    }

    @Test fun anIdleGoalResumeLeavesTheQuoteAndPhotoInTheBox() = withFixture(canonical = true, seed = {
        it.extraCommands = listOf("/goal" to "Set a goal")
    }) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "goal" } == true }
        fixture.commandDispatchResult = json("type" to "send", "message" to "Continue the outline", "display" to "/goal resume", "goal_resume" to "synthetic-resume")
        val (quote, photo) = quoteWithPhoto(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("/goal resume")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { submitParams(fixture).any { it.string("goal_resume") == "synthetic-resume" } }
        val sent = submitParams(fixture).single { it.string("goal_resume") == "synthetic-resume" }
        assertEquals("Continue the outline", sent.string("text"))
        assertEquals(0, sent.optJSONArray("attachments")?.length() ?: 0)
        assertEquals(quote, vm.composer.value.text)
        assertEquals(listOf(photo), vm.attachments.value)
    }

    private fun quoteWithPhoto(vm: BeaconViewModel, fixture: NativeExperienceFixture): Pair<String, JSONObject> {
        val quote = dev.hermes.android.ui.quotedDraft("The outline", "")
        val photo = json("id" to "00000000-0000-4000-8000-000000000097", "name" to "Synthetic.png", "mime" to "image/png",
            "staged_base64" to "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGOwzooCAAHjAQDNwnQXAAAAAElFTkSuQmCC",
            "scope_key" to fixture.scope.session("chat-a").key)
        compose.runOnIdle {
            vm.composer(TextFieldValue(quote))
            flow<List<JSONObject>>(vm, "_attachments").value = listOf(photo)
        }
        return quote to photo
    }

    @Test fun aBusySkillSaysQueueAndItsWireTextCannotBeSteered() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        startTurn(vm, fixture, runtime = "chat-a")
        compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.string("session_id") == "chat-a" }
        compose.runOnIdle {
            vm.setBusySendAction("steer")
            vm.storeData("slash:catalog", json("commands" to org.json.JSONArray().put(json("name" to "outline", "skill" to true))))
        }
        fixture.commandDispatchResult = json("type" to "skill", "message" to "Expanded outline")
        compose.onNodeWithTag("message-input").performTextInput("/outline chapter")
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Queue").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.wire == "Expanded outline" } }
        val row = vm.chat.value.queued.single { it.wire == "Expanded outline" }
        compose.onNodeWithTag("queue-steer:${row.id}").assertDoesNotExist()
        runBlocking { vm.steerQueued(row.id).join() }
        assertTrue(vm.chat.value.queued.any { it.id == row.id && it.state == "queued" })
        assertEquals(0, steersSent(fixture).size)
    }

    @Test fun scopedCatalogDispatchesAnUppercaseAliasWithATab() = withFixture(canonical = true, seed = {
        it.extraCommands = listOf("/context" to "Context")
        it.commandCatalogFields = json("canon" to json("/ctx" to "/context"), "retired" to json("/heartbeat" to "Use /loop."))
    }) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "ctx" } == true }
        assertTrue(fixture.requests.any { it.string("method") == "commands.catalog" && it.optJSONObject("params")?.string("session_id") == "chat-a" })
        fixture.commandDispatchResult = json("type" to "exec", "output" to "Context shown")
        compose.onNodeWithTag("message-input").performTextReplacement("/CTX\tshow")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.ui.value.notice == "Context shown" && vm.composer.value.text.isBlank() }
        assertEquals("ctx show", fixture.requests.single { it.string("method") == "slash.exec" }.getJSONObject("params").string("command"))
        assertEquals(0, submits(fixture))
    }

    @Test fun firstSendShowsWhileProjectAssignmentWaitsAndRestoresOnRefusal() = withFixture(canonical = true) { vm, fixture ->
        val path = "C:/synthetic-workspace/research"
        val project = json("id" to "p_research", "name" to "Research", "archived" to false, "primary_path" to path,
            "folders" to org.json.JSONArray().put(json("path" to path, "is_primary" to true)))
        fixture.projects["p_research"] = project
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-action:New conversation").performClick()
        compose.waitUntil(15_000) { vm.hasComposerDestination() && vm.chat.value.sessionId.isNotBlank() && vm.chat.value.sessionId != "chat-a" }
        compose.onNodeWithTag("message-input").performTextInput("Use the chosen project")
        fixture.refuseNextProjectMove.set(true)
        try {
            compose.runOnIdle {
                vm.storeData("native-projects", json("projects" to org.json.JSONArray().put(project)))
                vm.chooseComposerProject("p_research")
            }
            compose.waitUntil(15_000) { fixture.projectMoveCaptured.count == 0L }
            compose.onNodeWithTag("message-send").performClick()
            compose.onAllNodes(inTranscript("Use the chosen project"), true).assertCountEquals(1)
            compose.onNodeWithTag("composer-destination").assertDoesNotExist()
            assertEquals(0, submits(fixture))
            fixture.releaseProjectMove.countDown()
            compose.waitUntil(15_000) { vm.composerDestination.value.error.isNotBlank() && vm.chat.value.uncertain.isBlank() }
            assertEquals("Use the chosen project", vm.composer.value.text)
            assertEquals(0, submits(fixture))
            compose.onAllNodes(inTranscript("Use the chosen project"), true).assertCountEquals(0)
        } finally { fixture.releaseProjectMove.countDown() }
    }

    @Test fun aHeldOfflineRowSaysWhyItWaits() = withFixture { vm, _ ->
        val item = QueuedMessage("Waiting for an answer", held = "Answer the request first.", outcome = OFFLINE_OUTCOME)
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false)
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(item))
        }
        compose.onNodeWithTag("queue-held:${item.id}", true).assertTextEquals(item.held)
        compose.onNodeWithTag("queue-not-sent:${item.id}", true).assertDoesNotExist()
    }
    @Test fun aSettingCommandThatPrintsNothingClearsTheBoxAndSaysNothing() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        compose.waitUntil(15_000) { vm.data.value["slash:catalog"] != null && "slash:catalog" !in vm.refreshing.value }
        compose.runOnIdle { vm.storeData("slash:catalog", json("commands" to org.json.JSONArray().put(json("name" to "fast")))) }
        compose.onNodeWithTag("message-input").performTextInput("/fast fast")
        compose.waitUntil(10_000) { vm.composer.value.text == "/fast fast" }
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(10_000) { fixture.requests.any { it.string("method") == "config.set" && it.optJSONObject("params")?.string("key") == "fast" } }
        compose.waitUntil(10_000) { vm.composer.value.text.isEmpty() }
        assertEquals("", vm.ui.value.notice)
        assertEquals("", vm.ui.value.error)
    }

    private fun printedCommand(command: String, busy: Boolean = false, skill: Boolean = false, lateEdit: Boolean = false, refusedGoal: Boolean = false) =
        withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        if (busy) startTurn(vm, fixture, runtime = "chat-a")
        val name = command.substringBefore(' ').removePrefix("/")
        val file = json("id" to "00000000-0000-4000-8000-000000000083", "name" to "outline.txt")
        val quote = if (skill) dev.hermes.android.ui.quotedDraft("Which chapter?", "") else ""
        val submitsBefore = submits(fixture)
        val output = if (skill || refusedGoal) "This command couldn't start." else "Command completed"
        fixture.commandDispatchResult = json("type" to "exec", "output" to output)
        fixture.holdCommandAcknowledgement = true
        try {
            compose.waitUntil(15_000) { vm.data.value["slash:catalog"] != null && "slash:catalog" !in vm.refreshing.value }
            compose.runOnIdle {
                vm.storeData("slash:catalog", json("commands" to org.json.JSONArray().put(json("name" to name, "skill" to skill))))
                if (skill) {
                    vm.composer(TextFieldValue(quote, androidx.compose.ui.text.TextRange(quote.length)))
                    flow<List<JSONObject>>(vm, "_attachments").value = listOf(file)
                }
            }
            compose.onNodeWithTag("message-input").performTextInput(command)
            compose.waitUntil(10_000) { vm.composer.value.text == quote + command }
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(10_000) { fixture.hasHeldAcknowledgement() }
            assertEquals(1, fixture.requests.count { it.string("method") == "slash.exec" })
            assertEquals(skill, vm.chat.value.uncertain.isNotBlank())
            compose.onAllNodes(inTranscript(command), true).assertCountEquals(if (skill) 1 else 0)
            compose.onNodeWithTag("live-status").assertExists()
            if (lateEdit) compose.onNodeWithTag("message-input").performTextInput("My next draft")
            fixture.releaseHeldOnly()
            compose.waitUntil(10_000) { vm.ui.value.notice == output && vm.chat.value.uncertain.isBlank() }
            // The line and the box change in one main-thread step: read after it.
            compose.waitForIdle()
            assertEquals(quote + if (lateEdit) "$command\n\nMy next draft" else if (skill || refusedGoal) command else "", vm.composer.value.text)
            assertEquals(if (skill) listOf(file) else emptyList(), vm.attachments.value)
            assertEquals(submitsBefore, submits(fixture))
            assertTrue(vm.chat.value.queued.none { command in it.text })
            compose.onAllNodes(inTranscript(command), true).assertCountEquals(0)
            if (busy) assertTrue(vm.chat.value.replyRunning()) else compose.onNodeWithTag("live-status").assertDoesNotExist()
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    @Test fun aSlowSlashPrefillKeepsTheNextDraft() = withFixture { vm, fixture ->
        fixture.commandDispatchResult = json("type" to "prefill", "message" to "Hermes text", "notice" to "Command completed")
        fixture.holdCommandAcknowledgement = true
        try {
            compose.runOnIdle {
                vm.composer(TextFieldValue("/back"))
                vm.runSlashCommand("back")
            }
            compose.waitUntil(10_000) { fixture.hasHeldAcknowledgement() }
            compose.runOnIdle { vm.composer(TextFieldValue("My next draft")) }
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { vm.ui.value.notice == "Command completed" }
            compose.runOnIdle { assertEquals("the next draft survives the prefill", "My next draft", vm.composer.value.text) }
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    @Test fun aSlowSlashSendQueuesOnlyTheFilesAtTheTap() = withFixture { vm, fixture ->
        val typed = "/outline Read this document"
        val first = json("id" to "00000000-0000-4000-8000-000000000031", "name" to "first.txt")
        val next = json("id" to "00000000-0000-4000-8000-000000000032", "name" to "next.txt")
        startTurn(vm, fixture)
        fixture.commandDispatchResult = json("type" to "skill", "message" to "Expanded plan")
        fixture.holdCommandAcknowledgement = true
        try {
            compose.runOnIdle {
                vm.storeData("slash:catalog", json("commands" to org.json.JSONArray().put(json("name" to "outline", "skill" to true))))
                vm.composer(TextFieldValue(typed))
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(first)
                vm.runSlashCommand("outline", "Read this document")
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
                assertEquals("the sent file left the box, the later one stays", listOf(next.toString()), vm.attachments.value.map { it.toString() })
                assertEquals(1, submits(fixture))
            }
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    @Test fun aLateGoalPromptSendsOnceFromItsOriginalChat() = lateGoalPrompt()
    @Test fun reopeningBeforeAGoalReceiptConsumesItsUntouchedInvocation() = lateGoalPrompt(reopenBeforeReceipt = true)
    @Test fun editingBackToTheSameInvocationLeavesItInTheClosedDraft() = lateGoalPrompt(next = "/goal Organize the synthetic notes")
    @Test fun theNextWordsAloneStayWhenTheGoalGoesOutAfterLeaving() = lateGoalPrompt(next = "Then sort the photos")

    @Test fun aGoalRefusedWhileHeWasAwayWaitsInItsBoxWithItsMark() = withFixture(canonical = true) { vm, fixture ->
        fixture.commandDispatchResult = json("type" to "exec", "output" to "Synthetic goal refusal")
        fixture.holdCommandAcknowledgement = true
        try {
            openWatchedChat(vm)
            compose.runOnIdle { vm.composer(TextFieldValue("Unsent message")); vm.editGoal(fixture.scope.session("chat-a"), "Amended goal") }
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            openWatchedChat(vm, "chat-b")
            compose.onNodeWithTag("goal-draft").assertDoesNotExist()
            assertEquals("", vm.composer.value.text)
            fixture.releaseHeldOnly()
            openWatchedChat(vm)
            compose.waitUntil(15_000) { vm.composer.value.text == "Amended goal" && !vm.goalEditor.value.busy }
            compose.onNodeWithTag("goal-draft").performClick()
            compose.waitUntil(5_000) { vm.composer.value.text == "Unsent message" }
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    /** A tap on Send while Hermes still answers the command before it: the second command goes next, and is not taken for the first one's double tap. */
    @Test fun aSecondCommandGoesOnceTheFirstIsAnswered() = withFixture { vm, fixture ->
        fun commands() = fixture.requests.filter { it.string("method") == "command.dispatch" }.map { it.getJSONObject("params").string("arg") }
        fixture.commandReply = { json("type" to "exec", "output" to "Synthetic answer") }
        fixture.holdCommandAcknowledgement = true
        try {
            compose.runOnIdle {
                vm.composer(TextFieldValue("/summary today"))
                vm.runSlashCommand("summary", "today")
            }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            compose.runOnIdle {
                vm.composer(TextFieldValue("/summary tomorrow"))
                vm.runSlashCommand("summary", "tomorrow")
            }
            compose.waitForIdle()
            assertEquals(listOf("today"), commands())
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { commands().size == 2 }
            assertEquals(listOf("today", "tomorrow"), commands())
            compose.waitUntil(15_000) { vm.composer.value.text.isEmpty() }
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    private fun lateGoalPrompt(reopenBeforeReceipt: Boolean = false, next: String = "") = withFixture(canonical = true) { vm, fixture ->
        val typed = "/goal Organize the synthetic notes"
        val prompt = "Start the goal: Organize the synthetic notes"
        fixture.persistCanonicalUserRows = true
        fixture.commandDispatchResult = json("type" to "send", "message" to prompt, "display" to typed)
        fixture.holdCommandAcknowledgement = true
        try {
            compose.runOnIdle {
                vm.storeData("slash:catalog", json("commands" to org.json.JSONArray().put(json("name" to "goal"))))
                vm.composer(TextFieldValue(typed))
                vm.runSlashCommand("goal", "Organize the synthetic notes")
            }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            if (next.isNotEmpty()) compose.runOnIdle {
                vm.composer(TextFieldValue("A different draft"))
                vm.composer(TextFieldValue(next))
            }
            openWatchedChat(vm, "chat-b")
            compose.runOnIdle { vm.composer(TextFieldValue("Unrelated draft")) }
            if (reopenBeforeReceipt) {
                openWatchedChat(vm)
                compose.waitUntil(15_000) { vm.composer.value.text == typed }
                compose.runOnIdle { vm.runSlashCommand("goal", "Organize the synthetic notes") }
            }
            fixture.holdPromptAcknowledgement = true
            fixture.releaseHeldOnly()
            compose.waitUntil(20_000) { submitParams(fixture).any { it.string("text") == prompt } }
            if (!reopenBeforeReceipt) {
                assertEquals("Unrelated draft", vm.composer.value.text)
                openWatchedChat(vm)
            }
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { vm.chat.value.messages.any { it.role == "user" && it.sentAsGoal } }
            val sent = submitParams(fixture).single { it.string("text") == prompt }
            assertTrue(sent.string("session_id") in setOf("chat-a", "runtime-chat-a"))
            assertEquals(1, fixture.userRowsIn("chat-a", prompt).size)
            assertEquals(next, vm.composer.value.text)
            assertEquals(next, savedDraftOf(fixture, "chat-a")?.text)
            assertEquals(1, fixture.requests.count { it.string("method") in setOf("slash.exec", "command.dispatch") })
        } finally {
            fixture.holdCommandAcknowledgement = false
            fixture.releaseHeldOnly()
            fixture.releasePromptAcknowledgement()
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
        compose.onNodeWithTag("queue-text:$id", useUnmergedTree = true).assertTextEquals("Newer message while it runs")
        compose.onAllNodesWithTag("queued-message:$id").assertCountEquals(0)
        compose.onAllNodes(inTranscript("Newer message while it runs"), useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("Newer message while it runs").assertCountEquals(1)
        assertEquals("Hermes has only the first message", 1, submits(fixture))
        // It waits for as long as the reply runs: nothing is sent, and it stays in the box and out of the chat.
        runCatching { compose.waitUntil(2_500) { submits(fixture) > 1 } }
        assertEquals("Nothing is sent while the reply runs", 1, submits(fixture))
        compose.onNodeWithTag("queue-text:$id", useUnmergedTree = true).assertIsDisplayed()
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
        compose.onAllNodesWithTag("queue-text:$id", useUnmergedTree = true).assertCountEquals(0)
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

    /** A chat opened during a turn begun elsewhere called its running step "No result" until Hermes had said that the turn runs. */
    @Test fun aStepWithoutAResultSaysNothingUntilHermesSaysWhetherItsTurnRuns() = withFixture(canonical = true) { vm, fixture ->
        fun statuses() = compose.onAllNodesWithTag("tool-card-status", useUnmergedTree = true).fetchSemanticsNodes()
            .map { it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription)?.joinToString().orEmpty() }
        fixture.sessions.getValue("chat-b").getJSONArray("messages")
            .put(json("role" to "user", "text" to "Run the long check", "row_id" to "asked-elsewhere"))
            .put(json("role" to "assistant", "text" to "", "row_id" to "call-elsewhere",
                "tool_calls" to JSONArray().put(json("tool_call_id" to "terminal-elsewhere", "name" to "terminal", "args" to "command=sleep 54"))))
        fixture.holdUnseenTurn("chat-b")
        fixture.nativeTurnStatus = "working"
        fixture.holdActiveListAcknowledgement = true
        try {
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() && compose.onAllNodesWithTag("tool-card-toggle").fetchSemanticsNodes().isNotEmpty() }
            assertEquals("nobody knows yet how the step ended", emptyList<String>(), statuses())
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { statuses() == listOf("Running") }
        } finally { fixture.releasePromptAcknowledgement() }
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

    @Test fun heldIdleProbeReleasesOnlyItsOwnChatsQueueAfterChangingConversations() = withFixture { vm, fixture ->
        openWatchedChat(vm)
        fixture.holdActiveListAcknowledgement = true
        val before = fixture.requests.count { it.string("method") == "session.active_list" }
        enqueueThroughComposer("Keep this in chat A")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "session.active_list" } > before && fixture.hasHeldAcknowledgement() }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        assertEquals("nothing sent while the idle probe is held", 0, submits(fixture))
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { submits(fixture) > 0 }
        assertEquals(listOf("runtime-chat-a" to "Keep this in chat A"), submittedTexts(fixture))
        assertEquals("the closed chat sends without reopening", "chat-b", vm.chat.value.sessionId)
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

    @Test fun aHeldReceiptReleasesOnlyItsOwnChatsQueueAfterSwitchingChats() = withFixture(canonical = true) { vm, fixture ->
        openWatchedChat(vm)
        val (firstId, admission) = queueCanonicalHead(vm, fixture)
        fixture.holdReceiptAcknowledgement = true
        val before = fixture.requests.count { it.string("method") == "prompt.receipt" }
        fixture.setCanonicalAdmission(admission, "terminal", "completed")
        compose.waitUntil(10_000) { fixture.requests.count { it.string("method") == "prompt.receipt" } > before && fixture.hasHeldAcknowledgement() }
        assertEquals("only the first send while A is open and its receipt is held", listOf("chat-a" to "First queued input"), submittedTexts(fixture))
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        val beforeQueue = vm.chat.value.queued.map { it.id to it.state }
        compose.runOnIdle { vm.composer(TextFieldValue("Draft for chat B")) }
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { submits(fixture) >= 2 }
        assertEquals("both sends belong to A", listOf("chat-a" to "First queued input", "chat-a" to "Second queued input"), submittedTexts(fixture))
        assertEquals("chat-b", vm.chat.value.sessionId)
        assertEquals("Draft for chat B", vm.composer.value.text)
        assertEquals(beforeQueue, vm.chat.value.queued.map { it.id to it.state })
        assertTrue(vm.chat.value.queued.none { it.id == firstId })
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

    @Test fun aRefusedSteerFromAWaitingRowSaysItIsStillQueued() = withFixture { vm, fixture ->
        fixture.steerStatus = "rejected"
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" && vm.preferences.value.busySendLoaded }
        startTurn(vm, fixture)
        enqueueThroughComposer("Waiting correction")
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.text == "Waiting correction" }
        val id = vm.chat.value.queued.single().id
        compose.onNodeWithTag("queue-steer:$id").performClick()
        compose.waitUntil(15_000) { vm.ui.value.notice == "Couldn't send it now. It's in the queue." }
        assertEquals("queued", vm.chat.value.queued.single().state)
        assertEquals(1, methodCount(fixture, "session.steer"))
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
        compose.waitUntil(20_000) { fixture.requests.any { it.string("method") == "session.steer" } }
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
     * Owner, 26 Nov (independent review 1.2.4), and row 100 (17 Dec): a chat that composes empty must arm follow when its first
     * row and first streamed words arrive. A reply taller than the viewport stops following at its first line so the owner
     * reads it from the start; Jump-to-latest reaches the newest words and resumes following.
     */
    @Test fun aFreshChatArmsFollowForItsFirstMessageAndStreamingReply() = withFixture(
        seed = { it.sessions.getValue("chat-a").put("messages", org.json.JSONArray()) },
    ) { vm, fixture ->
        compose.waitUntil(15_000) { vm.chat.value.projectionReady && vm.chat.value.messages.isEmpty() && vm.chat.value.liveText.isEmpty() }
        val list = compose.runOnIdle { TranscriptScrollProbe.state }
        assertNotNull("the transcript state", list)
        val widthDp = compose.runOnIdle { with(compose.activity.resources.displayMetrics) { widthPixels / density } }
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
        val stopped = runCatching { compose.waitUntil(20_000) { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isNotEmpty() } }.isSuccess
        assertTrue("a long streamed reply stops following at its first line (canScrollForward=${list!!.canScrollForward})", stopped)
        compose.waitUntil(15_000) { list.layoutInfo.visibleItemsInfo.any { it.key == "live" } && list.canScrollForward }
        val live = list.layoutInfo.visibleItemsInfo.first { it.key == "live" }
        assertTrue("the reply's first line stays in view (offset=${live.offset}, viewportStart=${list.layoutInfo.viewportStartOffset})",
            live.offset >= list.layoutInfo.viewportStartOffset)
        val firstLineNode = runCatching { compose.onNodeWithText("Streamed line 0", substring = true).fetchSemanticsNode() }
        val transcriptBounds = compose.onNodeWithTag("conversation-transcript").fetchSemanticsNode().boundsInRoot
        val lineBounds = firstLineNode.getOrNull()?.boundsInRoot
        val firstLineShown = lineBounds != null && lineBounds.width > 0f && lineBounds.height > 0f &&
            lineBounds.left >= transcriptBounds.left && lineBounds.right <= transcriptBounds.right &&
            lineBounds.top >= transcriptBounds.top && lineBounds.bottom <= transcriptBounds.bottom
        assertTrue(
            "the reply's first line stays displayed (live=${live.offset}..${live.offset + live.size}, " +
                "viewport=${list.layoutInfo.viewportStartOffset}..${list.layoutInfo.viewportEndOffset}, " +
                "visible=${list.layoutInfo.visibleItemsInfo.map { "${it.key}@${it.offset}+${it.size}" }}, " +
                "first=${list.firstVisibleItemIndex}/${list.firstVisibleItemScrollOffset}, canForward=${list.canScrollForward}, " +
                "sealed=${vm.chat.value.liveSealed.size}, newlines=${vm.chat.value.liveText.count { it == '\n' }}, " +
                "textHead=${vm.chat.value.liveText.take(60).replace("\n", "\\n")}, " +
                "transcript=$transcriptBounds, lineNode=$lineBounds, " +
                "lineError=${firstLineNode.exceptionOrNull()?.message}, " +
                "lineNodes=${runCatching { compose.onAllNodesWithText("Streamed line 0", substring = true).fetchSemanticsNodes().map { it.boundsInRoot } }.getOrNull()})",
            firstLineShown,
        )
        // Jump-to-latest takes the owner to the newest words and resumes following.
        compose.onNodeWithTag("scroll-to-latest").performClick()
        compose.waitUntil(15_000) { !list.canScrollForward && compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isEmpty() }
        val atBottom = list.layoutInfo
        val tail = atBottom.visibleItemsInfo.firstOrNull { it.key == "live" }
        assertNotNull("the streamed tail is in view", tail)
        assertTrue("the streamed tail ends at the viewport bottom", tail!!.offset + tail.size <= atBottom.viewportEndOffset + 2)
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
        // This bare activity gives no insets: an open keyboard would cover the message box.
        compose.runOnUiThread { compose.activity.window.run { androidx.core.view.WindowInsetsControllerCompat(this, decorView).hide(androidx.core.view.WindowInsetsCompat.Type.ime()) } }
        Thread.sleep(700); compose.waitForIdle()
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
            compose.onNodeWithTag("queue-text:$held", useUnmergedTree = true).assertIsDisplayed()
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
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("queue-text:${ids.first()}", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("queue-text:${ids[1]}", useUnmergedTree = true).assertIsDisplayed()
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

    /** A letter typed while the box is saved for Edit: the message's words and his both stay, on the screen and in the saved box. */
    @Test fun aLetterTypedWhileEditSavesTheBoxKeepsTheMessage() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val row = QueuedMessage("Synthetic words to edit")
        suspend fun saved() = app.cache.read(scope, "draft")?.let(Draft::decodeStored)
        runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(row)) } }
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var typed = false
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(row))
            vm.editQueued(row.id)
            // Holds the main thread through the write, so the letter lands after it and before Edit goes on. The words stand there already.
            val type = object : Runnable {
                override fun run() {
                    val box = runBlocking { kotlinx.coroutines.withTimeoutOrNull(100) { saved() } }
                    if (box?.text == row.text) { typed = vm.composer.value.text == row.text; vm.composer(TextFieldValue(row.text + "x")) } else main.post(this)
                }
            }
            main.post(type)
        }
        compose.waitUntil(15_000) { vm.chat.value.queued.isEmpty() }
        compose.waitUntil(15_000) { runBlocking { saved() }?.text == "Synthetic words to editx" }
        assertTrue("the words came before the letter", typed)
        assertEquals("Synthetic words to editx", vm.composer.value.text)
    }

    /** Hermes comes back in the moment Edit's write ends and the chat is selected again: the message's words stand in the composer and in the saved box, once. */
    @Test fun aChatSelectedAgainWhileEditSavesTheBoxKeepsTheMessage() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val row = QueuedMessage("Synthetic words to edit")
        runBlocking { app.cache.changeBox(scope) { Draft(queued = listOf(row)) } }
        val notify = dev.hermes.android.data.OutboxEvents.changed
        var again = false
        try {
            compose.runOnIdle {
                flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(row))
                // Told on the main thread once the box is written, before Edit goes on.
                dev.hermes.android.data.OutboxEvents.changed = { changed ->
                    notify?.invoke(changed)
                    if (changed == scope && !again) { again = true; vm.selectSession("chat-a", reopen = true) }
                }
                vm.editQueued(row.id)
            }
            compose.waitUntil(15_000) { again }
            runBlocking { kotlinx.coroutines.withTimeout(20_000) { vm.awaitSelection() } }
            fun saved() = runBlocking { app.cache.read(scope, "draft") }?.let(Draft::decodeStored)
            compose.waitUntil(15_000) { vm.composer.value.text == row.text && saved()?.let { it.text == row.text && it.queued.isEmpty() } == true }
            assertTrue("the row is gone", vm.chat.value.queued.isEmpty())
            assertTrue("nothing went out", fixture.requests.none { it.string("method") == "prompt.submit" })
        } finally { dev.hermes.android.data.OutboxEvents.changed = notify }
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
        fixture.persistTerminalMessages = true
        startTurn(vm, fixture)
        compose.onNodeWithTag("message-input").performTextInput("Guidance after refusal")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.singleOrNull()?.let { it.text == "Guidance after refusal" && it.kind == "queue" && it.state == "queued" } == true }
        assertEquals(1, fixture.requests.count { it.string("method") == "session.steer" })
        assertEquals(fixture.liveCollectorSocketId, fixture.nativeSocketMethods.single { it.second == "session.steer" }.first)
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" })
        assertEquals("runtime-chat-a", vm.chat.value.streamId)
        assertEquals("Couldn't send it now. It's in the queue.", vm.ui.value.notice)
        val id = vm.chat.value.queued.single().id
        fixture.nativeTurnStatus = "idle"
        fixture.emitNativeEvent("message.complete", json("text" to "Synthetic reply", "status" to "completed"))
        compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() }
        compose.runOnIdle { vm.retryQueued(id); vm.retryQueued(id) }
        compose.waitUntil(15_000) { "Guidance after refusal" in submittedText(fixture) }
        compose.waitForIdle()
        assertEquals(1, submittedText(fixture).count { it == "Guidance after refusal" })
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

    @Test fun droppedSteerAcknowledgementSettlesFromCompactedHermesHistory() = withFixture { vm, fixture ->
        fixture.steerStatus = "queued"
        startTurn(vm, fixture)
        fixture.holdSteerAcknowledgement = true
        val words = "Keep the synthetic answer short"
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "session.steer" } }
        val id = vm.chat.value.queued.single { it.text == words }.id
        fixture.interruptActiveNativeStream()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.id == id && it.state == "unknown" } }
        assertFalse(vm.chat.value.queued.single { it.id == id }.inBox())

        val delivered = json("row_id" to 9901, "role" to "user", "display_kind" to "steer",
            "content" to "[OUT-OF-BAND USER MESSAGE note]\n$words\n[/OUT-OF-BAND USER MESSAGE]")
        val reply = json("row_id" to 9902, "role" to "assistant", "content" to "Synthetic answer")
        fixture.compactedHistory["chat-a"] = org.json.JSONArray().put(delivered).put(reply)
        fixture.sessions.getValue("chat-a").put("messages", org.json.JSONArray().put(reply))
        fixture.nativeTurnStatus = "idle"
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        compose.runOnIdle { vm.selectSession("chat-a") }
        compose.waitUntil(20_000) {
            vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && fixture.compactedHistoryReads.get() > 0 &&
                vm.chat.value.queued.none { it.id == id && it.rowId.isBlank() }
        }
        compose.runOnIdle { assertNull(vm.retryQueued(id)); vm.removeQueued(id) }
        compose.waitForIdle()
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

    /** The next chat is tapped while the phone still saves the queued message: its words stand in the queue alone, never in the box as well. */
    @Test fun aMessageQueuedRightBeforeAnotherChatOpensLeavesTheBox() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        compose.runOnIdle { vm.composer(TextFieldValue("Queued and left")); vm.queue(); vm.openConversation(json("session_id" to "chat-b")) }
        fun stands(chat: String) = compose.waitUntil(15_000) { vm.chat.value.run { sessionId == chat && projectionReady } }
        stands("chat-b")
        assertEquals("", vm.composer.value.text)
        compose.runOnIdle { vm.openConversation(json("session_id" to "chat-a")) }
        stands("chat-a")
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        assertEquals("" to listOf("Queued and left"), vm.composer.value.text to vm.chat.value.queued.map { it.text })
    }

    @Test fun aDirectSendRightBeforeAnotherChatOpensLeavesTheSavedBox() = sendDuringChatSelection("chat-b")

    @Test fun aDirectSendDuringTheSameChatSelectionGoesOutWithoutLeaving() = sendDuringChatSelection("chat-a")

    private fun sendDuringChatSelection(destination: String) = withFixture(canonical = true) { vm, fixture ->
        fixture.persistCanonicalUserRows = true
        openWatchedChat(vm)
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        val words = "Send before the chat opens"
        compose.runOnIdle { vm.composer(TextFieldValue(words)) }
        runBlocking(Dispatchers.Main) { vm.checkpointNow() }
        assertEquals(words, savedDraftOf(fixture, "chat-a")?.text)
        val lock = cacheLock()
        runBlocking { lock.lock() }
        val send = try {
            compose.runOnIdle {
                val sending = vm.send()
                assertTrue("the direct claim waits for the cache", vm.heldBySend())
                vm.selectSession(destination, reopen = true)
                sending
            }
        } finally { lock.unlock() }
        runBlocking(Dispatchers.Main) { withTimeout(15_000) { send.join(); vm.awaitSelection() } }
        assertEquals(destination, vm.chat.value.sessionId)
        assertEquals("the original draft is empty before any return", "", savedDraftOf(fixture, "chat-a")?.text.orEmpty())
        assertFalse("changing visits needs no queue notice", vm.ui.value.notice.contains("Couldn't send it now."))
        compose.waitUntil(15_000) { fixture.userRowsIn("chat-a", words).isNotEmpty() }
        if (destination != "chat-a") openWatchedChat(vm)
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.waitUntil("the old send does not leave a Sending marker", 15_000) { vm.chat.value.status != "Sending" }
        assertEquals("one message went out in the original chat", 1, fixture.userRowsIn("chat-a", words).size)
        val editor = compose.onNodeWithTag("message-input").fetchSemanticsNode()
        assertEquals("", editor.config[androidx.compose.ui.semantics.SemanticsProperties.EditableText].text)
    }

    @Test fun aSideQuestionAcceptedAfterOpeningAnotherChatLeavesItsSavedBox() =
        detachedDuringChatSelection(background = false)

    @Test fun aBackgroundRunAcceptedAfterOpeningAnotherChatLeavesItsSavedBox() =
        detachedDuringChatSelection(background = true)

    @Suppress("UNCHECKED_CAST")
    @Test fun duringACallInAnotherChatAskOnSideSaysWhyAndKeepsTheWords() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        val calls = dev.hermes.android.voice.CallController::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(vm.app.calls) as MutableStateFlow<dev.hermes.android.voice.CallState>
        val before = calls.value
        val question = "What should we check?"
        try {
            compose.runOnIdle {
                vm.composer(TextFieldValue(question))
                calls.value = dev.hermes.android.voice.CallState(active = true, state = "listening", callId = "call-elsewhere", conversationScope = fixture.scope.copy(session = "chat-b"))
            }
            compose.onNodeWithTag("ask-on-side").performClick()
            compose.waitUntil("the tap says why", 15_000) { vm.ui.value.notice == "Finish the call or answer the request first." }
            assertEquals(question, vm.composer.value.text)
        } finally { compose.runOnIdle { calls.value = before } }
    }

    private fun detachedDuringChatSelection(background: Boolean) = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        val question = "What should we check?"
        compose.runOnIdle { vm.composer(TextFieldValue(question)) }
        fixture.holdDetachedAcknowledgement = true
        try {
            if (background) {
                compose.onNodeWithTag("message-send").performTouchInput { longClick() }
                compose.onNodeWithText("Run in background", ignoreCase = true).performClick()
            } else compose.onNodeWithTag("ask-on-side").performClick()
            compose.onNodeWithTag("ask-on-side").assertIsNotEnabled()
            compose.onNodeWithTag("message-send").assertIsNotEnabled() // The same words are on their way: a tap would do nothing.
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            openWatchedChat(vm, "chat-b")
            runBlocking(Dispatchers.Main) { vm.awaitSelection() }
            assertEquals(question, savedDraftOf(fixture, "chat-a")?.text)
            compose.runOnIdle { vm.composer(TextFieldValue("Other chat draft")) }
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { savedDraftOf(fixture, "chat-a")?.text.orEmpty().isEmpty() }
            assertEquals("Other chat draft", vm.composer.value.text)
            openWatchedChat(vm)
            runBlocking(Dispatchers.Main) { vm.awaitSelection() }
            assertEquals("", vm.composer.value.text)
        } finally {
            fixture.holdDetachedAcknowledgement = false
            fixture.releaseHeldOnly()
        }
    }

    @Test fun changingAndRetypingTheQuestionKeepsItButTheNextUntouchedQuestionClears() = withFixture { vm, fixture ->
        startTurn(vm, fixture)
        val original = "What should we check?"
        fixture.holdDetachedAcknowledgement = true
        try {
            fun ask(question: String) = compose.runOnIdle { vm.composer(TextFieldValue(question)); vm.askOnSide() }
            val edited = ask(original)
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            compose.runOnIdle {
                vm.composer(TextFieldValue("A different question"))
                vm.composer(TextFieldValue(original))
            }
            fixture.releaseHeldOnly()
            runBlocking { withTimeout(15_000) { edited.join() } }
            assertTrue(vm.chat.value.learningNotes.any { it.id == "btw:${fixture.sideTask}" })
            assertEquals(original, vm.composer.value.text)

            val untouched = ask("What comes next?")
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            compose.runOnIdle { vm.selectSession("chat-a", reopen = true) }
            runBlocking(Dispatchers.Main) { vm.awaitSelection() }
            fixture.releaseHeldOnly()
            runBlocking { withTimeout(15_000) { untouched.join() } }
            assertEquals("", vm.composer.value.text)
        } finally {
            fixture.holdDetachedAcknowledgement = false
            fixture.releaseHeldOnly()
        }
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
    private fun restarted(old: BeaconViewModel, fixture: NativeExperienceFixture, chat: String, offline: Boolean = false, block: (BeaconViewModel) -> Unit) {
        compose.runOnUiThread { old.viewModelScope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
        val store = ViewModelStore()
        try {
            lateinit var next: BeaconViewModel
            compose.runOnUiThread { next = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(next, "originGeneration", 100)
                if (offline) field(next, "cachedOwnerScope", fixture.scope) else field(next, "client", fixture.client)
                flow<AppState>(next, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = !offline, restoringSession = false)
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

    /** He taps Send and opens another chat, and only then the first chat fails to open for the message. Hermes is there, so it goes out by itself, once. */
    @Test fun aSendCutBeforeItsWriteGoesOutThoughHeOpenedAnotherChat() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words cut on their way"
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput(words)
        fixture.holdResumeRefusals = true
        fixture.failingResumes.set(1)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.heldRefusalCount() == 1 }
        compose.runOnIdle { vm.selectSession("chat-b") }
        compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
        runBlocking(kotlinx.coroutines.Dispatchers.Main) { vm.awaitSelection() }
        compose.waitForIdle()
        assertTrue("nothing left the phone yet", submittedText(fixture).isEmpty())
        fixture.releaseHeldRefusals()
        compose.waitUntil(20_000) { submittedText(fixture).isNotEmpty() }
        Thread.sleep(2_000)
        assertEquals(listOf("chat-a" to words), submittedTexts(fixture))
        assertEquals("", vm.composer.value.text)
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

    /** 210: he leaves Beacon while his photo uploads. The phone's own job knows the chat, the message goes once, and a quiet Sent says so. */
    @Test fun aPhotoStillUploadingWhenHeLeavesGoesOnceAndSaysSent() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Synthetic words with a photo he left"
        val photo = json("id" to java.util.UUID.randomUUID().toString(), "name" to "synthetic.png", "mime" to "image/png", "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
        val manager = app.getSystemService(android.app.NotificationManager::class.java)
        fun stored() = runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it) }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.persistTerminalMessages = true; fixture.persistCanonicalUserRows = true; fixture.answerLegacyImageAttach = true
        fixture.holdStagingAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.runOnIdle { flow<List<JSONObject>>(vm, "_attachments").value = listOf(photo) }
        compose.onNodeWithTag("message-send").performClick()
        awaitSettled(vm, words, 15_000) { fixture.requests.any { it.string("method") in setOf("image.attach_bytes", "image.attach") } && stored() != null }
        // His words and photo left the box: nothing there to send a second time.
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() && compose.onAllNodesWithTag("message-send").fetchSemanticsNodes().isEmpty() }
        assertTrue(vm.attachments.value.isEmpty() && vm.composer.value.text.isEmpty())
        compose.onAllNodesWithTag("composer-attachments").assertCountEquals(0)
        captureShot("210-photo-uploading")
        val tag = "sent:" + requireNotNull(stored()).submissionId
        fun said() = manager.activeNotifications.singleOrNull { it.tag == tag }?.notification
        try {
            compose.runOnIdle { vm.foreground(false) }
            awaitSettled(vm, words, 15_000) { runBlocking { "chat-a" in dev.hermes.android.push.outboxWaitingChats(app.cache, fixture.scope) } }
            assertNull("nothing is said while it uploads", said())
            fixture.holdStagingAcknowledgement = false
            fixture.releaseHeldOnly()
            awaitSettled(vm, words, 15_000) { said() != null }
            assertEquals("it went once", 1, submitParams(fixture).size)
            val notice = requireNotNull(said())
            assertEquals("Sent", notice.extras.getCharSequence(android.app.Notification.EXTRA_TITLE).toString())
            assertEquals("quiet", android.app.NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(notice.channelId).importance)
            assertNull("the lock screen has none of his words", notice.publicVersion.extras.getCharSequence(android.app.Notification.EXTRA_TEXT))
        } finally { manager.cancel(tag, 1); compose.runOnIdle { vm.foreground(true) } }
    }

    /** A photo held on its way in chat-a, sent from the message box with [words]; its saved claim. */
    private fun photoOnItsWay(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String): PendingSend {
        val scope = fixture.scope.session("chat-a")
        val photo = json("id" to java.util.UUID.randomUUID().toString(), "name" to "synthetic.png", "mime" to "image/png", "staged_base64" to "c2FtcGxl", "scope_key" to scope.key)
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.holdStagingAcknowledgement = true
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.runOnIdle { flow<List<JSONObject>>(vm, "_attachments").value = listOf(photo) }
        compose.onNodeWithTag("message-send").performClick()
        awaitSettled(vm, words, 15_000) { fixture.requests.any { it.string("method") == "image.attach_bytes" } && runBlocking { app.cache.read(scope, "pending") } != null }
        return PendingSend.decode(scope, requireNotNull(runBlocking { app.cache.read(scope, "pending") }))
    }

    /** 494: Stop while his photo uploads. The message never goes, its words and photo are in the message box, and what waited behind it goes. */
    @Test fun stopDuringAnUploadFreesTheQueueAndKeepsTheDraft() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Synthetic words with a photo he stops"
        val behind = "Synthetic words that waited behind it"
        try {
            val sent = photoOnItsWay(vm, fixture, words)
            compose.onNodeWithTag("message-input").performTextInput(behind)
            compose.onNodeWithTag("message-send").performClick()
            awaitSettled(vm, behind, 15_000) { vm.chat.value.queued.any { it.text == behind && it.state == "queued" } }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-stop").performClick()
            awaitSettled(vm, behind, 20_000) { submittedText(fixture) == listOf(behind) }
            assertEquals(words, vm.composer.value.text)
            assertEquals(sent.draft.attachments.map { it.string("id") }, vm.attachments.value.map { it.string("id") })
            val saved = requireNotNull(savedDraftOf(fixture, "chat-a"))
            assertEquals("saved too", words, saved.text)
            assertEquals(1, saved.attachments.size)
            assertTrue("not in the box", saved.queued.none { it.id == sent.id })
            assertFalse("the send has ended", sent.submissionId in sendsBeforeWrite)
            assertEquals("no turn was stopped", 0, methodCount(fixture, "session.interrupt"))
            fixture.holdStagingAcknowledgement = false
            fixture.releaseHeldOnly()
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("the stopped message never goes", listOf(behind), submittedText(fixture))
            assertTrue(runBlocking { app.cache.read(scope, "pending") }?.let { PendingSend.decode(scope, it).id } != sent.id)
        } finally { fixture.holdStagingAcknowledgement = false; fixture.releaseHeldOnly() }
    }

    /** 494: he typed on meanwhile: Stop in the message's own menu puts its words before the new ones, and says it was not sent. */
    @Test fun stopDuringAnUploadKeepsWhatHeTypedSince() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words he takes back"
        val since = "Synthetic words typed since"
        try {
            val sent = photoOnItsWay(vm, fixture, words)
            compose.onNodeWithTag("message-input").performTextInput(since)
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-bubble:${sent.id}"))
            compose.onNodeWithTag("queued-bubble:${sent.id}").performTouchInput { longClick() }
            compose.onNodeWithTag("message-stop-send").performClick()
            compose.waitUntil(15_000) { vm.composer.value.text == "$words\n\n$since" }
            assertEquals(sent.draft.attachments.map { it.string("id") }, vm.attachments.value.map { it.string("id") })
            compose.waitUntil(15_000) { vm.ui.value.notice == "Not sent. Your draft is kept." }
            compose.waitUntil(15_000) { sent.submissionId !in sendsBeforeWrite }
            assertTrue("nothing went", submitParams(fixture).isEmpty())
        } finally { fixture.holdStagingAcknowledgement = false; fixture.releaseHeldOnly() }
    }

    /** 494 S2: Stop once the photo is with Hermes and before the reply has a name. Nothing is refused, and that one reply is stopped when it starts. */
    @Test fun stopBeforeTheReplyHasANameStopsItOnceItRuns() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words stopped late"
        try {
            photoOnItsWay(vm, fixture, words)
            fixture.queueNextCanonicalSubmission.set(true)
            fixture.holdPromptAcknowledgement = true
            fixture.holdStagingAcknowledgement = false
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { submittedText(fixture) == listOf(words) && fixture.hasHeldAcknowledgement() }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-stop").performClick()
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("message-stop") and isNotEnabled()).fetchSemanticsNodes().isNotEmpty() }
            captureShot("494-stop-heard")
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { vm.chat.value.raw.string("_display_admission_id").isNotBlank() }
            assertEquals("nothing runs yet", 0, methodCount(fixture, "session.interrupt"))
            fixture.startCanonicalTurn(vm.chat.value.raw.string("_display_admission_id"))
            compose.waitUntil(20_000) { methodCount(fixture, "session.interrupt") == 1 }
            assertEquals("no error", "", vm.ui.value.error)
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("once, and no later reply", 1, methodCount(fixture, "session.interrupt"))
        } finally { fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /** 494: Stop after the upload, and the connection drops with Hermes' answer, for the send and for the ask that follows. The reply is still stopped, once. */
    @Test fun aStopOutlivesALostAnswer() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words stopped, answer lost"
        try {
            val sent = photoOnItsWay(vm, fixture, words)
            fixture.queueNextCanonicalSubmission.set(true)
            fixture.holdPromptAcknowledgement = true
            fixture.holdStagingAcknowledgement = false
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { submittedText(fixture) == listOf(words) && fixture.hasHeldAcknowledgement() }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-stop").performClick()
            compose.waitUntil(15_000) { vm.stopWished() }
            fixture.dropHeldAcknowledgements(keepHolding = true)
            // Beacon asks again under the same id, and his Stop still stands.
            compose.waitUntil(20_000) { submitParams(fixture).size == 2 && fixture.hasHeldAcknowledgement() }
            compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("message-stop") and isNotEnabled()).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("nothing runs yet", 0, methodCount(fixture, "session.interrupt"))
            fixture.dropHeldAcknowledgements()
            fixture.startCanonicalTurn(fixture.canonicalAdmissions.keys.single(), live = false)
            compose.waitUntil(45_000) { methodCount(fixture, "session.interrupt") == 1 }
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("once", 1, methodCount(fixture, "session.interrupt"))
            assertEquals("one message, asked under one id", setOf(sent.submissionId), submitParams(fixture).map { it.string("submission_id") }.toSet())
            compose.waitUntil(15_000) { !vm.stopWished() && vm.stopWishes.value.isEmpty() }
        } finally { fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /** A message Hermes holds, stopped before its reply has a name; [waits] of Beacon's looks wait for that reply. Its admission. */
    private fun stoppedAndHeld(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String, waits: Int): String {
        val scope = fixture.scope.session("chat-a")
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        fixture.queueNextCanonicalSubmission.set(true)
        compose.onNodeWithTag("message-input").performTextInput(words)
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.raw.string("_display_admission_id").isNotBlank() }
        val admission = vm.chat.value.raw.string("_display_admission_id")
        val send = PendingSend.create(scope, Draft(words)).copy(submissionId = submitParams(fixture).single().string("submission_id"))
        val wait = BeaconViewModel::class.java.declaredMethods.single { it.name == "endStopWish" }.apply { isAccessible = true }
        compose.runOnIdle {
            flow<Set<String>>(vm, "_stopWishes").value = setOf(send.submissionId)
            repeat(waits) { wait.invoke(vm, fixture.client, scope, send, json("status" to "queued", "admission_id" to admission)) }
        }
        return admission
    }

    /** 494: the ask and the look at the history can both wait for the reply he stopped. It is stopped once: the next reply runs under the same id. */
    @Test fun twoWaitingForAStoppedReplyStopItOnce() = withFixture(canonical = true) { vm, fixture ->
        val admission = stoppedAndHeld(vm, fixture, "Synthetic words waited for twice", waits = 2)
        fixture.startCanonicalTurn(admission)
        compose.waitUntil(20_000) { methodCount(fixture, "session.interrupt") > 0 }
        Thread.sleep(3_000); compose.waitForIdle()
        assertEquals("once", 1, methodCount(fixture, "session.interrupt"))
    }

    /** 494 S5: Hermes has the message, then does not answer for a while. His Stop still stands when it answers again. */
    @Test fun aStopOutlivesABadConnection() = withFixture(canonical = true) { vm, fixture ->
        val admission = stoppedAndHeld(vm, fixture, "Synthetic words on a bad line", waits = 1)
        val held = requireNotNull(fixture.canonicalAdmissions.remove(admission))
        fixture.receiptsOnlyForAdmissions = true
        try {
            val asked = methodCount(fixture, "prompt.receipt")
            compose.waitUntil(60_000) { methodCount(fixture, "prompt.receipt") >= asked + 7 }
            fixture.canonicalAdmissions[admission] = held
            fixture.startCanonicalTurn(admission)
            compose.waitUntil(20_000) { methodCount(fixture, "session.interrupt") == 1 }
        } finally { fixture.receiptsOnlyForAdmissions = false }
    }

    /** 494 S4: he stopped it, the answer was lost twice, and he taps Resend. That is his newest word: the reply runs. */
    @Test fun resendAfterALostAnswerForgetsTheStop() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words sent after all"
        try {
            val sent = photoOnItsWay(vm, fixture, words)
            fixture.queueNextCanonicalSubmission.set(true)
            fixture.holdPromptAcknowledgement = true
            fixture.holdStagingAcknowledgement = false
            fixture.releaseHeldOnly()
            compose.waitUntil(15_000) { submittedText(fixture) == listOf(words) && fixture.hasHeldAcknowledgement() }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-stop").performClick()
            compose.waitUntil(15_000) { vm.stopWished() }
            fixture.dropHeldAcknowledgements(keepHolding = true)
            compose.waitUntil(20_000) { submitParams(fixture).size == 2 && fixture.hasHeldAcknowledgement() }
            fixture.dropHeldAcknowledgements(keepHolding = true)
            // The menu's own call, made in the moment it may be tapped: Beacon asks again by itself soon after.
            var resent: Job? = null
            compose.waitUntil(20_000) { compose.runOnUiThread { if (resent == null) { val stands = vm.stopWished(); resent = vm.resendPendingSend(sent.id); if (resent != null) assertTrue("his Stop stood until now", stands) } }; resent != null }
            assertTrue("Resend forgets the Stop", vm.stopWishes.value.isEmpty())
            fixture.releasePromptAcknowledgement()
            fixture.startCanonicalTurn(fixture.canonicalAdmissions.keys.single())
            compose.waitUntil(20_000) { vm.chat.value.streamId.isNotBlank() }
            Thread.sleep(5_000); compose.waitForIdle()
            assertEquals("the reply runs", 0, methodCount(fixture, "session.interrupt"))
            assertTrue(vm.chat.value.streamId.isNotBlank())
        } finally { fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /**
     * 494: he taps Stop on his message and its reply starts while Hermes' answer is still out, so the open chat shows that reply before the wait for it
     * begins. [scene] sets what the Stop then meets. The message's admission.
     */
    private fun stoppedThenShown(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String, scene: () -> Unit): String {
        photoOnItsWay(vm, fixture, words)
        fixture.queueNextCanonicalSubmission.set(true)
        fixture.holdPromptAcknowledgement = true
        fixture.holdStagingAcknowledgement = false
        fixture.releaseHeldOnly()
        compose.waitUntil(15_000) { submittedText(fixture) == listOf(words) && fixture.hasHeldAcknowledgement() }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-stop").performClick()
        compose.waitUntil(15_000) { vm.stopWished() }
        val admission = fixture.canonicalAdmissions.keys.single()
        fixture.startCanonicalTurn(admission)
        scene()
        fixture.releasePromptAcknowledgement()
        compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() }
        return admission
    }

    /** 494: the Stop request itself is lost on the way while the chat shows the reply. It is sent again, and Hermes takes one. */
    @Test fun aStopThatDoesNotArriveIsSentAgain() = withFixture(canonical = true) { vm, fixture ->
        try {
            stoppedThenShown(vm, fixture, "Synthetic words, the stop is lost") { fixture.loseNextRequestOf = "session.interrupt" }
            compose.waitUntil(30_000) { methodCount(fixture, "session.interrupt") == 2 }
            Thread.sleep(3_000); compose.waitForIdle()
            assertNull("the first never reached Hermes", fixture.loseNextRequestOf)
            assertEquals("one lost, one taken", 2, methodCount(fixture, "session.interrupt"))
            assertEquals("no error", "", vm.ui.value.error)
        } finally { fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /** 494: his message's receipt still says its reply runs, but the running reply is already the next one. That one is not stopped. */
    @Test fun aLateStopLeavesTheNextReplyAlone() = withFixture(canonical = true) { vm, fixture ->
        try {
            val admission = stoppedThenShown(vm, fixture, "Synthetic words stopped too late") {
                fixture.canonicalRunning = "synthetic-admission-next" to fixture.executingGeneration + 1
            }
            val asked = methodCount(fixture, "prompt.receipt")
            compose.waitUntil(30_000) { methodCount(fixture, "session.interrupt") > 0 || methodCount(fixture, "prompt.receipt") >= asked + 3 }
            assertEquals("the next reply runs on", 0, methodCount(fixture, "session.interrupt"))
            fixture.setCanonicalAdmission(admission, "terminal", "completed")
            compose.waitUntil(20_000) { vm.stopWishes.value.isEmpty() }
            assertEquals(0, methodCount(fixture, "session.interrupt"))
        } finally { fixture.canonicalRunning = null; fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /**
     * 494: Hermes has his message, the answer is lost and the line is down, so it stands unconfirmed; he removes it in its own menu, and the line is
     * still down when this ends. [lineDown] is how the line fails; [beforeTap] sets the scene with the menu open. The message's admission.
     */
    private fun removedUnconfirmed(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String, stopFirst: Boolean,
        lineDown: () -> Unit = { fixture.refuseConnection = true }, beforeTap: () -> Unit = {}): String {
        val scope = fixture.scope.session("chat-a")
        val sent = photoOnItsWay(vm, fixture, words)
        fixture.queueNextCanonicalSubmission.set(true)
        fixture.holdPromptAcknowledgement = true
        fixture.holdStagingAcknowledgement = false
        fixture.releaseHeldOnly()
        compose.waitUntil(15_000) { submittedText(fixture) == listOf(words) && fixture.hasHeldAcknowledgement() }
        if (stopFirst) {
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-stop").performClick()
            compose.waitUntil(15_000) { vm.stopWished() }
        }
        val admission = fixture.canonicalAdmissions.keys.single()
        lineDown()
        fixture.dropHeldAcknowledgements()
        compose.waitUntil(30_000) { vm.chat.value.uncertain == sent.id && vm.chat.value.status != "Sending" }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("queued-bubble:${sent.id}"))
        compose.onNodeWithTag("queued-bubble:${sent.id}").performTouchInput { longClick() }
        beforeTap()
        compose.onNodeWithTag("message-remove:${sent.id}").performClick()
        compose.waitUntil(15_000) { vm.chat.value.uncertain.isBlank() && runBlocking { app.cache.read(scope, "pending") } == null }
        // The answer was lost, so only Hermes' list names the message. From here on: nothing before the tap finds it.
        fixture.listsHeldMessages = true
        return admission
    }

    /** 494: Stop, lost answer, Remove: the message had started by then, and its reply is stopped. */
    @Test fun removeAfterALostAnswerKeepsTheStop() = withFixture(canonical = true) { vm, fixture ->
        try {
            val admission = removedUnconfirmed(vm, fixture, "Synthetic words stopped and removed", stopFirst = true)
            fixture.startCanonicalTurn(admission)
            fixture.refuseConnection = false
            compose.waitUntil(45_000) { methodCount(fixture, "session.interrupt") == 1 }
            compose.waitUntil(15_000) { vm.stopWishes.value.isEmpty() }
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("once", 1, methodCount(fixture, "session.interrupt"))
        } finally { fixture.refuseConnection = false; fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /** 494: he removes it while Beacon reconnects and has no connection at all. His Stop goes with the next one. */
    @Test fun removeWhileBeaconReconnectsKeepsTheStop() = withFixture(canonical = true) { vm, fixture ->
        try {
            val admission = removedUnconfirmed(vm, fixture, "Synthetic words removed offline", stopFirst = true) { compose.runOnIdle { field(vm, "client", null) } }
            fixture.startCanonicalTurn(admission)
            fixture.refuseConnection = false
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("no connection yet", 0, methodCount(fixture, "session.interrupt"))
            compose.runOnIdle { field(vm, "client", fixture.client) }
            compose.waitUntil(45_000) { methodCount(fixture, "session.interrupt") == 1 }
        } finally {
            compose.runOnIdle { field(vm, "client", fixture.client) }
            fixture.refuseConnection = false; fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement()
        }
    }

    /** 494: Beacon's own second ask for it still waits for the line when he removes it. The ask then ends without an answer, and his Stop stands. */
    @Test fun removeWhileBeaconAsksAgainKeepsTheStop() = withFixture(canonical = true) { vm, fixture ->
        @Suppress("UNCHECKED_CAST")
        val asks = BeaconViewModel::class.java.getDeclaredField("askJobs").apply { isAccessible = true }.get(vm) as Map<String, Job>
        fun asking() = compose.runOnUiThread { asks.values.any { it.isActive } }
        try {
            // The line opens and then says nothing, so the ask waits instead of failing at once.
            val admission = removedUnconfirmed(vm, fixture, "Synthetic words removed during the ask", stopFirst = true, lineDown = { fixture.holdReady.set(Int.MAX_VALUE) }) {
                assertTrue("the ask is still open", asking())
                compose.runOnIdle { field(vm, "client", null) }
            }
            assertTrue("and outlives the tap", asking())
            fixture.startCanonicalTurn(admission)
            compose.waitUntil(45_000) { !asking() }
            assertEquals("his Stop stands", 1, vm.stopWishes.value.size)
            fixture.holdReady.set(0)
            compose.runOnIdle { field(vm, "client", fixture.client) }
            compose.waitUntil(45_000) { methodCount(fixture, "session.interrupt") == 1 }
        } finally {
            fixture.holdReady.set(0)
            compose.runOnIdle { field(vm, "client", fixture.client) }
            fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement()
        }
    }

    /** 494: stopped, removed, and Hermes still holds it in its queue: it is taken back once and never starts, and nothing is said. */
    @Test fun removeTakesAStoppedQueuedMessageBack() = withFixture(canonical = true) { vm, fixture ->
        val words = "Synthetic words taken back"
        try {
            val admission = removedUnconfirmed(vm, fixture, words, stopFirst = true)
            fixture.refuseConnection = false
            compose.waitUntil(45_000) { fixture.canonicalAdmissions.getValue(admission).string("status") == "terminal" }
            compose.waitUntil(15_000) { vm.stopWishes.value.isEmpty() }
            Thread.sleep(2_000); compose.waitForIdle()
            assertEquals("once", 1, methodCount(fixture, "prompt.cancel"))
            assertEquals("nothing ran", 0, methodCount(fixture, "session.interrupt"))
            assertEquals("no error", "", vm.ui.value.error)
            compose.onAllNodesWithText(words, substring = true).assertCountEquals(0)
        } finally { fixture.refuseConnection = false; fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /** 494: the line is back before Hermes has stored his message, so its list does not name it at first. His Stop waits for it. */
    @Test fun aStoppedMessageHermesListsLateIsStillTakenBack() = withFixture(canonical = true) { vm, fixture ->
        try {
            val admission = removedUnconfirmed(vm, fixture, "Synthetic words listed late", stopFirst = true)
            fixture.listsHeldMessages = false
            val looked = methodCount(fixture, "session.events.since")
            fixture.refuseConnection = false
            compose.waitUntil(45_000) { methodCount(fixture, "session.events.since") > looked }
            Thread.sleep(3_000)
            fixture.listsHeldMessages = true
            compose.waitUntil(20_000) { vm.stopWishes.value.isEmpty() }
            assertEquals("taken back", "cancelled", fixture.canonicalAdmissions.getValue(admission).string("outcome"))
            assertEquals("once", 1, methodCount(fixture, "prompt.cancel"))
        } finally { fixture.refuseConnection = false; fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /** 494: another reply runs in the chat while the message he stopped and removed is taken back. Hermes says the message ended; that reply streams on. */
    @Test fun takingAMessageBackLeavesTheRunningReplyAlone() = withFixture(canonical = true) { vm, fixture ->
        val gate = java.util.concurrent.CountDownLatch(1)
        try {
            fixture.nativeTurnStatus = "working"
            fixture.executingAdmission = "admission-other-client"
            fixture.receiptGate = gate
            val admission = stoppedAndHeld(vm, fixture, "Synthetic words behind another reply", waits = 1)
            @Suppress("UNCHECKED_CAST")
            val removed = BeaconViewModel::class.java.getDeclaredField("removedStops").apply { isAccessible = true }.get(vm) as MutableSet<String>
            compose.runOnIdle { removed += vm.stopWishes.value }
            compose.waitUntil(15_000) { vm.chat.value.streamId == "chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
            fixture.emitNativeEvent("message.delta", json("text" to "Another reply"))
            compose.waitUntil(15_000) { vm.chat.value.liveText == "Another reply" }
            val streams = fixture.liveCollectorSubscriptions.get()
            fixture.receiptGate = null
            gate.countDown()
            compose.waitUntil(20_000) { vm.stopWishes.value.isEmpty() && fixture.canonicalAdmissions.getValue(admission).string("outcome") == "cancelled" }
            fixture.emitNativeEvent("message.delta", json("text" to " goes on"))
            runCatching { compose.waitUntil(8_000) { vm.chat.value.liveText == "Another reply goes on" } }
            assertEquals("the reply streams on, on the same stream", "Another reply goes on" to streams, vm.chat.value.liveText to fixture.liveCollectorSubscriptions.get())
            assertEquals("chat-a", vm.chat.value.streamId)
            assertEquals("and is not stopped", 0, methodCount(fixture, "session.interrupt"))
        } finally { fixture.receiptGate = null; gate.countDown() }
    }

    /** 494: Remove alone is no Stop: a message he only removed is not taken back, and its reply runs. */
    @Test fun removeWithoutStopLeavesTheReplyRunning() = withFixture(canonical = true) { vm, fixture ->
        try {
            val admission = removedUnconfirmed(vm, fixture, "Synthetic words only removed", stopFirst = false)
            fixture.refuseConnection = false
            Thread.sleep(5_000); compose.waitForIdle()
            assertEquals("not taken back", 0, methodCount(fixture, "prompt.cancel"))
            fixture.startCanonicalTurn(admission)
            Thread.sleep(6_000); compose.waitForIdle()
            assertEquals("the reply runs", 0, methodCount(fixture, "session.interrupt"))
        } finally { fixture.refuseConnection = false; fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /** 494: he removes the stopped message while Beacon reconnects, and Hermes then ends the sign-in. The wait ends with it. */
    @Test fun anEndedSignInEndsTheWaitOfRemove() = withFixture(canonical = true) { vm, fixture ->
        try {
            removedUnconfirmed(vm, fixture, "Synthetic words removed before the sign-in ended", stopFirst = true) { compose.runOnIdle { field(vm, "client", null) } }
            assertEquals("Remove waits", 1, vm.stopWishes.value.size)
            val fail = BeaconViewModel::class.java.getDeclaredMethod("fail", Throwable::class.java).apply { isAccessible = true }
            compose.runOnIdle { fail.invoke(vm, dev.hermes.android.data.ApiFailure(401, "Synthetic sign-in ended")) }
            assertFalse(vm.ui.value.authenticated)
            assertTrue("nothing waits", vm.stopWishes.value.isEmpty())
        } finally { fixture.refuseConnection = false; fixture.holdStagingAcknowledgement = false; fixture.releasePromptAcknowledgement() }
    }

    /** 494: he signs out while Beacon waits for the reply he stopped. The wait ends: nothing more is asked. */
    @Test fun signingOutEndsTheStopWait() = withFixture(canonical = true) { vm, fixture ->
        stoppedAndHeld(vm, fixture, "Synthetic words waited for at sign-out", waits = 1)
        compose.waitUntil(15_000) { methodCount(fixture, "prompt.receipt") > 0 }
        val out = compose.runOnIdle { vm.logout() }
        runBlocking { kotlinx.coroutines.withTimeout(30_000) { out.join() } }
        compose.waitUntil(15_000) { vm.stopWishes.value.isEmpty() }
        Thread.sleep(5_000); compose.waitForIdle()
        val asked = methodCount(fixture, "prompt.receipt")
        Thread.sleep(6_000); compose.waitForIdle()
        assertEquals("no more asking", asked, methodCount(fixture, "prompt.receipt"))
    }

    /** 494 S3: Stop while Beacon reconnects during the upload. It needs no connection: the words and photo are back at once and nothing goes later. */
    @Test fun stopDuringAnUploadWorksWhileBeaconReconnects() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val words = "Synthetic words stopped offline"
        try {
            val sent = photoOnItsWay(vm, fixture, words)
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { field(vm, "client", null) }
            compose.onNodeWithTag("message-stop").performClick()
            compose.waitUntil(15_000) { vm.composer.value.text == words }
            assertEquals(sent.draft.attachments.map { it.string("id") }, vm.attachments.value.map { it.string("id") })
            assertNull(runBlocking { app.cache.read(scope, "pending") })
            compose.runOnIdle { field(vm, "client", fixture.client) }
            fixture.holdStagingAcknowledgement = false
            fixture.releaseHeldOnly()
            Thread.sleep(2_000); compose.waitForIdle()
            assertTrue("nothing went", submitParams(fixture).isEmpty())
            assertEquals(words, vm.composer.value.text)
        } finally { compose.runOnIdle { field(vm, "client", fixture.client) }; fixture.holdStagingAcknowledgement = false; fixture.releaseHeldOnly() }
    }

    /** A message set to Send at a reset keeps its place; what he sends meanwhile goes at once, typed or by its row's own Send. */
    @Test fun aScheduledMessageHoldsUpNoLaterOne() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val scheduled = QueuedMessage("Synthetic words for the reset", createdAt = 1L, sendAtMs = System.currentTimeMillis() + 3_600_000L)
        val waiting = QueuedMessage("Synthetic words that wait", createdAt = 2L)
        fun sent() = submitParams(fixture).map { it.toString() }
        fun box(vararg rows: QueuedMessage) {
            runBlocking { app.cache.changeBox(scope) { Draft(queued = rows.toList()) } }
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = rows.toList()) }
        }
        box(scheduled, waiting)
        compose.onNodeWithTag("queue-held:${scheduled.id}", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("queue-send:${waiting.id}").performClick()
        compose.waitUntil(20_000) { sent().any { waiting.text in it } }
        assertTrue("the scheduled one stays", vm.chat.value.queued.any { it.id == scheduled.id && it.state == "queued" })
        compose.onNodeWithTag("queue-held:${scheduled.id}", useUnmergedTree = true).assertExists()
        assertTrue("and is not sent", sent().none { scheduled.text in it })
    }

    /**
     * C (audit 53 S4): a Send at a few seconds ahead comes due while the page stands open and nothing drains the box, so nothing but the
     * composer's own wake changes anything. The word turns to Queue at that moment, and the tap then does what the word said: the timed one goes first.
     */
    @Test fun aMomentThatComesWhileThePageStandsOpenTurnsTheWordAndTheTapQueues() = withFixture { vm, fixture ->
        val before = submitParams(fixture).size
        val scheduled = QueuedMessage("Synthetic words for a moment away", createdAt = 1L,
            sendAtMs = System.currentTimeMillis() + 6_000L)
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(scheduled)) } }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(scheduled)) }
        compose.onNodeWithTag("message-input").performTextInput("Synthetic words that wait their turn")
        // Its moment is ahead, so the row lets his words pass and the button says Send.
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Send")
        // Nothing else touches the page: the word changes because the composer woke once at that moment.
        compose.waitUntil(30_000) {
            runCatching { compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Queue") }.isSuccess
        }
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(20_000) { submitParams(fixture).size > before }
        assertTrue("the timed one goes first", scheduled.text in submitParams(fixture)[before].toString())
        assertTrue("and his words wait behind it", vm.chat.value.queued.any { it.text == "Synthetic words that wait their turn" })
    }

    @Test fun wordsTypedBehindAScheduledMessageGoAtOnce() = withFixture { vm, fixture ->
        val scheduled = QueuedMessage("Synthetic words for the reset", createdAt = 1L, sendAtMs = System.currentTimeMillis() + 3_600_000L)
        runBlocking { app.cache.changeBox(fixture.scope.session("chat-a")) { Draft(queued = listOf(scheduled)) } }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(scheduled)) }
        compose.onNodeWithTag("message-input").performTextInput("Synthetic words sent now")
        // The button says what the tap does.
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Send")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(20_000) { submitParams(fixture).any { "Synthetic words sent now" in it.toString() } }
        assertTrue("the scheduled one stays", vm.chat.value.queued.any { it.id == scheduled.id && it.state == "queued" })
        assertEquals("and only the new words went", 1, submitParams(fixture).size)
    }

    /** 210 S1: the phone's job waits hours for a Send at reset. He leaves while a photo uploads: the job runs now, so Android keeps the upload going. */
    @Test fun aPhotoOnItsWayDoesNotWaitForASendAtReset() = withFixture(canonical = true) { vm, fixture ->
        val scheduler = app.getSystemService(android.app.job.JobScheduler::class.java)
        val id = dev.hermes.android.push.OutboxJob.ID
        try {
            photoOnItsWay(vm, fixture, "Synthetic words before a reset")
            scheduler.cancel(id)
            dev.hermes.android.push.OutboxJob.arm(app, fixture.scope, notBeforeMs = System.currentTimeMillis() + 3 * 3_600_000L)
            assertTrue("the job waits for the reset", requireNotNull(scheduler.getPendingJob(id)).minLatencyMillis > 0L)
            compose.runOnIdle { vm.foreground(false) }
            compose.waitUntil(15_000) { dev.hermes.android.push.OutboxJob.active || (scheduler.getPendingJob(id)?.minLatencyMillis ?: 0L) == 0L }
        } finally {
            fixture.holdStagingAcknowledgement = false; fixture.releaseHeldOnly(); scheduler.cancel(id)
            compose.runOnIdle { vm.foreground(true) }
        }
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
     * 1. Nothing running: the command's message reaches Hermes as the turn.
     * 2. A reply running: Hermes would refuse it, so the command and photo stay in the composer.
     */
    @Test fun aPlanCommandGoesOutWhenIdleAndKeepsItsPhotoWhenBusy() = withFixture { vm, fixture ->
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

            // 2. Both Hermes versions refuse a new plan while the first reply is running.
            compose.waitUntil(15_000) { vm.chat.value.streamId.isNotBlank() && vm.composer.value.text.isBlank() }
            compose.runOnIdle {
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("id" to "00000000-0000-4000-8000-000000000021", "name" to "documents.pdf",
                    "mime" to "application/pdf", "scope_key" to fixture.scope.session("chat-a").key, "staged_base64" to "JVBERi0xLjQK"))
            }
            compose.onNodeWithTag("message-input").performTextInput(typed)
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { vm.ui.value.notice == "Wait for the reply and attachments first." }
            assertEquals(typed, vm.composer.value.text)
            assertEquals("documents.pdf", vm.attachments.value.single().string("name"))
            assertTrue(vm.chat.value.queued.none { it.state == "queued" && it.text == typed })
            assertEquals(1, fixture.requests.count { it.string("method") == "command.dispatch" })
            assertEquals(1, submits(fixture))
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
     * in the box as Not sent with its words and photo, the composer is empty and nothing reached Hermes. Back in front (onStart,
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
            compose.waitUntil(15_000) { vm.chat.value.uncertain.isBlank() }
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

    /** Audit 156: his own send on an older Hermes, never answered, holds nothing in a chat he left: it stays there as it was, and what he queued behind it goes out. */
    @Test fun anUnansweredLegacySendHoldsNothingInAClosedChat() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val behind = savedOfflineRows(fixture).first()
        val send = PendingSend.create(scope, Draft("Sent before he left")).copy(state = "legacy", afterRowId = "20")
        runBlocking { app.cache.write(scope, "pending", send.encode(), true) }
        compose.runOnIdle { vm.drainOfflineOutbox() }
        compose.waitUntil(15_000) { submittedText(fixture).contains(behind.text) }
        assertEquals(UNCONFIRMED_OUTCOME, savedDraftOf(fixture, scope.session)?.queued?.singleOrNull { it.id == send.id }?.outcome)
        assertFalse("and is never sent again", submittedText(fixture).contains("Sent before he left"))
    }

    /** ... and an answer that comes after he left lets what he queued behind that send go out by itself. */
    @Test fun aRowBehindASendAnsweredAfterHeLeftGoesOutByItself() = aRowBehindASendAnsweredAfterHeLeft(canonical = true)
    @Test fun aRowBehindASendOfAnOlderHermesAnsweredAfterHeLeftGoesOutByItself() = aRowBehindASendAnsweredAfterHeLeft(canonical = false)
    private fun aRowBehindASendAnsweredAfterHeLeft(canonical: Boolean) = withFixture(canonical = canonical) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        openWatchedChat(vm)
        fixture.persistTerminalMessages = true
        val row = QueuedMessage("Queued behind it", state = "queued", afterRowId = "")
        fixture.holdPromptAcknowledgement = true
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Sent before he left")); vm.send() }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
            runBlocking { app.cache.changeBox(scope) { (it ?: Draft()).copy(queued = listOf(row)) }; app.cache.write(fixture.scope, OFFLINE_OUTBOX_KIND, org.json.JSONArray(listOf(scope.session)).toString(), true) }
            compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(row)) }
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            // Writing in the next chat lets the phone's copy of the left box in memory go: the saved one decides.
            val boxes = BeaconViewModel::class.java.getDeclaredField("drafts").apply { isAccessible = true }
            compose.runOnIdle { (boxes.get(vm) as MutableMap<*, *>).remove(scope.key) }
        } finally { fixture.releasePromptAcknowledgement() }
        fixture.nativeTurnStatus = "idle"
        if (canonical) fixture.endOwnTurn("chat-a", "Sent before he left", "Synthetic reply")
        runCatching { compose.waitUntil(45_000) { submittedText(fixture).contains(row.text) } }
        // An answer that took over four seconds is asked for again under the same id, which Hermes answers with the message it already holds. A server without ids is never asked again.
        val sent = submitParams(fixture).map { it.string("submission_id") to it.string("text") }.let { if (canonical) it.distinctBy { (id) -> id } else it }
        assertEquals("both went out, each as one message, without his return: $sent", listOf("Sent before he left", row.text), sent.map { it.second })
        assertEquals("chat-b", vm.chat.value.sessionId)
    }

    /** Audit 157: his send's answer is lost, he leaves Beacon and the phone's own job settles it. Back in the chat his next message goes out: nothing waits for the settled one. */
    @Test fun aSendTheJobSettledWhileHeWasAwayHoldsNothingInTheOpenChat() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        openWatchedChat(vm)
        fixture.persistTerminalMessages = true
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.composer(TextFieldValue("Sent in a dead zone")); vm.send() }
        compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
        compose.runOnIdle { vm.foreground(false) }
        fixture.dropHeldAcknowledgements()
        compose.waitUntil(15_000) { sendsBeforeWrite.isEmpty() }
        fixture.endOwnTurn("chat-a", "Sent in a dead zone", "Synthetic reply"); fixture.nativeTurnStatus = "idle"
        assertNotNull("its answer is still open on the phone", runBlocking { app.cache.read(scope, "pending") })
        val job = fixture.client.detached()
        try { runBlocking { dev.hermes.android.push.OutboxDrain(dev.hermes.android.push.SavedOutbox(app.cache), dev.hermes.android.push.BeaconOutboxHermes(job)).sendNext(scope) } }
        finally { job.closeNative() }
        assertNull("the job settled it", runBlocking { app.cache.read(scope, "pending") })
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(20_000) { vm.chat.value.messages.any { it.text == "Synthetic reply" } }
        compose.runOnIdle { vm.composer(TextFieldValue("And the next one")); vm.send() }
        runCatching { compose.waitUntil(20_000) { submittedText(fixture).contains("And the next one") } }
        assertEquals("each went out once", listOf("Sent in a dead zone", "And the next one"), submittedText(fixture))
    }

    /** Audit 158: the job found his message queued at Hermes and saved that. Back in the chat it is Hermes' message with its row, and the reply settles it; nothing waits behind it. */
    @Test fun aSendTheJobFoundQueuedAtHermesIsTakenOverByTheOpenChat() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        openWatchedChat(vm)
        fixture.persistTerminalMessages = true
        fixture.holdPromptAcknowledgement = true
        compose.runOnIdle { vm.composer(TextFieldValue("Sent in a dead zone")); vm.send() }
        compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
        compose.runOnIdle { vm.foreground(false) }
        fixture.dropHeldAcknowledgements()
        compose.waitUntil(15_000) { sendsBeforeWrite.isEmpty() }
        fixture.nativeTurnStatus = "idle"
        val job = fixture.client.detached()
        try { runBlocking { dev.hermes.android.push.OutboxDrain(dev.hermes.android.push.SavedOutbox(app.cache), dev.hermes.android.push.BeaconOutboxHermes(job)).sendNext(scope) } }
        finally { job.closeNative() }
        val kept = requireNotNull(runBlocking { app.cache.read(scope, "pending") }) { "Hermes still holds it, so its record stands" }
        assertEquals(SEND_ADMITTED, PendingSend.decode(scope, kept).state)
        compose.runOnIdle { vm.foreground(true) }
        compose.waitUntil(20_000) { vm.chat.value.uncertain.isBlank() && vm.chat.value.queued.any { it.text == "Sent in a dead zone" && it.state == "accepted" } }
        fixture.endOwnTurn("chat-a", "Sent in a dead zone", "Synthetic reply")
        compose.waitUntil(30_000) { runBlocking { app.cache.read(scope, "pending") } == null }
        compose.runOnIdle { vm.composer(TextFieldValue("And the next one")); vm.send() }
        runCatching { compose.waitUntil(20_000) { submittedText(fixture).contains("And the next one") } }
        // The job asks for the lost answer under the same submission: Hermes answers it with the admission it has, never with a second message.
        val asked = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params") }
        assertEquals("each went out once", listOf("Sent in a dead zone", "And the next one"), asked.distinctBy { it.string("submission_id") }.map { it.string("text") })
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
            fixture.holdPromptOf = "runtime-chat-b"
            val savedDrafts = BeaconViewModel::class.java.getDeclaredField("drafts").apply { isAccessible = true }
            // Each model's look is one resume (F3): both are held, so both go on at the same moment.
            listOf(vm, other).forEachIndexed { index, model ->
                fixture.holdNextResumeOf = "chat-b"
                compose.runOnIdle {
                    @Suppress("UNCHECKED_CAST")
                    (savedDrafts.get(model) as MutableMap<String, Draft>)[scope.key] = Draft(queued = rows)
                    model.drainOfflineOutbox()
                }
                compose.waitUntil(15_000) { fixture.resumedSessionIds().count { it == "chat-b" } > index }
            }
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
        fixture.holdNextResumeOf = "chat-b"
        try {
            compose.runOnIdle { vm.drainOfflineOutbox() }
            compose.waitUntil(15_000) { fixture.hasHeldAcknowledgement() }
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
        identicalInputWhileTheFirstSaveIsHeld(dev.hermes.android.ui.quotedDraft(dev.hermes.android.ui.quoteExcerpt("Which slot?"), "The morning one")) { vm ->
            // Quote in reply carries the owner's own words: a quote-only draft is not sendable. Typing the same reply again and quoting the message rebuilds the sent draft.
            vm.composer(TextFieldValue("The morning one", androidx.compose.ui.text.TextRange(15)))
            vm.quoteInReply("Which slot?")
        }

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
            // The dust stands there from Send to the reply: no call can start in between.
            compose.onAllNodes(hasTestTag("chat-call-beacon") and isEnabled()).assertCountEquals(0)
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

    // ---- F3: the look after a send hands its socket to the stream ----

    /** The app's own socket may stay (it is closed here); any other one still open is a leak. */
    private fun assertNoSocketLeft(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        runCatching { compose.waitUntil(10_000) { compose.runOnUiThread { vm.client?.closeNative() }; fixture.openSockets().isEmpty() } }
        assertEquals("sockets left open: ${fixture.nativeSocketMethods}", emptySet<Int>(), fixture.openSockets())
    }

    /** From Hermes' "queued" to the subscription: one socket and one resume (two of each before, the look's and the stream's). */
    @Test fun aSentMessagesReplyIsFollowedOnTheSocketThatLookedForIt() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val from = fixture.nativeSocketMethods.size
        val admission = startCanonicalTurn(vm, fixture)
        val stream = fixture.liveCollectorSocketId
        val calls = fixture.nativeSocketMethods.drop(from).let { all -> all.drop(all.indexOfFirst { it.second == "prompt.submit" } + 1) }
        val upToStream = calls.take(calls.indexOf(stream to "session.events.since") + 1)
        reportLine("f3 stream=$stream calls=$upToStream")
        assertEquals("one resume, on the stream's own socket: $calls", listOf(stream), upToStream.filter { it.second == "session.resume" }.map { it.first })
        endCanonicalTurn(fixture, admission)
        compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() }
        assertNoSocketLeft(vm, fixture)
    }

    @Test fun stopStraightAfterASendStopsItsReplyOnceAndLeavesNoSocket() = withFixture(canonical = true) { vm, fixture ->
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-stop").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-stop").performClick()
        compose.waitUntil(15_000) { methodCount(fixture, "session.interrupt") > 0 && fixture.liveCollectorSubscriptions.get() > 0 }
        endCanonicalTurn(fixture, fixture.canonicalAdmissions.keys.single())
        compose.waitUntil(15_000) { vm.chat.value.streamId.isBlank() }
        assertEquals("stopped once", 1, methodCount(fixture, "session.interrupt"))
        assertEquals("no error", "", vm.ui.value.error)
        assertNoSocketLeft(vm, fixture)
    }

    /** Each stream's read of its marker is held, so its job is cancelled there, before its own cleanup is in place. */
    @Test fun aStreamCancelledWhileItReadsTheSavedChatClosesTheSocketItTookOver() = withFixture(canonical = true) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        @Suppress("UNCHECKED_CAST") fun <T> held(name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as Map<String, T>
        fun follower() = compose.runOnUiThread { held<dev.hermes.android.data.BeaconClient>("streamClients")[scope.key] }
        val looks = List(2) { requireNotNull(vm.client).detached().also { look -> runBlocking { look.nativeSession("chat-a") } } }
        val gates = List(2) { java.util.concurrent.CountDownLatch(1) }
        val reads = java.util.concurrent.atomic.AtomicInteger()
        app.cache.readKindsForTest = { asked, kinds ->
            if (asked == scope && kinds == listOf(dev.hermes.android.data.RUNNING_TURN_KIND)) gates.getOrNull(reads.getAndIncrement())?.await(30, java.util.concurrent.TimeUnit.SECONDS)
        }
        try {
            looks.forEachIndexed { index, look ->
                compose.runOnUiThread { check(vm.attachStreamForTest(look, scope, "chat-a", 600_000L)) { "The attach did not start" } }
                assertSame("the stream takes the look's client over", look, follower())
                compose.waitUntil(10_000) { reads.get() == index + 1 }
            }
            // The second attach cancelled the first.
            gates[0].countDown()
            compose.waitUntil(10_000) { !looks[0].nativeChatBound("chat-a") }
            assertSame("the newer stream keeps its entry", looks[1], follower())
            assertTrue("and its socket", looks[1].nativeChatBound("chat-a"))
            compose.runOnUiThread { held<Job>("streams").getValue(scope.key).cancel() }
            gates[1].countDown()
            compose.waitUntil(10_000) { !looks[1].nativeChatBound("chat-a") }
            assertNull("no entry is left behind", follower())
        } finally { gates.forEach { it.countDown() }; app.cache.readKindsForTest = null }
        assertNoSocketLeft(vm, fixture)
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
        dev.hermes.android.data.NativeGateway.secureAwaiting = { _, method, _, _ -> notices += method }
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
