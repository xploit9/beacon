package dev.hermes.android.ui

import android.app.Activity
import android.content.Intent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.core.app.ActivityOptionsCompat
import dev.hermes.android.agentphone.AgentPhoneViewScreen
import dev.hermes.android.agentphone.ViewActions
import dev.hermes.android.agentphone.ViewPhase
import dev.hermes.android.agentphone.ViewUi
import dev.hermes.android.voice.CallToolReceipt
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconRoot
import dev.hermes.android.LocalCallSharing
import dev.hermes.android.rememberCallSharing
import dev.hermes.android.BeaconViewModel
import androidx.compose.ui.semantics.SemanticsProperties
import dev.hermes.android.EditorState
import dev.hermes.android.uiux.gaps.*
import dev.hermes.android.core.json
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.voice.AudioRoute
import dev.hermes.android.voice.CallState
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test

class FoldPlaceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var width by mutableIntStateOf(411)
    private val restore by lazy { StateRestorationTester(compose) }

    private fun show(content: @Composable () -> Unit) = restore.setContent {
        val density = LocalDensity.current
        val size = LocalWindowInfo.current.containerSize
        val fit = minOf(density.density, size.width / 784f, size.height / 724f)
        CompositionLocalProvider(LocalDensity provides Density(fit)) {
            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width.toFloat(), 724f)) {
                NativeLocalization("en") { BeaconTheme { Box(Modifier.requiredSize(width.dp, 724.dp)) { content() } } }
            }
        }
    }

    private fun resize(dp: Int) = compose.runOnIdle { width = dp }

    private fun BeaconViewModel.openFoldChat(list: Boolean = false) {
        takeLaunchDestination()
        openSyntheticChat("fold", scoped = true)
        appFlow.value = appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true,
            tab = "Chat", showSessions = list, sessions = listOf(json("id" to "fold", "title" to "Trip", "profile" to "default")))
    }

    @Test fun connectionKeepsItsScrolledPageAndConfirmation() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.appFlow.value = vm.appFlow.value.copy(tab = "More", morePage = "Connection") }
        show { MoreScreen(vm) }
        compose.onNodeWithTag("settings-connection-page").performScrollToNode(hasTestTag("connection-sign-out"))
        compose.onNodeWithTag("connection-sign-out").performClick()
        compose.onNodeWithTag("connection-sign-out-confirm").assertExists()
        resize(724)
        compose.onNodeWithTag("settings-wide-detail").assertExists()
        compose.onNodeWithTag("connection-sign-out-confirm").assertExists()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("connection-sign-out-confirm").assertExists()
        resize(411)
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("connection-sign-out").assertIsDisplayed()
    }

    @Test fun codeKeepsItsLineAndFullScreenZoom() = withClientlessVm(compose) { vm ->
        val scope = GapsOwner.session("fold")
        compose.runOnIdle { vm.openSyntheticChat("fold", scoped = true) }
        show {
            ChatWorkbenchHost(vm, scope, vm.chat.collectAsState(), rememberLazyListState(), remember { ReadingLines() },
                width >= 640, moved = {}, follows = { true }, readFromItsStart = { false }, stopFollowing = {}) { }
        }
        val code = (1..160).joinToString("\n") { "line $it" }
        compose.runOnIdle { vm.workbench.show(scope, RichItem(RichItemKind.Code, code)) }
        fun line(index: Int) = compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("viewer-line:$index", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        line(0)
        compose.onNodeWithTag("viewer-list").performScrollToIndex(80)
        fun top(index: Int): Float {
            line(index)
            val row = compose.onNodeWithTag("viewer-line:$index", useUnmergedTree = true).assertIsDisplayed()
            return row.fetchSemanticsNode().positionInRoot.y - compose.onNodeWithTag("viewer-list").fetchSemanticsNode().positionInRoot.y
        }
        val aligned = top(80)
        val slop = android.view.ViewConfiguration.get(compose.activity).scaledTouchSlop
        fun same(index: Int, wanted: Float) = top(index).let { check(kotlin.math.abs(it - wanted) < slop) { "line $index at $it, was $wanted" } }
        compose.onNodeWithTag("viewer-list").performTouchInput {
            down(center)
            moveBy(androidx.compose.ui.geometry.Offset(0f, -slop - 2f))
            advanceEventTime(200)
            moveBy(androidx.compose.ui.geometry.Offset.Zero)
            up()
        }
        val offset = top(80)
        check(offset < aligned)
        resize(724)
        compose.onNodeWithTag("workbench-pane").assertExists()
        same(80, offset)
        compose.onNodeWithTag("full-screen-open:code").performClick()
        compose.onNodeWithTag("full-screen-viewer").assertExists()
        same(80, offset)
        compose.onNodeWithTag("viewer-list").performScrollToIndex(40)
        same(40, aligned)
        compose.onNodeWithTag("viewer-zoom-in").performClick()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("viewer-scale").assertTextEquals("2x")
        resize(411)
        compose.onNodeWithTag("viewer-scale").assertTextEquals("2x")
        compose.onNodeWithTag("viewer-zoom-reset").performClick()
        same(40, aligned)
        compose.onNodeWithTag("viewer-close").performClick()
        compose.runOnIdle { vm.workbench.show(scope, RichItem(RichItemKind.Code, code)) }
        compose.onNodeWithTag("viewer-scale").assertTextEquals("1x")
        line(0)
    }

    @Test fun fileKeepsItsPreviewReviewAndSelection() = withClientlessVm(compose) { vm ->
        val draft = TextFieldValue("my draft", TextRange(2, 6))
        compose.runOnIdle {
            vm.openSyntheticChat("fold", scoped = true)
            vm.stateFlowNamed<EditorState>("_editor").value = EditorState(GapsOwner, "notes.md", draft,
                serverText = "before", opened = true, reviewRequired = true, pc = true)
        }
        show { SpacesScreen(vm) }
        compose.onNodeWithContentDescription("Preview").performClick()
        compose.onNodeWithText("Review changes").performClick()
        compose.onNodeWithText("Back to editor").assertExists()
        resize(724)
        compose.onNodeWithText("Back to editor").assertExists()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Back to editor").performClick()
        resize(411)
        compose.onNodeWithContentDescription("Edit source").performClick()
        compose.onNode(hasSetTextAction()).assertTextEquals("my draft").assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, draft.selection))
    }

    @Test fun boardKeepsTheTaskInTheOpenColumn() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.storeData(KANBAN_BOARDS_KEY, json("current" to "default", "boards" to JSONArray().put(json("slug" to "default", "name" to "Board"))))
            val tasks = JSONArray()
            repeat(50) { tasks.put(json("id" to "id-$it", "title" to "Task $it")) }
            vm.storeData(kanbanBoardKey("default"), json("columns" to JSONArray().put(json("name" to "todo", "tasks" to tasks))))
        }
        show { KanbanScreen(vm) }
        compose.onNodeWithTag("kanban-list:todo").performScrollToIndex(24)
        compose.onNodeWithTag("kanban-edit:id-24").assertIsDisplayed()
        resize(724)
        compose.onNodeWithTag("kanban-edit:id-24").assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        resize(411)
        compose.onNodeWithTag("kanban-edit:id-24").assertIsDisplayed()
    }

    @Test fun botsKeepTheTeamMemberInView() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            val bots = JSONArray()
            repeat(50) { bots.put(json("profile" to "bot-$it", "title" to "Bot $it")) }
            vm.botMode.showCached(json("bots" to bots), "", "", "default")
        }
        show { NativeBotModeScreen(vm) }
        compose.onNodeWithTag("bot-mode-home-list").performScrollToIndex(24)
        compose.onNodeWithTag("teammate-row:bot-23").assertIsDisplayed()
        resize(724)
        compose.onNodeWithTag("teammate-row:bot-23").assertIsDisplayed()
        restore.emulateSavedInstanceStateRestore()
        resize(411)
        compose.onNodeWithTag("teammate-row:bot-23").assertIsDisplayed()
    }

    @Test fun setupKeepsTheExplanationOpen() {
        show {
            SetupShell(2, "Setup", content = { KeepConnectedSetupGroup(false, true, false, {}, {}) })
        }
        compose.onNodeWithTag("setup-keep-connected-info").performClick()
        compose.onNodeWithTag("setup-keep-connected-details").assertExists()
        resize(724)
        compose.onNodeWithTag("setup-keep-connected-details").assertExists()
        restore.emulateSavedInstanceStateRestore()
        resize(411)
        compose.onNodeWithTag("setup-keep-connected-details").assertExists()
    }

    @Test fun callKeepsTheAudioMenuAtTheHinge() = withClientlessVm(compose) { vm ->
        val calls = vm.app.calls
        val before = calls.state.value
        try {
            compose.runOnIdle {
                vm.openFoldChat()
                calls.update { CallState(active = true, state = "listening", callId = "fold",
                    conversationScope = vm.authenticatedScope(), routes = listOf(AudioRoute("test", "Test headset"))) }
            }
            show { CompositionLocalProvider(LocalTabletopPosture provides (width == 724)) { ChatScreen(vm) } }
            compose.onNodeWithTag("beacon-speaker").performClick()
            compose.onNodeWithText("Test headset").assertExists()
            resize(724)
            compose.onNodeWithText("Test headset").assertExists()
            restore.emulateSavedInstanceStateRestore()
            resize(784)
            compose.onNodeWithText("Test headset").assertExists()
        } finally {
            compose.runOnIdle { calls.update { before } }
        }
    }

    @Test fun reasoningMenuSurvivesRecreation() = withClientlessVm(compose) { vm ->
        show {
            ComposerModelMenu(vm, null, "model", "", "", reasoningFacts(null), true, width < 480,
                unknown = false, loadFailed = false, error = "", note = "", deferred = false)
        }
        compose.onNodeWithTag("composer-model-effort").performClick()
        compose.onNodeWithTag("composer-model-menu").assertExists()
        resize(724)
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("composer-model-menu").assertExists()
    }

    @Test fun scheduleKeepsItsActions() {
        show { ScheduleMenu("job", false, false, true, true, {}, {}, {}, {}) }
        compose.onNodeWithTag("schedule-menu:job").performClick()
        compose.onNodeWithTag("schedule-action:job:edit").assertExists()
        resize(724)
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("schedule-action:job:edit").assertExists()
    }

    @Test fun chatKeepsItsMenu() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.openSyntheticChat("fold", scoped = true) }
        show { ChatScreen(vm) }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-actions-menu").assertExists()
        resize(724)
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("conversation-actions-menu").assertExists()
    }

    @Test fun readingElsewhereHidesTheUnreadRowButKeepsTheRename() = withClientlessVm(compose) { vm ->
        fun row(read: Long) = json("id" to "other", "profile" to "default", "title" to "Trip",
            "last_active" to 1700000000L, "last_read_at" to read, "message_count" to 1)
        compose.runOnIdle {
            vm.openFoldChat(list = true)
            vm.appFlow.value = vm.appFlow.value.copy(sessions = listOf(row(0)))
        }
        show { BeaconRoot(vm) }
        val list = compose.onNodeWithTag("navigation-menu")
        list.performScrollToNode(hasTestTag("history-folder:unread"))
        compose.onNodeWithTag("history-folder:unread").performClick()
        list.performScrollToNode(hasTestTag("history-row:other"))
        compose.onNodeWithTag("history-row:other").performTouchInput { longClick() }
        compose.onNodeWithText("Rename").performClick()
        val field = compose.onNodeWithTag("conversation-rename-field")
        field.performTextReplacement("Weekend")
        compose.runOnIdle { vm.appFlow.value = vm.appFlow.value.copy(sessions = listOf(row(1700000001L))) }
        compose.onNodeWithTag("history-row:other").assertDoesNotExist()
        field.assertTextEquals("Weekend")
        compose.runOnIdle {
            vm.appFlow.value = vm.appFlow.value.copy(sessions = listOf(row(0).put("_local_deleted", true)))
        }
        field.assertDoesNotExist()
    }

    @Test fun historyKeepsTheHalfTypedNameAcrossHomeAndDrawer() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.openFoldChat(list = true) }
        show { BeaconRoot(vm) }
        compose.onNodeWithTag("navigation-menu").performScrollToNode(hasTestTag("history-row:fold"))
        compose.onNodeWithTag("history-row:fold").performTouchInput { longClick() }
        compose.onNodeWithText("Rename").performClick()
        val field = compose.onNodeWithTag("conversation-rename-field")
        val selection = TextRange(2, 5)
        field.performTextReplacement("Weekend")
        field.performTextInputSelection(selection)
        restore.emulateSavedInstanceStateRestore()
        field.assertTextEquals("Weekend").assert(SemanticsMatcher.expectValue(SemanticsProperties.TextSelectionRange, selection))
        // A real fold builds the page anew from what was saved. Here the box moves inside one page, loses the focus and with it the marking.
        resize(724)
        field.assertTextEquals("Weekend")
        resize(411)
        field.assertTextEquals("Weekend")
        compose.runOnIdle { vm.toggleSessions(false) }
        field.assertDoesNotExist()
        compose.runOnIdle { vm.toggleSessions(true) }
        field.assertDoesNotExist()
    }

    @Test fun setupKeepsThePickedProviderBeforeContinue() {
        show {
            val page = voiceProviderPage("fold", { _, _ -> })
            SetupShell(2, "Setup", content = page.content, actions = page.actions)
        }
        val grok = compose.onNodeWithTag("voice-model-grok")
        val choice = if (grok.fetchSemanticsNode().config[SemanticsProperties.Selected])
            compose.onNodeWithTag("voice-model-gemini") else grok
        choice.performScrollTo().performClick().assertIsSelected()
        resize(724)
        restore.emulateSavedInstanceStateRestore()
        choice.assertIsSelected()
    }

    @Test fun heldPhoneTextGoesOnceBeforeDone() {
        val sent = mutableListOf<String>()
        val actions = ViewActions(text = { sent.add(it) }, done = { sent.add("done") })
        show {
            AgentPhoneViewScreen(ViewUi(phase = ViewPhase.Live, keyboard = true, helper = "ready"), null, "Beacon",
                actions, checklist = {}, rowKeyboard = false)
        }
        compose.mainClock.autoAdvance = false
        compose.onNodeWithTag("agent-phone-text").performTextInput("caf\u00e9")
        resize(724)
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithTag("agent-phone-done").performClick()
        compose.mainClock.autoAdvance = true
        compose.runOnIdle { check(sent == listOf("caf\u00e9", "done")) }
    }

    @Test fun aCameraAnswerFindsTheSameCallAcrossTheSplit() = withClientlessVm(compose) { vm ->
        var code = -1
        val owner = object : ActivityResultRegistry(), ActivityResultRegistryOwner {
            override val activityResultRegistry get() = this
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
                code = requestCode
            }
        }
        val calls = vm.app.calls
        val before = calls.state.value
        try {
            compose.runOnIdle {
                vm.openFoldChat()
                calls.update { CallState(active = true, callId = "fold", state = "listening", conversationScope = vm.authenticatedScope()) }
            }
            show {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                    CompositionLocalProvider(LocalCallSharing provides rememberCallSharing(vm)) { BeaconRoot(vm) }
                }
            }
            compose.onNodeWithTag("beacon-camera").performClick()
            compose.runOnIdle {
                check(code >= 0)
                vm.appFlow.value = vm.appFlow.value.copy(tab = "More", morePage = "Connection")
            }
            compose.onNodeWithTag("settings-connection-page").assertExists()
            compose.onNodeWithTag("beacon-camera").assertDoesNotExist()
            resize(724)
            restore.emulateSavedInstanceStateRestore()
            compose.runOnIdle { check(owner.dispatchResult(code, Activity.RESULT_CANCELED, Intent())) }
            compose.waitUntil(5_000) { vm.ui.value.notice.startsWith("Allow camera access") }
        } finally {
            compose.runOnIdle { calls.update { before } }
        }
    }

    @Test fun watchedPhoneStaysOpenInLandscape() {
        val call = CallState(active = true, state = "listening", callId = "synthetic-fold")
        show { LiveCallSurface(call, CallUiActions({}, {}, {}, {}, {}, {}), false, onConversation = {}) { } }
        compose.onNodeWithTag("beacon-call-phone").performClick()
        compose.onNodeWithTag("call-phone-panel").assertExists()
        resize(784)
        compose.onNodeWithTag("call-phone-panel").assertExists()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("call-phone-panel").assertExists()
    }

    @Test fun fadedToolDoesNotReappearWithMotionOrRecreation() {
        val call = CallState(active = true, callId = "fold", toolReceipts = listOf(CallToolReceipt("id", "web_search", "failed")))
        show { CallNotices(call, width > 600) {} }
        compose.onNodeWithTag("beacon-call-tool-stack").assertExists()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("beacon-call-tool-stack").fetchSemanticsNodes().isEmpty() }
        resize(724)
        compose.onNodeWithTag("beacon-call-tool-stack").assertDoesNotExist()
        restore.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("beacon-call-tool-stack").assertDoesNotExist()
    }

    @Test fun aChangedResultRestartsTheFadeButAnIdenticalReceiptDoesNot() {
        var receipt by mutableStateOf(CallToolReceipt("id", "web_search", "completed"))
        show { CallToolStack(listOf(receipt), false, false, fadeMillis = 300L) }
        compose.onNodeWithTag("beacon-tool-badge-attention").assertExists()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("beacon-call-tool-stack").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { receipt = receipt.copy(resultText = "ignored") }
        compose.onNodeWithTag("beacon-call-tool-stack").assertDoesNotExist()
        compose.runOnIdle { receipt = receipt.copy(hasResult = true) }
        compose.onNodeWithTag("beacon-tool-badge-done").assertExists()
    }
}
