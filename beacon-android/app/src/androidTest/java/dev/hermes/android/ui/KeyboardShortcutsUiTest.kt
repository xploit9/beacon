package dev.hermes.android.ui

import android.view.KeyEvent
import androidx.compose.ui.input.key.Key
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Surface
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.Scope
import dev.hermes.android.voice.CallState
import androidx.compose.ui.text.input.TextFieldValue
import dev.hermes.android.ChatPlan
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

@OptIn(ExperimentalTestApi::class)
class KeyboardShortcutsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Suppress("UNCHECKED_CAST")
    private fun prepareChat(vm: BeaconViewModel, sessions: Boolean = false, scoped: Boolean = false, clientCreated: Boolean = false) {
        compose.runOnIdle {
            vm.openSyntheticChat("shortcut-chat", "Synthetic chat", scoped = scoped)
            if (clientCreated) {
                val created = BeaconViewModel::class.java.getDeclaredField("clientCreatedSessions").apply { isAccessible = true }.get(vm) as MutableSet<String>
                created += GapsOwner.session("shortcut-chat").key
            }
            vm.appFlow.value = AppState(
                origin = if (scoped) GapsOwner.origin else "https://synthetic.example.com",
                owner = if (scoped) GapsOwner.owner else "synthetic-owner",
                profile = if (scoped) GapsOwner.profile else vm.preferences.value.assistantProfile,
                authenticated = true,
                connected = false,
                loading = false,
                restoringSession = false,
                tab = "Chat",
                initialChatReady = true,
                showSessions = sessions,
            )
            vm.chatFlow.value = vm.chatFlow.value.copy(projectionReady = true)
        }
    }

    private fun showChat(skin: String = "default", wide: Boolean = false, scoped: Boolean = false, clientCreated: Boolean = false, block: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        prepareChat(vm, scoped = scoped, clientCreated = clientCreated)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true, skin = skin) {
                    if (wide) {
                        CompositionLocalProvider(LocalDensity provides Density(1f), LocalWindowInfo provides testWindowInfo(900f, 600f, 1f)) {
                            Box(Modifier.requiredSize(900.dp, 600.dp)) {
                                NativeWindowLayout(compose.activity) {
                                    Surface(Modifier.fillMaxSize()) { ChatScreen(vm) }
                                }
                            }
                        }
                    } else {
                        NativeWindowLayout(compose.activity) {
                            Surface(Modifier.fillMaxSize()) { ChatScreen(vm) }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        block(vm)
    }

    private fun showUnfoldedChat(block: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        prepareChat(vm, sessions = true, scoped = true)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(1f),
                        LocalWindowInfo provides testWindowInfo(900f, 600f, 1f),
                    ) {
                        Box(Modifier.requiredSize(900.dp, 600.dp)) {
                            NativeWindowLayout(compose.activity) {
                                CompositionLocalProvider(LocalPersistentNavigation provides true) {
                                    Row(Modifier.fillMaxSize()) {
                                        Surface(Modifier.width(320.dp).fillMaxHeight()) { SessionList(vm, Modifier.fillMaxSize()) }
                                        Surface(Modifier.weight(1f).fillMaxHeight()) { ChatScreen(vm) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        block(vm)
    }

    private fun showDrawerChat(botMode: Boolean = false, block: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        prepareChat(vm)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(1f),
                        LocalWindowInfo provides testWindowInfo(360f, 720f, 1f),
                    ) {
                        Box(Modifier.requiredSize(360.dp, 720.dp)) {
                            NativeWindowLayout(compose.activity) {
                                val ui by vm.ui.collectAsStateWithLifecycle()
                                val drawer = rememberDrawerState(DrawerValue.Closed)
                                LaunchedEffect(ui.showSessions) { drawer.snapTo(if (ui.showSessions) DrawerValue.Open else DrawerValue.Closed) }
                                Surface(Modifier.fillMaxSize()) {
                                    AdaptiveCallNavigation(drawer, ui.showSessions, onDismissNavigation = { vm.toggleSessions(false) }, navigation = { _ ->
                                        if (botMode) NativeBotModeSidebar(vm, Modifier.fillMaxSize())
                                        else SessionList(vm, Modifier.testTag("navigation-menu"))
                                    }) { ChatScreen(vm) }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        block(vm)
    }

    private fun hardwareKey(keyCode: Int, metaState: Int = 0) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, keyCode, 0, metaState))
        instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, keyCode, 0, metaState))
    }

    private fun hardwareEscape() = hardwareKey(KeyEvent.KEYCODE_ESCAPE)
    private fun hardwareTab() = hardwareKey(KeyEvent.KEYCODE_TAB)
    private fun hardwareCtrl(keyCode: Int) = hardwareKey(keyCode, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("shots") != "1") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 3_000)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot for $name" }
        val directory = java.io.File(requireNotNull(compose.activity.getExternalFilesDir(null)), "platform-b1-shots").apply { mkdirs() }
        val saved = java.io.File(directory, "$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
        check(saved) { "Could not save $name" }
    }

    @Test fun normalTypingStillWorksAndCtrlNStartsANewChat() = showChat { vm ->
        val field = compose.onNodeWithTag("message-input").performClick()
        field.performTextInput("Plan a synthetic note")
        compose.runOnIdle { assertEquals("Plan a synthetic note", vm.composer.value.text) }
        capture("hardware-typing")
        hardwareCtrl(KeyEvent.KEYCODE_N)
        compose.waitUntil(5_000) { vm.ui.value.notice.contains("Reconnect to open a chat") }
        compose.runOnIdle { assertEquals("Plan a synthetic note", vm.composer.value.text) }
        capture("hardware-new-chat-notice")
    }

    @Test fun enterDuringACallDoesNotSendWhileAnAttachmentIsPreparing() = showChat(wide = true) { vm ->
        val app = vm.app
        val profile = vm.preferences.value.assistantProfile
        val scope = Scope("https://synthetic.example.com", "synthetic-owner", profile, "shortcut-chat")
        val priorCall = app.calls.state.value
        val priorOwner = app.calls.ownerScope
        val sourceScope = BeaconViewModel::class.java.getDeclaredField("sourceScope").apply { isAccessible = true }
        try {
            compose.runOnIdle {
                sourceScope.set(vm, scope)
                app.calls.ownerScope = scope.copy(session = "")
                app.calls.update { CallState(active = true, state = "listening", callId = "prep-call", conversationScope = scope) }
                vm.stateFlowNamed<List<JSONObject>>("_attachmentPreparation").value =
                    listOf(JSONObject().put("id", "prep-1").put("name", "notes.txt").put("status", "preparing"))
                vm.stateFlowNamed<TextFieldValue>("_composer").value = TextFieldValue("Keep this call draft")
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-send").assertIsNotEnabled()
            val input = compose.onNodeWithTag("message-input").performClick()
            input.performKeyInput { pressKey(Key.Enter) }
            compose.waitUntil(5_000) { vm.ui.value.notice == "Finish or remove attachments before sending" }
            compose.runOnIdle {
                assertEquals("Keep this call draft", vm.composer.value.text)
                assertEquals("Keep this call draft", vm.stateFlowNamed<TextFieldValue>("_composer").value.text)
            }
        } finally {
            compose.runOnIdle {
                app.calls.update { priorCall }
                app.calls.ownerScope = priorOwner
                vm.stateFlowNamed<List<JSONObject>>("_attachmentPreparation").value = emptyList()
                sourceScope.set(vm, null)
            }
        }
    }

    @Test fun ctrlKOpensSearchAndEscapeClosesTopmostSheetMenuThenSearch() = showChat { vm ->
        compose.onNodeWithTag("message-input").performClick()
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("find-in-conversation").assertIsFocused()

        compose.runOnIdle { vm.stateFlowNamed<String>("_catalog").value = "Model & provider" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("find-in-conversation").assertExists()

        compose.onNodeWithTag("chat-header-title").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-actions-menu").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("conversation-actions-menu").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("find-in-conversation").assertExists()

        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("find-in-conversation").assertDoesNotExist()
    }

    @Test fun hardwareCtrlShortcutsWorkOnAnUntouchedChat() = showChat { vm ->
        hardwareCtrl(KeyEvent.KEYCODE_N)
        compose.waitUntil(5_000) { vm.ui.value.notice == "Couldn't open the chat." }
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("find-in-conversation").assertIsFocused()
        capture("hardware-find")
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isEmpty() }
        capture("hardware-escape")
    }

    @Test fun hardwareEscapeClosesTheGlassPickerWithoutFocus() = showChat { vm ->
        compose.runOnIdle { vm.stateFlowNamed<String>("_catalog").value = "Model & provider" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun hardwareEscapeClosesThePlainSkinPickerWithoutFocus() = showChat(skin = "graphite") { vm ->
        compose.runOnIdle { vm.stateFlowNamed<String>("_catalog").value = "Model & provider" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("catalog-sheet").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) {
            vm.stateFlowNamed<String>("_catalog").value.isBlank() &&
                compose.onAllNodesWithTag("catalog-sheet").fetchSemanticsNodes().isEmpty()
        }
    }

    @Test fun hardwareEscapeClosesAnOmittedBottomSheetWithoutFocus() = withClientlessVm(compose) { vm ->
        var dismissed by mutableStateOf(false)
        compose.runOnIdle {
            vm.appFlow.value = AppState(
                origin = "https://synthetic.example.com",
                owner = "synthetic-owner",
                profile = vm.preferences.value.assistantProfile,
                authenticated = true,
                connected = false,
                loading = false,
                restoringSession = false,
                tab = "Chat",
                initialChatReady = true,
            )
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) {
                        if (!dismissed) CallHistorySheet(vm, onOpenCall = { _, _ -> }, onDismiss = { dismissed = true })
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Call history").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { dismissed }
    }

    @Test fun glassPickerClaimsEscapeBeforeHistorySearch() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("persistent-shortcut", "Synthetic chat")
            vm.appFlow.value = AppState(
                origin = "https://synthetic.example.com",
                owner = "synthetic-owner",
                profile = vm.preferences.value.assistantProfile,
                authenticated = true,
                connected = false,
                loading = false,
                restoringSession = false,
                tab = "Chat",
                initialChatReady = true,
                showSessions = true,
            )
            vm.chatFlow.value = vm.chatFlow.value.copy(projectionReady = true)
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(
                        LocalDensity provides Density(1f),
                        LocalWindowInfo provides testWindowInfo(900f, 600f, 1f),
                    ) {
                        Box(Modifier.requiredSize(900.dp, 600.dp)) {
                            NativeWindowLayout(compose.activity) {
                                CompositionLocalProvider(LocalPersistentNavigation provides true) {
                                    Row(Modifier.fillMaxSize()) {
                                        Surface(Modifier.width(320.dp).fillMaxHeight()) { SessionList(vm, Modifier.fillMaxSize()) }
                                        Surface(Modifier.weight(1f).fillMaxHeight()) { ChatScreen(vm) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search").performTextInput("synthetic-query")
        compose.onNodeWithTag("history-search").assertTextContains("synthetic-query")

        compose.runOnIdle { vm.stateFlowNamed<String>("_catalog").value = "Model & provider" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("history-search").assertTextContains("synthetic-query")
        compose.onNodeWithTag("history-search").assertIsFocused()
        compose.onNodeWithTag("history-search").performTextInput("-after")
        compose.onNodeWithTag("history-search").assertTextContains("synthetic-query-after")

        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("message-input").performTouchInput { click() }
        compose.onNodeWithTag("message-input").assertIsFocused()
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search").performClick()
        compose.onNodeWithTag("history-search").performTextInput("priority-query")
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.onNodeWithTag("history-search").assertIsFocused()
        compose.onNodeWithTag("find-in-conversation").assertExists()
        compose.onNodeWithTag("find-in-conversation").performTouchInput { click() }
        compose.onNodeWithTag("find-in-conversation").assertIsFocused()
        compose.onNodeWithTag("history-search").assertIsNotFocused()
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("history-search").assertTextContains("priority-query")
        compose.onNodeWithTag("message-input").performTouchInput { click() }
        compose.onNodeWithTag("message-input").assertIsFocused()
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("find-in-conversation").assertIsFocused()
        compose.onNodeWithTag("history-search").assertTextContains("priority-query")

        compose.onNodeWithTag("history-search").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithTag("history-search").assertIsFocused()
        // An unmodified Tab leaves Android touch mode so the clickable Clear search button can take focus.
        hardwareTab()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Clear search").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithContentDescription("Clear search").assertIsFocused()
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("find-in-conversation").assertExists()

        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search").performTextInput("button-query")
        compose.onNodeWithTag("history-search").assertIsFocused()
        hardwareTab()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Clear search").performSemanticsAction(SemanticsActions.RequestFocus)
        compose.onNodeWithContentDescription("Clear search").assertIsFocused()
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.onNodeWithTag("history-search").assertIsFocused()
        compose.onNodeWithTag("history-search").assertTextContains("button-query")
        compose.onNodeWithTag("find-in-conversation").assertExists()
    }

    @Test fun hardwareEscapeClosesBackgroundActivityWithoutFocus() = withClientlessVm(compose) { vm ->
        var dismissed by mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) {
                        if (!dismissed) ChatActivitySheet(activity = null, onDismiss = { dismissed = true })
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("chat-activity-title").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { dismissed }
    }

    @Test fun hardwareEscapeClosesComposerCommandsBeforeHistorySearch() = showUnfoldedChat { _ ->
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search").performTextInput("history-query")
        compose.onNodeWithTag("message-input").performTouchInput { click() }
        compose.onNodeWithTag("message-input").assertIsFocused()
        compose.onNodeWithTag("message-input").performTextInput("/")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-command-list").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-command-list").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("history-search").assertTextContains("history-query")
        compose.onNodeWithTag("message-input").assertIsFocused()

        compose.onNodeWithTag("composer-attach").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("attach-photos").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("attach-photos").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("history-search").assertTextContains("history-query")
        compose.onNodeWithTag("message-input").assertIsFocused()
    }

    @Test fun hardwareEscapeInComposerKeepsHistorySearchAndFocus() = showUnfoldedChat { _ ->
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search").performTextInput("invoice-query")
        compose.waitForIdle()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-input").performTouchInput { click() }
        compose.onNodeWithTag("message-input").assertIsFocused()
        hardwareEscape()
        compose.waitForIdle()
        compose.onNodeWithTag("history-search").assertTextContains("invoice-query")
        compose.onNodeWithTag("message-input").assertIsFocused()
    }

    @Test fun hardwareEscapeClosesGoalDetailsSheetWithoutFocus() {
        val steps = JSONArray().put(JSONObject().put("content", "Open example.com").put("status", "completed"))
        val goal = JSONObject().put("title", "Verify example.com").put("status", "active").put("turns_used", 1).put("max_turns", 3)
        val plan = ChatPlan(goal, steps)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) { SessionPlanBlock(plan) }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("goal-plan-count").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("goal-plan-count").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("goal-close-details").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("goal-close-details").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun hardwareEscapeClosesLicenseTextSheetWithoutFocus() = withClientlessVm(compose) { vm ->
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) { LicenseScreen(vm) }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("licenses-page").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("licenses-page").performScrollToNode(hasTestTag("license-document-hermes-LICENSE.txt"))
        compose.onNodeWithTag("license-document-hermes-LICENSE.txt").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("hermes-LICENSE.txt").fetchSemanticsNodes().size == 2 }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("hermes-LICENSE.txt").fetchSemanticsNodes().size == 1 }
    }

    @Test fun emailRuleSheetEscapeHonorsBusyThenDismisses() {
        var busy by mutableStateOf(true)
        var dismissed by mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) {
                        if (!dismissed) EmailRuleSheet("important", null, busy = busy, error = "", onSave = {}, onJustThisEmail = {}, onDismiss = { dismissed = true })
                    }
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("email-rule-sheet").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitForIdle()
        assertEquals(false, dismissed)
        compose.onNodeWithTag("email-rule-sheet").assertExists()
        compose.runOnIdle { busy = false }
        compose.waitForIdle()
        hardwareEscape()
        compose.waitUntil(5_000) { dismissed }
    }

    @Test fun compactDrawerEscapeLeavesHiddenFindOpen() = showDrawerChat { vm ->
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.waitUntil(5_000) { vm.ui.value.showSessions }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("navigation-menu").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        hardwareEscape()
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
        compose.onNodeWithTag("find-in-conversation").assertExists()
    }

    @Test fun compactDrawerEscapeLeavesOpenComposerPanelAlone() = showDrawerChat { vm ->
        compose.onNodeWithTag("message-input").performClick()
        compose.onNodeWithTag("message-input").performTextInput("/")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-command-list").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.waitUntil(5_000) { vm.ui.value.showSessions }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("navigation-menu").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        hardwareEscape()
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
        compose.onNodeWithTag("composer-command-list").assertExists()
        compose.onNodeWithTag("message-input").assertTextContains("/")
    }

    @Test fun compactDrawerEscapeClearsHistorySearchBeforeClosing() = showDrawerChat { vm ->
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.waitUntil(5_000) { vm.ui.value.showSessions }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search").performTextInput("invoice-query")
        compose.waitForIdle()
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isEmpty() }
        assertEquals(true, vm.ui.value.showSessions)
        hardwareEscape()
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
    }

    @Test fun compactBotModeDrawerClosesOnEscape() = showDrawerChat(botMode = true) { vm ->
        compose.onNodeWithTag("navigation-toggle").performClick()
        compose.waitUntil(5_000) { vm.ui.value.showSessions }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("bot-mode-sidebar").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        hardwareEscape()
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
    }

    @Test fun glassPickerClaimsEscapeBeforeOpenComposerPanel() = showChat { vm ->
        compose.onNodeWithTag("message-input").performClick()
        compose.onNodeWithTag("message-input").performTextInput("/")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-command-list").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.runOnIdle { vm.stateFlowNamed<String>("_catalog").value = "Model & provider" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("composer-command-list").assertExists()
        compose.onNodeWithTag("message-input").assertTextContains("/")
    }

    @Test fun hardwareEscapeClosesComposerDestinationPicker() = showChat(scoped = true, clientCreated = true) { _ ->
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-destination-open").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-input").performClick()
        compose.onNodeWithTag("message-input").performTextInput("Synthetic draft")
        compose.onNodeWithTag("composer-destination-open").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-destination-panel").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-destination-panel").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("message-input").assertTextContains("Synthetic draft")
        compose.onNodeWithTag("composer-destination-open").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-destination-panel").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-destination-panel").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("composer-destination-open").assertExists()
        compose.onNodeWithTag("message-input").assertTextContains("Synthetic draft")
    }

    @Test fun glassPickerConsumesCtrlKAndKeepsSearchFocus() = showChat { vm ->
        compose.runOnIdle { vm.stateFlowNamed<String>("_catalog").value = "Model & provider" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("models-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("models-search").performClick()
        compose.onNodeWithTag("models-search").performTextInput("synthetic-model")
        compose.onNodeWithTag("models-search").assertIsFocused()
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.waitForIdle()
        compose.onAllNodesWithTag("find-in-conversation").assertCountEquals(0)
        compose.onNodeWithTag("models-search").assertIsFocused().assertTextContains("synthetic-model")
        compose.onNodeWithTag("models-search").performTextInput("-after")
        compose.onNodeWithTag("models-search").assertTextContains("synthetic-model-after")
    }

    @Test fun ctrlKDuringNarrowActiveCallRevealsFind() = withClientlessVm(compose) { vm ->
        val before = vm.app.calls.state.value
        try {
            prepareChat(vm, scoped = true)
            compose.runOnIdle {
                vm.app.calls.update { CallState(active = true, state = "listening", callId = "synthetic-shortcut-call", conversationScope = vm.authenticatedScope()) }
            }
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = true) {
                        NativeWindowLayout(compose.activity) {
                            Box(Modifier.requiredSize(360.dp, 720.dp)) {
                                Surface(Modifier.fillMaxSize()) { ChatScreen(vm) }
                            }
                        }
                    }
                }
            }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("beacon-call-stage").fetchSemanticsNodes().isNotEmpty() }
            hardwareCtrl(KeyEvent.KEYCODE_K)
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty() }
        } finally {
            compose.runOnIdle { vm.app.calls.update { before } }
        }
    }

    @Test fun hardwareEscapeClosesMessageDetailsWithoutFocus() = showChat { vm ->
        compose.runOnIdle {
            vm.stateFlowNamed<List<JSONObject>>("_attachments").value = listOf(JSONObject().put("name", "notes.txt").put("mime", "text/plain"))
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("pending-attachment-chip").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("pending-attachment-chip").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Message details").fetchSemanticsNodes().isNotEmpty() }
        hardwareEscape()
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Message details").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun secondEscapeDuringMenuExitReachesChatSearch() = escapeWhileTheMenuCloses { hardwareEscape() }

    /** Android moves the keys to the chat's window a moment after the menu starts to close, so an Escape can still land in the menu's window. */
    @Test fun anEscapeThatLandsInTheClosingMenuReachesChatSearch() = escapeWhileTheMenuCloses {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val menu = android.view.inspector.WindowInspector.getGlobalWindowViews().last { it !== compose.activity.window.decorView }
            for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) menu.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_ESCAPE))
        }
    }

    private fun escapeWhileTheMenuCloses(secondEscape: () -> Unit) = showChat { _ ->
        hardwareCtrl(KeyEvent.KEYCODE_K)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chat-header-title").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-menu-surface").fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.autoAdvance = false
        try {
            hardwareEscape()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(32)
            compose.onNodeWithTag("glass-menu-surface").assertExists()
            compose.onNodeWithTag("glass-menu-surface").assertHasNoClickAction()
            compose.onNodeWithTag("conversation-actions-menu").assertDoesNotExist()
            secondEscape()
            compose.waitUntil(5_000) {
                compose.mainClock.advanceTimeByFrame()
                compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isEmpty()
            }
        } finally {
            compose.mainClock.autoAdvance = true
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-menu-surface").fetchSemanticsNodes().isEmpty() }
    }
}
