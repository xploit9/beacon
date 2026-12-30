package dev.hermes.android.ui

import androidx.compose.ui.test.assertTextEquals
import android.graphics.Bitmap
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.CHAT_PLAN_KIND
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatPlan
import dev.hermes.android.ChatState
import dev.hermes.android.LearningNote
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.Scope
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.SseEvent
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.decodeChatPlan
import dev.hermes.android.preferences
import dev.hermes.android.releaseTerminalChat
import dev.hermes.android.withControl
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import java.io.File

/** Synthetic stills of the chat-pass rows in this run's theme and language (the real strings are Hermes' own). */
class ChatPassUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val args get() = InstrumentationRegistry.getArguments()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun inGoalChat(vm: BeaconViewModel, scope: Scope, generation: Int = 1) {
        field(vm, "sourceScope", scope)
        field(vm, "sessionGeneration", generation)
        flow<ChatState>(vm, "_chat").value = ChatState(sessionId = scope.session, projectionReady = true,
            raw = json("session_id" to scope.session, "profile" to scope.profile, "messages" to JSONArray()),
            plan = ChatPlan(goal = json("title" to "Synthetic goal", "status" to "active")))
    }

    private fun withGoalViewModel(run: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        val fixture = NativeExperienceFixture("synthetic-goal-review")
        val store = ViewModelStore()
        val prior = runBlocking { app.preferences.data.first() }
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.cache.delete(fixture.scope, "chat-notice-state")
            }
            val vm = compose.runOnUiThread {
                val vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "client", fixture.client)
                val owner = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(origin = owner.origin, authenticated = true, owner = owner.owner,
                    profile = owner.profile, chatProfile = owner.profile, tab = "Chat", connected = true, restoringSession = false)
                inGoalChat(vm, owner.session("chat-a"))
                vm
            }
            run(vm, fixture)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.cache.delete(fixture.scope, "chat-notice-state")
                app.cache.delete(fixture.scope.session("chat-a"), "draft")
                app.preferences.updateData { prior }
            }
        }
    }

    @Test fun goalControlUnlocksWhenTheReceiptArrivesInAnotherChat() = withGoalViewModel { vm, fixture ->
        val goalChat = fixture.scope.session("chat-a")
        runBlocking { fixture.client.nativeSession(goalChat.session) }
        fixture.controlSnapshots["chat-a"] = json("goal" to json("title" to "Synthetic goal", "status" to "active"), "revision" to "1")
        fixture.holdGoalControlAcknowledgement = true
        compose.setContent {
            val chat = vm.chat.collectAsStateWithLifecycle().value
            val editor = vm.goalEditor.collectAsStateWithLifecycle().value
            NativeLocalization("en") { BeaconTheme(dark = true) {
                SessionPlanBlock(chat.plan, busy = editor.scope?.session == chat.sessionId && editor.busy,
                    onControl = { vm.controlGoal(goalChat, it) })
            } }
        }
        compose.onNodeWithTag("goal-clear").performClick()
        compose.waitUntil(10_000) { fixture.hasHeldAcknowledgement() || vm.goalEditor.value.notice.isNotBlank() }
        assertTrue("The fixture held the native goal control: ${vm.goalEditor.value.notice}", fixture.hasHeldAcknowledgement())
        compose.onNodeWithTag("goal-clear").assertIsNotEnabled()
        compose.runOnIdle { inGoalChat(vm, fixture.scope.session("chat-b"), 2) }
        compose.onNodeWithTag("goal-clear").assertIsEnabled()
        fixture.releaseHeldOnly()
        compose.runOnIdle { inGoalChat(vm, goalChat, 3) }
        compose.waitUntil(4_000) { !vm.goalEditor.value.busy }
        compose.onNodeWithTag("goal-clear").assertIsEnabled()
    }

    @Test fun aReopenedGoalEditRestoresTheReplacedDraftAndSelection() = withGoalViewModel { vm, fixture ->
        val owner = fixture.scope.session("chat-a")
        val previous = TextFieldValue("Unsent message", androidx.compose.ui.text.TextRange(2, 7))
        compose.runOnIdle {
            vm.composer(previous)
            vm.editGoal(owner, "Amended goal")
        }
        runBlocking { vm.checkpointNow() }
        val saved = runBlocking { Draft.decodeStored(requireNotNull(app.cache.read(owner, "draft"))) }
        val coldStore = ViewModelStore()
        try {
            compose.runOnIdle {
                val reopened = ViewModelProvider(coldStore, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                inGoalChat(reopened, owner)
                BeaconViewModel::class.java.getDeclaredMethod("restoreDraft", Draft::class.java, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }.invoke(reopened, saved, false)
                assertTrue("Restored Goal chip", reopened.goalEditor.value.armed)
                assertEquals("Amended goal", flow<TextFieldValue>(reopened, "_composer").value.text)
                reopened.clearGoalEditor(owner)
                assertEquals(previous, flow<TextFieldValue>(reopened, "_composer").value)
            }
        } finally { compose.runOnIdle { coldStore.clear() } }
    }

    @Test fun completionShowsMinutesForLongGoals() {
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            GoalCompletionLine(json("created_at" to 1000, "updated_at" to 1437))
        } } }
        compose.onNodeWithText("Goal achieved · 7 min").assertIsDisplayed()
    }

    @Test fun aReplyShowsOneThoughtAndWithdrawsOnlyTheDismissedNotice() = withGoalViewModel { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        compose.runOnUiThread { compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        val event = BeaconViewModel::class.java.getDeclaredMethod("applyEvent", Scope::class.java, SseEvent::class.java)
            .apply { isAccessible = true }
        fun emit(type: String, payload: JSONObject, id: String = "") {
            event.invoke(vm, scope, SseEvent(type, payload.toString(), id))
        }
        val chat = flow<ChatState>(vm, "_chat")
        val displaySettings = mutableStateOf(JSONObject())
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                CompositionLocalProvider(LocalBeaconSettings provides displaySettings.value) {
                    Box(Modifier.fillMaxSize().imePadding().safeDrawingPadding()) { ChatScreen(vm) }
                }
            } }
        }
        compose.runOnIdle {
            val queued = QueuedMessage("A queued request", id = "queued-448", state = "sending")
            chat.value = chat.value.copy(uncertain = queued.id, status = "Sending", queued = listOf(queued))
        }
        compose.onNodeWithTag("live-status").assertIsDisplayed()
        compose.onNodeWithTag("transcript-status").assertDoesNotExist()
        compose.runOnIdle {
            val send = PendingSend.create(scope, Draft("Compare the choices"))
            @Suppress("UNCHECKED_CAST")
            val pending = BeaconViewModel::class.java.getDeclaredField("pending").apply { isAccessible = true }
                .get(vm) as MutableMap<String, PendingSend>
            pending[scope.key] = send
            chat.value = chat.value.copy(uncertain = send.id, status = "Sending", queued = emptyList())
        }
        compose.onNodeWithText("Compare the choices").assertIsDisplayed()
        compose.onAllNodesWithTag("live-status").assertCountEquals(1)
        compose.onNodeWithTag("live-status").assertIsDisplayed()
        compose.onNodeWithTag("transcript-status").assertDoesNotExist()
        compose.onNodeWithTag("reply-actions:reply-448").assertDoesNotExist()
        saveGoalCapture("row448-pending")
        compose.runOnIdle {
            chat.value = chat.value.copy(uncertain = "", streamId = "runtime-a", status = "Thinking",
                messages = listOf(Message("request-448", "user", "Compare the choices", sessionId = scope.session)))
            emit("session_info", json("session_id" to "other", "title" to "Foreign title"))
            emit("session_info", json("session_id" to scope.session, "title" to "Choice comparison"))
            emit("reasoning", json("text" to "Checking the choices"))
        }
        compose.onNodeWithText("Choice comparison").assertIsDisplayed()
        compose.onNodeWithText("Foreign title").assertDoesNotExist()
        compose.onNodeWithTag("live-thought").assertIsDisplayed()
        val longThought = " Earlier words from the model.".repeat(40) + " Comparing two trade-offs"
        compose.runOnIdle { emit("reasoning", json("text" to longThought)) }
        compose.onAllNodesWithText("Comparing two trade-offs", substring = true).assertCountEquals(1)
        // The line keeps the newest words: its own layout trims from the start, not the end.
        val thoughtLayout = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("live-thought").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(thoughtLayout) }
        assertEquals(androidx.compose.ui.text.style.TextOverflow.StartEllipsis, thoughtLayout.single().layoutInput.overflow)
        compose.onNodeWithText("Checking the choices").assertDoesNotExist()
        saveGoalCapture("row448-thinking")
        compose.runOnIdle { chat.value = chat.value.copy(status = "Using search", liveTools = listOf(json("name" to "search", "id" to "search-448"))) }
        compose.onNodeWithTag("live-thought").assertDoesNotExist()
        compose.onNodeWithTag("message-reasoning:live-reply").assertIsDisplayed()
        compose.runOnIdle { chat.value = chat.value.copy(status = "Thinking") }
        compose.runOnIdle { displaySettings.value = json("show_thinking" to false) }
        compose.onNodeWithTag("live-thought").assertDoesNotExist()
        compose.onNodeWithTag("live-status").assertIsDisplayed()
        compose.runOnIdle {
            chat.value = chat.value.copy(streamId = "", status = "", liveReasoning = "", liveText = "", liveTools = emptyList(),
                messages = chat.value.messages + listOf(
                    Message("tool-step-448", "assistant", "Checking the source.",
                        tools = listOf(json("name" to "search", "id" to "search-448")), sessionId = scope.session),
                    Message("reply-448", "assistant", "The first choice is faster.", sessionId = scope.session)))
            emit("notification", json("key" to "notice-a", "text" to "Synthetic update", "detail" to "Verified synthetic detail"), "runtime-a:1")
            emit("notification", json("key" to "notice-b", "text" to "Synthetic update"), "runtime-a:2")
        }
        compose.onNodeWithTag("live-thought").assertDoesNotExist()
        compose.onNodeWithTag("reply:message-copy:reply-448").assertIsDisplayed()
        compose.onNodeWithTag("reply:message-share:reply-448").assertIsDisplayed()
        compose.onNodeWithTag("reply:message-read-aloud:reply-448").assertIsDisplayed()
        compose.onNodeWithTag("reply-actions:tool-step-448").assertDoesNotExist()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("chat-notice:notice-a").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chat-notice:notice-b").assertIsDisplayed()
        compose.onNodeWithTag("notice-details:notice-a").performScrollTo().performClick()
        compose.onNodeWithText("Verified synthetic detail").assertIsDisplayed()
        compose.onNodeWithTag("notice-details:notice-a").performClick()
        compose.onNodeWithTag("message-input").performClick()
        compose.onNodeWithTag("composer-attach").assertIsDisplayed()
        compose.onNodeWithTag("dismiss-chat-notice:notice-a").performScrollTo().assertIsDisplayed()
        saveGoalCapture("row448-notices")
        compose.onNodeWithTag("dismiss-chat-notice:notice-a").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("chat-notice:notice-a").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { emit("notification", json("key" to "notice-a", "text" to "Synthetic update"), "runtime-a:1") }
        compose.onNodeWithTag("chat-notice:notice-a").assertDoesNotExist()
        compose.onNodeWithTag("chat-notice:notice-b").assertIsDisplayed()
        saveGoalCapture("row448-dismissed")
        compose.runOnIdle { emit("notification", json("key" to "notice-a", "text" to "New synthetic warning", "level" to "warn"), "runtime-a:3") }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("New synthetic warning").fetchSemanticsNodes().isNotEmpty() }
        closeSoftKeyboard()
    }

    /** Row 448: a notice cut at two lines opens in full on a tap and stays open when the dock is drawn again. */
    @Test fun aToolKeepsTheWordsBeforeItAndTheAnswerKeepsItsPlaceWhenSaved() = withGoalViewModel { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val stream = "runtime-a"
        val preamble = "Let me check."
        val answer = "The file is ready."
        val chat = flow<ChatState>(vm, "_chat")
        val event = BeaconViewModel::class.java.getDeclaredMethod("applyEvent", Scope::class.java, SseEvent::class.java).apply { isAccessible = true }
        fun emit(type: String, payload: JSONObject) { event.invoke(vm, scope, SseEvent(type, payload.toString())) }
        val prompt = json("row_id" to 801, "role" to "user", "text" to "Check the file")
        val tool = json("tool_call_id" to "read-802", "name" to "read_file")
        compose.runOnIdle {
            chat.value = chat.value.copy(streamId = stream, plan = ChatPlan(),
                raw = chat.value.raw.copy().put("messages", JSONArray().put(prompt)), messages = listOf(Message.from(prompt, 0, scope.session)))
            emit("token", json("text" to preamble))
        }
        compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm) } } }
        fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        fun liveBubble(words: String) = compose.onAllNodes(hasAnyAncestor(hasTestTag("live-reply")) and hasAnyDescendant(hasText(words)) and
            SemanticsMatcher.keyIsDefined(SemanticsProperties.IsTraversalGroup), useUnmergedTree = true).onFirst().assertIsDisplayed().getUnclippedBoundsInRoot()
        fun fromPrompt(words: String) = liveBubble(words).top - bounds("message-bubble:801").top
        val preambleTop = fromPrompt(preamble)
        compose.runOnIdle { emit("tool", tool) }
        assertEquals("The tool did not move the words relative to the prompt", preambleTop.value, fromPrompt(preamble).value, 1f)
        val statusWasBelowTool = bounds("live-status").top >= bounds("tool-steps").bottom

        compose.runOnIdle {
            emit("tool_complete", tool.copy().put("result", "Ready"))
            emit("token", json("text" to answer))
        }
        assertEquals("Sealing did not move the earlier words", preambleTop.value, fromPrompt(preamble).value, 1f)
        val liveAnswer = liveBubble(answer)
        val liveAnswerFromPrompt = fromPrompt(answer)
        val answerWasBelowTool = liveAnswer.top >= bounds("tool-steps").bottom
        val status = bounds("live-status")
        val allowance = status.bottom - status.top + 3.dp
        val rows = JSONArray().put(prompt)
            .put(json("row_id" to 802, "role" to "assistant", "text" to preamble, "tool_calls" to JSONArray().put(tool)))
            .put(json("row_id" to 803, "role" to "tool", "tool_call_id" to "read-802", "text" to "Ready"))
            .put(json("row_id" to 804, "role" to "assistant", "text" to answer))
        compose.runOnIdle {
            emit("done", json("text" to answer))
            emit("state_saved", json("session" to chat.value.raw.copy().put("messages", rows)))
            chat.value = releaseTerminalChat(chat.value, stream, replyConfirmed = true, terminalStatus = "")
        }
        compose.onNodeWithTag("live-reply").assertDoesNotExist()
        val savedAnswer = bounds("message-bubble:804")
        val savedAnswerFromPrompt = savedAnswer.top - bounds("message-bubble:801").top
        // Bottom alignment can translate the whole transcript; also compare against the same prompt.
        assertTrue("The answer moved from ${liveAnswer.top} to ${savedAnswer.top} (one status row: $allowance)",
            kotlin.math.abs((savedAnswer.top - liveAnswer.top).value) <= allowance.value &&
                kotlin.math.abs((savedAnswerFromPrompt - liveAnswerFromPrompt).value) <= allowance.value)
        assertTrue("The status belongs below activity even before the answer starts", statusWasBelowTool)
        assertTrue("New answer words belong below the tool", answerWasBelowTool)
    }

    /** Some models hand over their thought only after the answer: it stands above the words at once, and nothing trades places when the reply is saved. */
    @Test fun aThoughtStandsAboveItsWordsWhileTheReplyRunsAndAfterItIsSaved() = withGoalViewModel { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val chat = flow<ChatState>(vm, "_chat")
        val event = BeaconViewModel::class.java.getDeclaredMethod("applyEvent", Scope::class.java, SseEvent::class.java).apply { isAccessible = true }
        fun emit(type: String, payload: JSONObject) { event.invoke(vm, scope, SseEvent(type, payload.toString())) }
        val answer = "The hall is free on Friday."
        val prompt = json("row_id" to 801, "role" to "user", "content" to "Is the hall free?")
        compose.runOnIdle {
            chat.value = chat.value.copy(streamId = "runtime-a", plan = ChatPlan(),
                raw = chat.value.raw.copy().put("messages", JSONArray().put(prompt)), messages = listOf(Message.from(prompt, 0, scope.session)))
        }
        compose.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm) } } }
        val words = hasText(answer) and hasAnyAncestor(hasTestTag("conversation-transcript"))
        fun top(node: SemanticsMatcher) = compose.onNode(node, useUnmergedTree = true).getUnclippedBoundsInRoot().top.value
        fun places(reply: String) = listOf(hasTestTag("message-reasoning:$reply"), words).map { top(it) - top(hasTestTag("message-bubble:801")) }
        compose.runOnIdle {
            emit("token", json("text" to answer)); emit("reasoning", json("text" to "I look at the hall's calendar.")); emit("done", json("text" to answer))
        }
        val live = places("live-reply")
        assertTrue("The thought stands above its words: $live", live[0] < live[1])
        // He opens it and reads on: the saved row takes its place without closing it.
        compose.onNodeWithTag("reasoning-toggle:live-reply").performClick()
        compose.onNodeWithText("I look at the hall's calendar.").assertIsDisplayed()
        val open = places("live-reply")
        compose.runOnIdle {
            val saved = json("row_id" to 802, "role" to "assistant", "content" to answer, "reasoning" to "I look at the hall's calendar.")
            emit("state_saved", json("session" to chat.value.raw.copy().put("messages", JSONArray().put(prompt).put(saved))))
            chat.value = releaseTerminalChat(chat.value, chat.value.streamId, replyConfirmed = true, terminalStatus = "")
        }
        compose.onNodeWithText("I look at the hall's calendar.").assertIsDisplayed()
        val saved = places("802")
        assertTrue("Nothing moves when the reply is saved: $open then $saved", open.zip(saved).all { (a, b) -> kotlin.math.abs(a - b) <= 1f })
    }

    @Test fun twoLiveToolGroupsKeepTheirPlaceAndAnOpenCardStaysOpenWhenSaved() = savedToolAfterLive(recreate = false)
    @Test fun anOpenLiveToolStaysOpenWhenSavedAfterRecreation() = savedToolAfterLive(recreate = true)

    private fun savedToolAfterLive(recreate: Boolean) = withGoalViewModel { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val chat = flow<ChatState>(vm, "_chat")
        val event = BeaconViewModel::class.java.getDeclaredMethod("applyEvent", Scope::class.java, SseEvent::class.java).apply { isAccessible = true }
        fun emit(type: String, payload: JSONObject) { event.invoke(vm, scope, SseEvent(type, payload.toString())) }
        val before = "First I will read it."
        val middle = "Now I can write it."
        val after = "The new file is ready."
        val read = json("tool_call_id" to "read-168", "name" to "read_file", "args" to json("path" to "before.txt"))
        val write = json("tool_call_id" to "write-168", "name" to "write_file", "args" to json("path" to "after.txt"))
        val prompt = json("row_id" to 801, "role" to "user", "content" to "Update the file")
        compose.runOnIdle {
            chat.value = chat.value.copy(streamId = "runtime-a", plan = ChatPlan(),
                raw = chat.value.raw.copy().put("messages", JSONArray().put(prompt)), messages = listOf(Message.from(prompt, 0, scope.session)))
            emit("token", json("text" to before))
        }
        val restoration = StateRestorationTester(compose)
        restoration.setContent { NativeLocalization("en") { BeaconTheme { ChatScreen(vm) } } }
        fun words(text: String) = hasText(text) and hasAnyAncestor(hasTestTag("conversation-transcript"))
        fun header(name: String) = hasTestTag("tool-steps") and androidx.compose.ui.test.hasContentDescription("$name, 1 step")
        val readStep = header("Read file")
        val writeStep = header("Write a file")
        fun order(vararg nodes: SemanticsMatcher) {
            val tops = nodes.map { compose.onNode(it, useUnmergedTree = true).getUnclippedBoundsInRoot().top }
            assertTrue("Transcript order: $tops", tops.zipWithNext().all { (a, b) -> a < b })
        }
        fun runs(step: SemanticsMatcher) = compose.onAllNodes(hasTestTag("gold-thread") and hasAnySibling(step) and
            SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        compose.runOnIdle { emit("tool", read) }
        order(words(before), readStep)
        assertTrue("A running step shows that it runs", runs(readStep))
        compose.onNode(readStep).performClick()
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithText("before.txt", substring = true).assertIsDisplayed()
        compose.runOnIdle { emit("tool_complete", read.copy().put("result", "Found it")); emit("token", json("text" to "\n\n$middle")) }
        order(words(before), readStep, words(middle))
        assertTrue("A finished step no longer runs", !runs(readStep))
        compose.runOnIdle { emit("tool", write) }
        order(words(before), readStep, words(middle), writeStep)
        assertTrue("Only the new step runs", !runs(readStep) && runs(writeStep))
        compose.runOnIdle { emit("tool_complete", write.copy().put("result", "Written")); emit("token", json("text" to after)) }
        order(words(before), readStep, words(middle), writeStep, words(after))
        assertTrue("Short words keep a short bubble", compose.onNodeWithTag("live-sealed:1", useUnmergedTree = true).getUnclippedBoundsInRoot().let { it.right - it.left } < 260.dp)
        compose.onNodeWithText("before.txt", substring = true).assertIsDisplayed()
        if (recreate) restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { emit("done", json("text" to after)) }
        order(words(before), readStep, words(middle), writeStep, words(after))
        fun call(step: JSONObject) = json("id" to step.getString("tool_call_id"), "type" to "function",
            "function" to json("name" to step.getString("name"), "arguments" to step.getJSONObject("args").toString()))
        val rows = JSONArray().put(prompt)
            .put(json("row_id" to 802, "role" to "assistant", "content" to before, "tool_calls" to JSONArray().put(call(read))))
            .put(json("row_id" to 803, "role" to "tool", "tool_call_id" to "read-168", "content" to "Found it"))
            .put(json("row_id" to 804, "role" to "assistant", "content" to middle, "tool_calls" to JSONArray().put(call(write))))
            .put(json("row_id" to 805, "role" to "tool", "tool_call_id" to "write-168", "content" to "Written"))
            .put(json("row_id" to 806, "role" to "assistant", "content" to after))
        compose.runOnIdle {
            emit("state_saved", json("session" to chat.value.raw.copy().put("messages", rows)))
            chat.value = releaseTerminalChat(chat.value, "runtime-a", replyConfirmed = true, terminalStatus = "")
        }
        fun card(name: String) = hasTestTag("tool-card-toggle") and androidx.compose.ui.test.hasContentDescription("$name, Completed", substring = true)
        order(words(before), card("Read file"), words(middle), card("Write a file"), words(after))
        compose.onNodeWithText("before.txt", substring = true).assertIsDisplayed()
    }

    @Test fun aCutNoticeOpensInFullAndAShortOneTakesNoTap() = withGoalViewModel { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val long = "Synthetic notice. " + "Check example.com before the next run. ".repeat(8).trim()
        val dock = mutableStateOf(true)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding()) { if (dock.value) ChatNoticeDock(vm.chatNotices, scope) }
        } } } }
        fun show(key: String, text: String) = compose.runOnIdle { vm.chatNotices.show(scope, key, "$key $text", text, "", 0) }
        fun waitFor(key: String) = compose.waitUntil(5_000) { compose.onAllNodesWithTag("chat-notice:$key").fetchSemanticsNodes().isNotEmpty() }
        show("long", long); show("short", "Synthetic short notice")
        waitFor("long"); waitFor("short")
        assertEquals(2, linesOf(long))
        compose.onNodeWithTag("notice-details:short").assertDoesNotExist()
        compose.onNodeWithText(long, useUnmergedTree = true).performClick()
        assertTrue("The tap brings the rest of the notice", linesOf(long) > 2)
        compose.onNodeWithTag("notice-details:long")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Expanded"))
        saveGoalCapture("row448-open-notice")
        compose.runOnIdle { dock.value = false }
        compose.onNodeWithTag("chat-notice-dock").assertDoesNotExist()
        compose.runOnIdle { dock.value = true }
        show("newer", "A newer synthetic notice"); waitFor("newer")
        assertTrue("A hidden dock or a new notice closes nothing", linesOf(long) > 2)
        compose.onNodeWithText(long, useUnmergedTree = true).performScrollTo().performClick()
        assertEquals(2, linesOf(long))
        compose.onNodeWithText(long, useUnmergedTree = true).performClick()
        fun waitForWords(text: String) = compose.waitUntil(5_000) { compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        show("long", "$long 42%"); waitForWords("$long 42%")
        assertTrue("New words under the key leave it open", linesOf("$long 42%") > 2)
        compose.onNodeWithTag("dismiss-chat-notice:long").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("chat-notice:long").fetchSemanticsNodes().isEmpty() }
        show("long", "$long 43%"); waitForWords("$long 43%")
        assertEquals("A dismissed notice comes back closed", 2, linesOf("$long 43%"))
    }

    /** Row 348: a notice Hermes cleared stands grey with a tick at the same height for about two seconds, then leaves; the same key in that time stands normally again. */
    @Test fun aNoticeHermesClearedTurnsGreyWithATickThenLeaves() = withGoalViewModel { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        val dock = mutableStateOf(true)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            Surface(Modifier.fillMaxSize()) { Box(Modifier.safeDrawingPadding()) { if (dock.value) ChatNoticeDock(vm.chatNotices, scope) } }
        } } }
        fun row() = compose.onAllNodesWithTag("chat-notice:disk").fetchSemanticsNodes()
        fun ticked() = compose.onAllNodes(hasTestTag("event-badge:Done"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        fun show(event: String) = runBlocking { vm.chatNotices.show(scope, "disk", event, "Disk almost full", "", 0, "warning").join() }
        fun clear() = runBlocking { vm.chatNotices.clear(scope, "disk", account = false).join() }
        show("one")
        compose.waitUntil(5_000) { row().isNotEmpty() }
        val stood = row().single().boundsInRoot
        assertFalse(ticked())
        compose.mainClock.autoAdvance = false
        try {
            clear()
            compose.mainClock.advanceTimeBy(300)
            assertTrue("grey with a tick", ticked())
            assertEquals("nothing moves", stood, row().single().boundsInRoot)
            saveGoalCapture("row348-settled-notice")
            show("two")
            compose.mainClock.advanceTimeBy(3_000)
            assertEquals("the same key stands again", 1, row().size)
            assertFalse(ticked())
            clear()
            compose.mainClock.advanceTimeBy(1_500)
            assertTrue("still there", ticked())
            compose.mainClock.advanceTimeBy(1_000)
            assertTrue("gone after about two seconds", row().isEmpty())
            compose.runOnIdle { dock.value = false }
            compose.mainClock.advanceTimeBy(100)
            show("three"); clear()
            compose.runOnIdle { dock.value = true }
            compose.mainClock.advanceTimeBy(300)
            assertTrue("one cleared while the chat was away does not come up", row().isEmpty())
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun aLongPluginCardOpensInFullAndClosesAgain() {
        val words = (1..12).joinToString("\n") { "Synthetic line $it" }
        val restore = StateRestorationTester(compose)
        restore.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { Surface(Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding()) {
                PluginCardView(LearningNote("plugin-long", words, 1, "plugin", json("plugin_id" to "weather", "card_id" to "card-1")))
            }
        } } } }
        assertEquals(6, linesOf(words))
        compose.onNodeWithText(words, useUnmergedTree = true).performClick()
        assertEquals("The tap brings the rest of the card", 12, linesOf(words))
        saveGoalCapture("row448-open-card")
        restore.emulateSavedInstanceStateRestore()
        assertEquals(12, linesOf(words))
        compose.onNodeWithText(words, useUnmergedTree = true).performClick()
        assertEquals(6, linesOf(words))
    }

    private fun linesOf(text: String): Int {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText(text, useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        return layouts.single().lineCount
    }

    @Test fun pausedGoalHasItsOwnStateAndClearControl() {
        val plan = ChatPlan(goal = json("title" to "Verify example.com", "status" to "paused",
            "turns_used" to 2, "max_turns" to 5))
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { SessionPlanBlock(plan) } } }
        compose.onNodeWithText("Goal paused").assertIsDisplayed()
        compose.onNodeWithTag("goal-clear").assertIsDisplayed()
    }

    @Test fun atLargeTextTheGoalKeepsItsOwnWords() {
        val plan = ChatPlan(goal = json("title" to "Verify example.com", "status" to "active", "turns_used" to 2, "max_turns" to 250,
            "created_at" to System.currentTimeMillis() / 1000 - 4000))
        compose.setContent {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(androidx.compose.ui.platform.LocalDensity.current.density, 2f)) {
                NativeLocalization("en") { BeaconTheme(dark = true) { SessionPlanBlock(plan) } }
            }
        }
        val words = compose.onNodeWithTag("chat-plan-goal", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue("The goal's words have ${words.width} px", words.width > 120 * compose.activity.resources.displayMetrics.density)
        compose.onNodeWithTag("goal-clear").assertIsDisplayed()
    }

    @Test fun goalDockFoldsThePlanAndKeepsClearReachable() {
        val title = "Verify example.com and record the synthetic result"
        val initial = json("title" to title, "status" to "active", "turns_used" to 2, "max_turns" to 5,
            "created_at" to 1000)
        val steps = JSONArray().put(json("content" to "Open example.com", "status" to "completed"))
            .put(json("content" to "Inspect example.com", "status" to "completed"))
            .put(json("content" to "Record result", "status" to "in_progress"))
            .put(json("content" to "Close the chat", "status" to "pending"))
        val plan = mutableStateOf(ChatPlan(initial, steps))
        val actions = mutableListOf<String>()
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    androidx.compose.foundation.layout.Column(Modifier.safeDrawingPadding(),
                        verticalArrangement = androidx.compose.foundation.layout.Arrangement.Bottom) {
                        SessionPlanBlock(plan.value, onControl = { verb ->
                            actions += verb
                            val next = when (verb) {
                                "pause" -> JSONObject(initial.toString()).put("status", "paused")
                                "resume" -> initial
                                else -> JSONObject.NULL
                            }
                            plan.value = plan.value.withControl(json("goal" to next, "revision" to actions.size.toString()))
                        })
                    }
                }
            } }
        }
        compose.onNodeWithTag("goal-clear").assertIsDisplayed()
        compose.onNodeWithText("2 of 4").assertIsDisplayed()
        compose.onNodeWithText("Open example.com").assertDoesNotExist()
        saveGoalCapture("active")
        compose.onNodeWithTag("goal-plan-count").performClick()
        compose.onNodeWithTag("goal-full-text").assertIsDisplayed()
        compose.onNodeWithText("Record result").assertIsDisplayed()
        compose.onNodeWithText("[>]").assertDoesNotExist()
        saveGoalCapture("details")
        compose.onNodeWithTag("goal-detail-pause").performClick()
        compose.onNodeWithTag("goal-detail-resume").assertIsDisplayed()
        saveGoalCapture("paused")
        compose.onNodeWithTag("goal-detail-resume").performClick()
        compose.runOnIdle { assertEquals(listOf("pause", "resume"), actions) }
        compose.onNodeWithTag("goal-close-details").performClick()
        compose.onNodeWithTag("goal-clear").performClick()
        compose.onNodeWithTag("goal-clear").assertDoesNotExist()
        compose.onNodeWithText("2 of 4").assertIsDisplayed()
        saveGoalCapture("cleared")
        compose.runOnIdle {
            assertEquals(listOf("pause", "resume", "clear"), actions)
            plan.value = plan.value.withControl(json("goal" to JSONObject(initial.toString()).put("status", "done")
                .put("updated_at", 1053), "revision" to "complete"))
        }
        compose.onNodeWithTag("goal-completion").assertIsDisplayed()
        compose.onNodeWithText("Goal achieved · 53 s").assertIsDisplayed()
        saveGoalCapture("completed")
    }

    private fun saveGoalCapture(state: String) {
        val size = args.getString("goal_capture_size") ?: return
        compose.waitForIdle()
        val shot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val folder = File(app.getExternalFilesDir(null), "goal-dock-shots").apply { mkdirs() }
        File(folder, "$size-$state.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        shot.recycle()
    }

    @Test fun aLateCacheWriteKeepsTheChatAndProfileOfItsControlReceipt() {
        val fixture = NativeExperienceFixture()
        val store = ViewModelStore()
        val first = fixture.scope.copy(profile = "default", session = "goal-cache-chat")
        val second = fixture.scope.copy(profile = "work", session = first.session)
        lateinit var vm: BeaconViewModel
        lateinit var lock: Mutex
        val prior = runBlocking { app.preferences.data.first() }
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                lock = BeaconViewModel::class.java.getDeclaredField("chatPlanWrites").apply { isAccessible = true }.get(vm) as Mutex
            }
            runBlocking { lock.lock() }
            try {
                compose.runOnUiThread {
                    field(vm, "sourceScope", first)
                    flow<ChatState>(vm, "_chat").value = ChatState(sessionId = first.session, plan = ChatPlan(goal = json("title" to "Old goal", "status" to "active")))
                    val event = BeaconViewModel::class.java.getDeclaredMethod("applyEvent", Scope::class.java, SseEvent::class.java)
                        .apply { isAccessible = true }
                    event.invoke(vm, first, SseEvent("control", json("session_id" to first.session,
                        "control" to json("goal" to JSONObject.NULL, "revision" to "")).toString()))
                    field(vm, "sourceScope", second)
                    flow<ChatState>(vm, "_chat").value = ChatState(sessionId = second.session,
                        plan = ChatPlan(goal = json("title" to "Other profile goal", "status" to "active")))
                }
            } finally { lock.unlock() }
            compose.waitUntil(10_000) { runBlocking { app.cache.read(first, CHAT_PLAN_KIND) }?.let { decodeChatPlan(it).goalKnown } == true }
            val saved = runBlocking { app.cache.read(first, CHAT_PLAN_KIND) }
            assertEquals(null, decodeChatPlan(saved).goal)
            assertEquals("Other profile goal", vm.chat.value.plan.goal?.optString("title"))
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.cache.delete(first, CHAT_PLAN_KIND)
                app.preferences.updateData { prior }
            }
        }
    }

    @Test fun theLearningLineAndPlanBlockAreDrawn() {
        val theme = args.getString("native_ui_theme", "dark")
        val language = args.getString("native_ui_language", "en")
        val fixture = NativeExperienceFixture()
        val owner = fixture.scope
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        val prior = runBlocking { app.preferences.data.first() }
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it[stringPreferencesKey("assistant_profile")] = "default" } }
            compose.runOnUiThread {
                compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", owner.session("chat-a"))
                flow<AppState>(vm, "_ui").value = AppState(origin = owner.origin, authenticated = true, owner = owner.owner, profile = owner.profile,
                    chatProfile = owner.profile, tab = "Chat", connected = true, restoringSession = false,
                    bootstrap = json("optional_features" to json("plugin" to "available")))
                val at = System.currentTimeMillis()
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Synthetic chat",
                    messages = listOf(Message("u1", "user", "Synthetic question", recordedAt = at - 4_000, sentAsGoal = true),
                        Message("a1", "assistant", "Synthetic reply", recordedAt = at - 3_000)),
                    raw = json("session_id" to "chat-a", "profile" to owner.profile, "message_count" to 2),
                    projectionReady = true,
                    learningNotes = listOf(LearningNote("demo:1", "Memory updated", at - 2_000, "memory")),
                    plan = ChatPlan(goal = json("title" to "Synthetic goal", "status" to "active", "turns_used" to 1, "max_turns" to 5),
                        todos = JSONArray().put(json("id" to "1", "content" to "Synthetic plan step", "status" to "in_progress")), todoRevision = 1))
            }
            compose.setContent {
                CompositionLocalProvider(LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                    NativeLocalization(language) { BeaconTheme(dark = theme != "light") {
                        CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject()) {
                            // The app's shell paints this page; without it the still keeps the test window's light background.
                            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                                Box(Modifier.fillMaxSize().imePadding().safeDrawingPadding()) { ChatScreen(vm) }
                            }
                        }
                    } }
                }
            }
            compose.waitUntil(15_000) {
                compose.onAllNodesWithTag("learned-card:demo:1").fetchSemanticsNodes().isNotEmpty() &&
                    compose.onAllNodesWithTag("chat-plan").fetchSemanticsNodes().isNotEmpty()
            }
            compose.waitForIdle()
            compose.onNodeWithTag("learned-card:demo:1").assertIsDisplayed()
            compose.onNodeWithTag("chat-plan").assertIsDisplayed()
            compose.onNodeWithTag("sent-as-goal:u1").assertIsDisplayed()
            if (args.getString("goal_capture_size") != null) {
                saveGoalCapture("chat-active")
                compose.onNodeWithTag("goal-plan-count").performClick()
                compose.onNodeWithTag("goal-detail-edit").performClick()
                compose.onNodeWithTag("goal-draft").assertIsDisplayed()
                compose.onNodeWithTag("message-send").assertIsDisplayed()
                saveGoalCapture("armed")
                compose.onNodeWithTag("goal-draft").performClick()
                closeSoftKeyboard()
                compose.runOnIdle {
                    vm.composer(TextFieldValue())
                    val chat = flow<ChatState>(vm, "_chat")
                    chat.value = chat.value.copy(plan = chat.value.plan.copy(
                        goal = json("title" to "Synthetic goal", "status" to "done", "turns_used" to 2,
                            "created_at" to 1000, "updated_at" to 1053), completionRow = "a1"))
                }
                compose.onNodeWithTag("goal-completion").assertIsDisplayed()
                saveGoalCapture("inline")
            }
            val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
            if (bitmap != null) {
                val directory = File(app.getExternalFilesDir(null), "chat-pass-shots").apply { mkdirs() }
                File(directory, "$theme-$language.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    /** 445: a running goal showed no time at all. */
    @Test fun aRunningGoalShowsItsTimeAndAPausedOneHoldsIt() {
        val started = System.currentTimeMillis() / 1000 - 65
        fun goal(status: String) = ChatPlan(goal = json("title" to "Verify example.com", "status" to status, "created_at" to started,
            "updated_at" to started + 30))
        val plan = androidx.compose.runtime.mutableStateOf(goal("active"))
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { SessionPlanBlock(plan.value) } } }
        fun seconds(): Int {
            val clock = compose.onNodeWithTag("goal-elapsed", useUnmergedTree = true).fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text.split(':').map { it.toInt() }
            return clock[0] * 60 + clock[1]
        }
        assertTrue("starts at the goal's age", seconds() in 65..75)
        compose.mainClock.advanceTimeBy(60_000)
        val advanced = seconds()
        assertTrue("moves on with the clock", advanced >= 120)
        compose.runOnIdle { plan.value = goal("paused") }
        compose.mainClock.advanceTimeBy(60_000)
        assertTrue("a pause holds it", seconds() in advanced..advanced + 2)
    }

    /** 445: a goal Hermes paused says why on its sheet; the owner's own pause and a running goal say nothing. */
    @Test fun aGoalHermesPausedSaysWhyOnItsSheet() {
        fun goal(status: String, reason: String) = ChatPlan(goal = json("title" to "Verify example.com", "status" to status,
            "paused_reason" to reason, "turns_used" to 20, "max_turns" to 20))
        val plan = mutableStateOf(goal("paused", "turn budget exhausted (20/20)"))
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { SessionPlanBlock(plan.value) } } }
        compose.onNodeWithTag("chat-plan-goal", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("goal-pause-reason").assertTextEquals("All turns used")
        saveGoalCapture("row445-pause-reason")
        compose.runOnIdle { plan.value = goal("paused", "waiting on you: Please confirm the synthetic release.") }
        compose.onNodeWithTag("goal-pause-reason").assertTextEquals("\u2068Please confirm the synthetic release.\u2069")
        compose.onAllNodesWithText("Waiting for you", useUnmergedTree = true).assertCountEquals(2)
        saveGoalCapture("goal-waits-for-owner")
        compose.runOnIdle { plan.value = goal("paused", "user-paused") }
        compose.onNodeWithTag("goal-pause-reason").assertDoesNotExist()
        compose.runOnIdle { plan.value = goal("active", "turn budget exhausted (20/20)") }
        compose.onNodeWithTag("goal-pause-reason").assertDoesNotExist()
    }

    /** 445: Hermes keeps no pause time, so a goal opened already paused shows no time (its last turn's time would not be the goal's). */
    @Test fun aGoalOpenedPausedShowsNoTime() {
        val plan = ChatPlan(goal = json("title" to "Verify example.com", "status" to "paused", "created_at" to 1000, "updated_at" to 1090))
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { SessionPlanBlock(plan) } } }
        compose.onNodeWithText("Goal paused").assertIsDisplayed()
        compose.onNodeWithTag("goal-elapsed", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("chat-plan-goal", useUnmergedTree = true).performClick()
        compose.onNodeWithTag("goal-full-text").assertIsDisplayed()
        compose.onNodeWithTag("goal-detail-elapsed").assertDoesNotExist()
    }
}
