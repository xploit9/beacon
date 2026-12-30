package dev.hermes.android.ui

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.voice.CallHandoff
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallTranscript
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The lane's short transitions: a call dissolves into the chat, the composer leaves and returns, a tab swaps its body once,
 * and the call status keeps one node at rest. Synthetic rows and a synthetic call state only; no account, provider or network.
 * The system animator scale is the same switch the app reads, so the reduced-motion cases are the real setting.
 */
@RunWith(AndroidJUnit4::class)
class MotionTransitionsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private lateinit var store: ViewModelStore
    private lateinit var vm: BeaconViewModel
    private lateinit var target: Scope
    private lateinit var calls: MutableStateFlow<CallState>
    private var landscapeHeight by mutableStateOf(0)
    private var landscapeScale by mutableStateOf(1f)
    private var look by mutableStateOf<Pair<String, Boolean>?>(null)

    private fun scope() = Scope("https://synthetic.example", "synthetic-owner", "default", nativeProvider = "hermes-dashboard").session("motion-fixture")

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    @Suppress("UNCHECKED_CAST")
    private fun callFlow(): MutableStateFlow<CallState> = app.calls.javaClass.getDeclaredField("_state")
        .apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    /** The app reads this setting; put it back exactly as it was found. */
    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try {
            block()
        } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    private fun rows(): JSONArray = JSONArray().apply {
        repeat(30) { index ->
            put(json("row_id" to 100 + index, "role" to if (index % 2 == 0) "user" else "assistant",
                "content" to "Synthetic motion row ${index + 1} keeps the transcript long enough to scroll.",
                "timestamp" to 1_764_000_000.0 + index * 60))
        }
    }

    /** The only client this host can attach is the synthetic fixture. */
    private fun host(root: Boolean = false, draft: String = "", connected: Boolean = false, wide: Boolean = false, drawerOnly: Boolean = false, narrowRoot: Boolean = false, empty: Boolean = false, scene: Boolean = false, destination: Boolean = false, fixture: NativeExperienceFixture? = null) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        target = if (fixture == null) scope() else fixture.scope.session("motion-fixture")
        calls = callFlow()
        store = ViewModelStore()
        val raw = json("session_id" to target.session, "profile" to target.profile, "messages" to if (empty) JSONArray() else rows())
        compose.runOnUiThread {
            vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            field("originGeneration", 100)
            field("client", fixture?.client)
            if (fixture != null) app.calls.ownerScope = fixture.scope
            field("sourceScope", target)
            // A chat the phone made and never sent: the composer's own project row stands over it.
            if (destination) {
                @Suppress("UNCHECKED_CAST")
                val madeHere = vm.javaClass.getDeclaredField("clientCreatedSessions").apply { isAccessible = true }.get(vm) as MutableSet<String>
                madeHere.add(target.key)
            }
            flow<AppState>("_ui").value = AppState(origin = target.origin, authenticated = true, owner = target.owner, profile = target.profile,
                chatProfile = target.profile, tab = "Chat", connected = connected, loading = false, restoringSession = false, initialChatReady = true)
            val messages = raw.rows("messages").mapIndexed { index, row -> Message.from(row, index, target.session) }
            if (wide && empty) {
                @Suppress("UNCHECKED_CAST")
                val watches = vm.javaClass.getDeclaredField("helperWatches").apply { isAccessible = true }.get(vm)
                    as MutableMap<List<String>, kotlinx.coroutines.flow.StateFlow<dev.hermes.android.HelpersAtWork>>
                watches[listOf(target.origin, target.owner, target.profile)] = MutableStateFlow(dev.hermes.android.HelpersAtWork(listOf("one", "two")))
            }
            val savedAnchor = root && wide
            flow<ChatState>("_chat").value = ChatState(sessionId = target.session, title = "Motion", raw = raw,
                messages = messages, projectionReady = true, anchorId = if (savedAnchor) messages[3].id else "",
                anchor = if (savedAnchor) 3 else 0, anchorOffset = if (savedAnchor) 9 else 0)
            if (draft.isNotEmpty()) flow<TextFieldValue>("_composer").value = TextFieldValue(draft)
        }
        val chatHost: @Composable () -> Unit = {
                Box(Modifier.fillMaxSize()) {
                    if (drawerOnly) Box(Modifier.widthIn(max = 410.dp).fillMaxSize()) { SessionList(vm, Modifier.fillMaxSize().testTag("navigation-menu")) }
                    // Settings splits on the window's width, so a narrow Box alone still splits on an unfolded screen.
                    else if (narrowRoot) CompositionLocalProvider(androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(410f, currentWindowHeightDp())) {
                        Box(Modifier.widthIn(max = 410.dp).fillMaxSize()) { BeaconRoot(vm) }
                    }
                    else if (root && wide) CompositionLocalProvider(LocalDensity provides Density(1f), androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(1000f, 600f, 1f)) {
                        Box(Modifier.requiredSize(1000.dp, 600.dp)) { BeaconRoot(vm) }
                    }
                    else if (root) BeaconRoot(vm)
                    else if (landscapeHeight > 0) CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject(),
                        LocalDensity provides Density(1f, landscapeScale), androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(640f, 360f, 1f)) {
                        Box(Modifier.requiredSize(640.dp, landscapeHeight.dp).testTag("short-chat")) { ChatScreen(vm) }
                    }
                    else if (wide) CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject(), LocalDensity provides Density(1f), androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(900f, 600f, 1f)) {
                        Box(Modifier.requiredSize(900.dp, 600.dp).testTag("motion-wide-chat")) { ChatScreen(vm) }
                    } else CompositionLocalProvider(LocalAssistantName provides "Beacon", LocalBeaconSettings provides JSONObject(), LocalDensity provides Density(1f), androidx.compose.ui.platform.LocalWindowInfo provides testWindowInfo(360f, 640f, 1f)) {
                        // A fixed phone window: the motion cases must not depend on the emulator's current physical rotation.
                        Box(Modifier.requiredSize(360.dp, 640.dp)) { ChatScreen(vm) }
                    }
                }
        }
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(look?.second ?: androidx.compose.foundation.isSystemInDarkTheme(), look?.first ?: "default") { NativeWindowLayout(compose.activity) {
                if (scene) BeaconScene(Modifier.fillMaxSize()) { chatHost() } else chatHost()
            } } }
        }
        compose.waitForIdle()
    }

    private fun hostCallHistory() {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        target = scope()
        val owner = target.copy(session = "")
        calls = callFlow()
        store = ViewModelStore()
        val now = System.currentTimeMillis() / 1000
        CallHistoryMemory.clear()
        CallHistoryMemory.remember(owner, listOf(
            CallHistoryEntry("cached-1", "outgoing", "completed", now, 83, null, target.session, null, null, hasTranscript = true),
            CallHistoryEntry("cached-2", "incoming", "missed", now - 60, null, null, target.session, "No answer", null),
        ), null, emptyList())
        compose.runOnUiThread {
            vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            field("originGeneration", 100)
            field("client", null)
            field("cachedOwnerScope", owner)
            field("sourceScope", target)
            flow<AppState>("_ui").value = AppState(origin = target.origin, authenticated = true, owner = target.owner, profile = target.profile,
                chatProfile = target.profile, tab = "Chat", connected = false, loading = false, restoringSession = false, initialChatReady = true)
        }
        compose.setContent {
            NativeLocalization("en") { BeaconTheme { NativeWindowLayout(compose.activity) {
                BeaconScene(Modifier.fillMaxSize()) {
                    CallHistorySheet(vm, onOpenCall = { _, _ -> }, onDismiss = {})
                }
            } } }
        }
        compose.waitForIdle()
    }

    @OptIn(androidx.compose.runtime.InternalComposeTracingApi::class)
    @Test fun streamingTextUpdatesTheReplyWithoutRecomposingTheComposerOrSavedRows() = animations("0") {
        val bodies = java.util.concurrent.atomic.AtomicInteger()
        val composers = java.util.concurrent.atomic.AtomicInteger()
        val savedRows = java.util.concurrent.atomic.AtomicInteger()
        val tracer = object : androidx.compose.runtime.CompositionTracer {
            override fun isTraceInProgress() = true
            override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                if (info.startsWith("dev.hermes.android.ui.ChatScreenBody (")) bodies.incrementAndGet()
                if (info.startsWith("dev.hermes.android.ui.Composer (")) composers.incrementAndGet()
                if (info.startsWith("dev.hermes.android.ui.MessageRow (")) savedRows.incrementAndGet()
            }
            override fun traceEventEnd() = Unit
        }
        androidx.compose.runtime.Composer.setTracer(tracer)
        try {
            host()
            val state = flow<ChatState>("_chat")
            compose.runOnIdle { state.value = state.value.copy(streamId = "synthetic-stream", liveText = "Stream 0") }
            compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("live-status"))
            compose.onNodeWithText("Stream 0").assertExists()
            assertTrue("The tracer observed the conversation entering composition", bodies.get() > 0)
            val initial = bodies.get()
            val initialComposers = composers.get()
            val initialRows = savedRows.get()
            assertTrue("The tracer observed the composer and a saved row in the initial chat", initialComposers > 0 && initialRows > 0)
            for (index in 1..8) {
                compose.runOnIdle { state.value = state.value.copy(liveText = "Stream $index") }
                compose.onNodeWithText("Stream $index").assertExists()
            }
            InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
                putString("render_counts", "updates=8 conversation=${bodies.get()-initial} composer=${if (initialComposers>0) composers.get()-initialComposers else null} saved_rows=${if (initialRows>0) savedRows.get()-initialRows else null}")
            })
            assertEquals("The conversation body stays at rest for eight text-only updates", 0, bodies.get() - initial)
            assertTrue("Composer ran ${composers.get() - initialComposers} times for eight text-only updates", composers.get() - initialComposers <= 1)
            assertEquals("Saved messages stay at rest", 0, savedRows.get() - initialRows)
        } finally {
            androidx.compose.runtime.Composer.setTracer(null)
        }
    }

    @After fun clean() {
        runCatching { compose.runOnUiThread { if (::store.isInitialized) store.clear() } }
        runCatching { CallHistoryMemory.clear() }
        runCatching { app.calls.ownerScope = null }
        runCatching { if (::calls.isInitialized) calls.value = CallState() }
        runCatching { kotlinx.coroutines.runBlocking { app.cache.delete(scope(), "session"); app.cache.delete(scope(), "draft") } }
    }

    @Test fun settingsNavigationMovesOnePageAndKeepsTheChatDraft() = animations("1") {
        host(narrowRoot = true, draft = "A draft for my return")
        compose.runOnIdle { vm.more("") }
        compose.onNodeWithTag("settings-overview").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { vm.more("Appearance") }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(48)
            compose.onAllNodesWithTag("settings-overview").assertCountEquals(0)
            val page = compose.onNodeWithTag("appearance-settings")
            val entering = page.fetchSemanticsNode().boundsInWindow.left
            compose.mainClock.advanceTimeBy(300)
            val resting = page.fetchSemanticsNode().boundsInWindow.left
            assertTrue("The incoming page is still settling at 48 ms, then rests at its original position", entering > resting + 1f)
            compose.onAllNodesWithTag("appearance-settings").assertCountEquals(1)
            compose.runOnIdle { vm.backFromSettings() }
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("appearance-settings").assertCountEquals(0)
            compose.mainClock.advanceTimeBy(300)
            compose.onAllNodesWithTag("settings-overview").assertCountEquals(1)
            compose.runOnIdle { vm.more("Beacon") }
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("voice-hero").assertExists()
            compose.runOnIdle { vm.setVoicePage("provider") }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(48)
            val provider = compose.onNodeWithTag("setup-voice-continue")
            val enteringPanel = provider.fetchSemanticsNode().boundsInWindow.left
            compose.mainClock.advanceTimeBy(300)
            assertTrue("The provider panel uses the same entry within the Voice & calls route", enteringPanel > provider.fetchSemanticsNode().boundsInWindow.left + 1f)
            compose.onAllNodesWithTag("setup-voice-continue").assertCountEquals(1)
            compose.runOnIdle { vm.setVoicePage("home") }
            compose.mainClock.advanceTimeBy(300)
            compose.onAllNodesWithTag("voice-hero").assertCountEquals(1)
            compose.runOnIdle { vm.tab("Chat") }
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("message-input").assertTextContains("A draft for my return")
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun settingsPagesSwapInOneFrameWithMotionOff() = animations("0") {
        host(narrowRoot = true)
        compose.runOnIdle { vm.more("") }
        compose.onNodeWithTag("settings-overview").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { vm.more("Appearance") }
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("appearance-settings").assertCountEquals(1)
            compose.onAllNodesWithTag("settings-overview").assertCountEquals(0)
            compose.runOnIdle { vm.backFromSettings() }
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("appearance-settings").assertCountEquals(0)
            compose.onAllNodesWithTag("settings-overview").assertCountEquals(1)
            compose.runOnIdle { vm.more("Beacon") }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { vm.setVoicePage("provider") }
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("setup-voice-continue").assertCountEquals(1)
            compose.onAllNodesWithTag("voice-hero").assertCountEquals(0)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun toolDetailsGrowAndCollapseWithoutDuplicatingTheirRow() = animations("1") {
        val tool = json("name" to "calculator", "status" to "completed", "result" to "First line\nSecond line\nThird line")
        compose.setContent { BeaconTheme { ToolCard(tool) } }
        val card = compose.onNodeWithTag("tool-card")
        val toggle = compose.onNodeWithTag("tool-card-toggle")
        val closedHeight = card.fetchSemanticsNode().boundsInWindow.height
        compose.mainClock.autoAdvance = false
        try {
            toggle.performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(48)
            val opening = card.fetchSemanticsNode().boundsInWindow.height
            compose.mainClock.advanceTimeBy(300)
            val fullHeight = card.fetchSemanticsNode().boundsInWindow.height
            assertTrue("The expanded row settles over more than one frame", closedHeight < opening && opening < fullHeight)
            compose.onAllNodesWithTag("tool-card-details").assertCountEquals(1)
            toggle.performClick()
            compose.mainClock.advanceTimeBy(300)
            compose.onAllNodesWithTag("tool-card").assertCountEquals(1)
            compose.onAllNodesWithTag("tool-card-details").assertCountEquals(0)
            assertEquals(closedHeight, card.fetchSemanticsNode().boundsInWindow.height, 1f)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun toolDetailsOpenAndCloseInOneFrameWithMotionOff() = animations("0") {
        val tool = json("name" to "calculator", "status" to "completed", "result" to "103")
        compose.setContent { BeaconTheme { ToolCard(tool) } }
        compose.mainClock.autoAdvance = false
        try {
            val toggle = compose.onNodeWithTag("tool-card-toggle")
            toggle.performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("tool-card-details").assertCountEquals(1)
            toggle.performClick()
            // One shape with motion on or off (an open card keeps its place through a fold): the frame after the tap ends the exit, and the next one drops the content.
            repeat(2) { compose.mainClock.advanceTimeByFrame() }
            compose.onAllNodesWithTag("tool-card-details").assertCountEquals(0)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun insertingADrawerChatMovesTheSurvivingRowOverSeveralFrames() = drawerRowChange(true)

    @Test fun drawerRowsMoveInOneFrameWithMotionOff() = drawerRowChange(false)

    @Test fun wideNavigationSettlesWithoutAttachingASecondTranscript() = wideNavigationChange(true)

    @Test fun wideNavigationReturnsTheChatInOneFrameWithMotionOff() = wideNavigationChange(false)

    private fun wideNavigationChange(motion: Boolean) = animations(if (motion) "1" else "0") {
        host(root = true, wide = true, draft = "Draft while navigation is open")
        val transcript = compose.onNodeWithTag("conversation-transcript")
        val scroll = requireNotNull(TranscriptScrollProbe.state)
        val place = 3 to 9
        assertEquals("The saved reading position is visible", place, scroll.firstVisibleItemIndex to scroll.firstVisibleItemScrollOffset)
        compose.mainClock.autoAdvance = false
        try {
            for (open in listOf(true, false)) {
                compose.runOnIdle { vm.toggleSessions(open) }
                compose.mainClock.advanceTimeByFrame()
                if (motion) compose.mainClock.advanceTimeBy(48)
                compose.onAllNodesWithTag("beacon-persistent-navigation").assertCountEquals(if (open) 1 else 0)
                compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
                val entering = transcript.fetchSemanticsNode().boundsInWindow.left
                compose.mainClock.advanceTimeBy(300)
                val atRest = transcript.fetchSemanticsNode().boundsInWindow.left
                if (motion) assertTrue("The wide layout still moves at 48 ms", kotlin.math.abs(entering - atRest) > 1f)
                else assertEquals("The new width is fully in place in one frame", atRest, entering, 1f)
                assertSame(scroll, TranscriptScrollProbe.state)
                assertEquals(place, scroll.firstVisibleItemIndex to scroll.firstVisibleItemScrollOffset)
                compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            }
            compose.onNodeWithTag("message-input").assertTextContains("Draft while navigation is open")
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun aLoadedTranscriptAppearsOnceAfterItsSkeleton() = loadingChange(true)

    @Test fun aLoadedTranscriptReplacesItsSkeletonInOneFrameWithMotionOff() = loadingChange(false)

    private fun loadingChange(motion: Boolean) = animations(if (motion) "1" else "0") {
        host(draft = "Draft while history loads")
        val state = flow<ChatState>("_chat")
        // ff1d3ed3 (P2-11): kept rows draw at once, so the skeleton stands only for a chat with nothing loaded yet.
        val loaded = state.value.messages
        compose.runOnIdle { state.value = state.value.copy(projectionReady = false, messages = emptyList()) }
        compose.onNodeWithTag("chat-skeleton", useUnmergedTree = true).assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { state.value = state.value.copy(projectionReady = true, messages = loaded) }
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("chat-skeleton", useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            if (motion) compose.mainClock.advanceTimeBy(48)
            val list = compose.onNodeWithTag("conversation-transcript")
            val entering = list.fetchSemanticsNode().boundsInWindow.top
            val scroll = requireNotNull(TranscriptScrollProbe.state)
            compose.mainClock.advanceTimeBy(300)
            val resting = list.fetchSemanticsNode().boundsInWindow.top
            if (motion) assertTrue("The loaded transcript is still entering at 48 ms", entering > resting + 1f)
            else assertEquals(resting, entering, 1f)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            assertSame(scroll, TranscriptScrollProbe.state)
            assertEquals("Draft while history loads", vm.composer.value.text)
        } finally { compose.mainClock.autoAdvance = true }
    }

    private fun drawerRowChange(motion: Boolean) = animations(if (motion) "1" else "0") {
        host(drawerOnly = true, draft = "Draft while the drawer is open")
        val ui = flow<AppState>("_ui")
        fun chat(id: String, order: Int) = json("id" to id, "session_id" to id, "profile" to "default", "title" to id,
            "source" to "android", "message_count" to 2, "last_active" to 1_790_000_000L + order)
        val first = chat("First", 3)
        val second = chat("Second", 1)
        val inserted = chat("Inserted", 2)
        compose.runOnIdle { ui.value = ui.value.copy(sessions = listOf(first, second)) }
        val row = compose.onNodeWithTag("history-row:Second")
        row.assertIsDisplayed()
        val start = row.fetchSemanticsNode().boundsInWindow.top
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { ui.value = ui.value.copy(sessions = listOf(first, inserted, second)) }
            compose.mainClock.advanceTimeByFrame()
            if (motion) compose.mainClock.advanceTimeBy(48)
            val middle = row.fetchSemanticsNode().boundsInWindow.top
            compose.mainClock.advanceTimeBy(400)
            val end = row.fetchSemanticsNode().boundsInWindow.top
            assertTrue("Inserting the chat moved the row below it", end > start + 1f)
            if (motion) assertTrue("The surviving row glides to its new place", middle > start && middle < end)
            else assertEquals("The new position is visible in one frame", end, middle, 1f)
            compose.runOnIdle { ui.value = ui.value.copy(sessions = listOf(first, second)) }
            compose.mainClock.advanceTimeByFrame()
            if (motion) compose.mainClock.advanceTimeBy(400)
            compose.onAllNodesWithTag("history-row:Inserted").assertCountEquals(0)
            compose.onAllNodesWithTag("history-row:Second").assertCountEquals(1)
            compose.onAllNodesWithTag("navigation-menu").assertCountEquals(1)
            assertEquals(start, row.fetchSemanticsNode().boundsInWindow.top, 1f)
            assertEquals("Draft while the drawer is open", vm.composer.value.text)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun motionOffSwapsTheCallStageAndComposerWithoutMoving() = animations("0") {
        host()
        compose.onNodeWithTag("conversation-transcript").assertExists()
        compose.onNodeWithTag("message-input").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", callId = "motion-call", conversationScope = target) }
            compose.mainClock.advanceTimeByFrame()
            // The joined scene kit snaps after composition, so Still swaps on the next frame with no intermediate state.
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("beacon-call-stage").assertExists()
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
            compose.onAllNodesWithTag("message-input").assertCountEquals(0)
            compose.runOnIdle { calls.value = CallState() }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("conversation-transcript").assertExists()
            compose.onNodeWithTag("message-input").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun theCallStageReplacesTheTranscriptAndReturnsToItsPlace() = animations("1") {
        host()
        val transcript = compose.onNodeWithTag("conversation-transcript")
        transcript.performTouchInput { swipeUp() }
        compose.waitForIdle()
        val before = requireNotNull(TranscriptScrollProbe.state) { "the transcript must be on screen" }
        val place = before.firstVisibleItemIndex to before.firstVisibleItemScrollOffset
        compose.runOnIdle { calls.value = CallState(active = true, state = "listening", callId = "motion-call", conversationScope = target) }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-call-stage").assertExists()
        compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
        compose.runOnIdle { calls.value = CallState() }
        compose.waitForIdle()
        compose.onNodeWithTag("conversation-transcript").assertExists()
        val after = requireNotNull(TranscriptScrollProbe.state) { "the transcript must be back" }
        assertSame("the transcript keeps its own list state across the call", before, after)
        assertEquals("the transcript keeps its scroll position across the call", place, after.firstVisibleItemIndex to after.firstVisibleItemScrollOffset)
    }

    @Test fun theComposerReturnsWithItsDraft() = animations("1") {
        host(draft = "Half-written note that must survive the call")
        compose.onNodeWithTag("message-input").assertTextContains("Half-written note that must survive the call")
        compose.runOnIdle { calls.value = CallState(active = true, state = "listening", callId = "motion-call", conversationScope = target) }
        compose.waitForIdle()
        compose.onAllNodesWithTag("message-input").assertCountEquals(0)
        compose.runOnIdle { calls.value = CallState() }
        compose.waitForIdle()
        compose.onNodeWithTag("message-input").assertTextContains("Half-written note that must survive the call")
    }

    @Test fun theCallStatusKeepsOneNodeAtRest() {
        var call by mutableStateOf(CallState(active = true, state = "listening", callId = "motion-status"))
        val actions = CallUiActions(mute = {}, camera = {}, flip = {}, allowBubble = {}, end = {}, route = {})
        compose.setContent {
            BeaconTheme(dark = true) {
                LiveCallSurface(call, actions, true, Modifier.fillMaxSize(), onConversation = {}) { }
            }
        }
        compose.onNodeWithTag("beacon-call-status").assertTextEquals("Listening")
        compose.runOnIdle { call = call.copy(state = "speaking") }
        compose.onNodeWithTag("beacon-call-status").assertTextEquals("Speaking")
        compose.onAllNodesWithTag("beacon-call-status").assertCountEquals(1)
        compose.runOnIdle { call = call.copy(state = "listening", muted = true) }
        compose.onNodeWithTag("beacon-call-status").assertTextEquals("You're muted")
        compose.onAllNodesWithTag("beacon-call-status").assertCountEquals(1)
    }

    @Test fun theCallFailurePanelAppearsAndLeaves() = animations("1") {
        host()
        compose.runOnIdle { calls.value = CallState(active = false, state = "ending", callId = "motion-failed", conversationScope = target, failureReason = "Synthetic call failure") }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-call-failure-panel").assertExists()
        compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
        compose.runOnIdle { calls.value = CallState() }
        compose.waitForIdle()
        compose.onNodeWithTag("conversation-transcript").assertExists()
        compose.onAllNodesWithTag("beacon-call-failure-panel").assertCountEquals(0)
    }

    @Test fun theOfflineBannerAppearsAndLeaves() = animations("1") {
        host(root = true, connected = true)
        compose.onAllNodesWithTag("beacon-offline-banner").assertCountEquals(0)
        compose.runOnIdle { flow<AppState>("_ui").value = flow<AppState>("_ui").value.copy(connected = false, loading = false) }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-offline-banner").assertExists()
        compose.runOnIdle { flow<AppState>("_ui").value = flow<AppState>("_ui").value.copy(connected = true) }
        compose.waitForIdle()
        compose.onAllNodesWithTag("beacon-offline-banner").assertCountEquals(0)
    }

    @Test fun theOutgoingCallKeepsItsStatusAndTimerWhileItLeaves() = animations("1") {
        host()
        val startedAt = System.currentTimeMillis() - 65_000
        compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = startedAt, callId = "motion-freeze", conversationScope = target) }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-call-status").assertTextEquals("Listening")
        compose.onNodeWithTag("beacon-call-timer").assertTextContains("01:0", substring = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState() }
            compose.mainClock.advanceTimeBy(50)
            compose.onAllNodesWithTag("beacon-call-status").assertCountEquals(0)
            compose.onNodeWithTag("beacon-call-status", useUnmergedTree = true).assertTextEquals("Listening")
            compose.onNodeWithTag("beacon-call-timer", useUnmergedTree = true).assertTextContains("01:0", substring = true)
            compose.mainClock.advanceTimeBy(250)
            compose.onNodeWithTag("conversation-transcript").assertExists()
            compose.onAllNodesWithTag("beacon-call-stage").assertCountEquals(0)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun theOutgoingFailureKeepsItsReason() = animations("1") {
        host()
        compose.runOnIdle { calls.value = CallState(active = false, state = "ending", callId = "motion-failed", conversationScope = target, failureReason = "Synthetic call failure") }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-call-failure-reason").assertTextEquals("Synthetic call failure")
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState() }
            compose.mainClock.advanceTimeBy(50)
            compose.onAllNodesWithTag("beacon-call-failure-reason").assertCountEquals(0)
            compose.onNodeWithTag("beacon-call-failure-reason", useUnmergedTree = true).assertTextEquals("Synthetic call failure")
            compose.mainClock.advanceTimeBy(250)
            compose.onAllNodesWithTag("beacon-call-failure-panel").assertCountEquals(0)
            compose.onNodeWithTag("conversation-transcript").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun aLandscapeKeyboardCannotTakeTheLastRowFromStopOrEnd() = animations("0") {
        // Unfolded, the chat stands beside the call, so nothing opens it: this is the folded phone held sideways.
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.screenWidthDp < 600)
        landscapeHeight = 360
        host(draft = "A long draft ".repeat(12))
        compose.runOnIdle { calls.value = CallState(active = true, state = "listening", callId = "landscape", conversationScope = target) }
        compose.onNodeWithTag("beacon-view-conversation").performClick()
        for (scale in listOf(1f, 2f)) for (keyboard in listOf(200, 240)) for (camera in listOf(false, true)) {
            compose.runOnIdle {
                landscapeScale = scale
                landscapeHeight = 360 - keyboard - 24
                calls.value = calls.value.copy(cameraSharing = camera, screenSharing = !camera)
            }
            val window = compose.onNodeWithTag("short-chat").getUnclippedBoundsInRoot()
            assertEquals(landscapeHeight.dp, window.bottom - window.top)
            for (tag in listOf("beacon-mute", "beacon-speaker", "beacon-hang-up", "beacon-camera", "beacon-share-screen", "beacon-conversation-toggle")) {
                val b = compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
                assertTrue("$tag is too small in $window at $scale, $b", b.right - b.left >= 48.dp && b.bottom - b.top >= 48.dp)
                assertTrue("$tag leaves $window at $scale, $b", b.left >= window.left && b.right <= window.right && b.top >= window.top && b.bottom <= window.bottom)
            }
            compose.onNodeWithContentDescription(if (camera) "Stop camera" else "Stop sharing").assertIsEnabled().assertHasClickAction()
            compose.onNodeWithTag("message-input").assertIsDisplayed()
        }
        compose.onNodeWithTag("beacon-conversation-toggle").performClick()
        compose.onNodeWithTag("beacon-live-call-surface").assertExists()
    }

    @Test fun viewChatKeepsOneRowOfControlsWithAndWithoutTheKeyboard() = animations("0") {
        host()
        compose.runOnIdle {
            calls.value = CallState(active = true, state = "listening", callId = "controls", conversationScope = target, screenSharing = true)
        }
        compose.onNodeWithTag("beacon-view-conversation").performClick()
        fun checkDock() {
            compose.onNodeWithTag("beacon-call-share-group").assertDoesNotExist()
            val centers = listOf("beacon-mute", "beacon-hang-up", "beacon-camera", "beacon-share-screen").map { tag ->
                compose.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot().let { (it.top + it.bottom) / 2 }
            }
            assertTrue("one row of controls: $centers", centers.max() - centers.min() <= 1.dp)
            compose.onNodeWithContentDescription("Stop sharing").assertIsEnabled()
        }
        checkDock()
        compose.onNodeWithTag("beacon-conversation-toggle").assertIsDisplayed()
        val prior = shell("settings get secure show_ime_with_hard_keyboard")
        try {
            shell("settings put secure show_ime_with_hard_keyboard 1")
            compose.onNodeWithTag("message-input").performClick()
            val window = compose.activity.window
            compose.runOnIdle { WindowCompat.getInsetsController(window, window.decorView).show(WindowInsetsCompat.Type.ime()) }
            compose.waitUntil(10_000) { ViewCompat.getRootWindowInsets(window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
            checkDock()
            compose.onNodeWithTag("beacon-conversation-toggle").assertDoesNotExist()
            val returns = SemanticsMatcher("Return to call") { node ->
                node.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.OnClick)?.label == "Return to call"
            }
            compose.onAllNodes(returns).assertCountEquals(1)
            compose.onNodeWithTag("chat-header-title").assertTextContains("On a call").performClick()
            compose.onNodeWithTag("beacon-view-conversation").assertIsDisplayed()
        } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete secure show_ime_with_hard_keyboard" else "settings put secure show_ime_with_hard_keyboard $prior")
        }
    }

    @Test fun theLiveRecordFollowsTheEndHonorsACloseAndFoldsOnHangUp() = animations("1") {
        host(empty = true)
        val chat = flow<ChatState>("_chat")
        val first = CallTranscript("live:user:1", "user", "Synthetic question", turnId = "1")
        compose.runOnIdle {
            calls.value = CallState(active = true, state = "listening", callId = "live", conversationScope = target)
            chat.value = chat.value.copy(callMessages = listOf(first))
        }
        compose.onNodeWithTag("beacon-view-conversation").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithText(first.text).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(first.text).assertIsDisplayed()
        compose.onNodeWithTag("call-row-toggle:live").performClick()
        compose.runOnIdle {
            chat.value = chat.value.copy(callMessages = listOf(first, CallTranscript("live:assistant:1", "assistant", "Synthetic answer", turnId = "1")))
        }
        compose.onNodeWithText("Synthetic answer").assertDoesNotExist()
        compose.onNodeWithTag("call-row-toggle:live").performClick()
        compose.onNodeWithText("Synthetic answer").assertIsDisplayed()
        compose.runOnIdle {
            chat.value = chat.value.copy(callMessages = chat.value.callMessages + (2..30).map {
                CallTranscript("live:assistant:$it", "assistant", "Another line $it", turnId = it.toString())
            })
        }
        compose.onNodeWithText("Another line 30").assertIsDisplayed()
        val list = requireNotNull(TranscriptScrollProbe.state)
        assertFalse(list.canScrollForward)
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown(durationMillis = 1_000) }
        compose.waitForIdle()
        assertTrue(list.canScrollForward)
        val place = list.firstVisibleItemScrollOffset
        compose.runOnIdle {
            chat.value = chat.value.copy(callMessages = chat.value.callMessages + CallTranscript("live:assistant:31", "assistant", "Last line", turnId = "31"))
        }
        compose.waitForIdle()
        assertEquals(place, list.firstVisibleItemScrollOffset)
        compose.runOnIdle {
            val lines = chat.value.callMessages
            calls.value = CallState()
            chat.value = chat.value.copy(callMessages = lines)
        }
        compose.onNodeWithTag("call-row-toggle:live").assertIsDisplayed()
        compose.onNodeWithText("Last line").assertDoesNotExist()
    }

    @Test fun newCaptionsStayInViewAboveALaterPostUntilTheOwnerScrolls() = animations("0") {
        val fixture = NativeExperienceFixture()
        try {
            host(empty = true, fixture = fixture)
            val chat = flow<ChatState>("_chat")
            val time = System.currentTimeMillis()
            val words = (1..30).map { CallTranscript("post:assistant:$it", "assistant", "Spoken line $it", final = false, turnId = it.toString(), at = time + it) }
            fun project(lines: List<CallTranscript>) {
                compose.runOnIdle { calls.value = calls.value.copy(transcripts = lines) }
                compose.waitUntil(5_000) { vm.chat.value.callMessages == lines }
            }
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", callId = "post", conversationScope = target) }
            compose.onNodeWithTag("beacon-view-conversation").performClick()
            project(words)
            assertTrue(vm.chat.value.messages.isEmpty())
            compose.onNodeWithText("Spoken line 30").assertIsDisplayed()
            val list = requireNotNull(TranscriptScrollProbe.state)
            assertEquals(0, list.firstVisibleItemIndex)
            assertEquals("call:post", list.layoutInfo.visibleItemsInfo.first().key)
            assertFalse(list.canScrollForward)

            compose.runOnIdle {
                chat.value = chat.value.copy(messages = listOf(Message("later", "assistant", "Scheduled post ".repeat(100), sessionId = target.session, recordedAt = time + 50)))
            }
            val partial = CallTranscript("post:assistant:31", "assistant", "Newest words", final = false, turnId = "31", at = time + 60)
            project(words + partial)
            compose.onNodeWithText(partial.text).assertIsDisplayed()
            val transcript = compose.onNodeWithTag("conversation-transcript")
            transcript.performTouchInput { swipeDown(durationMillis = 1_000) }
            compose.waitForIdle()
            compose.onNodeWithText(partial.text).assertIsNotDisplayed()
            val latest = compose.onNodeWithTag("scroll-to-latest")
            latest.assertIsDisplayed().performClick()
            compose.onNodeWithText(partial.text).assertIsDisplayed()
            assertTrue("the post is still below the call", list.canScrollForward)

            // Reading the later post to its end must not hand control back to the call.
            var swipes = 0
            while (list.canScrollForward && swipes++ < 15) {
                transcript.performTouchInput { swipeUp() }
                compose.waitForIdle()
            }
            assertFalse(list.canScrollForward)
            latest.assertIsDisplayed().performClick()
            compose.onNodeWithText(partial.text).assertIsDisplayed()

            val latestPlace = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
            transcript.performTouchInput { swipeDown(durationMillis = 1_000) }
            compose.waitUntil(5_000) {
                val saved = vm.chat.value
                val position = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
                position != latestPlace && !list.isScrollInProgress && saved.anchorId.isNotBlank() &&
                    position == (saved.anchor to saved.anchorOffset)
            }
            val place = list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset
            project(words + partial.copy(text = "Newer words ".repeat(30)))
            compose.waitForIdle()
            assertEquals(place, list.firstVisibleItemIndex to list.firstVisibleItemScrollOffset)
        } finally {
            fixture.client.closeNative()
        }
    }

    @Test fun hangingUpFromViewChatNeverSwapsBackToTheCallSurface() = animations("1") {
        host()
        compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-view", conversationScope = target) }
        compose.waitForIdle()
        Thread.sleep(300)
        compose.onNodeWithTag("beacon-view-conversation").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-conversation-toggle").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState() }
            compose.mainClock.advanceTimeBy(50)
            compose.onAllNodesWithTag("beacon-view-conversation").assertCountEquals(0)
            compose.onAllNodesWithTag("beacon-conversation-toggle").assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            compose.mainClock.advanceTimeBy(250)
            compose.onNodeWithTag("conversation-transcript").assertExists()
            compose.onAllNodesWithTag("beacon-call-stage").assertCountEquals(0)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun aWideCallKeepsOneTranscriptAndItsPlace() = animations("1") {
        host(wide = true)
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp() }
        compose.waitForIdle()
        // An item boundary keeps the pixel offset meaningful while the transcript changes width for the side pane.
        compose.onNodeWithTag("conversation-transcript").performScrollToIndex(15)
        compose.waitForIdle()
        val before = requireNotNull(TranscriptScrollProbe.state) { "the transcript must be on screen" }
        val place = before.firstVisibleItemIndex to before.firstVisibleItemScrollOffset
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-wide", conversationScope = target) }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            compose.onNodeWithTag("beacon-call-stage").assertExists()
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            assertSame("the wide call reuses the one transcript state", before, TranscriptScrollProbe.state)
            compose.mainClock.advanceTimeBy(250)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            Thread.sleep(300)
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { calls.value = CallState() }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            compose.mainClock.advanceTimeBy(250)
            compose.onAllNodesWithTag("beacon-call-stage").assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        val after = requireNotNull(TranscriptScrollProbe.state) { "the transcript must be back" }
        assertSame("the transcript keeps its list state across a wide call", before, after)
        assertEquals("the transcript keeps its scroll position across a wide call", place, after.firstVisibleItemIndex to after.firstVisibleItemScrollOffset)

        // A tap on the hand-off mark brings the chat beside the call to this call's place, from further down.
        compose.runOnIdle {
            calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-wide-tap", conversationScope = target,
                handoffs = listOf(CallHandoff("motion-job", "hermes_work", "started", at = System.currentTimeMillis())))
            val chat = flow<ChatState>("_chat")
            chat.value = chat.value.copy(callMessages = listOf(CallTranscript("motion-wide-tap:user:1", "user", "Synthetic words of this call", at = chat.value.messages[5].recordedAt - 1)))
        }
        compose.waitForIdle()
        fun toTheEnd() {
            var swipes = 0
            while (after.canScrollForward && swipes++ < 20) { compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp() }; compose.waitForIdle() }
            assertFalse("the chat stands at its end", after.canScrollForward)
        }
        // He reads a little above the end, by his own hand: the chat no longer follows the call and keeps that place.
        toTheEnd()
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown(durationMillis = 2_000) }
        compose.waitForIdle()
        Thread.sleep(500)
        compose.waitForIdle()
        assertTrue("newer rows stand below", after.canScrollForward)
        val away = after.firstVisibleItemIndex
        assertTrue("the chat stands further down before the tap: $away", away > 10)
        compose.onAllNodesWithTag("call-transcript-row:motion-wide-tap").assertCountEquals(0)
        compose.onNodeWithTag("beacon-handoff-badge").performClick()
        val end = System.currentTimeMillis() + 5_000
        while (after.firstVisibleItemIndex == away && System.currentTimeMillis() < end) { Thread.sleep(50); compose.waitForIdle() }
        compose.waitForIdle()
        Thread.sleep(500)
        compose.waitForIdle()
        assertEquals("the tap leaves the chat away from this call's place", 5, after.firstVisibleItemIndex)
        compose.onNodeWithTag("call-transcript-row:motion-wide-tap").assertIsDisplayed()
        // Newer rows stand under the call, so its words are not at the chat's end: the same tap goes back to them from there.
        // His touch stops the jump on its way: the call's next words do not pull him on to its row.
        toTheEnd()
        val from = after.firstVisibleItemIndex
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("beacon-handoff-badge").performClick()
            var frames = 0
            while (after.firstVisibleItemIndex >= from && frames++ < 120) { compose.mainClock.advanceTimeByFrame(); Thread.sleep(5) }
            compose.onNodeWithTag("conversation-transcript").performTouchInput { down(center); up() }
        } finally { compose.mainClock.autoAdvance = true }
        compose.waitForIdle()
        val stopped = after.firstVisibleItemIndex
        assertTrue("his touch stops the jump on its way: from $from to $stopped", stopped in 6 until from)
        compose.runOnIdle {
            val chat = flow<ChatState>("_chat")
            chat.value = chat.value.copy(callMessages = chat.value.callMessages + CallTranscript("motion-wide-tap:assistant:2", "assistant", "Synthetic next words of this call", at = chat.value.messages[5].recordedAt - 1))
        }
        Thread.sleep(1_000)
        compose.waitForIdle()
        assertEquals("the call's next words pull him on after he stopped the jump", stopped, after.firstVisibleItemIndex)
    }

    @Test fun aWideCallEndingInsideTheSettleKeepsOneTranscript() = animations("1") {
        host(wide = true)
        compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp() }
        compose.waitForIdle()
        compose.onNodeWithTag("conversation-transcript").performScrollToIndex(15)
        compose.waitForIdle()
        val before = requireNotNull(TranscriptScrollProbe.state) { "the transcript must be on screen" }
        val place = before.firstVisibleItemIndex to before.firstVisibleItemScrollOffset
        compose.mainClock.autoAdvance = false
        try {
            // Hang up inside the 220 ms settle of the wide entry: the transition pair, not a delayed previous stage, decides.
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-wide-fast", conversationScope = target) }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            compose.runOnIdle { calls.value = CallState() }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            compose.mainClock.advanceTimeBy(300)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            compose.onAllNodesWithTag("beacon-call-stage").assertCountEquals(0)
            assertSame("the wide fast call reuses the one transcript state", before, TranscriptScrollProbe.state)
            val after = requireNotNull(TranscriptScrollProbe.state) { "the transcript must be back" }
            // The item anchor survives; the pixel offset can shift when the transcript's width changes for the side pane.
            assertEquals("the wide fast call keeps its first visible item", place.first, after.firstVisibleItemIndex)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun aViewChatTapDuringAPhoneEntryKeepsOneTranscript() = animations("1") {
        host(scene = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-entry", conversationScope = target) }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            compose.onNodeWithTag("beacon-view-conversation").assertExists()
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            compose.onNodeWithTag("beacon-view-conversation").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            // Still inside the call entry: the outgoing chat remains the one transcript while the tap waits for the move to end.
            compose.mainClock.advanceTimeBy(100)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            var waited = 0
            while (compose.onAllNodesWithTag("beacon-conversation-toggle").fetchSemanticsNodes().isEmpty() && waited < 1_200) {
                Thread.sleep(50)
                compose.mainClock.advanceTimeBy(50)
                waited += 50
            }
            assertTrue("View chat did not take the deferred tap after the entry move (waited $waited ms)", waited < 1_200)
            compose.onNodeWithTag("beacon-conversation-toggle").assertExists()
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(1)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun fullCallEntryCarriesTheEmptyChatDustAndCallHeroThroughOneScene() = animations("1") {
        host(empty = true, scene = true)
        compose.onNodeWithTag("chat-sphere-empty").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-presence", conversationScope = target) }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            compose.onNodeWithTag("beacon-call-hero").assertExists()
            compose.onAllNodesWithTag("chat-sphere-empty").assertCountEquals(0)
            compose.onNodeWithTag("chat-sphere-empty", useUnmergedTree = true).assertExists()
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            compose.mainClock.advanceTimeBy(350)
            compose.onAllNodesWithTag("chat-sphere-empty", useUnmergedTree = true).assertCountEquals(0)
            compose.onNodeWithTag("beacon-call-hero").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun stillCallEntryDropsTheOutgoingDustSphereWithoutMoving() = animations("0") {
        host(empty = true, scene = true)
        compose.onNodeWithTag("chat-sphere-empty").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-presence-still", conversationScope = target) }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("beacon-call-stage").assertExists()
            compose.onNodeWithTag("beacon-call-hero").assertExists()
            compose.onAllNodesWithTag("chat-sphere-empty", useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(0)
            compose.runOnIdle { calls.value = CallState() }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("chat-sphere-empty").assertExists()
            compose.onAllNodesWithTag("beacon-call-stage", useUnmergedTree = true).assertCountEquals(0)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun wideEmptyChatCallKeepsBothPanesAndTheOneTranscript() = wideEmptyChatCallKeepsItsWords(project = false)

    @Test fun wideEmptyChatCallKeepsBothPanesWithAProjectRow() = wideEmptyChatCallKeepsItsWords(project = true)

    /** The empty chat's words stand where they were from the call's first frame to after it: both rows stay beside the call, off. */
    private fun wideEmptyChatCallKeepsItsWords(project: Boolean) = animations("1") {
        val theme = InstrumentationRegistry.getArguments().getString("ball_theme")
        if (theme != null) look = "glass" to (theme == "dark")
        host(wide = true, empty = true, scene = true, destination = project)
        compose.runOnIdle {
            val ui = flow<AppState>("_ui")
            ui.value = ui.value.copy(sessions = listOf(json("session_id" to "other", "title" to "Reading list", "message_count" to 1)))
        }
        fun places(): List<Float> {
            val transcript = hasTestTag("conversation-transcript")
            val top = compose.onNode(transcript).fetchSemanticsNode().boundsInRoot.top
            return listOf(hasText("Beacon"), hasTestTag("chat-starters")).map {
                compose.onNode(it and hasAnyAncestor(transcript), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top - top
            }
        }
        fun shot(stage: String) {
            if (theme == null) return
            val png = java.io.ByteArrayOutputStream()
            compose.onNodeWithTag("motion-wide-chat").captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, png)
            android.util.Base64.encodeToString(png.toByteArray(), android.util.Base64.NO_WRAP).chunked(3000).forEach { part ->
                InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply { putString("ball_$stage", part) })
            }
        }
        val original = places()
        compose.onNodeWithTag("helper-orbit", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("chat-sphere-empty").assertExists()
        val before = requireNotNull(TranscriptScrollProbe.state) { "the empty chat still owns one transcript list" }
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-wide-empty", conversationScope = target) }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            compose.onNodeWithTag("beacon-call-stage").assertExists()
            compose.onNodeWithTag("beacon-call-hero").assertExists()
            compose.onAllNodesWithTag("beacon-view-conversation").assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            assertSame("the wide call keeps the one transcript list", before, TranscriptScrollProbe.state)
            compose.mainClock.advanceTimeBy(350)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodesWithTag("chat-sphere-empty", useUnmergedTree = true).assertCountEquals(0)
            compose.onAllNodesWithTag("beacon-call-hero", useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodesWithTag("helper-orbit", useUnmergedTree = true).assertCountEquals(1)
            assertEquals(original, places())
            // Both rows stand beside the call and are off: a press changes nothing, so nothing of it opens when the call ends.
            compose.onNodeWithTag("private-chat-toggle").assertIsNotEnabled()
            compose.onNodeWithTag("private-chat-toggle").performClick()
            compose.runOnIdle { assertTrue("the off switch leaves this chat as it is", vm.chat.value.sessionId == target.session && !vm.chat.value.privateChat) }
            if (project) {
                compose.onNodeWithTag("composer-destination-open").assertIsNotEnabled()
                compose.onNodeWithTag("composer-destination-open").performClick()
            }
            shot("during")
            compose.runOnIdle { calls.value = CallState() }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(350)
            compose.onNodeWithTag("chat-sphere-empty").assertExists()
            compose.onAllNodesWithTag("beacon-call-stage", useUnmergedTree = true).assertCountEquals(0)
            assertSame("the chat returns on the same transcript list", before, TranscriptScrollProbe.state)
            assertEquals(original, places())
            compose.onNodeWithTag("helper-orbit", useUnmergedTree = true).assertExists()
            shot("after")
        } finally {
            compose.mainClock.autoAdvance = true
        }
        // Hung up, both rows work again: the press that did nothing during the call opened nothing here either.
        compose.onNodeWithTag("private-chat-toggle").assertIsEnabled()
        if (project) {
            compose.onAllNodesWithTag("composer-destination-panel").assertCountEquals(0)
            compose.onNodeWithTag("composer-destination-open").assertIsEnabled()
            compose.onNodeWithTag("composer-destination-open").performClick()
            compose.onNodeWithTag("composer-destination-panel").assertExists()
        }
    }

    @Test fun viewChatBackReturnsToTheCallAndBackInTheCallFallsThrough() = animations("1") {
        var underCalls by androidx.compose.runtime.mutableIntStateOf(0)
        val under = object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { underCalls++ }
        }
        InstrumentationRegistry.getInstrumentation().runOnMainSync { compose.activity.onBackPressedDispatcher.addCallback(compose.activity, under) }
        try {
            host(scene = true)
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-back", conversationScope = target) }
            compose.onNodeWithTag("beacon-view-conversation").assertExists()
            Thread.sleep(400)
            compose.waitForIdle()
            compose.onNodeWithTag("beacon-view-conversation").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("beacon-conversation-toggle").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("beacon-conversation-toggle").fetchSemanticsNodes().isEmpty() }
            compose.waitForIdle()
            compose.onNodeWithTag("beacon-call-stage").assertExists()
            compose.onNodeWithTag("beacon-view-conversation").assertExists()
            assertEquals("Back in View chat stays on the scene kit", 0, underCalls)
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitForIdle()
            assertEquals("Back in the active call falls through to the caller", 1, underCalls)
            compose.onNodeWithTag("beacon-call-stage").assertExists()
        } finally {
            InstrumentationRegistry.getInstrumentation().runOnMainSync { under.remove() }
        }
    }

    @Test fun callHistorySheetPaintsCachedRowsUnderTheSceneTitle() {
        hostCallHistory()
        compose.onNodeWithText("Call history").assertExists()
        compose.onNodeWithTag("call-history-row:cached-1").assertExists()
        compose.onNodeWithTag("call-history-row:cached-2").assertExists()
    }

    @Test fun topRightDestinationTakesTheTapDuringTheSceneMove() = animations("1") {
        var state by mutableStateOf("source")
        var taps by androidx.compose.runtime.mutableIntStateOf(0)
        compose.mainClock.autoAdvance = false
        try {
            compose.setContent {
                BeaconTheme(dark = true) {
                    BeaconScene(Modifier.fillMaxSize()) {
                        BeaconSceneSwitch(state, Modifier.fillMaxSize()) { current ->
                            Box(Modifier.fillMaxSize()) {
                                if (current == "source") LazyColumn(Modifier.fillMaxSize()) {
                                    items(30) { index -> androidx.compose.material3.Text("Source row $index") }
                                } else androidx.compose.material3.Button(
                                    { taps++ },
                                    Modifier.align(androidx.compose.ui.Alignment.TopEnd).testTag("top-right-destination"),
                                ) { androidx.compose.material3.Text("Destination") }
                            }
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { state = "destination" }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(48)
            compose.onNodeWithTag("top-right-destination").performClick()
            compose.mainClock.advanceTimeByFrame()
            assertEquals("the top-right destination took the tap during the move", 1, taps)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun aLaterFailedCallAfterViewChatHangUpStillAnimates() = animations("1") {
        host()
        compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-first", conversationScope = target) }
        compose.waitForIdle()
        Thread.sleep(300)
        compose.onNodeWithTag("beacon-view-conversation").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-conversation-toggle").assertExists()
        compose.runOnIdle { calls.value = CallState() }
        compose.waitForIdle()
        Thread.sleep(350)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState(active = false, state = "ending", callId = "motion-later-failed", conversationScope = target, failureReason = "Synthetic call failure") }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            compose.onNodeWithTag("beacon-call-failure-panel").assertExists()
            // The destination failure panel owns the semantics while the outgoing chat stays composed underneath.
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            compose.mainClock.advanceTimeBy(300)
            compose.onNodeWithTag("beacon-call-failure-panel").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun aWideFailedCallStillAnimatesThePanel() = animations("1") {
        host(wide = true)
        compose.runOnIdle { calls.value = CallState(active = true, state = "listening", startedAt = System.currentTimeMillis(), callId = "motion-wide-fail", conversationScope = target) }
        compose.waitForIdle()
        Thread.sleep(350)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { calls.value = CallState(active = false, state = "ending", callId = "motion-wide-fail", conversationScope = target, failureReason = "Synthetic call failure") }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(50)
            // The destination failure panel owns the semantics while the wide call and its transcript stay composed underneath.
            compose.onAllNodesWithTag("beacon-call-stage").assertCountEquals(0)
            compose.onNodeWithTag("beacon-call-stage", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("beacon-call-failure-panel").assertExists()
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
            compose.onAllNodesWithTag("conversation-transcript", useUnmergedTree = true).assertCountEquals(1)
            compose.mainClock.advanceTimeBy(300)
            compose.onAllNodesWithTag("beacon-call-stage").assertCountEquals(0)
            compose.onNodeWithTag("beacon-call-failure-panel").assertExists()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** Row 503: the page he leaves is gone at once, so the one he goes to is visible from its first frame. */
    @Test fun aPageChangeNeverShowsAnEmptyScreen() = animations("1") {
        fun contrast(): Int {
            val pixels = compose.onNodeWithTag("beacon-tab-body", useUnmergedTree = true).captureToImage().asAndroidBitmap()
            var low = 255; var high = 0
            for (y in 0 until pixels.height step 2) for (x in 0 until pixels.width step 2) { val g = android.graphics.Color.green(pixels.getPixel(x, y)); low = minOf(low, g); high = maxOf(high, g) }
            return high - low
        }
        host(root = true)
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { vm.tab("Tasks") }
            val frames = List(8) { compose.mainClock.advanceTimeByFrame(); contrast() }
            compose.mainClock.advanceTimeBy(300)
            val rest = contrast()
            assertTrue("every frame shows the page: $frames, at rest $rest", frames.all { it > rest / 3 })
        } finally { compose.mainClock.autoAdvance = true }
    }

    /** Offline without a saved copy these pages are their header over one line and Reconnect; the line's picture lay on the menu button. */
    @Test fun anOfflinePageKeepsItsPictureBelowTheMenuButton() = animations("1") {
        host(root = true)
        for ((tab, title) in listOf("Tasks" to "Schedules", "Kanban" to "Kanban", "Projects" to "Projects")) {
            compose.runOnIdle { vm.tab(tab) }
            compose.waitForIdle()
            compose.onNode(hasText(title) and SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.Heading)).assertExists()
            val menu = compose.onNodeWithTag("navigation-toggle").getBoundsInRoot()
            // The picture has no name of its own: 32 dp high, 12 dp above the line.
            val picture = compose.onNodeWithText("Reconnect to Hermes").getBoundsInRoot().top - 44.dp
            assertTrue("$title: the menu button ends at ${menu.bottom}, the picture starts at $picture", picture >= menu.bottom)
        }
    }

    /** Row 503, for the eye: the first frame of a page change, a later one and the page at rest, in glass (default), wallpaper and a solid skin. Only with row503_shot. */
    @Test(timeout = 300_000) fun capturePageChangesForReview() = animations("1") {
        org.junit.Assume.assumeTrue("pictures are taken only when asked for", InstrumentationRegistry.getArguments().getString("row503_shot") == "1")
        val shots = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "row503-shots").apply { deleteRecursively(); mkdirs() }
        fun shot(name: String) = java.io.File(shots, "$name.png").outputStream().use {
            assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        host(root = true)
        compose.mainClock.autoAdvance = false
        try {
            for (skin in listOf("default", "wallpaper", "graphite")) for (dark in listOf(true, false)) {
                compose.runOnIdle { look = skin to dark }
                compose.mainClock.advanceTimeBy(500)
                for ((page, tab) in listOf("tasks" to "Tasks", "files" to "Spaces", "settings" to "More", "chat" to "Chat")) {
                    val name = "$skin-${if (dark) "dark" else "light"}-$page"
                    compose.runOnIdle { vm.tab(tab) }
                    compose.mainClock.advanceTimeByFrame()
                    shot("$name-1-first")
                    compose.mainClock.advanceTimeBy(64)
                    shot("$name-2-later")
                    compose.mainClock.advanceTimeBy(500)
                    shot("$name-3-rest")
                }
            }
        } finally { compose.mainClock.autoAdvance = true }
        assertEquals(72, shots.list()?.size)
    }

    @Test fun theRootTabBodyIsOneAtRestAndSwapsOnce() = animations("1") {
        host(root = true)
        compose.onAllNodesWithTag("beacon-tab-body", useUnmergedTree = true).assertCountEquals(1)
        compose.onNodeWithTag("conversation-transcript").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { vm.tab("Tasks") }
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("beacon-tab-body", useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodesWithText("Reconnect to Hermes").assertCountEquals(1)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
            compose.mainClock.advanceTimeBy(200)
            compose.onAllNodesWithTag("beacon-tab-body", useUnmergedTree = true).assertCountEquals(1)
            compose.onAllNodesWithTag("conversation-transcript").assertCountEquals(0)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }
}
