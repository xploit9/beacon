package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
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
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.changeBox
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/**
 * queue-design-129 on a real chat screen (synthetic words; no message is ever sent: the states are set as the view model sets them).
 * What a tap will do while a reply runs, the box's marks, the hand-off from the box into the chat (motion on, and none with motion off),
 * the steer quoted in the reply it joined, and the new words fitting at 1.3 text and in Arabic.
 */
@OptIn(ExperimentalTestApi::class)
class QueueDesignUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val rendered = mutableStateOf<BeaconViewModel?>(null)
    private val now = System.currentTimeMillis()
    private val rows = listOf(
        Message("1", "user", "Which flights go to Lisbon on Friday?", sessionId = "chat-a", recordedAt = now - 300_000),
        Message("2", "assistant", "Three options: 07:10, 11:45 and 18:20.", sessionId = "chat-a", recordedAt = now - 290_000),
        Message("3", "user", "Thanks, check the prices for the morning one.", sessionId = "chat-a", recordedAt = now - 60_000),
    )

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

    private fun hardwareTab() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.sendKeySync(android.view.KeyEvent(0L, 0L, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_TAB, 0))
        instrumentation.sendKeySync(android.view.KeyEvent(0L, 0L, android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_TAB, 0))
    }

    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    private fun withChat(language: String = "en", fontScale: Float = 1f, densityScale: Float = 1f, block: (BeaconViewModel) -> Unit) = withFixture(language, fontScale, densityScale) { vm, _ -> block(vm) }

    /** [densityScale] below 1 lays the screen out wider in dp (0.5: about 820 dp on the pool emulators), as a tablet or an unfolded phone. */
    private fun withFixture(language: String = "en", fontScale: Float = 1f, densityScale: Float = 1f, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture()
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val kinds = listOf("pending", "draft", "session", "running-turn", "live:runtime-chat-a", "live:chat-a")
        val priorCache = runBlocking { kinds.associateWith { app.cache.read(scope, it) } }
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
                kinds.forEach { app.cache.delete(scope, it) }
            }
            val admission = checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission)
            fixture.client.markAuthPersisted(admission)
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "cachedOwnerAdmission", admission)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Lisbon trip", raw = snapshot, messages = rows, projectionReady = true)
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            rendered.value = vm
            compose.setContent {
                val density = androidx.compose.ui.platform.LocalDensity.current
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density * densityScale, fontScale),
                    androidx.compose.ui.platform.LocalLayoutDirection provides if (language == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr) {
                    NativeLocalization(language) { BeaconTheme(dark = true) {
                        androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize().background(androidx.compose.material3.MaterialTheme.colorScheme.background)) {
                            rendered.value?.let { ChatScreen(it) }
                        }
                    } }
                }
            }
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            block(vm, fixture)
        } finally {
            compose.mainClock.autoAdvance = true
            fixture.releasePromptAcknowledgement()
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                kinds.forEach { kind -> priorCache[kind]?.let { app.cache.write(scope, kind, it, true) } ?: app.cache.delete(scope, kind) }
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun chat(vm: BeaconViewModel, change: (ChatState) -> ChatState) { compose.runOnIdle { flow<ChatState>(vm, "_chat").value = change(vm.chat.value) }; compose.waitForIdle() }
    private fun draft(vm: BeaconViewModel, text: String) { compose.runOnIdle { flow<TextFieldValue>(vm, "_composer").value = TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length)) }; compose.waitForIdle() }
    private fun replying(vm: BeaconViewModel, queued: List<QueuedMessage> = emptyList(), live: String = "Checking the morning flight on three sites…") {
        runBlocking { app.cache.changeBox(openScope(vm)) { (it ?: Draft()).copy(queued = queued) } }
        chat(vm) { it.copy(streamId = "runtime-chat-a", liveText = live, queued = queued) }
    }

    /** The laid-out text of a node shows every character (no ellipsis, nothing cut at the line end). */
    private fun assertWhole(node: SemanticsNodeInteraction, what: String) {
        val results = mutableListOf<TextLayoutResult>()
        node.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        val layout = results.single()
        val text = layout.layoutInput.text.text
        assertFalse("$what is ellipsized: $text", (0 until layout.lineCount).any { layout.isLineEllipsized(it) })
        assertEquals("$what ends where its text ends: $text", text.length, layout.getLineEnd(layout.lineCount - 1))
    }

    @Test fun whileAReplyRunsTheComposerSaysWhatATapDoes_andOneTapFlipsSteerAndQueue() = withChat { vm ->
        replying(vm)
        draft(vm, "Be concise")
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Steer").assertHasClickAction()
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Steer")
        compose.onNodeWithTag("composer-queue-caption").performClick()
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Queue")
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Queue")
        assertEquals("the draft stays as it was", "Be concise", vm.composer.value.text)
        compose.onNodeWithTag("composer-queue-caption").performClick()
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "steer" }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Steer")
        // Files can only wait: the chip says Queue and cannot be flipped.
        compose.runOnIdle { flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("name" to "passport-scan.jpg", "mime" to "image/jpeg")) }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Queue").assertHasNoClickAction()
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Queue")
        compose.runOnIdle { flow<List<JSONObject>>(vm, "_attachments").value = emptyList() }
        // Nothing typed: no chip (Stop is the trailing button).
        draft(vm, "")
        compose.onAllNodesWithTag("composer-queue-caption").assertCountEquals(0)
    }

    /** Root (steer-129): a steer typed while Hermes asks a question would sit unseen behind its card, so it queues; the composer and the box say so. */
    @Test fun whileHermesAsksAQuestionEverythingTypedQueues() = withChat { vm ->
        val a = QueuedMessage("Also compare hotels near the airport", createdAt = now - 40_000)
        replying(vm, listOf(a))
        chat(vm) { it.copy(clarification = json("clarify_id" to "qd-question", "question" to "Which day suits you?", "choices" to org.json.JSONArray().put("Friday").put("Saturday"))) }
        draft(vm, "Under 300 euros")
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Queue").assertHasNoClickAction()
        compose.onNodeWithTag("message-send").assertContentDescriptionEquals("Queue")
        compose.onAllNodesWithTag("queue-steer:${a.id}").assertCountEquals(0)
        compose.onNodeWithTag("queue-row:${a.id}").assertExists()
        chat(vm) { it.copy(clarification = null) }
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Steer")
        compose.onNodeWithTag("queue-steer:${a.id}").assertExists()
    }

    private fun boxOrder(vm: BeaconViewModel) = queueBoxItems(vm.chat.value.queued).map { it.text }
    private fun posted(fixture: NativeExperienceFixture) = fixture.requests.count { it.string("method") in setOf("prompt.submit", "session.steer") }

    /** Root msg_738748c33d3f: a long-press lifts a waiting message and a drag puts it elsewhere in line; the order is saved and nothing is posted. */
    @Test fun aLongPressAndDragPutsAMessageElsewhereInLine_andPostsNothing() = withFixture { vm, fixture ->
        val a = QueuedMessage("First waiting message", createdAt = now - 40_000)
        val b = QueuedMessage("Second waiting message", createdAt = now - 30_000)
        val c = QueuedMessage("Third waiting message", createdAt = now - 20_000)
        replying(vm, listOf(a, b, c))
        val before = posted(fixture)
        val row = compose.onNodeWithTag("queue-row:${c.id}").fetchSemanticsNode().boundsInRoot.height
        val words = compose.onNodeWithTag("queue-edit:${c.id}")
        words.performTouchInput { down(center) }
        compose.mainClock.advanceTimeBy(android.view.ViewConfiguration.getLongPressTimeout() + 150L)
        // One step for each drawn frame, as under a finger: all 24 in one burst can end before the row has followed them.
        repeat(24) { words.performTouchInput { moveBy(androidx.compose.ui.geometry.Offset(0f, -row * 2.2f / 24)); advanceEventTime(32) } }
        words.performTouchInput { up() }
        compose.waitUntil(15_000) { boxOrder(vm).first() == "Third waiting message" }
        assertEquals(listOf("Third waiting message", "First waiting message", "Second waiting message"), boxOrder(vm))
        val saved = runBlocking { app.cache.read(fixture.scope.session("chat-a"), "draft") }?.let(Draft::decode)
        assertEquals("the new order is saved with the draft", boxOrder(vm), saved?.let { queueBoxItems(it.queued).map { q -> q.text } })
        assertEquals("a move posts nothing", before, posted(fixture))
        assertEquals("the box keeps its set of times", listOf(a, b, c).map { it.createdAt }, queueBoxItems(vm.chat.value.queued).map { it.createdAt })
        // TalkBack moves it back one place at a time.
        compose.onNodeWithTag("queue-edit:${c.id}").performCustomAccessibilityActionWithLabel("Move down")
        compose.waitUntil(15_000) { boxOrder(vm)[1] == "Third waiting message" }
        compose.onNodeWithTag("queue-edit:${a.id}").performCustomAccessibilityActionWithLabel("Move down")
        compose.waitUntil(15_000) { boxOrder(vm)[1] == "First waiting message" }
        assertEquals(listOf("Third waiting message", "First waiting message", "Second waiting message"), boxOrder(vm))
        assertEquals("still nothing posted", before, posted(fixture))
    }

    /** Root (28 Dec): a waiting or refused row is one named, focusable control for Tab, keyboard and TalkBack; the refused menu stays. */
    @Test fun aWaitingOrRefusedRowHasOneNamedFocusableControl() = try { withFixture { vm, _ ->
        val waiting = QueuedMessage("Wait by the gate", createdAt = now - 50_000)
        val refused = QueuedMessage("Book a window seat", state = "settled", outcome = "cancelled", createdAt = now - 40_000)
        replying(vm, listOf(waiting, refused))
        compose.onNodeWithTag("queue-steer:${waiting.id}").assertExists()
        compose.onNodeWithTag("queue-retry:${refused.id}").assertExists()
        fun focusWithTab(item: QueuedMessage) {
            compose.onNodeWithTag("queue-remove:${item.id}").performSemanticsAction(SemanticsActions.RequestFocus)
            compose.onNodeWithTag("queue-remove:${item.id}").assertIsFocused()
            var tabs = 0
            while (tabs < 4 && runCatching { compose.onNodeWithTag("queue-edit:${item.id}").assertIsFocused() }.isFailure) {
                hardwareTab()
                compose.waitForIdle()
                tabs++
            }
            assertTrue("the row's named control is reached with Tab after $tabs tabs", tabs in 1..3)
            compose.onNodeWithTag("queue-edit:${item.id}").assertIsFocused()
                .assertContentDescriptionEquals("Edit ${item.text}").assertHasClickAction()
        }
        // Under a finger Android gives a button no focus: this is a person with a keyboard.
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        focusWithTab(waiting)
        // Keyboard activation goes to the same named node (the composer takes its words and the row leaves the box).
        compose.onNodeWithTag("queue-edit:${waiting.id}").performKeyInput { pressKey(Key.Enter) }
        compose.waitUntil(15_000) { vm.composer.value.text == waiting.text }
        focusWithTab(refused)
        // The refused row's long-press menu is named for TalkBack, still opens, and its copy action still works.
        assertEquals("Message actions", compose.onNodeWithTag("queue-edit:${refused.id}").fetchSemanticsNode().config[SemanticsActions.OnLongClick].label)
        compose.onNodeWithTag("queue-edit:${refused.id}").performTouchInput { longClick() }
        compose.onNodeWithTag("message-copy:${refused.id}").assertIsDisplayed()
        compose.onNodeWithTag("message-copy:${refused.id}").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:${refused.id}").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("queue-edit:${refused.id}").assertExists()
    } } finally { InstrumentationRegistry.getInstrumentation().setInTouchMode(true) }

    /** Advisor's case: a message that went back to the box (a refused steer) and goes again is drawn once: its bubble, never also a sending row. */
    @Test fun aMessageThatCameBackAndGoesAgainIsDrawnOnce() = animations("1") {
        withChat { vm ->
            val a = QueuedMessage("Also compare hotels near the airport", createdAt = now - 40_000)
            replying(vm, listOf(a))
            chat(vm) { it.copy(queued = listOf(a.copy(state = "sending", kind = "steer", afterRowId = "3"))) }
            chat(vm) { it.copy(queued = listOf(a.copy(state = "queued", kind = "queue"))) }
            compose.onNodeWithTag("queue-row:${a.id}").assertExists()
            chat(vm) { it.copy(queued = listOf(a.copy(state = "sending", kind = "steer", afterRowId = "3"))) }
            chat(vm) { it.copy(queued = listOf(a.copy(state = "accepted", kind = "steer", afterRowId = "3", sentAt = now))) }
            compose.onAllNodesWithTag("queue-departing:${a.id}", useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodesWithTag("queue-row:${a.id}").assertCountEquals(0)
            compose.onNodeWithTag("queued-message:${a.id}").assertExists()
            compose.onAllNodesWithText("Also compare hotels near the airport").assertCountEquals(1)
        }
    }

    /** Advisor's case: Undo belongs to the chat the message was removed from; another chat never shows it. */
    @Test fun undoStaysWithTheChatItCameFrom() = withChat { vm ->
        val a = QueuedMessage("Remove me here", createdAt = now - 40_000)
        replying(vm, listOf(a))
        compose.onNodeWithTag("queue-remove:${a.id}").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == a.id } }
        compose.onNodeWithTag("queue-undo").assertExists()
        chat(vm) { it.copy(sessionId = "chat-b", title = "Another chat", streamId = "", liveText = "", queued = emptyList()) }
        compose.onAllNodesWithTag("queue-undo").assertCountEquals(0)
    }

    /** A swipe toward the row's start removes it; Undo puts it back exactly as it was. */
    @Test fun aSwipeRemovesAMessage_andUndoBringsItBack() = withFixture { vm, fixture ->
        val a = QueuedMessage("Swipe me away", createdAt = now - 40_000)
        val b = QueuedMessage("Stay in line", createdAt = now - 30_000)
        replying(vm, listOf(a, b))
        val before = posted(fixture)
        compose.onNodeWithTag("queue-row:${a.id}").performTouchInput { swipeLeft(startX = right - 8f, endX = left + 8f, durationMillis = 300) }
        compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == a.id } }
        compose.onNodeWithTag("queue-undo").assertIsDisplayed()
        compose.onNodeWithTag("queue-undo-button").performClick()
        compose.waitUntil(15_000) { vm.chat.value.queued.any { it.id == a.id } }
        assertEquals("back exactly as it was", a, vm.chat.value.queued.single { it.id == a.id })
        assertEquals(listOf("Swipe me away", "Stay in line"), boxOrder(vm))
        compose.onAllNodesWithTag("queue-undo").assertCountEquals(0)
        assertEquals("nothing posted", before, posted(fixture))
    }

    /** Root msg_a9622bf3c1e8: while the first message is on its way (or in doubt), Send stays on and reads Queue: the tap waits in the box behind it. */
    @Test fun whileTheFirstMessageIsOnItsWaySendStaysOnAndQueues() = withChat { vm ->
        val first = QueuedMessage("Book the morning flight", state = "sending", createdAt = now - 2_000, afterRowId = "3")
        chat(vm) { it.copy(queued = listOf(first), uncertain = "pending-first-send", status = "Sending") }
        draft(vm, "And a window seat")
        compose.onNodeWithTag("message-send").assertIsEnabled().assertContentDescriptionEquals("Queue")
        compose.onNodeWithTag("composer-queue-caption").assertTextEquals("Queue").assertHasNoClickAction()
        // In doubt (the send's outcome is not known yet): the same.
        chat(vm) { it.copy(status = "") }
        compose.onNodeWithTag("message-send").assertIsEnabled().assertContentDescriptionEquals("Queue")
        chat(vm) { it.copy(uncertain = "", status = "", queued = emptyList()) }
        compose.onNodeWithTag("message-send").assertIsEnabled().assertContentDescriptionEquals("Send")
    }

    @Test fun theBoxNumbersWaitingMessagesInSendOrder_andMarksTheOthers() = withChat { vm ->
        val a = QueuedMessage("Also compare hotels near the airport", createdAt = now - 40_000)
        val refused = QueuedMessage("Only direct flights, please", state = "settled", outcome = "cancelled", createdAt = now - 30_000)
        val b = QueuedMessage("Remind me to pack a charger", createdAt = now - 20_000)
        val offline = QueuedMessage("Running late, start without me", state = "queued", outcome = OFFLINE_OUTCOME, createdAt = now - 10_000)
        replying(vm, listOf(a, refused, b, offline))
        runCatching { compose.onNodeWithTag("queue-header").assertExists() }.onFailure { compose.onNodeWithTag("queue-box").printToLog("QD-BOX", maxDepth = 6); throw it }
        compose.onNodeWithTag("queue-header").assertContentDescriptionEquals("Queued, 4")
        compose.onNode(hasText("1") and hasAnyAncestor(hasTestTag("queue-row:${a.id}")), useUnmergedTree = true).assertExists()
        compose.onNode(hasText("2") and hasAnyAncestor(hasTestTag("queue-row:${b.id}")), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("queue-steer:${a.id}").assertIsDisplayed()
        compose.onNodeWithTag("queue-retry:${refused.id}").assertIsDisplayed()
        compose.onAllNodesWithTag("queue-retry:${offline.id}").assertCountEquals(0)
        compose.onNodeWithTag("queue-not-sent:${refused.id}", useUnmergedTree = true).assertTextEquals("Not sent")
        // This phone is connected, so the row that waits for the box to drain says Waiting; Offline stands only beside the offline line (QueueBoxUiTest).
        compose.onNodeWithTag("queue-not-sent:${offline.id}", useUnmergedTree = true).assertTextEquals("Waiting")
        // TalkBack: the whole words (as on the base build), "Edit <words>", the action, then Remove.
        compose.onNodeWithTag("queue-edit:${a.id}").assertContentDescriptionEquals("Edit Also compare hotels near the airport").assertHasClickAction()
        compose.onNodeWithTag("queue-remove:${a.id}").assertContentDescriptionEquals("Remove Also compare hotels near the airport")
        // No pencil any more: Edit is the tap on the words.
        compose.onAllNodes(hasContentDescription("Edit") and hasAnyAncestor(hasTestTag("queue-box"))).assertCountEquals(0)
    }

    private fun handOff(motion: Boolean, language: String = "en") = animations(if (motion) "1" else "0") {
        withChat(language = language) { vm ->
            val a = QueuedMessage(if (language == "ar") "قارن أيضًا الفنادق القريبة من المطار" else "Also compare hotels near the airport", createdAt = now - 40_000)
            replying(vm, listOf(a))
            val row = rect("queue-row:${a.id}")
            val screen = compose.onRoot().fetchSemanticsNode().size.width.toFloat()
            compose.mainClock.autoAdvance = false
            // Steer, as the view model claims it: the row leaves the box and its bubble enters the chat, still sending.
            compose.runOnUiThread { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(a.copy(state = "sending", kind = "steer", afterRowId = "3"))) }
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            val ghosts = compose.onAllNodesWithTag("hand-off-ghost:${a.id}", useUnmergedTree = true)
            if (!motion) {
                ghosts.assertCountEquals(0)
                // Owner 2 Dec: motion off keeps the row as a still line while the message sends; the chat already shows its bubble.
                compose.onNodeWithTag("queue-departing:${a.id}", useUnmergedTree = true).assertExists()
                compose.onNodeWithTag("queued-message:${a.id}").assertExists()
                compose.runOnUiThread { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(a.copy(state = "accepted", kind = "steer", afterRowId = "3", sentAt = now))) }
                assertTrue("the still line goes once Hermes has it", framesUntil { !anyShown("queue-departing:${a.id}") })
            } else {
                // While Hermes takes it, it stays in the tray with its running line; nothing flies yet.
                compose.onNodeWithTag("queue-departing:${a.id}", useUnmergedTree = true).assertExists()
                ghosts.assertCountEquals(0)
                // Hermes took it: it lifts off.
                compose.runOnUiThread { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(a.copy(state = "accepted", kind = "steer", afterRowId = "3", sentAt = now))) }
                assertTrue("it flies once Hermes has it", framesUntil { ghostShown(a.id) })
                compose.mainClock.advanceTimeBy(160)
                frame("$language-flight-mid")
                val mid = rect("hand-off-ghost:${a.id}")
                // REVIEW-5LANES-129 #10: in Arabic the zero-size flight layer sat at the screen's far edge, so the ghost flew off screen.
                assertTrue("mid-flight the ghost is on screen ($language): $mid, screen 0..$screen", mid.left >= -1f && mid.right <= screen + 1f)
                assertTrue("the ghost rises out of the tray toward the chat: row ${row.top}, ghost ${mid.top}", mid.top < row.top - 8f)
                var last = mid
                var bubble = rect("queued-bubble:${a.id}")
                var frames = 0
                while (ghostShown(a.id) && frames++ < 120) { last = rect("hand-off-ghost:${a.id}"); bubble = rect("queued-bubble:${a.id}"); compose.mainClock.advanceTimeByFrame() }
                assertTrue("it lands on its own bubble ($language): last flying frame $last, bubble $bubble",
                    abs(last.left - bubble.left) <= 6f && abs(last.top - bubble.top) <= 6f && abs(last.right - bubble.right) <= 6f && abs(last.bottom - bubble.bottom) <= 6f)
                compose.mainClock.advanceTimeBy(700)
                compose.onAllNodesWithTag("hand-off-ghost:${a.id}", useUnmergedTree = true).assertCountEquals(0)
                compose.onAllNodesWithTag("queue-departing:${a.id}", useUnmergedTree = true).assertCountEquals(0)
                compose.onNodeWithTag("queued-bubble:${a.id}", useUnmergedTree = true).assertExists()
            }
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            compose.onAllNodesWithTag("queue-row:${a.id}").assertCountEquals(0)
            compose.onAllNodesWithText(a.text).assertCountEquals(1)
        }
    }

    @Test fun aMessageLeavingTheBoxFliesIntoItsBubble() = handOff(motion = true)
    @Test fun inArabicAMessageLeavingTheBoxFliesOntoItsBubble() = handOff(motion = true, language = "ar")

    private fun ghostShown(id: String) = compose.onAllNodesWithTag("hand-off-ghost:$id", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    /** One look at the tree for any of [tags] (each fetch costs real time inside a timed loop). */
    private fun anyShown(vararg tags: String) =
        compose.onAllNodes(tags.map { hasTestTag(it) }.reduce { a, b -> a or b }, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    /**
     * [anyShown] as the last stepped frame left the screen, read on the UI thread without first waiting for Compose to go idle. fetchSemanticsNodes
     * waits for idle before it reads (ui-test 1.9.4 AndroidTestOwner.getRoots), and with the clock stepped by hand that wait held the next frame back
     * (pre-reds-send diag2: 150-180 ms after the tap), so a tap was measured slower than the screen draws it.
     */
    private fun drawnNow(vararg tags: String): Boolean = compose.runOnUiThread {
        fun android.view.View.roots(): List<androidx.compose.ui.node.RootForTest> = (this as? androidx.compose.ui.node.RootForTest)?.let(::listOf)
            ?: (this as? android.view.ViewGroup)?.let { group -> (0 until group.childCount).flatMap { group.getChildAt(it).roots() } }.orEmpty()
        fun androidx.compose.ui.semantics.SemanticsNode.has(): Boolean = config.getOrNull(SemanticsProperties.TestTag) in tags || children.any { it.has() }
        compose.activity.window.decorView.roots().any { it.semanticsOwner.unmergedRootSemanticsNode.has() }
    }
    /** A node's place, unclipped: boundsInRoot clips, so a ghost placed off screen would read as an empty rect. */
    private fun rect(tag: String): Rect = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().let { node ->
        Rect(node.positionInRoot, androidx.compose.ui.geometry.Size(node.size.width.toFloat(), node.size.height.toFloat()))
    }
    /** How far the 2 dp line at the bubble foot stands out from the fill above it: the motion-off still line. */
    private fun stillLineContrast(image: android.graphics.Bitmap, bubble: Rect): Int {
        val d = compose.density.density
        val yLine = (bubble.bottom - 1.5f * d).toInt().coerceIn(0, image.height - 1)
        val yFill = (bubble.bottom - 4f * d).toInt().coerceIn(0, image.height - 1)
        val from = (bubble.left + bubble.width * .25f).toInt()
        val to = (bubble.right - bubble.width * .25f).toInt()
        var total = 0L
        for (x in from..to) {
            val line = image.getPixel(x, yLine)
            val fill = image.getPixel(x, yFill)
            total += abs(android.graphics.Color.red(line) - android.graphics.Color.red(fill)) +
                abs(android.graphics.Color.green(line) - android.graphics.Color.green(fill)) +
                abs(android.graphics.Color.blue(line) - android.graphics.Color.blue(fill))
        }
        return (total / (to - from + 1)).toInt()
    }
    /** The screen as drawn now (the clock may be paused mid-motion), kept with the lane's captures under files/queue-design-shots/motion-frames. */
    private fun frame(name: String): android.graphics.Bitmap {
        val image = compose.onRoot().captureToImage().asAndroidBitmap()
        val dir = java.io.File(app.filesDir, "queue-design-shots/motion-frames").apply { mkdirs() }
        java.io.File(dir, "$name.png").outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        return image
    }
    private fun draftLock(vm: BeaconViewModel) =
        BeaconViewModel::class.java.getDeclaredField("draftWriteLock").apply { isAccessible = true }.get(vm) as kotlinx.coroutines.sync.Mutex
    private fun submits(fixture: NativeExperienceFixture) = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("text") }
    /** A large file kept on the phone for a waiting message (ChatAttachmentStore), as a send leaves it. */
    private fun keptFile(name: String): Pair<java.io.File, JSONObject> {
        val id = java.util.UUID.randomUUID().toString()
        val source = java.io.File(app.cacheDir, "queue-design-kept-$id").apply { writeBytes(ByteArray(64 * 1024) { 7 }) }
        return ChatAttachmentStore.adopt(source, id) to json("id" to id, "name" to name, "mime" to "application/pdf", "size" to 64 * 1024, "staged_file" to true)
    }
    private fun startATurn(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        compose.runOnIdle { vm.setBusySendAction("queue") }
        compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { vm.chat.value.streamId == "runtime-chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
        fixture.emitNativeEvent("message.delta", json("text" to "Existing live output"))
        compose.waitUntil(15_000) { vm.chat.value.liveText == "Existing live output" }
    }
    /** Steps the paused clock frame by frame (real time passing for the view model's own work) until [done]. */
    private fun framesUntil(done: () -> Boolean): Boolean {
        repeat(400) { compose.mainClock.advanceTimeByFrame(); if (done()) return true; Thread.sleep(10) }
        return false
    }

    /**
     * The real paths, not states set by hand: a Steer tap on a box row (steerQueued) and a steer typed and sent while the reply runs (submitBusy)
     * both reach their bubble through the hand-off. The fixture holds Hermes' answer, so the bubble is still "sending" while it flies.
     */
    @Test fun aRealSteerTapAndATypedSteerBothFlyIntoTheChat() = animations("1") {
        withFixture { vm, fixture ->
            fixture.steerStatus = "queued"
            compose.runOnIdle { vm.setBusySendAction("queue") }
            compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
            compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
            compose.waitUntil(15_000) { vm.chat.value.streamId == "runtime-chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
            fixture.emitNativeEvent("message.delta", json("text" to "Existing live output"))
            compose.waitUntil(15_000) { vm.chat.value.liveText == "Existing live output" }
            compose.onNodeWithTag("message-input").performTextInput("Please focus on cost")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Please focus on cost" && it.state == "queued" } }
            val queued = vm.chat.value.queued.single { it.text == "Please focus on cost" }.id
            compose.onNodeWithTag("queue-steer:$queued").assertIsDisplayed()
            fixture.holdSteerAcknowledgement = true
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag("queue-steer:$queued").performClick()
            assertTrue("a Steer tap flies its row into the chat", framesUntil { ghostShown(queued) })
            assertTrue("and lands", framesUntil { !ghostShown(queued) })
            compose.mainClock.autoAdvance = true
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { vm.chat.value.queued.single { it.id == queued }.state == "accepted" }
            compose.runOnIdle { vm.setBusySendAction("steer") }
            compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "steer" }
            compose.onNodeWithTag("message-input").performTextInput("Be concise")
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag("message-send").performClick()
            assertTrue("the typed steer is taken", framesUntil { vm.chat.value.queued.any { it.text == "Be concise" && it.kind == "steer" } })
            val typed = vm.chat.value.queued.single { it.text == "Be concise" }.id
            assertTrue("a typed steer flies from the composer into the chat", framesUntil { ghostShown(typed) })
            assertTrue("and lands", framesUntil { !ghostShown(typed) })
            compose.mainClock.autoAdvance = true
            fixture.releasePromptAcknowledgement()
            compose.waitForIdle()
            assertEquals("each steer was posted once", 2, fixture.requests.count { it.string("method") == "session.steer" })
            compose.onAllNodesWithText("Please focus on cost").assertCountEquals(1)
            compose.onAllNodesWithText("Be concise").assertCountEquals(1)
        }
    }
    @Test fun withMotionOffAMessageLeavingTheBoxIsInTheChatAtOnce() = handOff(motion = false)

    @Test fun theReplyQuotesTheSteerItTook_untilItEnds() = withChat { vm ->
        val steer = QueuedMessage("Only direct flights, please", state = "sending", kind = "steer", createdAt = now - 3_000, afterRowId = "3")
        replying(vm, listOf(steer))
        compose.onAllNodesWithTag("steer-quote:${steer.id}").assertCountEquals(0)
        replying(vm, listOf(steer.copy(state = "accepted", sentAt = now)), live = "Checking the morning flight on three sites… Looking at direct flights only.")
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("steer-quote:${steer.id}"))
        compose.onNodeWithTag("steer-quote:${steer.id}").assertIsDisplayed().assertContentDescriptionEquals("Steer: Only direct flights, please")
        compose.onNode(hasTestTag("steer-marker:${steer.id}") and hasAnyAncestor(hasTestTag("queued-message:${steer.id}")), useUnmergedTree = true).assertExists()
        chat(vm) { it.copy(streamId = "", liveText = "") }
        compose.onAllNodesWithTag("steer-quote:${steer.id}").assertCountEquals(0)
    }

    /**
     * Doherty (owner's reference, Root msg_dd4c5f07ab49): a tap shows its response within 400 ms. Measured in real time on the device's normal
     * clock (the frame-stepped tests above pause it): tap -> the row's running line or its ghost or bubble (Steer on a box row), tap -> the
     * steer's ghost or bubble (a steer typed and sent), tap -> the new row in the tray (Queue). Nothing in these paths waits on the network:
     * each shows before its post (steerQueued, submitBusy).
     */
    @Test fun eachTapShowsItsResponseWithin400ms() = animations("1") {
        withFixture { vm, fixture ->
            fixture.steerStatus = "queued"
            compose.runOnIdle { vm.setBusySendAction("queue") }
            compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "queue" }
            compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { vm.chat.value.streamId == "runtime-chat-a" && fixture.liveCollectorSubscriptions.get() > 0 }
            fixture.emitNativeEvent("message.delta", json("text" to "Existing live output"))
            compose.waitUntil(15_000) { vm.chat.value.liveText == "Existing live output" }
            // performClick waits for Compose to go idle, and the tray's entry and the sending hold keep it busy for a second; so the clock is
            // paused for the tap and frames are stepped at the screen's own pace (16 ms of real time each) until the change is on screen
            // ([drawnNow]: checked between frames without an idle wait of its own).
            // The tap's own instant: the view model's time below is read from it, not from before the wait for the button.
            var tapAt = 0L
            fun timed(target: String, visible: () -> Boolean): Long {
                // The button is on screen (clock running) before the clock stops for the tap.
                compose.waitUntil(15_000) { compose.onAllNodesWithTag(target).fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                // The screen's last change is drawn before the tap, so the time is the tap's own: the tray's first full draw can keep the RenderThread
                // busy (fixrev-queue2 trace: one-time GPU shader compiles on the emulator's software GPU, 200-430 ms), and waitForIdle does not wait for it.
                Thread.sleep(600); compose.waitForIdle()
                val node = compose.onNodeWithTag(target)
                compose.mainClock.autoAdvance = false
                try {
                    val start = System.nanoTime()
                    tapAt = start
                    node.performClick()
                    var frames = 0
                    while (!visible() && frames++ < 300) { compose.mainClock.advanceTimeByFrame(); Thread.sleep(16) }
                    return (System.nanoTime() - start) / 1_000_000
                } finally { compose.mainClock.autoAdvance = true; compose.waitForIdle() }
            }
            // How long the view model itself takes to change the message (its saving before any post, steer-129's part), seen from the same tap.
            var stateAt = 0L
            fun watchState(changed: () -> Boolean) = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                while (!changed()) kotlinx.coroutines.delay(2)
                stateAt = (System.nanoTime() - tapAt) / 1_000_000
            }
            compose.onNodeWithTag("message-input").performTextInput("Please focus on cost")
            val screenBusy = kotlinx.coroutines.CompletableDeferred<Unit>()
            val screenRelease = kotlinx.coroutines.CompletableDeferred<Unit>()
            val screenSave = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                app.cache.edit {
                    write(fixture.scope, "screens:queue-timing", json("screen" to " ".repeat(4 * 1024 * 1024)).toString())
                    screenBusy.complete(Unit)
                    screenRelease.await()
                    delete(fixture.scope, "screens:queue-timing")
                }
            }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { screenBusy.await() } }
            val queueWatch = watchState { vm.savingQueueRow() != null }
            val queueMs = try {
                timed("message-send") { vm.savingQueueRow()?.let { drawnNow("queue-row:${it.id}") } == true }
            } finally { screenRelease.complete(Unit) }
            runBlocking { kotlinx.coroutines.withTimeout(15_000) { queueWatch.join(); screenSave.join() } }
            val queueStateMs = stateAt
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Please focus on cost" } }
            val queued = vm.chat.value.queued.single { it.text == "Please focus on cost" }.id
            fixture.holdSteerAcknowledgement = true
            val steerWatch = watchState { vm.chat.value.queued.any { it.id == queued && it.state != "queued" } }
            val steerMs = timed("queue-steer:$queued") { drawnNow("queue-sending:$queued", "queue-departing:$queued", "hand-off-ghost:$queued", "queued-bubble:$queued") }
            runBlocking { steerWatch.join() }
            val steerStateMs = stateAt
            fixture.releasePromptAcknowledgement()
            compose.waitUntil(15_000) { vm.chat.value.queued.single { it.id == queued }.state == "accepted" }
            compose.runOnIdle { vm.setBusySendAction("steer") }
            compose.waitUntil(15_000) { vm.preferences.value.busySendAction == "steer" }
            compose.onNodeWithTag("message-input").performTextInput("Be concise")
            compose.waitForIdle()
            val typedWatch = watchState { vm.chat.value.queued.any { it.text == "Be concise" } }
            val typedMs = timed("message-send") {
                vm.chat.value.queued.firstOrNull { it.text == "Be concise" }?.let { drawnNow("hand-off-ghost:${it.id}", "queued-bubble:${it.id}") } == true }
            runBlocking { typedWatch.join() }
            val typedStateMs = stateAt
            android.util.Log.i("QD", "QD_LATENCY queue_tap_to_row_ms=$queueMs (view model $queueStateMs) steer_tap_to_visible_ms=$steerMs (view model $steerStateMs) " +
                "typed_steer_tap_to_visible_ms=$typedMs (view model $typedStateMs)")
            // REVIEW-5LANES-129 #11: the bound is the Doherty threshold itself (quiet emulator: 187 / 364 / 237 ms, QUEUE-DESIGN-REPORT section 6).
            assertTrue("Steer tap -> visible in $steerMs ms", steerMs < 400)
            assertTrue("Queue tap -> row in $queueMs ms (queue state at $queueStateMs ms)", queueMs < 400)
            assertTrue("typed steer tap -> visible in $typedMs ms", typedMs < 400)
        }
    }

    // ---------------------------------------------------------------- fixrev-queue (REVIEW-5LANES-129 findings 5, 7, 10, 11)

    /**
     * MUST 5, the device case: Undo tapped while the Remove still waits for storage (the draft lock is held) keeps the message and its file.
     * The base build found no removal record yet, cleared the Undo, and the Remove then went through, file and all.
     */
    @Test fun undoTappedWhileTheRemoveWaitsForStorageKeepsTheMessageAndItsFile() = withChat { vm ->
        val (file, attachment) = keptFile("Synthetic undo report.pdf")
        val a = QueuedMessage("Synthetic undo check", listOf(attachment), createdAt = now - 40_000)
        try {
            replying(vm, listOf(a))
            runBlocking { vm.checkpointNow() }
            compose.onNodeWithTag("queue-remove:${a.id}").assertExists()
            val lock = draftLock(vm)
            runBlocking { lock.lock() }
            try {
                compose.onNodeWithTag("queue-remove:${a.id}").performClick()
                compose.onNodeWithTag("queue-undo-button").assertIsDisplayed()
                assertTrue("the Remove is still waiting for storage", vm.chat.value.queued.any { it.id == a.id })
                compose.onNodeWithTag("queue-undo-button").performClick()
            } finally { lock.unlock() }
            Thread.sleep(1_000); compose.waitForIdle()
            // Compared as written: the row comes back from its saved copy, whose file entry is a new JSONObject (it has no equals).
            assertEquals("the message stays exactly as it was", "$a", "${vm.chat.value.queued.singleOrNull { it.id == a.id }}")
            compose.onNodeWithTag("queue-row:${a.id}").assertExists()
            compose.onAllNodesWithTag("queue-undo").assertCountEquals(0)
            Thread.sleep(QUEUE_UNDO_HOLD_MS + 2_000)
            assertTrue("its file stays", file.isFile)
            assertEquals("$a", "${vm.chat.value.queued.singleOrNull { it.id == a.id }}")
        } finally { file.delete() }
    }

    /** MUST 5: a row the drain claims while its Remove waits for storage is not removed, and no "Removed." stays up for it. */
    @Test fun aRowClaimedWhileItsRemoveWaitsShowsNoRemovedNotice() = withChat { vm ->
        val a = QueuedMessage("Synthetic claimed check", createdAt = now - 40_000)
        replying(vm, listOf(a))
        runBlocking { vm.checkpointNow() }
        val lock = draftLock(vm)
        // The test clock is paused: an idle wait would run any screen timer (the base build's 5 s Undo) in virtual time and hide what shows.
        compose.mainClock.autoAdvance = false
        runBlocking { lock.lock() }
        try {
            compose.onNodeWithTag("queue-remove:${a.id}").performClick()
            repeat(3) { compose.mainClock.advanceTimeByFrame() }
            // Meanwhile a steer claims it, saved as updateQueued saves a claim (the saved row is what the waiting write then reads).
            val claimed = a.copy(state = "sending", kind = "steer", afterRowId = "3")
            runBlocking { app.cache.changeBox(openScope(vm)) { it?.copy(queued = listOf(claimed)) } }
            compose.runOnUiThread { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(claimed)) }
        } finally { lock.unlock() }
        try {
            Thread.sleep(1_000)
            repeat(5) { compose.mainClock.advanceTimeByFrame() }
            assertEquals("not removed: it is on its way", "sending", vm.chat.value.queued.singleOrNull { it.id == a.id }?.state)
            compose.onAllNodesWithTag("queue-undo").assertCountEquals(0)
        } finally { compose.mainClock.autoAdvance = true }
    }

    /**
     * #11: a box pill the view model refuses at once (Send while the first prompt is still unconfirmed and no stream is attached) leaves the row
     * as it was in the very next frame, its controls and all, with motion on or off. The base build hid them for 1.5 s behind a "going" look.
     */
    private fun refusedPillTap(motion: Boolean) = animations(if (motion) "1" else "0") {
        withChat { vm ->
            val a = QueuedMessage("Book the window seat", createdAt = now - 40_000)
            chat(vm) { it.copy(queued = listOf(a), uncertain = "pending-first-send") }
            compose.onNodeWithTag("queue-send:${a.id}").assertIsDisplayed()
            compose.runOnIdle { vm.notice("") }
            compose.mainClock.autoAdvance = false
            try {
                compose.onNodeWithTag("queue-send:${a.id}").performClick()
                repeat(3) { compose.mainClock.advanceTimeByFrame() }
                assertTrue("refused, with its notice", vm.ui.value.notice.isNotBlank())
                compose.onNodeWithTag("queue-send:${a.id}").assertExists()
                compose.onNodeWithTag("queue-remove:${a.id}").assertExists()
                compose.onAllNodesWithTag("queue-sending:${a.id}", useUnmergedTree = true).assertCountEquals(0)
            } finally { compose.mainClock.autoAdvance = true }
            assertEquals("queued", vm.chat.value.queued.single { it.id == a.id }.state)
        }
    }
    @Test fun aRefusedPillTapKeepsTheRowsControls() = refusedPillTap(motion = true)
    @Test fun withMotionOffARefusedPillTapKeepsTheRowsControls() = refusedPillTap(motion = false)

    /**
     * #11, owner 2 Dec: with motion off a Steer tap shows the same still gold line while the view model carries it, its pill and × gone;
     * once Hermes has it the message is in the chat. Nothing moves first, and a second tap has nothing to reach.
     */
    @Test fun withMotionOffASteerTapIsInTheChatAtOnce() = animations("0") {
        withFixture { vm, fixture ->
            fixture.steerStatus = "queued"
            startATurn(vm, fixture)
            compose.onNodeWithTag("message-input").performTextInput("Please focus on cost")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.text == "Please focus on cost" && it.state == "queued" } }
            val id = vm.chat.value.queued.single { it.text == "Please focus on cost" }.id
            compose.onNodeWithTag("queue-steer:$id").assertIsDisplayed()
            fixture.holdSteerAcknowledgement = true
            val steersBefore = fixture.requests.count { it.string("method") == "session.steer" }
            val steerCentre = compose.onNodeWithTag("queue-steer:$id").fetchSemanticsNode().boundsInRoot.center
            compose.mainClock.autoAdvance = false
            try {
                compose.onNodeWithTag("queue-steer:$id").performClick()
                assertTrue("the carried row shows its still line at once", framesUntil { anyShown("queue-departing:$id") })
                compose.onAllNodesWithTag("queue-steer:$id").assertCountEquals(0)
                compose.onAllNodesWithTag("queue-remove:$id").assertCountEquals(0)
                compose.onAllNodesWithTag("queue-edit:$id").assertCountEquals(0)
                assertTrue("the tap posts one steer", framesUntil { fixture.requests.count { it.string("method") == "session.steer" } == steersBefore + 1 })
                compose.onRoot().performTouchInput { click(steerCentre) }
                repeat(3) { compose.mainClock.advanceTimeByFrame() }
                assertEquals("a second tap starts nothing", steersBefore + 1, fixture.requests.count { it.string("method") == "session.steer" })
            } finally { compose.mainClock.autoAdvance = true; fixture.releasePromptAcknowledgement() }
            compose.waitUntil(15_000) { anyShown("queued-bubble:$id") }
            assertEquals("posted once", 1, fixture.requests.count { it.string("method") == "session.steer" })
        }
    }

    /**
     * Owner 2 Dec: with motion off a Send tap while the drain's look at Hermes is held draws the still gold line on the head row and hides
     * its pill and ×; a tap where the pill was does nothing, and one message goes when the look answers.
     */
    private fun sendTapOnAHeldLook(language: String, fontScale: Float) = animations("0") {
        withFixture(language = language, fontScale = fontScale) { vm, fixture ->
            val words = if (language == "ar") "قارن الفنادق" else "Compare hotels"
            val a = QueuedMessage(words, createdAt = now - 40_000)
            idleBox(vm, listOf(a))
            fixture.holdActiveListAcknowledgement = true
            fixture.holdSnapshotReads = true
            val before = looks(fixture)
            val pillCenter = compose.onNodeWithTag("queue-send:${a.id}").fetchSemanticsNode().boundsInRoot.center
            compose.onNodeWithTag("queue-send:${a.id}").performClick()
            compose.waitUntil(10_000) { looks(fixture) > before }
            compose.onNodeWithTag("queue-sending:${a.id}", useUnmergedTree = true).assertExists()
            compose.onAllNodesWithTag("queue-send:${a.id}").assertCountEquals(0)
            compose.onAllNodesWithTag("queue-remove:${a.id}").assertCountEquals(0)
            compose.onAllNodesWithTag("queue-edit:${a.id}").assertCountEquals(0)
            val shot = frame("fixux3c-$language-${fontScale}-send-still-line")
            assertTrue("the still gold line is drawn ($language)", stillLineContrast(shot, rect("queue-sending:${a.id}")) > 25)
            val looksWhileHeld = looks(fixture)
            compose.onRoot().performTouchInput { click(pillCenter) }
            compose.waitForIdle()
            assertEquals("a tap where the pill was starts nothing", looksWhileHeld, looks(fixture))
            assertEquals("and sends nothing", emptyList<String>(), submits(fixture))
            fixture.releaseCreateAcknowledgement()
            compose.waitUntil(15_000) { submits(fixture).isNotEmpty() }
            compose.waitForIdle()
            assertEquals("the one message goes, once", listOf(words), submits(fixture))
        }
    }
    @Test fun withMotionOffASendTapOnAHeldLookShowsAStillLineAndTakesNoSecondTap() = sendTapOnAHeldLook("en", 1f)
    @Test fun inArabicAtLargeTextWithMotionOffASendTapOnAHeldLookShowsAStillLine() = sendTapOnAHeldLook("ar", 1.3f)

    /**
     * #10: a Remove swipe uncovers the side its delete mark is on, in both directions. The row is held mid-swipe (under the 40% that removes),
     * the frame is kept, and the uncovered strip must hold the mark's glyph (pixels unlike the strip's own fill), not only the fill.
     */
    private fun swipeUncoversItsMark(language: String) = animations("1") {
        withChat(language = language) { vm ->
            val rtl = language == "ar"
            val a = QueuedMessage(if (rtl) "اسحبني بعيدًا" else "Swipe me away", createdAt = now - 40_000)
            replying(vm, listOf(a))
            val before = rect("queue-row:${a.id}")
            val step = (if (rtl) 1f else -1f) * before.width * .3f / 10
            val node = compose.onNodeWithTag("queue-row:${a.id}")
            node.performTouchInput { down(center); repeat(10) { moveBy(Offset(step, 0f)) } }
            compose.waitForIdle()
            val held = rect("queue-row:${a.id}")
            val image = frame("$language-swipe-mid")
            node.performTouchInput { repeat(10) { moveBy(Offset(-step, 0f)) }; up() }
            compose.waitForIdle()
            val moved = abs(held.left - before.left)
            assertTrue("the row is held mid-swipe ($language): moved $moved px", moved > before.width * .2f)
            val dp = compose.density.density
            // The strip the row uncovered: on the right in English (it moved left), on the left in Arabic (it moved right).
            val (from, to) = if (rtl) before.left + 12 * dp to minOf(before.left + 60 * dp, held.left - 4 * dp) else maxOf(before.right - 60 * dp, held.right + 4 * dp) to before.right - 12 * dp
            val ys = (before.center.y - 8 * dp).toInt()..(before.center.y + 8 * dp).toInt()
            val pixels = (from.toInt()..to.toInt()).flatMap { x -> ys.map { y -> image.getPixel(x, y) } }
            val fill = pixels.groupingBy { it }.eachCount().maxByOrNull { it.value }!!.key
            fun distance(a: Int, b: Int) = abs(android.graphics.Color.red(a) - android.graphics.Color.red(b)) + abs(android.graphics.Color.green(a) - android.graphics.Color.green(b)) + abs(android.graphics.Color.blue(a) - android.graphics.Color.blue(b))
            val glyph = pixels.count { distance(it, fill) > 80 }
            assertTrue("the uncovered strip shows the delete mark ($language): $glyph glyph pixels of ${pixels.size}", glyph > 40)
            assertEquals("released under the threshold: nothing removed", "queued", vm.chat.value.queued.single { it.id == a.id }.state)
        }
    }
    @Test fun aRemoveSwipeUncoversItsDeleteMark() = swipeUncoversItsMark("en")
    @Test fun inArabicARemoveSwipeUncoversItsDeleteMark() = swipeUncoversItsMark("ar")

    /** The box on an idle chat. The drain reads the saved box. */
    private fun idleBox(vm: BeaconViewModel, queued: List<QueuedMessage>) {
        chat(vm) { it.copy(streamId = "", liveText = "", queued = queued) }
        runBlocking { app.cache.changeBox(openScope(vm)) { (it ?: Draft()).copy(queued = queued) } }
    }
    /**
     * The open chat's box changed as the app saves a change, then drawn. Since outbox 736146da the saved queue is what a box write, the drain and a
     * checkpoint read (checkpointBoxes keeps it), so a change that is only drawn is not one the app acts on.
     */
    private fun saveBox(vm: BeaconViewModel, change: (List<QueuedMessage>) -> List<QueuedMessage>) {
        runBlocking { app.cache.changeBox(openScope(vm)) { (it ?: Draft(queued = vm.chat.value.queued)).let { saved -> saved.copy(queued = change(saved.queued)) } } }
        chat(vm) { it.copy(queued = change(it.queued)) }
    }
    private fun openScope(vm: BeaconViewModel) = BeaconViewModel::class.java.getDeclaredField("sourceScope").apply { isAccessible = true }.get(vm) as Scope
    private fun looks(fixture: NativeExperienceFixture) = fixture.requests.count {
        it.string("method") == "session.active_list" || it.string("method") == "session.resume" && it.optJSONObject("params")?.optBoolean("omit_messages") == true
    }

    /**
     * #7 with the production selector and drain (not a copy): an older message Hermes already has (accepted) blocks the reordered head; once it
     * settles, the message the owner moved first goes, once, and the one behind it waits.
     */
    @Test fun anAcceptedRowBlocksTheReorderedHeadUntilItSettles() = withFixture { vm, fixture ->
        val accepted = QueuedMessage("Already with Hermes", state = "accepted", createdAt = now - 60_000, afterRowId = "3", sentAt = now - 59_000)
        val a = QueuedMessage("Compare hotels", createdAt = now - 40_000)
        val b = QueuedMessage("Pack a charger", createdAt = now - 30_000)
        idleBox(vm, listOf(accepted, a, b))
        runBlocking { vm.moveQueued(b.id, 0).join() }
        compose.waitForIdle()
        assertEquals(listOf(b.id, a.id), queueBoxItems(vm.chat.value.queued).map { it.id })
        compose.onNodeWithTag("queue-send:${b.id}").performClick()
        Thread.sleep(2_000); compose.waitForIdle()
        assertEquals("the accepted one blocks first", emptyList<String>(), submits(fixture))
        // Hermes' row for it is saved: it settles.
        saveBox(vm) { queued -> queued.map { q -> if (q.id == accepted.id) q.copy(state = "sent", rowId = "4") else q } }
        // The same call the row's Send makes (its click handler); a second injected tap here raced the chat's relayout on the emulator.
        compose.runOnIdle { vm.retryQueued(b.id) }
        compose.waitUntil(15_000) { submits(fixture).isNotEmpty() }
        Thread.sleep(1_000); compose.waitForIdle()
        assertEquals("the moved head goes, once", listOf("Pack a charger"), submits(fixture))
        assertEquals("the next one waits", "queued", vm.chat.value.queued.single { it.id == a.id }.state)
    }

    /** #7: a first send that came back to the box (it failed before Hermes had it) goes before the message queued behind it meanwhile. */
    @Test fun aFirstSendThatCameBackGoesBeforeTheOneQueuedBehindIt() = withFixture { vm, fixture ->
        val a = QueuedMessage("Book the morning flight", state = "sending", createdAt = now - 40_000)
        val b = QueuedMessage("And a window seat", createdAt = now - 30_000)
        idleBox(vm, listOf(a, b))
        saveBox(vm) { queued -> queued.map { q -> if (q.id == a.id) q.copy(state = "queued") else q } }
        assertEquals(listOf(a.id, b.id), queueBoxItems(vm.chat.value.queued).map { it.id })
        compose.onNodeWithTag("queue-send:${b.id}").performClick()
        compose.waitUntil(15_000) { submits(fixture).isNotEmpty() }
        Thread.sleep(1_000); compose.waitForIdle()
        assertEquals("the older one goes first, once", listOf("Book the morning flight"), submits(fixture))
        assertEquals("queued", vm.chat.value.queued.single { it.id == b.id }.state)
    }

    /**
     * #7, the look: a reorder while the drain's look at Hermes is out (held here) sends the new head as soon as the look says idle. #11: while
     * the look is out, the tapped head shows it going; once another row is first, that row is the one the drain sends, so the look leaves A.
     */
    @Test fun aReorderDuringTheDrainsLookSendsTheNewHeadAtOnce() = animations("1") { withFixture { vm, fixture ->
        val a = QueuedMessage("Compare hotels", createdAt = now - 40_000)
        val b = QueuedMessage("Pack a charger", createdAt = now - 30_000)
        idleBox(vm, listOf(a, b))
        fixture.holdActiveListAcknowledgement = true
        fixture.holdSnapshotReads = true
        val before = looks(fixture)
        compose.onNodeWithTag("queue-send:${a.id}").performClick()
        compose.waitUntil(10_000) { looks(fixture) > before }
        compose.onNodeWithTag("queue-sending:${a.id}", useUnmergedTree = true).assertExists()
        runBlocking { vm.moveQueued(b.id, 0).join() }
        compose.waitForIdle()
        assertEquals(listOf(b.id, a.id), queueBoxItems(vm.chat.value.queued).map { it.id })
        compose.onAllNodesWithTag("queue-sending:${a.id}", useUnmergedTree = true).assertCountEquals(0)
        fixture.releaseCreateAcknowledgement()
        compose.waitUntil(15_000) { submits(fixture).isNotEmpty() }
        Thread.sleep(1_000); compose.waitForIdle()
        assertEquals("the new head goes, once", listOf("Pack a charger"), submits(fixture))
        assertEquals("queued", vm.chat.value.queued.single { it.id == a.id }.state)
    } }

    /** #7 (Root): a held message moved first during an explicit drain's look does not ride on that tap; it waits for its own Send. */
    @Test fun aHeldMessageMovedFirstDuringTheLookDoesNotRideOnTheTap() = withFixture { vm, fixture ->
        val a = QueuedMessage("Compare hotels", createdAt = now - 40_000)
        val b = QueuedMessage("Pack a charger", createdAt = now - 30_000, held = "Stopped.")
        idleBox(vm, listOf(a, b))
        fixture.holdActiveListAcknowledgement = true
        fixture.holdSnapshotReads = true
        val before = looks(fixture)
        compose.onNodeWithTag("queue-send:${a.id}").performClick()
        compose.waitUntil(10_000) { looks(fixture) > before }
        runBlocking { vm.moveQueued(b.id, 0).join() }
        compose.waitForIdle()
        assertEquals(listOf(b.id, a.id), queueBoxItems(vm.chat.value.queued).map { it.id })
        fixture.releaseCreateAcknowledgement()
        Thread.sleep(3_000); compose.waitForIdle()
        assertEquals("nothing goes on that tap", emptyList<String>(), submits(fixture))
        assertEquals("queued", vm.chat.value.queued.single { it.id == b.id }.state)
    }

    // ---------------------------------------------------------------- fixrev-queue2 (UX-REVIEW-FINAL-129 P0-1, P2-2, P2-3, P2-6, P2-8, P2-9)

    /**
     * P0-1: a row on its way looks like the owner's message going (never Not sent), the count holds while it is shown, and when it is the last row
     * the folding tray keeps drawing it as going: never again as a waiting row with its × (the fold drew the kept row with live, empty departures).
     */
    @Test fun aRowOnItsWayLooksLikeItIsGoing_andTheFoldNeverRedrawsItAsWaiting() = animations("1") {
        withChat { vm ->
            val a = QueuedMessage("Also compare hotels near the airport", createdAt = now - 40_000)
            replying(vm, listOf(a))
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnUiThread { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(a.copy(state = "sending", kind = "steer", afterRowId = "3"))) }
                repeat(3) { compose.mainClock.advanceTimeByFrame() }
                compose.onNodeWithTag("queue-departing:${a.id}", useUnmergedTree = true).assertExists()
                compose.onAllNodesWithTag("queue-not-sent:${a.id}", useUnmergedTree = true).assertCountEquals(0)
                compose.onNodeWithTag("queue-header").assertContentDescriptionEquals("Queued, 1")
                // Hermes does not answer within the hold: the row's hold ends and the tray folds. No frame shows it waiting again.
                var waitingAgain = 0
                repeat(150) {
                    compose.mainClock.advanceTimeByFrame()
                    waitingAgain += compose.onAllNodes(hasTestTag("queue-row:${a.id}") or hasTestTag("queue-remove:${a.id}"), useUnmergedTree = true).fetchSemanticsNodes().size
                }
                assertEquals("frames that drew the leaving message as waiting, with its ×", 0, waitingAgain)
            } finally { compose.mainClock.autoAdvance = true }
        }
    }

    /** P2-2: a waiting message's place in line is a number in a small pill, not a clock icon (that read as "1 min"). */
    @Test fun aWaitingMessagesPlaceInLineSitsInAPill() = withChat { vm ->
        val a = QueuedMessage("Also compare hotels near the airport", createdAt = now - 40_000)
        val b = QueuedMessage("Remind me to pack a charger", createdAt = now - 20_000)
        replying(vm, listOf(a, b))
        compose.onNodeWithTag("queue-order:${a.id}", useUnmergedTree = true).assertExists()
        compose.onNode(hasText("1") and hasAnyAncestor(hasTestTag("queue-order:${a.id}")), useUnmergedTree = true).assertExists()
        compose.onNode(hasText("2") and hasAnyAncestor(hasTestTag("queue-order:${b.id}")), useUnmergedTree = true).assertExists()
    }

    /** P2-3: on a wide screen (here about 820 dp) a row's pill and × sit next to its message, not across the tray from it. */
    @Test fun onAWideScreenARowsPillSitsNextToItsMessage() = withChat(densityScale = .5f) { vm ->
        val a = QueuedMessage("Also compare hotels near the airport", createdAt = now - 40_000)
        replying(vm, listOf(a))
        val pill = rect("queue-steer:${a.id}")
        val words = rect("queue-text:${a.id}")
        val dp = compose.density.density * .5f  // the layout's own density (the rule's is the device's)
        assertTrue("the screen is wide: ${compose.onRoot().fetchSemanticsNode().size.width / dp} dp", compose.onRoot().fetchSemanticsNode().size.width / dp >= 600f)
        val gap = (words.left - pill.right) / dp
        assertTrue("the pill sits next to its message: $gap dp between them", gap in 0f..48f)
    }

    // ---------------------------------------------------------------- owner, 30 Nov (Root msg_47e0ddaa28f5, msg_3dffc1c6a332): one line, a light strip

    private fun layoutOf(tag: String): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(results)
        return results.single()
    }
    private fun boxDp(): Float = compose.onNodeWithTag("queue-box").getUnclippedBoundsInRoot().let { (it.bottom - it.top).value }

    /** A queued row is one line, ended with "…"; its label is the whole message, and a tap opens the whole message in the composer. */
    @Test fun aQueuedRowIsOneLineAndATapOpensTheWholeMessage() = withChat { vm ->
        val long = "Also compare the hotels near the airport, the ones with a shuttle at night, and check which of them still have rooms on Friday"
        val a = QueuedMessage(long, createdAt = now - 40_000)
        val b = QueuedMessage("Remind me to pack a charger", createdAt = now - 20_000)
        replying(vm, listOf(a, b))
        runBlocking { vm.checkpointNow() }  // Edit takes the saved row
        compose.onNodeWithTag("queue-steer:${a.id}").assertExists()
        val layout = layoutOf("queue-text:${a.id}")
        assertEquals("a long message is one line", 1, layout.lineCount)
        assertTrue("and ends with an ellipsis", layout.isLineEllipsized(0))
        assertEquals("a short one is one line", 1, layoutOf("queue-text:${b.id}").lineCount)
        compose.onNodeWithTag("queue-edit:${a.id}", useUnmergedTree = true).assert(hasContentDescription("Edit $long"))
        compose.onNodeWithTag("queue-edit:${a.id}", useUnmergedTree = true).performClick()
        compose.waitUntil(15_000) { vm.composer.value.text == long }
    }

    /**
     * The box is a light strip above the composer: one message about a third lower than before, three grow it by one-line rows, and six scroll
     * inside about three rows (its cut edge fades), so it never lifts the chat by more.
     */
    @Test fun theBoxIsALightStripThatScrollsPastAboutThreeRows() = strip("en", 1f, one = 64f, three = 140f, six = 156f)
    @Test fun inArabicAt13TheBoxStaysALightStrip() = strip("ar", 1.3f, one = 76f, three = 172f, six = 200f)

    private fun strip(language: String, fontScale: Float, one: Float, three: Float, six: Float) = withChat(language = language, fontScale = fontScale) { vm ->
        val texts = if (language == "ar") listOf("قارن أيضًا الفنادق القريبة من المطار", "ذكّرني بأخذ الشاحن", "ابحث عن طاولة لشخصين قرب النهر مساء السبت",
            "أرسل لي مواعيد القطار من لشبونة إلى بورتو", "تحقق من الطقس يوم الأحد", "احجز سيارة أجرة إلى المطار")
            else listOf("Also compare hotels near the airport", "Remind me to pack a charger", "Find a table for two near the river on Saturday evening",
            "Send me the train times from Lisbon to Porto", "Check the weather for Sunday", "Book a taxi to the airport")
        val rows = texts.mapIndexed { i, text -> QueuedMessage(text, createdAt = now - 60_000 + i * 1_000) }
        replying(vm, rows.take(1))
        val h1 = boxDp()
        replying(vm, rows.take(3))
        val h3 = boxDp()
        // Up to three, the box grows by whole rows: nothing to scroll to, so no fade at its end (Arabic at 1.3 cut the third under a flat cap).
        compose.onAllNodesWithTag("queue-fade-end", useUnmergedTree = true).assertCountEquals(0)
        replying(vm, rows)
        val h6 = boxDp()
        android.util.Log.i("QD", "QD_STRIP $language@$fontScale one=$h1 three=$h3 six=$h6")
        assertTrue("one message: $h1 dp", h1 <= one)
        assertTrue("three messages: $h3 dp", h3 <= three)
        assertTrue("six messages scroll inside about three rows: $h6 dp", h6 <= six)
        compose.onNodeWithTag("queue-fade-end", useUnmergedTree = true).assertExists()
    }

    /** The row's smaller × and pill still take 48 dp to touch: Compose widens them at the touch layer (ViewConfiguration.minimumTouchTargetSize). */
    @Test fun aRowsSmallerControlsStillTake48dpToTouch() = withChat { vm ->
        val a = QueuedMessage("Also compare hotels near the airport", createdAt = now - 40_000)
        replying(vm, listOf(a))
        compose.onNodeWithTag("queue-remove:${a.id}").assertHasClickAction().assertTouchHeightIsEqualTo(48.dp).assertTouchWidthIsEqualTo(48.dp)
        compose.onNodeWithTag("queue-steer:${a.id}").assertHasClickAction().assertTouchHeightIsEqualTo(48.dp)
    }

    /** P2-6: someone who asked Android for more time to act (Accessibility > Time to take action) gets it for the tray's Undo too. */
    @Test fun theUndoWaitsAsLongAsAndroidAsksForPeopleWhoNeedMoreTime() = withChat { vm ->
        val key = "accessibility_interactive_ui_timeout_ms"
        val prior = shell("settings get secure $key")
        try {
            shell("settings put secure $key 20000")
            Thread.sleep(1_000)
            val a = QueuedMessage("Remove me, then think it over", createdAt = now - 40_000)
            replying(vm, listOf(a))
            compose.onNodeWithTag("queue-remove:${a.id}").performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.none { it.id == a.id } }
            Thread.sleep(QUEUE_UNDO_HOLD_MS + 3_000)
            compose.onNodeWithTag("queue-undo-button").assertExists()
            compose.onNodeWithTag("queue-undo-button").performClick()
            compose.waitUntil(15_000) { vm.chat.value.queued.any { it.id == a.id } }
        } finally { shell(if (prior == "null" || prior.isBlank()) "settings delete secure $key" else "settings put secure $key $prior") }
    }

    /** P2-8: at 1.3 the tray scrolls, and its cut edge fades into the tray instead of slicing a message in half. */
    @Test fun atLargeTextTheTraysCutEdgeFades() = withChat(fontScale = 1.3f) { vm ->
        val rows = (1..5).map { QueuedMessage("Synthetic waiting message $it for the tray", createdAt = now - 60_000L + it * 1_000L) }
        replying(vm, rows)
        compose.onNodeWithTag("queue-fade-end", useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("queue-fade-start", useUnmergedTree = true).assertCountEquals(0)
        frame("large-tray-fade")
    }

    /** P2-9: a held message says why on its own row, in the tray, and the transcript does not say it a second time. */
    @Test fun aHeldMessageSaysWhyOnItsOwnRow() = withChat { vm ->
        val held = QueuedMessage("Book the morning flight", createdAt = now - 40_000, held = dev.hermes.android.data.LOST_REPLY_HELD_ERROR)
        val b = QueuedMessage("Remind me to pack a charger", createdAt = now - 20_000)
        chat(vm) { it.copy(queued = listOf(held, b)) }
        val line = "Hermes restarted during the last reply. Send or delete it first."
        compose.onNodeWithTag("queue-held:${held.id}", useUnmergedTree = true).assertTextEquals(line)
        compose.onAllNodesWithText(line, useUnmergedTree = true).assertCountEquals(1)
        compose.onAllNodesWithTag("queue-held:${b.id}", useUnmergedTree = true).assertCountEquals(0)
    }

    private fun wordsFit(language: String) = withChat(language = language, fontScale = 1.3f) { vm ->
        val a = QueuedMessage(if (language == "ar") "قارن أيضًا الفنادق القريبة من المطار" else "Also compare hotels near the airport", createdAt = now - 40_000)
        val refused = QueuedMessage(if (language == "ar") "رحلات مباشرة فقط من فضلك" else "Only direct flights, please", state = "settled", outcome = "cancelled", createdAt = now - 30_000)
        replying(vm, listOf(a, refused))
        draft(vm, if (language == "ar") "تحت 300 يورو" else "Under 300 euros")
        for (action in listOf("steer", "queue")) {
            compose.runOnIdle { vm.setBusySendAction(action) }
            compose.waitUntil(15_000) { vm.preferences.value.busySendAction == action }
            compose.waitForIdle()
            textsUnder("composer-queue-caption").forEach { assertWhole(it, "intent chip ($action)") }
        }
        for (tag in listOf("queue-steer:${a.id}", "queue-retry:${refused.id}")) textsUnder(tag).forEach { assertWhole(it, tag) }
        assertWhole(compose.onNodeWithTag("queue-not-sent:${refused.id}", useUnmergedTree = true), "not sent line")
    }

    private fun textsUnder(tag: String): List<SemanticsNodeInteraction> {
        val nodes = compose.onAllNodes(hasAnyAncestor(hasTestTag(tag)) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
        val count = nodes.fetchSemanticsNodes().size
        assertTrue("$tag has words", count > 0)
        return (0 until count).map { nodes[it] }
    }

    @Test fun theNewWordsFitAt13Text() = wordsFit("en")
    @Test fun theNewWordsFitInArabicAt13Text() = wordsFit("ar")
}
