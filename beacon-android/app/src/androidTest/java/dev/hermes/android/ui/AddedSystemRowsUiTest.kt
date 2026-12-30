package dev.hermes.android.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Surface
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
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
import dev.hermes.android.core.json
import dev.hermes.android.data.NativeComponent
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Rows 11, 19 and 59 of the added system rows: the presence figure's tap, the drawer's Running now group, the new chords. */
class AddedSystemRowsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val profile = GapsOwner.profile

    private fun row(id: String, title: String) = json("id" to id, "title" to title, "profile" to profile, "source" to "android",
        "message_count" to 2, "updated_at" to 1_765_000_200_000L)

    private fun seedChats(vm: BeaconViewModel, vararg rows: JSONObject) {
        vm.appFlow.value = AppState(origin = GapsOwner.origin, owner = GapsOwner.owner, profile = profile, chatProfile = profile,
            authenticated = true, connected = false, loading = false, restoringSession = false, tab = "Chat",
            initialChatReady = true, showSessions = false, sessions = rows.toList())
    }

    /** Writes the inventory the History rows read, through the flow the ViewModel already published. */
    private fun seedWorking(vm: BeaconViewModel, working: Map<String, Map<String, String>>) {
        vm.stateFlowNamed<Map<String, Map<String, String>>>("_workingChats").value = working
    }

    private fun health() = NativeServerState(overall = "ok", version = "0.9.4", gatewayState = "running", activeAgents = 2,
        asked = true, answered = setOf("Health"), components = listOf(NativeComponent("gateway", "ok", "")))

    private fun closeKeyboard() {
        compose.runOnIdle {
            compose.activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                .hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0)
        }
        compose.waitUntil(10_000) {
            androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != true
        }
        compose.waitForIdle()
    }

    private fun showDrawer(vm: BeaconViewModel) = compose.setContent {
        NativeLocalization("en") {
            BeaconTheme(dark = true) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f),
                    LocalWindowInfo provides testWindowInfo(360f, 720f, 1f), LocalPersistentNavigation provides true) {
                    Box(Modifier.requiredSize(360.dp, 720.dp)) { Surface(Modifier.fillMaxSize()) { SessionList(vm, Modifier.fillMaxSize()) } }
                }
            }
        }
    }

    private fun showSettingsAndHistory(vm: BeaconViewModel) = compose.setContent {
        NativeLocalization("en") {
            BeaconTheme(dark = true) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalWindowInfo provides testWindowInfo(400f, 900f, 1f),
                    LocalPersistentNavigation provides false) {
                    val ui by vm.ui.collectAsStateWithLifecycle()
                    Column(Modifier.requiredSize(400.dp, 900.dp)) {
                        Box(Modifier.height(if (ui.showSessions) 360.dp else 580.dp)) { NativeServerSettings("Health", health(), onCheckUpdate = {}, onApplyUpdate = {}, onLogFile = {}, onLogSearch = {}, vm = vm) }
                        Box(Modifier.height(if (ui.showSessions) 540.dp else 320.dp)) {
                            if (ui.showSessions) Surface(Modifier.fillMaxSize()) { SessionList(vm, Modifier.fillMaxSize()) }
                            else ChatScreen(vm)
                        }
                    }
                }
            }
        }
    }

    /** Row 11 Should 7: the Settings tap clears every History filter first, then lands on Running now with the busy chats. */
    @Test fun thePresenceTapResetsHistoryFiltersAndScrollsToRunningNow() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            BeaconViewModel::class.java.getDeclaredField("cachedOwnerScope").apply { isAccessible = true }.set(vm, GapsOwner)
            seedChats(vm, row("chat-one", "Synthetic one"), row("chat-two", "Synthetic two"))
            vm.appFlow.value = vm.appFlow.value.copy(showSessions = true)
            seedWorking(vm, mapOf(profile to mapOf("chat-one" to "working", "chat-two" to "waiting")))
            vm.setHistoryFilters(setOf("android"), HistoryOrder.Title.key)
        }
        showSettingsAndHistory(vm)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("history-search-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("history-search").performTextInput("Synthetic two")
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("history-row:chat-one").fetchSemanticsNodes().isEmpty() }
        closeKeyboard()
        compose.onNodeWithTag("history-filter").performScrollTo().performClick()
        compose.onNodeWithTag("history-filter-archived").performScrollTo().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("history-running-now").assertDoesNotExist()
        compose.onNodeWithTag("server-settings").performScrollToNode(hasTestTag("server-active-metric"))
        compose.onNodeWithTag("server-active-metric").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("history-running-now").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-running-now").assertIsDisplayed().assertTextContains("Running now", substring = true).assertTextContains("2", substring = true)
        compose.onNodeWithTag("running-now-row:chat:$profile:chat-one").assertIsDisplayed()
        compose.onNodeWithTag("running-now-row:chat:$profile:chat-two").assertIsDisplayed()
        compose.onAllNodesWithTag("history-search").assertCountEquals(0)
        compose.onNodeWithTag("history-row:chat-one").assertExists()
        compose.runOnIdle {
            assertEquals(HistoryOrder.Recent.key, vm.preferences.value.historyOrder)
            assertTrue("hidden sources are reset too", vm.preferences.value.historyHiddenSources.isEmpty())
        }
    }

    /** Row 11 Should 8: Hermes-wide work with no drawer row draws the heading from Settings' own count and one short line. */
    @Test fun settingsWorkOutsideTheDrawerShowsTheRunningNowHeadingAndOneShortLine() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            BeaconViewModel::class.java.getDeclaredField("cachedOwnerScope").apply { isAccessible = true }.set(vm, GapsOwner)
            seedChats(vm, row("chat-one", "Synthetic one"))
            seedWorking(vm, mapOf(profile to emptyMap()))
        }
        showSettingsAndHistory(vm)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("server-settings").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("2 chats working").assertIsDisplayed()
        compose.onNodeWithTag("server-settings").performScrollToNode(hasTestTag("server-active-metric"))
        compose.onNodeWithTag("server-active-metric").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("history-running-outside").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-running-now").assertIsDisplayed().assertTextContains("Running now", substring = true).assertTextContains("2", substring = true)
        compose.onNodeWithText("Working outside your chats").assertIsDisplayed()
        compose.onAllNodesWithTag("running-now-row:chat:$profile:chat-one").assertCountEquals(0)
        // Settings' number is a snapshot: with History still open, it does not outlive the work.
        compose.mainClock.advanceTimeBy(RUNNING_NOW_REFRESH_MS + 1_000)
        compose.waitForIdle()
        compose.onAllNodesWithTag("history-running-outside").assertCountEquals(0)
    }

    /** 19: what is running now sits above the chats, with its count; a chat with nothing running is not in it. */
    @Test fun theDrawerListsWhatIsRunningNowAboveTheChats() = withClientlessVm(compose) { vm ->
        seedChats(vm, row("chat-one", "Synthetic one"), row("chat-two", "Synthetic two"))
        seedWorking(vm, mapOf(profile to mapOf("chat-two" to "working")))
        showDrawer(vm)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("history-running-now").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Running now · 1").assertIsDisplayed()
        compose.onNodeWithTag("running-now-row:chat:$profile:chat-two").assertIsDisplayed()
        compose.onNodeWithTag("running-now-row:chat:$profile:chat-one").assertDoesNotExist()
        // The group is above the chat rows it names.
        val groupTop = compose.onNodeWithTag("history-running-now").fetchSemanticsNode().boundsInRoot.top
        val chatTop = compose.onNodeWithTag("history-row:chat-two").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Running now must sit above the chats; group $groupTop, chat $chatTop", groupTop < chatTop)
    }

    /** 19's empty state: with nothing running the drawer says nothing about work at all. */
    @Test fun theDrawerSaysNothingWhenNothingRuns() = withClientlessVm(compose) { vm ->
        seedChats(vm, row("chat-one", "Synthetic one"))
        seedWorking(vm, mapOf(profile to emptyMap()))
        showDrawer(vm)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("history-row:chat-one").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-running-now").assertDoesNotExist()
        compose.onNodeWithText("Running now · 1").assertDoesNotExist()
    }

    /** 11 (382): the Settings presence figure opens History's list of busy chats, even from a new unsaved chat. */
    @Test fun thePresenceFigureOpensHistoryRunningNowForBusyChats() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            BeaconViewModel::class.java.getDeclaredField("cachedOwnerScope").apply { isAccessible = true }.set(vm, GapsOwner)
            seedChats(vm, row("chat-one", "Synthetic one"), row("chat-two", "Synthetic two"))
            seedWorking(vm, mapOf(profile to mapOf("chat-one" to "working", "chat-two" to "waiting")))
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalWindowInfo provides testWindowInfo(400f, 900f, 1f),
                        LocalPersistentNavigation provides false) {
                        val ui by vm.ui.collectAsStateWithLifecycle()
                        Column(Modifier.requiredSize(400.dp, 900.dp)) {
                            Box(Modifier.height(if (ui.showSessions) 360.dp else 580.dp)) { NativeServerSettings("Health", health(), onCheckUpdate = {}, onApplyUpdate = {}, onLogFile = {}, onLogSearch = {}, vm = vm) }
                            Box(Modifier.height(if (ui.showSessions) 540.dp else 320.dp)) {
                                if (ui.showSessions) Surface(Modifier.fillMaxSize()) { SessionList(vm, Modifier.fillMaxSize()) }
                                else ChatScreen(vm)
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("server-settings").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("2 chats working").assertIsDisplayed()
        compose.runOnIdle { assertTrue("the tap starts from an unsaved chat", vm.chat.value.sessionId.isBlank()) }
        compose.onNodeWithTag("server-settings").performScrollToNode(hasTestTag("server-active-metric"))
        compose.onNodeWithTag("server-active-metric").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("history-running-now").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertFalse("the list request is spent once History is shown", vm.runningNowAsk.value) }
        compose.onNodeWithText("Running now · 2").assertIsDisplayed()
        compose.onNodeWithTag("running-now-row:chat:$profile:chat-one").assertIsDisplayed()
        compose.onNodeWithTag("running-now-row:chat:$profile:chat-two").assertIsDisplayed()
        compose.onNodeWithTag("chat-activity-sheet").assertDoesNotExist()
        compose.onNodeWithTag("chat-activity-loading").assertDoesNotExist()
        compose.onNodeWithTag("running-now-row:chat:$profile:chat-two").performClick()
        compose.waitUntil(10_000) { vm.chat.value.sessionId == "chat-two" }
    }

    /** 59: Ctrl+] opens the chat after the open one and Ctrl+[ the one before it, on the fold's own keyboard. */
    @Test fun ctrlBracketsSwitchChatsOnTheFold() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("chat-one", "Synthetic one", raw = json("session_id" to "chat-one"), scoped = true)
            seedChats(vm, row("chat-one", "Synthetic one"), row("chat-two", "Synthetic two"))
            vm.chatFlow.value = vm.chat.value.copy(projectionReady = true)
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalWindowInfo provides testWindowInfo(900f, 600f, 1f),
                        LocalPersistentNavigation provides true) {
                        Box(Modifier.requiredSize(900.dp, 600.dp)) {
                            NativeWindowLayout(compose.activity) {
                                Row(Modifier.fillMaxSize()) {
                                    Box(Modifier.width(320.dp).fillMaxHeight()) { SessionList(vm, Modifier.fillMaxSize()) }
                                    Box(Modifier.weight(1f).fillMaxHeight()) { ChatScreen(vm) }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("history-search-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        hardwareCtrl(KeyEvent.KEYCODE_RIGHT_BRACKET)
        compose.waitUntil(10_000) { vm.chat.value.sessionId == "chat-two" }
        assertEquals("chat-two", vm.chat.value.sessionId)
        capture("fold-keyboard-chat-switch")
        hardwareCtrl(KeyEvent.KEYCODE_LEFT_BRACKET)
        compose.waitUntil(10_000) { vm.chat.value.sessionId == "chat-one" }
        assertEquals("chat-one", vm.chat.value.sessionId)
    }

    /** 59: the same chords work on a compact phone while the drawer is closed and owns no focus. */
    @Test fun ctrlBracketsSwitchChatsWithTheCompactDrawerClosed() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("chat-one", "Synthetic one", raw = json("session_id" to "chat-one"), scoped = true)
            seedChats(vm, row("chat-one", "Synthetic one"), row("chat-two", "Synthetic two"))
            vm.chatFlow.value = vm.chat.value.copy(projectionReady = true)
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalWindowInfo provides testWindowInfo(360f, 720f, 1f)) {
                        Box(Modifier.requiredSize(360.dp, 720.dp)) {
                            NativeWindowLayout(compose.activity) {
                                val drawer = rememberDrawerState(DrawerValue.Closed)
                                AdaptiveCallNavigation(drawer, showNavigation = false, onDismissNavigation = { vm.toggleSessions(false) },
                                    navigation = { SessionList(vm, Modifier.fillMaxSize()) }) { ChatScreen(vm) }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        hardwareCtrl(KeyEvent.KEYCODE_RIGHT_BRACKET)
        compose.waitUntil(10_000) { vm.chat.value.sessionId == "chat-two" }
        assertEquals("chat-two", vm.chat.value.sessionId)
    }

    /** 59: an open model picker keeps the same chord ownership as Ctrl+N and Ctrl+K. */
    @Test fun ctrlBracketsLeaveTheOpenModelPickerAlone() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("chat-one", "Synthetic one", raw = json("session_id" to "chat-one"), scoped = true)
            seedChats(vm, row("chat-one", "Synthetic one"), row("chat-two", "Synthetic two"))
            vm.chatFlow.value = vm.chat.value.copy(projectionReady = true)
            vm.stateFlowNamed<String>("_catalog").value = "Model & provider"
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, 1f), LocalWindowInfo provides testWindowInfo(900f, 600f, 1f),
                        LocalPersistentNavigation provides true) {
                        Box(Modifier.requiredSize(900.dp, 600.dp)) {
                            NativeWindowLayout(compose.activity) {
                                Row(Modifier.fillMaxSize()) {
                                    Box(Modifier.width(320.dp).fillMaxHeight()) { SessionList(vm, Modifier.fillMaxSize()) }
                                    Box(Modifier.weight(1f).fillMaxHeight()) { ChatScreen(vm) }
                                }
                            }
                        }
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        hardwareCtrl(KeyEvent.KEYCODE_RIGHT_BRACKET)
        compose.waitForIdle()
        assertEquals("chat-one", vm.chat.value.sessionId)
        compose.onNodeWithTag("glass-model-sheet").assertIsDisplayed()
    }

    private fun hardwareCtrl(keyCode: Int) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val meta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
        instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, keyCode, 0, meta))
    }

    private fun capture(name: String) {
        if (InstrumentationRegistry.getArguments().getString("shots") != "1") return
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.uiAutomation.waitForIdle(300, 3_000)
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot for $name" }
        val directory = java.io.File(requireNotNull(compose.activity.getExternalFilesDir(null)), "chat-added-system-shots").apply { mkdirs() }
        val saved = java.io.File(directory, "$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
        check(saved) { "Could not save $name" }
    }
}
