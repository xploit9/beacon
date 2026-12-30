package dev.hermes.android

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performFirstLinkClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.ui.ChatGlance
import dev.hermes.android.ui.ChatGlances
import dev.hermes.android.ui.GLANCE_PROFILES_KIND
import dev.hermes.android.ui.encodeFor
import dev.hermes.android.ui.ChatScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.TranscriptScrollProbe
import dev.hermes.android.voice.CallTranscript
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Red-first tabletops for CHAT batch 1 rows 42, 95, 96, 100 and 106. */
class ChatB1UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private var priorImeSetting: String? = null

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun rawFor(fixture: NativeExperienceFixture, scope: Scope, messages: List<Message>): JSONObject =
        fixture.snapshot(scope.session).apply {
            put("session_id", scope.session)
            put("profile", scope.profile)
            put("model", "synthetic-model")
            put("model_provider", "fixture")
            put("messages", JSONArray(messages.mapIndexed { index, message ->
                json(
                    "id" to message.id,
                    "role" to message.role,
                    "content" to message.text,
                    "timestamp" to if (message.recordedAt > 0L) message.recordedAt / 1000.0 else JSONObject.NULL,
                    "display_kind" to message.displayKind,
                )
            }))
        }

    private fun setChat(
        vm: BeaconViewModel,
        fixture: NativeExperienceFixture,
        scope: Scope,
        messages: List<Message>,
        streamId: String = "",
        liveText: String = "",
        callMessages: List<CallTranscript> = emptyList(),
        projectionReady: Boolean = true,
        approval: JSONObject? = null,
    ) {
        field(vm, "sourceScope", scope)
        field(vm, "sessionGeneration", 1)
        flow<ChatState>(vm, "_chat").value = ChatState(
            sessionId = scope.session,
            title = "Synthetic CHAT batch 1",
            messages = messages,
            raw = rawFor(fixture, scope, messages),
            streamId = streamId,
            liveText = liveText,
            callMessages = callMessages,
            projectionReady = projectionReady,
            approval = approval,
        )
    }

    private fun withChat(
        setup: (BeaconViewModel, Scope, NativeExperienceFixture) -> Unit,
        content: @Composable (BeaconViewModel) -> Unit = { ChatScreen(it) },
        restore: StateRestorationTester? = null,
        connected: Boolean = true,
        block: (BeaconViewModel, Scope, NativeExperienceFixture) -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val fixture = NativeExperienceFixture("synthetic-chat-b1")
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        val account = fixture.scope.copy(profile = "", session = "")
        val prior = runBlocking { app.preferences.data.first() }
        val priorGlanceProfiles = runBlocking { app.cache.read(account, GLANCE_PROFILES_KIND) }
        try {
            val admission = runBlocking {
                app.auth.persist(fixture.client.auth)
                checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission)
            }
            fixture.client.markAuthPersisted(admission)
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.cache.delete(scope, "draft")
                app.cache.delete(scope, "pending")
                app.cache.delete(scope, "session")
                app.cache.delete(fixture.scope, "chat-glances")
            }
            val vm = compose.runOnUiThread {
                ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnIdle {
                field(vm, "client", fixture.client)
                field(vm, "originGeneration", 1)
                field(vm, "cachedOwnerAdmission", admission)
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = scope.origin,
                    authenticated = true,
                    owner = scope.owner,
                    profile = scope.profile,
                    chatProfile = scope.profile,
                    tab = "Chat",
                    connected = connected,
                    restoringSession = false,
                )
                setup(vm, scope, fixture)
            }
            val rendered: @Composable () -> Unit = { NativeLocalization("en") { BeaconTheme(dark = true) { content(vm) } } }
            if (restore == null) compose.setContent(rendered) else restore.setContent(rendered)
            compose.waitForIdle()
            block(vm, scope, fixture)
        } finally {
            restoreImeSetting()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.cache.delete(scope, "draft")
                app.cache.delete(scope, "pending")
                app.cache.delete(scope, "session")
                app.cache.delete(fixture.scope, "chat-glances")
                if (priorGlanceProfiles == null) app.cache.delete(account, GLANCE_PROFILES_KIND)
                else app.cache.write(account, GLANCE_PROFILES_KIND, priorGlanceProfiles, protected = true)
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun history(scope: Scope, count: Int): List<Message> =
        (0 until count).map { index ->
            val role = if (index % 2 == 0) "user" else "assistant"
            Message("history-$index", role, "Synthetic history row $index", sessionId = scope.session, recordedAt = 1_700_000_000_000L + index * 1_000L)
        }

    private fun streamText(lines: Int): String = (0 until lines).joinToString("\n\n") {
        "Stream line $it with enough words to make this synthetic reply taller than the phone."
    }

    /** Row 42: Hermes waits on a write, as its command cards do; the description is what the card shows first. */
    private fun waitingApproval(): JSONObject = json("approval_id" to "p42-waiting", "kind" to "approval",
        "description" to "Synthetic approval p42", "command" to "<synthetic write>", "choices" to JSONArray(listOf("once", "deny")))

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    private fun restoreImeSetting() {
        val prior = priorImeSetting ?: return
        priorImeSetting = null
        shell(if (prior == "null" || prior.isBlank()) "settings delete secure show_ime_with_hard_keyboard" else "settings put secure show_ime_with_hard_keyboard $prior")
    }

    private fun showKeyboard() {
        if (priorImeSetting == null) {
            priorImeSetting = shell("settings get secure show_ime_with_hard_keyboard")
            shell("settings put secure show_ime_with_hard_keyboard 1")
        }
        compose.onNodeWithTag("message-input").performClick()
        compose.onNodeWithTag("message-input").performSemanticsAction(SemanticsActions.RequestFocus) { it() }
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            input.showSoftInput(compose.activity.currentFocus, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).show(WindowInsetsCompat.Type.ime())
        }
        compose.waitUntil(15_000) {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        compose.waitForIdle()
    }

    private fun visibleInputText(): String =
        compose.onNodeWithTag("message-input").fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun hideKeyboard() {
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            input.hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0)
            WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).hide(WindowInsetsCompat.Type.ime())
        }
        runCatching { Espresso.closeSoftKeyboard() }
        compose.waitUntil(15_000) {
            ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) != true
        }
        compose.waitForIdle()
    }

    @Test fun streamingBelowChangesCountAndPulsesOnlyWhileStreaming() = withChat(
        setup = { vm, scope, fixture ->
            setChat(vm, fixture, scope, history(scope, 12), streamId = "runtime-chat-a", liveText = streamText(36))
        },
    ) { vm, _, _ ->
        compose.waitUntil(15_000) { TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount?.let { it >= 13 } == true }
        val list = requireNotNull(TranscriptScrollProbe.state)
        // Row 42: the count stands only while the whole reply is below the screen, so the page goes above all of it.
        val transcript = compose.onNodeWithTag("conversation-transcript")
        repeat(12) {
            if (list.canScrollBackward) {
                transcript.performTouchInput { swipeDown() }
                compose.waitForIdle()
            }
        }
        compose.waitUntil(15_000) { !list.canScrollBackward }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertExists()
        compose.waitUntil(15_000) {
            runCatching {
                compose.onNodeWithTag("scroll-to-latest-count", useUnmergedTree = true).fetchSemanticsNode()
                    .config[SemanticsProperties.Text].joinToString("") { it.text } == "36"
            }.getOrDefault(false)
        }
        compose.onNodeWithTag("scroll-to-latest-count", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle {
            val current = flow<ChatState>(vm, "_chat").value
            flow<ChatState>(vm, "_chat").value = current.copy(liveText = streamText(40))
        }
        compose.waitUntil(10_000) {
            runCatching {
                compose.onNodeWithTag("scroll-to-latest-count", useUnmergedTree = true).fetchSemanticsNode()
                    .config[SemanticsProperties.Text].joinToString("") { it.text } == "40"
            }.getOrDefault(false)
        }
        // Row 42: a part of the reply on the screen is no number of lines below it; the arrow stays.
        repeat(12) {
            if (list.canScrollForward && list.layoutInfo.visibleItemsInfo.none { it.key == "live" }) {
                transcript.performTouchInput { swipeUp() }
                compose.waitForIdle()
            }
        }
        compose.waitUntil(15_000) { list.layoutInfo.visibleItemsInfo.any { it.key == "live" } }
        compose.onAllNodesWithTag("scroll-to-latest-count", useUnmergedTree = true).assertCountEquals(0)
        compose.onNodeWithTag("scroll-to-latest", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertExists()
        compose.runOnIdle {
            val current = flow<ChatState>(vm, "_chat").value
            // A finished turn lands in the transcript; a dangling live copy would send the ViewModel to settle it.
            val settled = Message("stream-settled", "assistant", current.liveText, sessionId = current.sessionId, recordedAt = 1_700_000_100_000L)
            flow<ChatState>(vm, "_chat").value = current.copy(messages = current.messages + settled, streamId = "", liveText = "")
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("scroll-to-latest-count", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        compose.onAllNodesWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertCountEquals(0)
        val settled = runCatching {
            compose.waitUntil(10_000) {
                TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount?.let { it >= 13 } == true &&
                    TranscriptScrollProbe.state?.canScrollForward == true
            }
        }.isSuccess
        val jumpStays = runCatching { compose.waitUntil(5_000) { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isNotEmpty() } }.isSuccess
        val live = TranscriptScrollProbe.state
        val state = vm.chat.value
        assertTrue(
            "the jump control stays while the hidden tail remains (settled=$settled, jump=$jumpStays, canScrollForward=${live?.canScrollForward}, " +
                "index=${live?.firstVisibleItemIndex}, offset=${live?.firstVisibleItemScrollOffset}, total=${live?.layoutInfo?.totalItemsCount}, " +
                "messages=${state.messages.size}, streamId='${state.streamId}', liveText=${state.liveText.length})",
            settled && jumpStays && live?.canScrollForward == true,
        )
    }

    /** Row 42: a waiting card below the screen is what the button says; a tap brings its first line up, and the words go once it shows or is answered. */
    @Test fun needsYouStandsWhileTheWaitingCardIsBelowAndATapBringsItsFirstLineUp() = withChat(
        setup = { vm, scope, fixture ->
            setChat(vm, fixture, scope, history(scope, 12), streamId = "runtime-chat-a", liveText = streamText(36), approval = waitingApproval())
        },
    ) { vm, _, _ ->
        compose.waitUntil(15_000) { TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount?.let { it >= 14 } == true }
        val list = requireNotNull(TranscriptScrollProbe.state)
        val approval = waitingApproval()
        val cardKey = "approval:" + approval.string("approval_id")
        // The page stands above the whole waiting card, as it does when the following stopped at the reply's first line.
        val transcript = compose.onNodeWithTag("conversation-transcript")
        repeat(12) {
            if (list.canScrollBackward) {
                transcript.performTouchInput { swipeDown() }
                compose.waitForIdle()
            }
        }
        compose.waitUntil(15_000) { !list.canScrollBackward }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest-needs-you", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Waiting for your answer").assertExists()
        // It takes the number's place, though the reply below the screen is one the count could name.
        compose.onAllNodesWithTag("scroll-to-latest-count", useUnmergedTree = true).assertCountEquals(0)
        // Answered elsewhere: the words go and the count of the hidden reply is back.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = null) }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest-needs-you", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        compose.waitUntil(15_000) {
            runCatching {
                compose.onNodeWithTag("scroll-to-latest-count", useUnmergedTree = true).fetchSemanticsNode()
                    .config[SemanticsProperties.Text].joinToString("") { it.text } == "36"
            }.getOrDefault(false)
        }
        // It waits again: the tap goes to the card's own first line, past no part of it, and the words go as it comes into view.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = approval) }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest-needs-you", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // With the keyboard up the card's buttons would stand under it: the tap puts it away.
        compose.onNodeWithTag("message-input").performClick()
        compose.waitUntil(10_000) { runCatching { compose.onNodeWithTag("message-input").assertIsFocused() }.isSuccess }
        compose.onNodeWithTag("scroll-to-latest").performClick()
        compose.waitUntil(15_000) { !list.canScrollForward && list.layoutInfo.visibleItemsInfo.any { it.key == cardKey } }
        compose.onNodeWithTag("message-input").assertIsNotFocused()
        compose.onNodeWithText("Synthetic approval p42").assertIsDisplayed()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("scroll-to-latest-needs-you", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
        // At the card nothing is left to go to: no control lies over its buttons.
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isEmpty() }
        // A card taller than the screen opens at its first line, not past it.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(approval = null,
            clarification = json("clarify_id" to "tall", "kind" to "clarify", "question" to "Synthetic tall question", "choices" to JSONArray((1..90).map { "Synthetic choice $it" }))) }
        repeat(12) {
            if (list.canScrollBackward) {
                transcript.performTouchInput { swipeDown() }
                compose.waitForIdle()
            }
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest-needs-you", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // One movement: on no frame of the way does the screen stand past the card's first line.
        var past = 0
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("scroll-to-latest").performClick()
        repeat(180) {
            compose.mainClock.advanceTimeByFrame()
            compose.runOnUiThread { list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "clarify:tall" }?.let { past = minOf(past, it.offset - list.layoutInfo.viewportStartOffset) } }
        }
        compose.mainClock.autoAdvance = true
        assertTrue("the way to the card went ${-past} px past its first line", past >= -2)
        // The list's own first item: the reply above may still end in the 12 dp of padding over the card, where nobody reads it.
        compose.waitUntil(15_000) { !list.isScrollInProgress && list.layoutInfo.visibleItemsInfo.any { it.index == list.firstVisibleItemIndex && it.key == "clarify:tall" } }
        compose.onNodeWithText("Synthetic tall question").assertIsDisplayed()
        assertTrue("the question is taller than the screen", list.canScrollForward)
    }

    @Test fun wordsUnderOtherKeepTheirFieldAfterAFold() = otherAfterAFold(
        json("clarify_id" to "one", "kind" to "clarify", "question" to "Which color?", "choices" to JSONArray().put("Amber").put("Blue")))

    @Test fun wordsUnderOtherOfOneOfTwoQuestionsKeepTheirFieldAfterAFold() = otherAfterAFold(
        json("clarify_id" to "two", "kind" to "clarify", "questions" to JSONArray()
            .put(json("qid" to "size", "question" to "Which size?", "choices" to JSONArray().put("Small").put("Large")))
            .put(json("qid" to "color", "question" to "Which color?", "choices" to JSONArray().put("Amber").put("Blue")))), choice = "Large")

    private fun otherAfterAFold(prompt: JSONObject, choice: String? = null) {
        val restore = StateRestorationTester(compose)
        withChat(
            setup = { vm, scope, fixture ->
                setChat(vm, fixture, scope, listOf(Message("asked", "user", "Paint the fence", sessionId = scope.session)))
                flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(clarification = prompt)
            },
            restore = restore,
        ) { _, _, _ ->
            compose.waitUntil(15_000) { compose.onAllNodesWithText("Other…").fetchSemanticsNodes().isNotEmpty() }
            choice?.let { compose.onNodeWithText(it).performScrollTo().performClick() }
            compose.onAllNodesWithText("Other…").onLast().performScrollTo().performClick()
            compose.onNode(hasSetTextAction() and hasText("Your answer")).performScrollTo().performTextInput("Green")
            compose.waitForIdle()
            restore.emulateSavedInstanceStateRestore()
            compose.waitForIdle()
            compose.onNode(hasSetTextAction() and hasText("Green")).assertExists()
            // A choice he tapped is no answer of his own words, and the field stays while he writes it anew.
            compose.onNode(hasSetTextAction() and hasText("Your answer")).performTextClearance()
            compose.onNode(hasSetTextAction() and hasText("Your answer")).assertExists()
        }
    }

    @Test fun unreadChatOpensAtFirstUnreadAndMarksOnlyThatGlanceSeen() {
        val restore = StateRestorationTester(compose)
        withChat(
            setup = { vm, scope, fixture ->
                val seen = 1_700_000_100_000L
                val messages = (0 until 32).map { index ->
                    val at = if (index < 16) seen - (16 - index) * 1_000L else seen + (index - 15) * 1_000L
                    Message("unread-$index", if (index % 2 == 0) "assistant" else "user", "Synthetic unread row $index", sessionId = scope.session, recordedAt = at)
                }
                setChat(vm, fixture, scope, messages)
                val ui = flow<AppState>(vm, "_ui").value
                flow<AppState>(vm, "_ui").value = ui.copy(sessions = listOf(json(
                    "session_id" to scope.session,
                    "profile" to scope.profile,
                    "title" to "Synthetic unread chat",
                    "message_count" to messages.size,
                    "started_at" to (seen - 60_000L) / 1000.0,
                    "last_active" to (seen + 17_000L) / 1000.0,
                )))
                val stored = ChatGlances(
                    account = scope.copy(profile = "", session = "").key,
                    base = mapOf(scope.profile to seen - 60_000L),
                    rows = mapOf("${scope.profile}:${scope.session}" to ChatGlance(seen = seen, preview = "Older line", role = "assistant", at = seen)),
                )
                runBlocking {
                    app.cache.write(scope.copy(session = ""), "chat-glances", stored.encodeFor(scope.profile), protected = true)
                }
                vm.loadGlances()
            },
            restore = restore,
        ) { vm, scope, _ ->
            val atFirstUnread = runCatching { compose.waitUntil(15_000) { TranscriptScrollProbe.state?.firstVisibleItemIndex == 16 } }.isSuccess
            val probe = TranscriptScrollProbe.state
            assertTrue(
                "an unread chat opens at its first new message (index=${probe?.firstVisibleItemIndex}, offset=${probe?.firstVisibleItemScrollOffset}, " +
                    "total=${probe?.layoutInfo?.totalItemsCount}, glanceRows=${vm.glances.value.rows.keys}, account=${vm.glances.value.account.take(12)}, " +
                    "current=${vm.glanceAccountKey().take(12)}, divider=${compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().size})",
                atFirstUnread,
            )
            compose.onNodeWithTag("unread-divider").assertIsDisplayed()
            compose.onNodeWithText("New messages").assertIsDisplayed()
            compose.onNodeWithText("Synthetic unread row 16").assertIsDisplayed()
            compose.waitUntil(15_000) {
                (vm.glances.value.rows["${scope.profile}:${scope.session}"]?.seen ?: 0L) >= 1_700_000_117_000L
            }
            val key = "${scope.profile}:${scope.session}"
            assertEquals("only the one glance row exists", listOf(key), vm.glances.value.rows.keys.toList())

            restore.emulateSavedInstanceStateRestore()
            compose.waitForIdle()
            val dividerRestored = runCatching {
                compose.waitUntil(5_000) {
                    compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().isNotEmpty() &&
                        TranscriptScrollProbe.state?.firstVisibleItemIndex == 16
                }
            }.isSuccess
            assertTrue("the seen divider stays after saved-state restoration", dividerRestored)
            compose.onNodeWithTag("unread-divider").assertIsDisplayed()
        }
    }

    /** A chat Hermes shortened while it was open is listed under a new id: looking at it still counts. */
    @Test fun aChatOpenUnderItsEarlierIdIsMarkedRead() = withChat(setup = { vm, scope, fixture ->
        val at = 1_700_000_100_000L
        setChat(vm, fixture, scope, listOf(Message("earlier-0", "assistant", "Synthetic answer", sessionId = scope.session, recordedAt = at)))
        flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(sessions = listOf(json("session_id" to "chat-newer", "_lineage_root_id" to scope.session,
            "profile" to scope.profile, "title" to "Synthetic chat", "message_count" to 1, "last_active" to at / 1000.0)))
        vm.loadGlances()
    }) { vm, scope, _ ->
        compose.waitUntil(8_000) { (vm.glances.value.rows["${scope.profile}:${scope.session}"]?.seen ?: 0L) >= 1_700_000_100_000L }
        compose.onAllNodesWithTag("unread-divider").assertCountEquals(0)
    }

    @Test fun profileSwitchWaitsForPendingGlanceBeforeResolvingUnread() {
        val seen = 1_700_000_100_000L
        val coderChatId = "coder-unread"
        val messages = (0 until 32).map { index ->
            val at = if (index < 16) seen - (16 - index) * 1_000L else seen + (index - 15) * 1_000L
            Message("coder-unread-$index", if (index % 2 == 0) "assistant" else "user", "Synthetic unread row $index",
                sessionId = coderChatId, recordedAt = at)
        }
        val captured = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gateUsed = AtomicBoolean(false)
        withChat(
            setup = { vm, scope, fixture ->
                vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                setChat(vm, fixture, scope, history(scope, 4))
                val coder = scope.copy(profile = "coder", session = "")
                val coderChat = coder.session(coderChatId)
                fixture.addProfileConversation("coder", coderChatId, "Synthetic coder unread chat")
                val rows = JSONArray().apply {
                    messages.forEach { message ->
                        put(json("id" to message.id, "role" to message.role, "content" to message.text,
                            "timestamp" to message.recordedAt / 1000.0, "display_kind" to message.displayKind))
                    }
                }
                fixture.sessions.getValue(coderChatId).put("messages", rows)
                fixture.sessions.getValue(coderChatId).getJSONObject("info")
                    .put("started_at", (seen - 60_000L) / 1000.0).put("last_active", (seen + 17_000L) / 1000.0)
                val raw = rawFor(fixture, coderChat, messages)
                val account = scope.copy(profile = "", session = "").key
                val stored = ChatGlances(
                    account = account,
                    base = mapOf("coder" to seen - 60_000L),
                    rows = mapOf("coder:$coderChatId" to ChatGlance(seen = seen, preview = "Older line", role = "assistant", at = seen)),
                )
                runBlocking {
                    app.cache.write(coder, "selected-session", coderChatId, protected = true)
                    app.cache.write(coder, "conversation-index", json("sessions" to JSONArray().put(json(
                        "session_id" to coderChatId,
                        "profile" to "coder",
                        "title" to "Synthetic coder unread chat",
                        "message_count" to messages.size,
                        "started_at" to (seen - 60_000L) / 1000.0,
                        "last_active" to (seen + 17_000L) / 1000.0,
                    ))).toString(), protected = true)
                    app.cache.write(coderChat, "session", raw.toString(), protected = false)
                    app.cache.write(coder, "chat-glances", stored.encodeFor("coder"), protected = true)
                }
            },
        ) { vm, scope, fixture ->
            val coder = scope.copy(profile = "coder", session = "")
            val coderChat = coder.session(coderChatId)
            val priorReadKinds = app.cache.readKindsForTest
            try {
                compose.waitUntil(30_000) { vm.ui.value.profile == "default" && vm.chat.value.sessionId == scope.session }
                app.cache.readKindsForTest = { profile, kinds ->
                    if (profile.profile == "coder" && "chat-glances" in kinds && gateUsed.compareAndSet(false, true)) {
                        captured.countDown()
                        check(release.await(600, TimeUnit.SECONDS))
                    }
                }
                compose.runOnIdle { vm.switchProfile("coder") }
                compose.waitUntil(30_000) { captured.count == 0L }
                val switched = runCatching {
                    compose.waitUntil(60_000) {
                        vm.ui.value.profile == "coder" && vm.chat.value.sessionId == coderChatId && vm.chat.value.projectionReady &&
                            vm.ui.value.sessions.any { it.string("session_id", it.string("id")) == coderChatId }
                    }
                }.isSuccess
                assertTrue(
                    "the switch reaches the coder chat while its glance read waits (profile='${vm.ui.value.profile}', " +
                        "session='${vm.chat.value.sessionId}', projectionReady=${vm.chat.value.projectionReady}, messages=${vm.chat.value.messages.size}, " +
                        "raw=${vm.chat.value.raw.length()}, sessions=${vm.ui.value.sessions.map { it.string("session_id", it.string("id")) }}, " +
                        "glanceAccount='${vm.glanceAccountKey().take(12)}', glanceLoaded=${vm.glanceLoadedProfiles.value}, " +
                        "gateUsed=${gateUsed.get()}, captured=${captured.count}, notice='${vm.ui.value.notice}', error='${vm.ui.value.error}')",
                    switched,
                )
                compose.waitUntil(15_000) { vm.glances.value.account == vm.glanceAccountKey() }
                compose.waitForIdle()
                assertTrue("the glance read is still waiting", gateUsed.get() && captured.count == 0L)
                assertTrue("the coder glance is not loaded yet", "coder" !in vm.glanceLoadedProfiles.value)
                compose.onAllNodesWithTag("unread-divider").assertCountEquals(0)

                release.countDown()
                val resolved = runCatching {
                    compose.waitUntil(60_000) {
                        TranscriptScrollProbe.state?.firstVisibleItemIndex == 16 &&
                            compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().isNotEmpty()
                    }
                }.isSuccess
                val probe = TranscriptScrollProbe.state
                assertTrue(
                    "a pending profile glance must not consume unread (index=${probe?.firstVisibleItemIndex}, " +
                        "rows=${vm.glances.value.rows.keys}, divider=${compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().size})",
                    resolved,
                )
                compose.onNodeWithTag("unread-divider").assertIsDisplayed()
                compose.onNodeWithText("Synthetic unread row 16").assertIsDisplayed()
            } finally {
                release.countDown()
                app.cache.readKindsForTest = priorReadKinds
                runBlocking {
                    listOf("selected-session", "conversation-index", "chat-glances", "screens", "read-invalidated-at",
                        "new-chat-shell", "new-chat-attempt", "initial-draft", "beacon-session", "beacon-opening").forEach { app.cache.delete(coder, it) }
                    listOf("session", "draft", "pending", "client-created-shell", "running-turn", "live-turn",
                        "live:runtime-$coderChatId", "live:$coderChatId", "side-question").forEach { app.cache.delete(coderChat, it) }
                }
            }
        }
    }

    @Test fun swipeRightQuotesCancelsAndSendsTheQuotePayload() = withChat(
        setup = { vm, scope, fixture ->
            setChat(vm, fixture, scope, listOf(
                Message("quote-target", "assistant", "Earlier synthetic reply for quoting", sessionId = scope.session, recordedAt = 1_700_000_000_000L),
                Message("quote-latest", "user", "Latest synthetic line", sessionId = scope.session, recordedAt = 1_700_000_001_000L),
            ))
        },
    ) { vm, _, fixture ->
        compose.onNodeWithTag("message-bubble:quote-target").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("message-row:quote-target").performTouchInput { swipeRight() }
        compose.onNodeWithTag("reply-bar").assertIsDisplayed()
        compose.onNodeWithTag("reply-quote-text", useUnmergedTree = true).assertTextEquals("Earlier synthetic reply for quoting")
        assertEquals("the visible field stays clean", "", visibleInputText())
        assertEquals("the quote stays a leading Markdown quote", "> Earlier synthetic reply for quoting\n\n", vm.composer.value.text)

        compose.onNodeWithTag("reply-cancel").performClick()
        compose.onAllNodesWithTag("reply-bar").assertCountEquals(0)

        compose.onNodeWithTag("message-bubble:quote-target").performTouchInput { longClick() }
        compose.onNodeWithTag("message-actions-more:quote-target").performScrollTo().performClick()
        compose.onNodeWithTag("message-quote:quote-target", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNodeWithTag("reply-bar").assertIsDisplayed()
        assertEquals("long-press Quote uses the reply bar and keeps the field clean", "", visibleInputText())

        compose.onNodeWithTag("reply-cancel").performClick()
        compose.onNodeWithTag("message-row:quote-target").performTouchInput { swipeRight() }
        compose.onNodeWithTag("reply-bar").assertIsDisplayed()
        compose.onNodeWithTag("message-input").performTextInput("Answer with context")
        compose.onNodeWithTag("message-send").performClick()
        val submitted = runCatching {
            compose.waitUntil(60_000) {
                fixture.requests.any { it.string("method") == "prompt.submit" } ||
                    vm.ui.value.notice.isNotBlank() || vm.ui.value.error.isNotBlank()
            }
        }.isSuccess && fixture.requests.any { it.string("method") == "prompt.submit" }
        assertTrue(
            "swipe-quoted reply sends (notice='${vm.ui.value.notice}', error='${vm.ui.value.error}', refusal=${vm.sendRefusal()}, " +
                "composer='${vm.composer.value.text}', uncertain='${vm.chat.value.uncertain}', " +
                "requests=${fixture.requests.map { it.string("method") }.takeLast(20)})",
            submitted,
        )
        val request = fixture.requests.last { it.string("method") == "prompt.submit" }
        assertEquals(
            "> Earlier synthetic reply for quoting\n\nAnswer with context",
            request.getJSONObject("params").string("text"),
        )
    }

    @Test fun quotedSlashCommandStagesKeepsAndSendsTheQuote() = withChat(
        setup = { vm, scope, fixture ->
            fixture.extraCommands = listOf("/plan" to "Write a markdown implementation plan")
            fixture.commandDispatchResult = json("type" to "send", "message" to "Expanded synthetic plan", "display" to "/plan check")
            setChat(vm, fixture, scope, listOf(
                Message("plan-quote", "assistant", "Earlier synthetic reply for planning", sessionId = scope.session, recordedAt = 1_700_000_000_000L),
                Message("plan-latest", "user", "Latest synthetic line", sessionId = scope.session, recordedAt = 1_700_000_001_000L),
            ))
        },
    ) { vm, _, fixture ->
        try {
            compose.waitUntil(15_000) {
                vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name").removePrefix("/") == "plan" } == true
            }
            compose.onNodeWithTag("message-bubble:plan-quote").performScrollTo().assertIsDisplayed()
            compose.onNodeWithTag("message-row:plan-quote").performTouchInput { swipeRight() }
            compose.onNodeWithTag("reply-bar").assertIsDisplayed()
            compose.onNodeWithTag("message-input").performTextInput("/pl")
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("slash-suggestions").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("composer-command:plan").performScrollTo().performClick()
            // Row 446: the pick is a chip; the box holds only the command's words.
            compose.waitUntil(10_000) { visibleInputText() == "" }
            compose.onNodeWithTag("command-draft").assertExists()
            assertEquals("> Earlier synthetic reply for planning\n\n/plan ", vm.composer.value.text)
            compose.onNodeWithTag("message-input").performTextInput("check")
            compose.waitUntil(10_000) { visibleInputText() == "check" }
            assertEquals("> Earlier synthetic reply for planning\n\n/plan check", vm.composer.value.text)
            assertEquals("the composer is ready to send", null, vm.sendRefusal())
            hideKeyboard()
            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.onNodeWithTag("conversation-actions-menu").assertIsDisplayed()
            compose.onNodeWithText("Send as text", useUnmergedTree = true).assertExists()
            Espresso.pressBack()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("conversation-actions-menu").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("message-send").performClick()
            val dispatchWait = runCatching {
                compose.waitUntil(60_000) {
                    fixture.requests.any { it.string("method") in setOf("command.dispatch", "slash.exec") } ||
                        vm.ui.value.notice.isNotBlank() || vm.ui.value.error.isNotBlank()
                }
            }.isSuccess
            val dispatched = fixture.requests.any { it.string("method") in setOf("command.dispatch", "slash.exec") }
            val submitWait = runCatching {
                compose.waitUntil(60_000) {
                    fixture.requests.any { it.string("method") == "prompt.submit" } ||
                        vm.ui.value.notice.isNotBlank() || vm.ui.value.error.isNotBlank()
                }
            }.isSuccess
            val submitted = fixture.requests.any { it.string("method") == "prompt.submit" }
            val planRow = vm.data.value["slash:catalog"]?.rows("commands")?.firstOrNull { it.string("name").removePrefix("/") == "plan" }
            assertTrue(
                "quoted slash command sends after command.dispatch (dispatchWait=$dispatchWait, dispatched=$dispatched, submitWait=$submitWait, " +
                    "notice='${vm.ui.value.notice}', error='${vm.ui.value.error}', refusal=${vm.sendRefusal()}, planRow=$planRow, " +
                    "composer='${vm.composer.value.text}', uncertain='${vm.chat.value.uncertain}', queued=${vm.chat.value.queued.map { it.text }}, " +
                    "channels=${fixture.requests.map { it.string("method") + it.string("path").takeIf(String::isNotBlank)?.let { path -> " $path" }.orEmpty() }.takeLast(30)}, " +
                    "rejected=${fixture.rejectedRequests})",
                submitted,
            )
            val sent = fixture.requests.last { it.string("method") == "prompt.submit" }.getJSONObject("params").string("text")
            assertEquals("> Earlier synthetic reply for planning\n\nExpanded synthetic plan", sent)
        } finally {
            fixture.extraCommands = emptyList()
            fixture.commandDispatchResult = null
        }
    }

    @Test fun quotedQueueKeepsTheQuoteAndStripsTheCommand() = withChat(
        setup = { vm, scope, fixture ->
            setChat(vm, fixture, scope, listOf(
                Message("queue-quote", "assistant", "Earlier synthetic reply for queue", sessionId = scope.session, recordedAt = 1_700_000_000_000L),
            ), streamId = "runtime-chat-a", liveText = "Synthetic running reply")
        },
    ) { vm, _, _ ->
        compose.onNodeWithTag("message-bubble:queue-quote").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("message-row:queue-quote").performTouchInput { swipeRight() }
        compose.onNodeWithTag("reply-bar").assertIsDisplayed()
        compose.onNodeWithTag("message-input").performTextInput("/queue wait")
        compose.waitUntil(10_000) { visibleInputText() == "/queue wait" }
        hideKeyboard()
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-actions-menu").assertIsDisplayed()
        compose.onNodeWithText("Queue as text", useUnmergedTree = true).assertExists()
        Espresso.pressBack()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("conversation-actions-menu").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("message-send").performClick()
        val expected = "> Earlier synthetic reply for queue\n\nwait"
        val queued = runCatching {
            compose.waitUntil(60_000) {
                vm.chat.value.queued.any { it.text == expected } ||
                    vm.ui.value.notice.isNotBlank() || vm.ui.value.error.isNotBlank()
            }
        }.isSuccess && vm.chat.value.queued.any { it.text == expected }
        assertTrue(
            "the queued payload keeps the quote and drops /queue (queued=${vm.chat.value.queued.map { it.text }}, " +
                "composer='${vm.composer.value.text}', notice='${vm.ui.value.notice}', error='${vm.ui.value.error}')",
            queued,
        )
        assertTrue("the queued payload retains the quote and drops /queue", vm.chat.value.queued.any { it.text == expected })
        assertTrue("no queued payload carries the /queue command", vm.chat.value.queued.none { it.text.contains("/queue", ignoreCase = true) })
    }

    @Test fun sentQuoteRendersAsARealQuoteBlock() = withChat(
        setup = { vm, scope, fixture ->
            setChat(vm, fixture, scope, listOf(
                Message("quoted-sent", "user", "> Earlier synthetic reply\n\nAnswer with context", sessionId = scope.session, recordedAt = 1_700_000_002_000L),
            ))
        },
    ) { _, _, _ ->
        compose.onAllNodesWithTag("message-quote", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithText("Earlier synthetic reply", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Answer with context", substring = true).assertIsDisplayed()
    }

    @Test fun longStreamStopsAtItsFirstLineAndJumpToLatestResumesFollowing() {
        val restore = StateRestorationTester(compose)
        withChat(
            setup = { vm, scope, fixture ->
                setChat(vm, fixture, scope, history(scope, 8), streamId = "runtime-chat-a", liveText = streamText(2))
            },
            restore = restore,
        ) { vm, _, _ ->
            val list = requireNotNull(TranscriptScrollProbe.state)
            compose.waitUntil(15_000) { !list.canScrollForward && list.layoutInfo.visibleItemsInfo.any { it.key == "live" } }
            compose.runOnIdle {
                val current = flow<ChatState>(vm, "_chat").value
                flow<ChatState>(vm, "_chat").value = current.copy(liveText = streamText(36))
            }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(15_000) {
                list.layoutInfo.visibleItemsInfo.any { it.key == "live" }
            }
            compose.onNodeWithText("Stream line 0", substring = true).assertIsDisplayed()
            compose.onNodeWithText("Stream line 35", substring = true).assertIsNotDisplayed()
            val live = list.layoutInfo.visibleItemsInfo.first { it.key == "live" }
            assertTrue("the reply's first line stays in view (offset=${live.offset})", live.offset >= list.layoutInfo.viewportStartOffset)

            compose.onNodeWithTag("scroll-to-latest").performClick()
            compose.waitUntil(15_000) {
                !list.canScrollForward && runCatching {
                    compose.onNodeWithText("Stream line 35", substring = true).assertIsDisplayed()
                }.isSuccess
            }
            compose.runOnIdle {
                val current = flow<ChatState>(vm, "_chat").value
                flow<ChatState>(vm, "_chat").value = current.copy(liveText = streamText(42))
            }
            compose.waitUntil(15_000) {
                runCatching { compose.onNodeWithText("Stream line 41", substring = true).assertIsDisplayed() }.isSuccess
            }

            restore.emulateSavedInstanceStateRestore()
            compose.waitForIdle()
            compose.waitUntil(15_000) {
                TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount?.let { it >= 9 } == true &&
                    runCatching { compose.onNodeWithText("Stream line 41", substring = true).assertIsDisplayed() }.isSuccess
            }
            compose.runOnIdle {
                val current = flow<ChatState>(vm, "_chat").value
                flow<ChatState>(vm, "_chat").value = current.copy(liveText = streamText(46))
            }
            val followed = runCatching {
                compose.waitUntil(15_000) {
                    runCatching { compose.onNodeWithText("Stream line 45", substring = true).assertIsDisplayed() }.isSuccess
                }
            }.isSuccess
            assertTrue("Jump-to-latest stays in force after saved-state restoration", followed)
        }
    }

    @Test fun keyboardFoldsComposerChipsAndClosingRestoresThem() = withChat(
        setup = { vm, scope, fixture ->
            fixture.canonicalAuthority = true
            setChat(vm, fixture, scope, history(scope, 4))
            fixture.usageAnswers[scope.session] = json(
                "input_tokens" to 1_500, "output_tokens" to 500,
                "prompt_tokens" to 1_500, "completion_tokens" to 500, "total_tokens" to 2_000, "api_calls" to 2,
                "last_prompt_tokens" to 20_000, "context_tokens" to 20_000, "context_length" to 100_000,
                "context_used" to 20_000, "context_max" to 100_000, "context_percent" to 20,
                "context_source" to "provider_usage", "context_estimated" to false,
                "compression_count" to 0, "model" to "synthetic-model", "provider" to "fixture",
            )
            fixture.breakdownAnswers[scope.session] = json(
                "categories" to JSONArray().put(json("id" to "conversation", "label" to "Conversation", "tokens" to 20_000)),
                "estimated_total" to 20_000, "context_max" to 100_000, "context_used" to 20_000,
                "context_percent" to 20, "context_estimated" to false, "context_source" to "provider_usage",
                "model" to "synthetic-model",
            )
        },
        content = { vm ->
            Box(Modifier.fillMaxSize().imePadding()) { ChatScreen(vm) }
        },
    ) { vm, scope, fixture ->
        compose.runOnUiThread {
            compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        val key = "native-usage:${scope.profile}:${scope.session}"
        fun usageReads() = fixture.requests.count {
            it.string("method") in setOf("session.usage", "session.stats") &&
                it.optJSONObject("params")?.string("session_id")?.let { id -> id == scope.session || id == "runtime-${scope.session}" } == true
        }
        val usageLoaded = runCatching {
            compose.waitUntil(60_000) {
                compose.onAllNodesWithTag("composer-context").fetchSemanticsNodes().isNotEmpty() &&
                    vm.data.value[key]?.has("context_used") == true && key !in vm.refreshing.value
            }
        }.isSuccess
        assertTrue(
            "canonical session usage loads before the keyboard opens (usage=${vm.data.value[key]}, refreshing=${key in vm.refreshing.value}, " +
                "reads=${fixture.requests.filter { it.string("method") in setOf("session.usage", "session.stats", "session.context_breakdown") }}, " +
                "notice='${vm.ui.value.notice}', error='${vm.ui.value.error}')",
            usageLoaded,
        )
        compose.waitForIdle()
        val readsBefore = usageReads()
        compose.onNodeWithTag("composer-context").assertIsDisplayed()
        compose.onNodeWithTag("composer-approvals").assertIsDisplayed()
        compose.onAllNodesWithTag("composer-chip-row").assertCountEquals(0)

        showKeyboard()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-chip-row").fetchSemanticsNodes().isNotEmpty() }
        val row = compose.onNodeWithTag("composer-chip-row")
        row.assertIsDisplayed()
        val rowNode = row.fetchSemanticsNode()
        val heightDp = compose.runOnUiThread { rowNode.boundsInRoot.height / compose.density.density }
        assertTrue("the folded chip row stays one small row (${heightDp}dp)", heightDp <= 48f)
        compose.onNode(hasTestTag("composer-model-effort") and hasAnyAncestor(hasTestTag("composer-chip-row")), useUnmergedTree = true).assertExists()
        compose.onAllNodesWithTag("composer-context").assertCountEquals(0)
        compose.onAllNodesWithTag("composer-approvals").assertCountEquals(0)

        hideKeyboard()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-chip-row").fetchSemanticsNodes().isEmpty() }
        val restored = runCatching {
            compose.waitUntil(15_000) {
                runCatching { compose.onNodeWithTag("composer-context").assertIsDisplayed() }.isSuccess &&
                    runCatching { compose.onNodeWithTag("composer-approvals").assertIsDisplayed() }.isSuccess
            }
        }.isSuccess
        val contextNodes = compose.onAllNodesWithTag("composer-context").fetchSemanticsNodes()
        val approvalNodes = compose.onAllNodesWithTag("composer-approvals").fetchSemanticsNodes()
        val chatNow = vm.chat.value
        assertTrue(
            "closing the keyboard restores context and approvals (context=${contextNodes.size}, approvals=${approvalNodes.size}, " +
                "chipRow=${compose.onAllNodesWithTag("composer-chip-row").fetchSemanticsNodes().size}, usage=${vm.data.value[key]}, " +
                "connected=${vm.ui.value.connected}, messages=${chatNow.messages.map { it.role }}, streamId='${chatNow.streamId}', liveText=${chatNow.liveText.length})",
            restored,
        )
        Thread.sleep(500)
        compose.waitForIdle()
        assertEquals("reopening the keyboard must not repeat the usage read", readsBefore, usageReads())
    }

    @Test fun modelMenuStaysOpenWhenItSendsTheKeyboardAway() = withChat(
        setup = { vm, scope, fixture ->
            fixture.canonicalAuthority = true
            setChat(vm, fixture, scope, history(scope, 4))
        },
        content = { vm -> Box(Modifier.fillMaxSize().imePadding()) { ChatScreen(vm) } },
    ) { _, _, _ ->
        compose.runOnUiThread { compose.activity.window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
        showKeyboard()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-chip-row").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-model-effort").performClick()
        val keyboardLeft = runCatching {
            compose.waitUntil(5_000) {
                ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) != true
            }
        }.isSuccess
        org.junit.Assume.assumeTrue("this keyboard stays under a menu, so the case proves nothing here", keyboardLeft)
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("composer-chip-row").fetchSemanticsNodes().isEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("composer-model-menu").assertIsDisplayed()
        compose.onNodeWithTag("composer-choose-model").assertIsDisplayed()
    }

    @Test fun anOpenedPictureStaysOpenOverAnUnfold() {
        val png = java.io.ByteArrayOutputStream().also { out ->
            android.graphics.Bitmap.createBitmap(240, 240, android.graphics.Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.CYAN) }.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out)
        }.toByteArray()
        staysOpenOverAnUnfold(Message("picture-sent", "assistant", "Here: ![Synthetic picture](data:image/png;base64,${java.util.Base64.getEncoder().encodeToString(png)})", recordedAt = 1_700_000_001_000L),
            hasContentDescription("Synthetic picture"), hasContentDescription("Close") and hasAnyAncestor(androidx.compose.ui.test.isDialog())) { performClick() }
    }

    @Test fun aVoiceMessagesPlayerStaysOpenOverAnUnfold() = staysOpenOverAnUnfold(
        Message("voice-sent", "user", "\"Move it to Friday\"\n[User sent audio: /home/example/.hermes/cache/audio/aud_5f2a.ogg]", recordedAt = 1_700_000_001_000L),
        hasContentDescription("Voice note, open"), hasTestTag("attachment-viewer")) { performClick() }

    @Test fun aFileOpenedFromALinkStaysOpenOverAnUnfold() = staysOpenOverAnUnfold(
        Message("link-sent", "assistant", "Here: [Synthetic list](/api/file/raw?path=/home/example/list.txt)", recordedAt = 1_700_000_001_000L),
        hasText("Here: Synthetic list"), hasText("Close") and hasAnyAncestor(androidx.compose.ui.test.isDialog())) { performFirstLinkClick() }

    /** Opens what [closed] shows in [message], builds the screen again at the unfolded width, and expects [opened] still there. */
    private fun staysOpenOverAnUnfold(message: Message, closed: androidx.compose.ui.test.SemanticsMatcher, opened: androidx.compose.ui.test.SemanticsMatcher,
        open: androidx.compose.ui.test.SemanticsNodeInteraction.() -> Unit) {
        val restore = StateRestorationTester(compose)
        // Not a state: the second width is read when the screen is built again, as a fold does it.
        var widthDp = 400f
        withChat(
            setup = { vm, scope, fixture ->
                setChat(vm, fixture, scope, listOf(
                    Message("asked", "user", "Synthetic question", sessionId = scope.session, recordedAt = 1_700_000_000_000L),
                    message.copy(sessionId = scope.session),
                ))
            },
            content = { vm ->
                val window = androidx.compose.ui.platform.LocalWindowInfo.current.containerSize.width
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(window / widthDp, 1f)) { ChatScreen(vm) }
            },
            restore = restore,
        ) { _, _, _ ->
            compose.waitUntil(15_000) { compose.onAllNodes(closed).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(closed).open()
            compose.onNode(opened).assertIsDisplayed()
            widthDp = 784f
            restore.emulateSavedInstanceStateRestore()
            compose.waitUntil(15_000) { compose.onAllNodes(opened).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test fun unreadCallGroupOpensAtItsGroupedRowAndMarksSeen() = withChat(
        setup = { vm, scope, fixture ->
            val seen = 1_700_000_100_000L
            val beforeCall = (0 until 16).map { index ->
                Message("call-read-$index", if (index % 2 == 0) "user" else "assistant", "Synthetic row before the call $index",
                    sessionId = scope.session, recordedAt = seen - (40 - index) * 1_000L)
            }
            // Enough rows after the call group that the list can open at the group's top on every screen shape.
            val tail = (0 until 20).map { index ->
                Message("call-tail-$index", if (index % 2 == 0) "user" else "assistant", "Synthetic later row $index",
                    sessionId = scope.session, recordedAt = seen + 11_000L + index * 1_000L)
            }
            val messages = beforeCall +
                Message("call-after", "assistant", "Synthetic row after the call", sessionId = scope.session, recordedAt = seen + 10_000L) + tail
            setChat(vm, fixture, scope, messages, callMessages = listOf(
                CallTranscript("call-1:user:1", "user", "Synthetic call question", final = true, at = seen - 2_000L, turnId = "1"),
                CallTranscript("call-1:assistant:2", "assistant", "Synthetic new call answer", final = true, at = seen + 2_000L, turnId = "2"),
            ))
            val ui = flow<AppState>(vm, "_ui").value
            flow<AppState>(vm, "_ui").value = ui.copy(sessions = listOf(json(
                "session_id" to scope.session,
                "profile" to scope.profile,
                "title" to "Synthetic unread call chat",
                "message_count" to messages.size,
                "started_at" to (seen - 60_000L) / 1000.0,
                "last_active" to (seen + 8_000L) / 1000.0,
            )))
            val stored = ChatGlances(
                account = scope.copy(profile = "", session = "").key,
                base = mapOf(scope.profile to seen - 60_000L),
                rows = mapOf("${scope.profile}:${scope.session}" to ChatGlance(seen = seen, preview = "Older line", role = "assistant", at = seen)),
            )
            runBlocking {
                app.cache.write(scope.copy(session = ""), "chat-glances", stored.encodeFor(scope.profile), protected = true)
            }
            vm.loadGlances()
        },
    ) { vm, scope, _ ->
        val atGroupedRow = runCatching {
            compose.waitUntil(15_000) {
                TranscriptScrollProbe.state?.firstVisibleItemIndex == 16 &&
                    compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().isNotEmpty()
            }
        }.isSuccess
        val probe = TranscriptScrollProbe.state
        assertTrue(
            "an unread call group opens at its grouped row (index=${probe?.firstVisibleItemIndex}, offset=${probe?.firstVisibleItemScrollOffset}, " +
                "visible=${probe?.layoutInfo?.visibleItemsInfo?.map { it.key }}, divider=${compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().size}, " +
                "loaded=${vm.glanceLoadedProfiles.value}, glances=${vm.glances.value.rows.keys})",
            atGroupedRow,
        )
        compose.onNodeWithTag("unread-divider").assertIsDisplayed()
        compose.onNodeWithText("Synthetic row after the call").assertIsDisplayed()
        compose.waitUntil(15_000) {
            (vm.glances.value.rows["${scope.profile}:${scope.session}"]?.seen ?: 0L) >= 1_700_000_110_000L
        }
    }

    @Test fun cachedUnreadChatOpensAtTheDividerOfflineWithoutProjectionReady() = withChat(
        setup = { vm, scope, fixture ->
            val seen = 1_700_000_100_000L
            val messages = (0 until 32).map { index ->
                val at = if (index < 16) seen - (16 - index) * 1_000L else seen + (index - 15) * 1_000L
                Message("cached-unread-$index", if (index % 2 == 0) "assistant" else "user", "Synthetic cached row $index",
                    sessionId = scope.session, recordedAt = at)
            }
            setChat(vm, fixture, scope, messages, projectionReady = false)
            field(vm, "client", null)
            field(vm, "cachedOwnerScope", scope.copy(session = ""))
            val ui = flow<AppState>(vm, "_ui").value
            flow<AppState>(vm, "_ui").value = ui.copy(connected = false, sessions = listOf(json(
                "session_id" to scope.session,
                "profile" to scope.profile,
                "title" to "Synthetic cached unread chat",
                "message_count" to messages.size,
                "started_at" to (seen - 60_000L) / 1000.0,
                "last_active" to (seen + 17_000L) / 1000.0,
            )))
            val stored = ChatGlances(
                account = scope.copy(profile = "", session = "").key,
                base = mapOf(scope.profile to seen - 60_000L),
                rows = mapOf("${scope.profile}:${scope.session}" to ChatGlance(seen = seen, preview = "Older line", role = "assistant", at = seen)),
            )
            runBlocking {
                app.cache.write(scope.copy(session = ""), "chat-glances", stored.encodeFor(scope.profile), protected = true)
            }
        },
        connected = false,
    ) { vm, scope, fixture ->
        val atFirstUnread = runCatching {
            compose.waitUntil(15_000) {
                TranscriptScrollProbe.state?.firstVisibleItemIndex == 16 &&
                    compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().isNotEmpty()
            }
        }.isSuccess
        val probe = TranscriptScrollProbe.state
        assertTrue(
            "a cached unread chat opens at its divider with projectionReady=false and no network " +
                "(index=${probe?.firstVisibleItemIndex}, projectionReady=${vm.chat.value.projectionReady}, connected=${vm.ui.value.connected}, " +
                "divider=${compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().size}, loaded=${vm.glanceLoadedProfiles.value}, " +
                "requests=${fixture.requests.map { it.string("method") }}, error='${vm.ui.value.error}', notice='${vm.ui.value.notice}')",
            atFirstUnread,
        )
        compose.onNodeWithTag("unread-divider").assertIsDisplayed()
        compose.onNodeWithText("Synthetic cached row 16").assertIsDisplayed()
        compose.waitUntil(15_000) {
            (vm.glances.value.rows["${scope.profile}:${scope.session}"]?.seen ?: 0L) >= 1_700_000_117_000L
        }
        assertTrue("an offline cached open makes no network requests (${fixture.requests})", fixture.requests.isEmpty())
    }

    @Test fun unreadGlanceResolvingDuringFindOpensAtTheDividerWhenFindCloses() {
        val seen = 1_700_000_100_000L
        val captured = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gateUsed = AtomicBoolean(false)
        var priorReadKinds: ((Scope, List<String>) -> Unit)? = null
        withChat(
            setup = { vm, scope, fixture ->
                val messages = (0 until 32).map { index ->
                    val at = if (index < 16) seen - (16 - index) * 1_000L else seen + (index - 15) * 1_000L
                    Message("find-unread-$index", if (index % 2 == 0) "assistant" else "user", "Synthetic find row $index",
                        sessionId = scope.session, recordedAt = at)
                }
                setChat(vm, fixture, scope, messages)
                val ui = flow<AppState>(vm, "_ui").value
                flow<AppState>(vm, "_ui").value = ui.copy(sessions = listOf(json(
                    "session_id" to scope.session,
                    "profile" to scope.profile,
                    "title" to "Synthetic find unread chat",
                    "message_count" to messages.size,
                    "started_at" to (seen - 60_000L) / 1000.0,
                    "last_active" to (seen + 17_000L) / 1000.0,
                )))
                val stored = ChatGlances(
                    account = scope.copy(profile = "", session = "").key,
                    base = mapOf(scope.profile to seen - 60_000L),
                    rows = mapOf("${scope.profile}:${scope.session}" to ChatGlance(seen = seen, preview = "Older line", role = "assistant", at = seen)),
                )
                runBlocking {
                    app.cache.write(scope.copy(session = ""), "chat-glances", stored.encodeFor(scope.profile), protected = true)
                }
                priorReadKinds = app.cache.readKindsForTest
                app.cache.readKindsForTest = { profile, kinds ->
                    if (profile.profile == scope.profile && "chat-glances" in kinds && gateUsed.compareAndSet(false, true)) {
                        captured.countDown()
                        check(release.await(600, TimeUnit.SECONDS))
                    }
                }
            },
        ) { vm, scope, _ ->
            try {
                compose.waitUntil(15_000) { captured.count == 0L }
                compose.onNodeWithContentDescription("Search in chat").performClick()
                compose.onNodeWithTag("find-in-conversation").performTextInput("Synthetic unmatched find query")
                compose.waitForIdle()
                assertTrue("Find stays open while the glance read waits", compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty())
                release.countDown()
                compose.waitUntil(15_000) { scope.profile in vm.glanceLoadedProfiles.value && vm.glances.value.account == vm.glanceAccountKey() }
                compose.waitForIdle()
                Thread.sleep(300)
                compose.waitForIdle()
                val whileFinding = TranscriptScrollProbe.state
                assertTrue(
                    "the unread open waits while Find is open (index=${whileFinding?.firstVisibleItemIndex}, offset=${whileFinding?.firstVisibleItemScrollOffset}, " +
                        "divider=${compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().size}, loaded=${vm.glanceLoadedProfiles.value})",
                    whileFinding?.firstVisibleItemIndex != 16 && compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().isEmpty(),
                )
                compose.onNodeWithContentDescription("Close search").performClick()
                val opened = runCatching {
                    compose.waitUntil(15_000) {
                        compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isEmpty() &&
                            TranscriptScrollProbe.state?.firstVisibleItemIndex == 16 &&
                            compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().isNotEmpty()
                    }
                }.isSuccess
                val probe = TranscriptScrollProbe.state
                assertTrue(
                    "closing Find retries the unread open that resolved during the search (index=${probe?.firstVisibleItemIndex}, " +
                        "offset=${probe?.firstVisibleItemScrollOffset}, divider=${compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().size}, " +
                        "loaded=${vm.glanceLoadedProfiles.value}, glances=${vm.glances.value.rows.keys})",
                    opened,
                )
                compose.onNodeWithTag("unread-divider").assertIsDisplayed()
                compose.onNodeWithText("Synthetic find row 16").assertIsDisplayed()
                compose.waitUntil(15_000) {
                    (vm.glances.value.rows["${scope.profile}:${scope.session}"]?.seen ?: 0L) >= 1_700_000_117_000L
                }
            } finally {
                release.countDown()
                app.cache.readKindsForTest = priorReadKinds
            }
        }
    }

    @Test fun partialUnreadAnchorWaitsForItsTopBeforeMarkingSeen() {
        val seen = 1_700_000_100_000L
        val captured = CountDownLatch(1)
        val release = CountDownLatch(1)
        val gateUsed = AtomicBoolean(false)
        var priorReadKinds: ((Scope, List<String>) -> Unit)? = null
        withChat(
            setup = { vm, scope, fixture ->
                val tallText = (0 until 60).joinToString("\n\n") { "Synthetic tall unread line $it with enough words to make this synthetic row taller than the phone." }
                val messages = (0 until 15).map { index ->
                    Message("partial-$index", if (index % 2 == 0) "user" else "assistant", "Synthetic earlier row $index",
                        sessionId = scope.session, recordedAt = seen - (15 - index) * 1_000L)
                } + Message("partial-anchor", "assistant", tallText, sessionId = scope.session, recordedAt = seen + 5_000L)
                setChat(vm, fixture, scope, messages)
                val ui = flow<AppState>(vm, "_ui").value
                flow<AppState>(vm, "_ui").value = ui.copy(sessions = listOf(json(
                    "session_id" to scope.session,
                    "profile" to scope.profile,
                    "title" to "Synthetic partial unread chat",
                    "message_count" to messages.size,
                    "started_at" to (seen - 60_000L) / 1000.0,
                    "last_active" to (seen + 6_000L) / 1000.0,
                )))
                val stored = ChatGlances(
                    account = scope.copy(profile = "", session = "").key,
                    base = mapOf(scope.profile to seen - 60_000L),
                    rows = mapOf("${scope.profile}:${scope.session}" to ChatGlance(seen = seen, preview = "Older line", role = "assistant", at = seen)),
                )
                runBlocking {
                    app.cache.write(scope.copy(session = ""), "chat-glances", stored.encodeFor(scope.profile), protected = true)
                }
                priorReadKinds = app.cache.readKindsForTest
                app.cache.readKindsForTest = { profile, kinds ->
                    if (profile.profile == scope.profile && "chat-glances" in kinds && gateUsed.compareAndSet(false, true)) {
                        captured.countDown()
                        check(release.await(600, TimeUnit.SECONDS))
                    }
                }
            },
        ) { vm, scope, _ ->
            try {
                compose.waitUntil(15_000) { captured.count == 0L }
                compose.waitUntil(15_000) {
                    TranscriptScrollProbe.state?.layoutInfo?.visibleItemsInfo?.any { it.key == "partial-anchor" } == true
                }
                val before = requireNotNull(TranscriptScrollProbe.state).layoutInfo.visibleItemsInfo.first { it.key == "partial-anchor" }
                val viewportStart = requireNotNull(TranscriptScrollProbe.state).layoutInfo.viewportStartOffset
                assertTrue("the anchor starts partially visible with its top off-screen (offset=${before.offset}, viewportStart=$viewportStart)",
                    before.offset < viewportStart)
                compose.onNodeWithContentDescription("Search in chat").performClick()
                compose.onNodeWithTag("find-in-conversation").performTextInput("Synthetic unmatched partial query")
                compose.waitForIdle()
                release.countDown()
                compose.waitUntil(15_000) { scope.profile in vm.glanceLoadedProfiles.value && vm.glances.value.account == vm.glanceAccountKey() }
                compose.waitForIdle()
                Thread.sleep(400)
                compose.waitForIdle()
                val rowKey = "${scope.profile}:${scope.session}"
                val glance = vm.glances.value.rows[rowKey]
                val partway = TranscriptScrollProbe.state?.layoutInfo?.visibleItemsInfo?.firstOrNull { it.key == "partial-anchor" }
                assertEquals(
                    "a partially visible anchor with its top off-screen does not mark the chat seen (offset=${partway?.offset}, " +
                        "viewportStart=${TranscriptScrollProbe.state?.layoutInfo?.viewportStartOffset}, index=${TranscriptScrollProbe.state?.firstVisibleItemIndex})",
                    seen, glance?.seen,
                )
                compose.onNodeWithContentDescription("Close search").performClick()
                val opened = runCatching {
                    compose.waitUntil(15_000) {
                        TranscriptScrollProbe.state?.firstVisibleItemIndex == 15 &&
                            compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().isNotEmpty()
                    }
                }.isSuccess
                val probe = TranscriptScrollProbe.state
                assertTrue("the anchor top and divider become visible (index=${probe?.firstVisibleItemIndex}, offset=${probe?.firstVisibleItemScrollOffset}, " +
                    "divider=${compose.onAllNodesWithTag("unread-divider").fetchSemanticsNodes().size})", opened)
                compose.onNodeWithTag("unread-divider").assertIsDisplayed()
                compose.waitUntil(15_000) {
                    (vm.glances.value.rows[rowKey]?.seen ?: 0L) >= 1_700_000_106_000L
                }
            } finally {
                release.countDown()
                app.cache.readKindsForTest = priorReadKinds
            }
        }
    }

    @Test fun sealedFirstSegmentKeepsTheStreamGuardCountAndPulse() = withChat(
        setup = { vm, scope, fixture ->
            // Row 42: enough history that the whole reply stands below the screen at the very top, which is the only place its count shows.
            setChat(vm, fixture, scope, history(scope, 20), streamId = "runtime-chat-a", liveText = streamText(2))
        },
    ) { vm, _, _ ->
        val list = requireNotNull(TranscriptScrollProbe.state)
        compose.waitUntil(15_000) { !list.canScrollForward && list.layoutInfo.visibleItemsInfo.any { it.key == "live" } }
        compose.runOnIdle {
            val current = flow<ChatState>(vm, "_chat").value
            // A long first segment closes at a tool step before the next segment arrives.
            flow<ChatState>(vm, "_chat").value = current.copy(liveSealed = listOf(streamText(36)), liveText = "")
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("live-sealed:0", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Stream line 0", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Stream line 35", substring = true).assertIsNotDisplayed()
        val live = list.layoutInfo.visibleItemsInfo.first { it.key == "live" }
        assertTrue("the sealed first line stays in view (offset=${live.offset}, viewportStart=${list.layoutInfo.viewportStartOffset})",
            live.offset >= list.layoutInfo.viewportStartOffset)
        // Row 42: the reply's first lines are on the screen, so the button carries the arrow alone.
        compose.onAllNodesWithTag("scroll-to-latest-count", useUnmergedTree = true).assertCountEquals(0)

        // Above the whole reply, sealed lines and live words together, the count stands.
        repeat(12) {
            if (list.canScrollBackward) {
                compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown() }
                compose.waitForIdle()
            }
        }
        compose.waitUntil(15_000) { !list.canScrollBackward }
        // Row 42 asks for the whole reply below the page before it counts it; a history shorter than the screen keeps its first line on it.
        assertTrue("the whole reply stands below the screen at the top (live=${list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == "live" }?.offset})",
            list.layoutInfo.visibleItemsInfo.none { it.key == "live" })
        compose.waitUntil(15_000) {
            runCatching {
                compose.onNodeWithTag("scroll-to-latest-count", useUnmergedTree = true).fetchSemanticsNode()
                    .config[SemanticsProperties.Text].joinToString("") { it.text } == "36"
            }.getOrDefault(false)
        }

        compose.runOnIdle {
            val current = flow<ChatState>(vm, "_chat").value
            // The next segment arrives after the tool step; the count includes sealed and live lines together.
            flow<ChatState>(vm, "_chat").value = current.copy(liveText = "Next segment")
        }
        compose.waitUntil(10_000) {
            runCatching {
                compose.onNodeWithTag("scroll-to-latest-count", useUnmergedTree = true).fetchSemanticsNode()
                    .config[SemanticsProperties.Text].joinToString("") { it.text } == "37"
            }.getOrDefault(false)
        }
        compose.onNodeWithTag("scroll-to-latest-pulse", useUnmergedTree = true).assertExists()
    }

    @OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
    @Test fun enterWithAnEmptyQuotedBodySendsAndQueuesNothing() = withChat(
        setup = { vm, scope, fixture ->
            setChat(vm, fixture, scope, listOf(
                Message("empty-quote-target", "assistant", "Earlier synthetic reply for empty body", sessionId = scope.session, recordedAt = 1_700_000_000_000L),
                Message("empty-quote-latest", "user", "Latest synthetic line", sessionId = scope.session, recordedAt = 1_700_000_001_000L),
            ))
        },
    ) { vm, _, fixture ->
        compose.onNodeWithTag("message-bubble:empty-quote-target").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("message-row:empty-quote-target").performTouchInput { swipeRight() }
        compose.onNodeWithTag("reply-bar").assertIsDisplayed()
        assertEquals("the visible field is empty", "", visibleInputText())
        val quoteOnly = "> Earlier synthetic reply for empty body\n\n"
        assertEquals(quoteOnly, vm.composer.value.text)

        compose.onNodeWithTag("message-input").performClick().performKeyInput { pressKey(Key.Enter) }
        val sentQuoteOnly = runCatching {
            compose.waitUntil(2_000) {
                fixture.requests.any { it.string("method") == "prompt.submit" } || vm.chat.value.queued.isNotEmpty()
            }
        }.isSuccess
        assertTrue(
            "Enter with an empty quoted body must not send (requests=${fixture.requests.map { it.string("method") }}, " +
                "composer='${vm.composer.value.text}', uncertain='${vm.chat.value.uncertain}')",
            !sentQuoteOnly,
        )
        assertEquals("the quoted draft stays in the composer", quoteOnly, vm.composer.value.text)

        compose.runOnIdle {
            val current = flow<ChatState>(vm, "_chat").value
            flow<ChatState>(vm, "_chat").value = current.copy(streamId = "runtime-chat-a", liveText = "Synthetic running reply")
        }
        compose.waitForIdle()
        compose.runOnUiThread { vm.queue() }
        val queuedQuoteOnly = runCatching {
            compose.waitUntil(2_000) {
                vm.chat.value.queued.isNotEmpty() || fixture.requests.any { it.string("method") == "prompt.submit" }
            }
        }.isSuccess
        assertTrue(
            "the queue path also refuses an empty quoted body (queued=${vm.chat.value.queued.map { it.text }}, " +
                "composer='${vm.composer.value.text}', requests=${fixture.requests.map { it.string("method") }})",
            !queuedQuoteOnly,
        )
        assertEquals("the quoted draft stays after the queue refusal", quoteOnly, vm.composer.value.text)
    }
}
