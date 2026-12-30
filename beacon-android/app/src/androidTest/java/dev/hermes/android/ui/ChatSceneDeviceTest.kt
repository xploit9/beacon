package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipe
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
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
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.CardMoveProbe
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.preferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Row 475 phase 2: chat area scene moves over synthetic fixtures (History to chat, search, model picker, sheets). */
class ChatSceneDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    /** A window of another size than the phone's own, drawn smaller where it does not fit. */
    private val window = mutableStateOf<DpSize?>(null)
    private val sideways = DpSize(784.dp, 724.dp)
    private val upright = DpSize(724.dp, 784.dp)
    private val narrow = DpSize(360.dp, 780.dp)
    /** Dark, or light for a film (`--arg film=light`). */
    private val dark = mutableStateOf(InstrumentationRegistry.getArguments().getString("film") != "light")

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.set(vm, value)

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)

    /** Row 475: the frames this phone drew for one transition, as `dumpsys gfxinfo` counts them (emulator numbers only). */
    private fun publish(tag: String, value: String) = InstrumentationRegistry.getInstrumentation()
        .sendStatus(2, android.os.Bundle().apply { putString(tag, value) })

    private fun motionFrames(): String {
        val summary = shell("dumpsys gfxinfo dev.hermes.android.debug")
        fun value(pattern: String) = Regex(pattern).find(summary)?.groupValues?.getOrNull(1)
        // The column order differs between Android versions, so it is read from the dump's own header.
        val lines = shell("dumpsys gfxinfo dev.hermes.android.debug framestats").lineSequence().toList()
        val header = lines.firstOrNull { it.startsWith("Flags,") }.orEmpty().split(',').map { it.trim() }
        val intendedAt = header.indexOf("IntendedVsync")
        val completedAt = header.indexOf("FrameCompleted")
        val durations = lines.mapNotNull { line ->
            val columns = line.trim().split(',')
            val intended = columns.getOrNull(intendedAt)?.toLongOrNull() ?: return@mapNotNull null
            val completed = columns.getOrNull(completedAt)?.toLongOrNull() ?: return@mapNotNull null
            (completed - intended) / 1_000_000.0
        }.filter { it >= 0.0 }.toList() // a frame still in flight carries no completion time
        val longest = durations.maxOrNull() ?: 0.0
        val janky = value("""Janky frames: (\d+)""") ?: "null"
        val jankyPct = value("""Janky frames: \d+ \(([\d.]+)%\)""") ?: "null"
        val total = value("""Total frames rendered: (\d+)""") ?: "null"
        val p99 = value("""99th percentile: (\d+)ms""") ?: "null"
        return """{"frames":${durations.size},"longest_ms":$longest,"janky":$janky,"janky_pct":$jankyPct,"total":$total,"p99":$p99}"""
    }

    private fun withFixture(showSessions: Boolean, language: String = "en", block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        val store = ViewModelStore()
        val fixture = NativeExperienceFixture()
        val scope = fixture.scope.session("chat-a")
        var constructed: BeaconViewModel? = null
        try {
            runBlocking { app.auth.persist(fixture.client.auth) }
            compose.runOnUiThread {
                constructed = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            val vm = constructed!!
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true,
                    loading = false, restoringSession = false, setupComplete = true, initialChatReady = true, tab = "Chat",
                    showSessions = showSessions, bootstrap = dev.hermes.android.core.json("voice" to dev.hermes.android.core.json("available" to false)),
                    sessions = fixture.sessions.keys.sorted().map(fixture::snapshot),
                )
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") }, projectionReady = true)
            }
            compose.setContent {
                NativeLocalization(language) {
                    BeaconTheme(dark = dark.value) {
                        NativeWindowLayout(compose.activity) {
                            val size = window.value
                            val screen = compose.activity.resources.displayMetrics
                            val density = LocalDensity.current.let { own -> if (size == null) own else Density(minOf(own.density, screen.widthPixels / size.width.value, screen.heightPixels / size.height.value), own.fontScale) }
                            CompositionLocalProvider(LocalDensity provides density, LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                                CompositionLocalProvider(LocalWindowInfo provides if (size == null) LocalWindowInfo.current else testWindowInfo(size.width.value, size.height.value)) {
                                    Box(if (size == null) Modifier.fillMaxSize() else Modifier.requiredSize(size)) { BeaconRoot(vm) }
                                }
                            }
                        }
                    }
                }
            }
            compose.waitForIdle()
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking {
                app.preferences.updateData { prior }
                app.auth.remove(fixture.scope.origin)
            }
        }
    }

    @Test fun historyRowOpensItsChatThroughTheScene() = withFixture(showSessions = true) { vm, _ ->
        await { compose.onAllNodesWithTag("history-row:chat-b").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-row:chat-b").performScrollTo().performClick()
        await { vm.chat.value.sessionId == "chat-b" }
        compose.waitForIdle()
        await { compose.onAllNodesWithTag("chat-header-title").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("chat-header-title").assertTextContains("Reading list")
    }

    @Test fun backFromTheChosenChatReturnsOwnershipToItsHistoryRow() = withFixture(showSessions = true) { vm, _ ->
        await { compose.onAllNodesWithTag("history-row:chat-b").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-row:chat-b").performScrollTo().performClick()
        await { vm.chat.value.sessionId == "chat-b" && !vm.ui.value.showSessions }
        compose.waitForIdle()
        await { compose.onAllNodesWithTag("chat-header-title").fetchSemanticsNodes().isNotEmpty() }

        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        await { vm.ui.value.showSessions && compose.onAllNodesWithTag("history-row:chat-b").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("history-row:chat-b").assertIsDisplayed()
    }

    @Test fun historySearchAndChatFindMoveThroughTheScene() = withFixture(showSessions = true) { vm, _ ->
        await { compose.onAllNodesWithTag("history-search-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search-toggle").performClick()
        await { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-search").performClick()
        compose.onNodeWithTag("history-search").performTextInput("Reading")
        await { compose.onAllNodesWithTag("history-row:chat-b").fetchSemanticsNodes().isNotEmpty() &&
            compose.onAllNodesWithTag("history-row:chat-a").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        await { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("history-row:chat-b").performScrollTo().performClick()
        await { vm.chat.value.sessionId == "chat-b" }
        compose.waitForIdle()
        await { compose.onAllNodesWithTag("chat-header-title").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Search in chat").performClick()
        await { compose.onAllNodesWithTag("find-in-conversation").fetchSemanticsNodes().isNotEmpty() &&
            compose.onAllNodesWithTag("find-navigator").fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() &&
            compose.onAllNodesWithTag("find-navigator").fetchSemanticsNodes().isEmpty() }
    }

    /** Row 475: the search field grows out of its icon, at the end of the row above it; in Arabic that is the left side. */
    @Test fun historySearchGrowsFromItsIcon() = searchGrowsFromItsIcon("en")

    @Test fun historySearchGrowsFromItsIconInArabic() = searchGrowsFromItsIcon("ar")

    private fun searchGrowsFromItsIcon(language: String) = animations("1") {
        withFixture(showSessions = true, language = language) { _, _ ->
            await { compose.onAllNodesWithTag("history-search-toggle").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            try {
                compose.onNodeWithTag("history-search-toggle").performClick()
                val frames = (1..40).mapNotNull {
                    compose.mainClock.advanceTimeByFrame()
                    val field = compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().firstOrNull()?.boundsInRoot ?: return@mapNotNull null
                    val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                    // What the field draws (outline, arrow, words) in its left and its right quarter.
                    fun lit(from: Float, to: Float) = (field.top.toInt() until field.bottom.toInt().coerceAtMost(bitmap.height) step 2).sumOf { y ->
                        ((field.left + field.width * from).toInt() until (field.left + field.width * to).toInt().coerceAtMost(bitmap.width) step 2).count { x ->
                            val pixel = bitmap.getPixel(x, y)
                            maxOf(pixel shr 16 and 0xFF, pixel shr 8 and 0xFF, pixel and 0xFF) > 110
                        }
                    }
                    lit(0f, .25f) to lit(.75f, 1f)
                }
                val (left, right) = frames.last()
                assertTrue("the open field shows on both sides: $frames", left > 0 && right > 0)
                val leftFirst = frames.count { it.first * 2 > left && it.second * 4 < right }
                val rightFirst = frames.count { it.second * 2 > right && it.first * 4 < left }
                assertTrue("it comes from the icon's side: $frames", if (language == "ar") leftFirst > 0 && rightFirst == 0 else rightFirst > 0 && leftFirst == 0)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /** Row 475's History search morph, measured in the process that draws: six open/close pairs after a reset. */
    @Test(timeout = 180_000) fun historySearchMorphFrames() = withFixture(showSessions = true) { _, _ ->
        await { compose.onAllNodesWithTag("history-search-toggle").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        Thread.sleep(800)
        shell("dumpsys gfxinfo dev.hermes.android.debug reset")
        repeat(6) {
            compose.onNodeWithTag("history-search-toggle").performClick()
            await { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            await { compose.onAllNodesWithTag("history-search").fetchSemanticsNodes().isEmpty() }
            compose.waitForIdle()
        }
        publish("scene_motion_search", motionFrames())
    }

    /** Row 475's chat switch through the chat scene, measured the same way: six switches between two chats. */
    @Test(timeout = 180_000) fun chatSwitchBodyFrames() = withFixture(showSessions = true) { vm, _ -> switchFrames("scene_motion_chat", vm) }

    @Test(timeout = 180_000) fun longChatSwitchBodyFrames() = withFixture(showSessions = true) { vm, fixture ->
        fixture.fill("chat-a", *longChat("Garden words")); fixture.fill("chat-b", *longChat("Kitchen words"))
        show(vm, fixture, "chat-a")
        switchFrames("scene_motion_longchat", vm)
    }

    private fun switchFrames(tag: String, vm: BeaconViewModel) {
        await { compose.onAllNodesWithTag("history-row:chat-b").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        Thread.sleep(800)
        shell("dumpsys gfxinfo dev.hermes.android.debug reset")
        repeat(6) { step ->
            val next = if (step % 2 == 0) "chat-b" else "chat-a"
            // Folded, the list is home and lies under the open chat (row 147).
            if (compose.activity.resources.configuration.screenWidthDp < 600) compose.runOnIdle { vm.toggleSessions(true) }
            compose.onNodeWithTag("history-row:$next").performScrollTo().performClick()
            await { vm.chat.value.sessionId == next }
            compose.waitForIdle()
            await { compose.onAllNodesWithTag("chat-header-title").fetchSemanticsNodes().isNotEmpty() }
        }
        publish(tag, motionFrames())
    }

    /** Row 475: the old chat's own rows are still there on one side while the new chat comes in on the other. */
    @Test fun aChatSwitchShowsTheOldChatLeaving() = animations("1") { assertTrue("no frame held both chats", bothChatsShowInAFrame()) }

    /** S3: Beacon's own chat and an ordinary one are one screen. */
    @Test fun goingToBeaconsChatShowsTheOldChatLeaving() = animations("1") { assertTrue("no frame held both chats", bothChatsShowInAFrame(toBeacon = true)) }

    @Test fun aPrivateChatLeavesNoPicture() = animations("1") { assertTrue("the private chat was still drawn", !bothChatsShowInAFrame(leavingPrivate = true)) }

    @Test fun aChatSwitchWithStillAnimationsIsInstant() = animations("0") { assertTrue("the old chat was still drawn", !bothChatsShowInAFrame()) }

    private fun show(vm: BeaconViewModel, fixture: NativeExperienceFixture, id: String, privateChat: Boolean = false, live: String = "",
        shownAs: String = id, ready: Boolean = true, approval: JSONObject? = null, connection: JSONObject? = null) = compose.runOnIdle {
        field(vm, "sourceScope", fixture.scope.session(shownAs))
        val snapshot = fixture.snapshot(id).apply { remove("runtime_session_id") }
        flow<ChatState>(vm, "_chat").value = ChatState(sessionId = shownAs, title = shownAs, raw = snapshot, approval = approval, connection = connection, privateChat = privateChat, streamId = if (live.isBlank()) "" else "run-$id",
            liveText = live, messages = if (ready) snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, shownAs) } else emptyList(), projectionReady = ready)
    }

    private fun NativeExperienceFixture.fill(id: String, vararg rows: JSONObject) = sessions.getValue(id).put("messages", JSONArray(rows.toList()))

    private fun longChat(words: String) = Array(30) { json("row_id" to 500 + it, "role" to if (it % 2 == 0) "user" else "assistant", "text" to "$words $it. ".repeat(4)) }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Row 475: a step opened in a chat is still open when he comes back to it. */
    @Test fun anOpenedToolStepIsStillOpenAfterASwitch() = animations("1") { withFixture(showSessions = false) { vm, fixture ->
        fixture.fill("chat-a", json("row_id" to 1, "role" to "user", "content" to "Synthetic question"),
            json("row_id" to 2, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-1", "function" to json("name" to "terminal", "arguments" to "{\"command\":\"synthetic\"}")))),
            json("row_id" to 3, "role" to "tool", "tool_name" to "terminal", "tool_call_id" to "call-1", "content" to "Synthetic result"),
            json("row_id" to 4, "role" to "assistant", "content" to "Synthetic answer"))
        show(vm, fixture, "chat-a")
        await { shown("tool-card") }
        compose.onNodeWithTag("tool-card").performTouchInput { click(topCenter + Offset(0f, 24.dp.toPx())) }
        await { shown("tool-card-details") }
        Thread.sleep(600)
        show(vm, fixture, "chat-b")
        await { !shown("tool-card") }
        Thread.sleep(900)
        show(vm, fixture, "chat-a")
        await { shown("tool-card") }
        Thread.sleep(900)
        compose.waitForIdle()
        assertTrue("the step he opened is open", shown("tool-card-details"))
    } }

    /** Row 475: only the last ten chats keep what was opened in them, so the screen's saved state stays small. */
    @Test fun aStepOpenedElevenChatsAgoIsClosedAgain() = animations("0") { withFixture(showSessions = false) { vm, fixture ->
        fixture.fill("chat-a", json("row_id" to 1, "role" to "user", "content" to "Synthetic question"),
            json("row_id" to 2, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-1", "function" to json("name" to "terminal", "arguments" to "{\"command\":\"synthetic\"}")))),
            json("row_id" to 3, "role" to "tool", "tool_name" to "terminal", "tool_call_id" to "call-1", "content" to "Synthetic result"),
            json("row_id" to 4, "role" to "assistant", "content" to "Synthetic answer"))
        show(vm, fixture, "chat-a")
        await { shown("tool-card") }
        compose.onNodeWithTag("tool-card").performTouchInput { click(topCenter + Offset(0f, 24.dp.toPx())) }
        await { shown("tool-card-details") }
        for (others in listOf(1, 10)) {
            repeat(others) { n -> show(vm, fixture, "chat-b", shownAs = "chat-b-$n"); compose.waitForIdle() }
            show(vm, fixture, "chat-a")
            await { shown("tool-card") }
            compose.waitForIdle()
            assertEquals("after $others other chats", others < 10, shown("tool-card-details"))
        }
    } }

    /** Row 475: right after a switch the old chat's picture still covers the new chat's request, so a tap there answers nothing; a moment later it does. */
    @Test fun aRequestUnderTheOldChatsPictureTakesNoTap() = animations("1") { withFixture(showSessions = false) { vm, fixture ->
        show(vm, fixture, "chat-a")
        await { shown("conversation-transcript") }
        fun answered() = vm.answering.value.isNotEmpty() || vm.ui.value.notice.isNotBlank() || fixture.requests.any { it.string("method") == "approval.respond" }
        CardMoveProbe.withWindow(CardMoveProbe.WIDE_WINDOW_MS) {
            compose.runOnIdle { vm.clearMessage() }
            show(vm, fixture, "chat-b", approval = json("approval_id" to "synthetic-approval", "command" to "Synthetic command", "choices" to JSONArray().put("once").put("deny")))
            compose.onNodeWithText("Allow once").performClick()
            compose.runOnIdle { assertTrue("the tap answered a request nobody could see", !answered()) }
            CardMoveProbe.waitToSettle(compose, "Allow once")
            compose.onNodeWithText("Allow once").performClick()
            await { answered() }
            // "Connect a tool" is answered straight to Hermes: of the two taps only the second may arrive.
            fun sent() = fixture.requests.count { it.string("method") == "connection.respond" }
            show(vm, fixture, "chat-a", connection = json("op_id" to "synthetic-connection", "targets" to JSONArray().put(json("name" to "Synthetic tool", "kind" to "mcp", "state" to "pending"))))
            compose.onNodeWithText("Connect").performClick()
            CardMoveProbe.waitToSettle(compose, "Connect")
            assertEquals("the tap answered a request nobody could see", 0, sent())
            compose.onNodeWithText("Connect").performClick()
            await { sent() == 1 }
        }
    } }

    /** Row 475: three chats, each left while its messages still rise in. The picture of the old chat once held the layer that drew it, and Beacon closed. */
    private fun chatsLeftWhileTheyAppear(language: String = "en", vararg privateChats: String) = animations("1") { withFixture(showSessions = false, language = language) { vm, fixture ->
        for (wait in listOf(0L, 40L, 100L, 160L)) {
            compose.mainClock.autoAdvance = false
            for (id in listOf("chat-a", "chat-b", "chat-c")) for (ready in listOf(false, true)) {
                show(vm, fixture, if (id == "chat-b") id else "chat-a", privateChat = id in privateChats, shownAs = id, ready = ready)
                compose.mainClock.advanceTimeByFrame()
                if (ready) compose.mainClock.advanceTimeBy(wait)
                Thread.sleep(150) // the clock stands still while the phone draws this moment
            }
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            Thread.sleep(600)
            assertTrue("left after $wait ms", shown("conversation-transcript"))
        }
    } }

    @Test fun chatsLeftWhileTheyAppearStillTurn() = chatsLeftWhileTheyAppear()

    @Test fun chatsLeftWhileTheyAppearStillTurnInArabic() = chatsLeftWhileTheyAppear("ar")

    @Test fun aPrivateChatBetweenTwoOrdinaryOnesStillTurns() = chatsLeftWhileTheyAppear("en", "chat-b")

    @Test fun anOrdinaryChatBetweenTwoPrivateOnesStillTurns() = chatsLeftWhileTheyAppear("en", "chat-a", "chat-c")

    /** Row 475: he comes to a chat whose reply is being written and scrolls at once; its list moves, and nothing of the old chat stays. */
    @Test fun aSwitchToAReplyBeingWrittenScrollsAtOnce() = animations("1") { withFixture(showSessions = false) { vm, fixture ->
        fixture.fill("chat-a", *longChat("Garden words")); fixture.fill("chat-b", *longChat("Kitchen words"))
        repeat(2) { round ->
            show(vm, fixture, "chat-a")
            await { shown("conversation-transcript") }
            Thread.sleep(900)
            show(vm, fixture, "chat-b", live = "The reply begins")
            compose.onNodeWithTag("conversation-transcript").performTouchInput { if (round == 0) swipeDown(durationMillis = 250) }
            repeat(25) { step ->
                compose.runOnIdle { flow<ChatState>(vm, "_chat").update { it.copy(liveText = it.liveText + " and goes on, part $step") } }
                Thread.sleep(40)
            }
            compose.waitForIdle()
            assertTrue("the new chat is there", compose.onAllNodesWithText("Kitchen words", substring = true).fetchSemanticsNodes().isNotEmpty())
            assertTrue("the old chat is gone", compose.onAllNodes(hasText("Garden words", substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript"))).fetchSemanticsNodes().isEmpty())
        }
    } }

    /** Row 147, folded: a chat is open, and what he does about a new one goes to this Hermes. */
    private fun folded(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        window.value = narrow
        withFixture(showSessions = false) { vm, fixture ->
            val admission = app.auth.read(fixture.scope.origin).signInAdmission
            fixture.client.markAuthPersisted(admission)
            field(vm, "cachedOwnerAdmission", admission)
            vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
            try { block(vm, fixture) } finally { fixture.releaseCreateAcknowledgement() }
        }
    }

    private fun goHome(vm: BeaconViewModel) {
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        await { vm.ui.value.showSessions }
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
    }

    private fun homeStaysOverTheNewChat(vm: BeaconViewModel) {
        await { vm.chat.value.run { sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening }
        compose.waitForIdle()
        assertTrue("the new chat came over home without a tap", vm.ui.value.showSessions)
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        compose.onNodeWithTag("message-input").assertIsNotDisplayed()
    }

    /** Row 475: the chat went back into its row, or into Beacon's card, and that place is drawn again. */
    @Test fun theRowOfTheChatHeLeftIsDrawnAgain() = animations("1") { folded { vm, fixture ->
        // The pixels in its place that stand out from what lies behind the list.
        fun drawn(tag: String): Int {
            val place = compose.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            val behind = bitmap.getPixel(place.left.toInt(), place.top.toInt())
            return (place.top.toInt() until place.bottom.toInt().coerceAtMost(bitmap.height) step 2).sumOf { y ->
                (place.left.toInt() until place.right.toInt().coerceAtMost(bitmap.width) step 2).count { x ->
                    listOf(0, 8, 16).any { shift -> kotlin.math.abs((bitmap.getPixel(x, y) shr shift and 0xFF) - (behind shr shift and 0xFF)) > 40 }
                }
            }
        }
        fun home() {
            compose.waitForIdle()
            goHome(vm)
            compose.waitForIdle()
            compose.onNodeWithTag("message-input").assertIsNotDisplayed()
        }
        home()
        await { shown("history-row:chat-b") }
        compose.onNodeWithTag("history-row:chat-b").performScrollTo()
        compose.waitForIdle()
        val places = listOf("history-row:chat-b", "history-beacon-row")
        val before = places.map(::drawn)
        assertTrue("both are drawn at first: $before", before.all { it > 100 })
        compose.onNodeWithTag(places[0]).performClick()
        await { vm.chat.value.sessionId == "chat-b" && !vm.ui.value.showSessions }
        home()
        val row = drawn(places[0])
        beaconsChatIs(vm, fixture, "chat-b")
        compose.runOnIdle { vm.toggleSessions(false) }
        home()
        val card = drawn(places[1])
        assertTrue("the row and the card are drawn again: $before, then $row and $card", row * 2 > before[0] && card * 2 > before[1])
    } }

    /** 120: a chat that takes long to read is never preceded by the chat before it, neither while its row opens nor when it stands. */
    @Test fun aSlowChatOpensFromItsRowWithoutTheChatBeforeIt() = aSlowChatOpens("1")

    /** The same on a phone whose animations are off. */
    @Test fun aSlowChatOpensWithoutTheChatBeforeItWithStillAnimations() = aSlowChatOpens("0")

    /** The whole read may end between two frames: the frame that brings the chat is then also the one that ends the wait. */
    @Test fun aSlowChatReadInOneFrameOpensWithoutTheChatBeforeIt() = aSlowChatOpens("1", readInOneFrame = true)

    private fun aSlowChatOpens(scale: String, readInOneFrame: Boolean = false) = animations(scale) { folded { vm, fixture ->
        fixture.fill("chat-a", *longChat("Red anchor"))
        fixture.fill("chat-b", *longChat("Blue lantern"))
        show(vm, fixture, "chat-a")
        compose.waitForIdle()
        goHome(vm)
        await { shown("history-row:chat-b") }
        compose.onNodeWithTag("history-row:chat-b").performScrollTo()
        compose.waitForIdle()
        fun page() = compose.onRoot().captureToImage().asAndroidBitmap().let { bitmap -> // Between the header and the message box, every fourth pixel.
            (bitmap.height / 5 until bitmap.height * 3 / 4 step 4).flatMap { y -> (0 until bitmap.width step 4).map { x -> bitmap.getPixel(x, y) } }.toIntArray()
        }
        fun differs(a: IntArray, b: IntArray) = a.indices.count { at -> listOf(0, 8, 16).any { shift -> kotlin.math.abs((a[at] shr shift and 0xFF) - (b[at] shr shift and 0xFF)) > 40 } }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        // The phone's storage is busy, so his half-typed words in the chat he leaves are still being saved as the row opens.
        val disk = CoroutineScope(Dispatchers.IO).launch { app.cache.edit { held.complete(Unit); release.await() } }
        runBlocking { withTimeout(10_000) { held.await() } }
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Half a thought")) }
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("history-row:chat-b").performClick()
            compose.mainClock.advanceTimeBy(1_000)
            assertEquals("the read was not held", "chat-a", vm.chat.value.sessionId)
            assertTrue("home did not close at the tap", !vm.ui.value.showSessions)
            compose.onNodeWithTag("message-input").assertIsNotDisplayed()
            val find = android.view.KeyEvent(0L, 0L, android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.KEYCODE_K, 0, android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON)
            var taken = true
            compose.runOnUiThread { taken = compose.activity.window.callback.dispatchKeyEvent(find) }
            assertTrue("a key opened Find in the chat before", !taken)
            val empty = page()
            release.complete(Unit)
            val frames = mutableListOf<IntArray>()
            val until = android.os.SystemClock.uptimeMillis() + 20_000
            if (readInOneFrame) runBlocking { withTimeout(20_000) { vm.awaitSelection() } }
            while (vm.chat.value.sessionId != "chat-b" && android.os.SystemClock.uptimeMillis() < until) { Thread.sleep(20); compose.mainClock.advanceTimeByFrame() }
            repeat(45) { frames += page(); compose.mainClock.advanceTimeByFrame() }
            compose.onNodeWithTag("message-input").assertIsDisplayed()
            val new = frames.last()
            val all = differs(new, empty)
            assertTrue("chat B is not on the page: $all", all > 400)
            // Its rows may still come in; what stands in neither the empty page nor chat B is the chat before.
            val foreign = frames.maxOf { frame -> frame.indices.count { at -> listOf(new, empty).all { other -> listOf(0, 8, 16).any { shift -> kotlin.math.abs((frame[at] shr shift and 0xFF) - (other[at] shr shift and 0xFF)) > 40 } } } }
            assertTrue("the chat before was drawn: $foreign of $all", foreign * 5 < all)
        } finally {
            release.complete(Unit)
            compose.mainClock.autoAdvance = true
            runBlocking { disk.join(); app.cache.delete(fixture.scope.session("chat-a"), "draft") }
        }
    } }

    /** A link on another page opens a chat: the page comes at the tap, and never with the chat before it. */
    @Test fun aChatOpenedFromAnotherPageNeverShowsTheChatBeforeIt() = folded { vm, fixture ->
        compose.runOnIdle { vm.tab("Tasks") }
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isEmpty() }
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val disk = CoroutineScope(Dispatchers.IO).launch { app.cache.edit { held.complete(Unit); release.await() } }
        try {
            runBlocking { withTimeout(10_000) { held.await() } }
            compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Half a thought")) }
            compose.runOnIdle { vm.openConversation(JSONObject().put("session_id", "chat-b")) }
            compose.waitForIdle()
            assertEquals("the read was not held", "chat-a", vm.chat.value.sessionId)
            assertEquals("Chat", vm.ui.value.tab)
            compose.onNodeWithTag("message-input").assertIsNotDisplayed()
            // Asked for once more (a notice names its chat, then its question), the page goes on waiting.
            compose.runOnIdle { vm.goToChat("chat-b") }
            compose.waitForIdle()
            compose.onNodeWithTag("message-input").assertIsNotDisplayed()
            // Another page he opens meanwhile is his at once.
            compose.runOnIdle { vm.tab("Tasks") }
            compose.waitForIdle()
            assertTrue("the page he went on to stayed empty", compose.onNodeWithTag("beacon-tab-body").fetchSemanticsNode().children.isNotEmpty())
            compose.runOnIdle { vm.openConversation(JSONObject().put("session_id", "chat-b")) }
            release.complete(Unit)
            await { vm.chat.value.run { sessionId == "chat-b" && projectionReady } }
            await { shown("message-input") }
        } finally {
            release.complete(Unit)
            runBlocking { disk.join(); app.cache.delete(fixture.scope.session("chat-a"), "draft") }
        }
    }

    /** The call fills its chat's page, so its controls stand there before Hermes has answered for the chat. */
    @Test fun aRunningCallStandsOnItsPageWhileItsChatIsRead() = animations("0") { folded { vm, fixture ->
        compose.runOnIdle { vm.tab("Tasks") }
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isEmpty() }
        fixture.holdMessagesOf = "chat-b"
        app.calls.update { dev.hermes.android.voice.CallState(active = true, state = "listening", callId = "synthetic-pill-call", conversationScope = fixture.scope.session("chat-b")) }
        try {
            // Its saved copy may stand there before the page's first frame: then only the call ever does.
            compose.mainClock.autoAdvance = false
            compose.runOnUiThread { vm.openCurrentCall("synthetic-pill-call") }
            val until = android.os.SystemClock.uptimeMillis() + 20_000
            while ((fixture.messagesHeld.count > 0L || vm.chat.value.sessionId != "chat-b") && android.os.SystemClock.uptimeMillis() < until) Thread.sleep(20)
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            assertTrue("the chat was already open", vm.comingChat.value != null)
            compose.onNodeWithTag("beacon-call-stage").assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
            fixture.releaseMessages.countDown()
            app.calls.update { dev.hermes.android.voice.CallState() }
        }
    } }

    /** A search hit from further back than the list this phone holds. */
    @Test fun aChatTheListDoesNotHoldIsHeadedByItsRowsTitle() = folded { vm, fixture ->
        fixture.holdMessagesOf = "chat-old"
        try {
            goHome(vm)
            compose.runOnIdle {
                fixture.addListedChat("chat-old", "Harbour plans", 1.0)
                vm.openConversation(JSONObject().put("session_id", "chat-old").put("title", "Harbour plans"))
            }
            await { vm.chat.value.sessionId == "chat-old" }
            assertEquals("the read was not held", 0, vm.chat.value.messages.size)
            assertEquals("Harbour plans", vm.chat.value.title)
        } finally { fixture.releaseMessages.countDown() }
    }

    /** He taps a row and is back in the list before that chat is read. */
    @Test fun homeStaysWhenATappedChatIsReadAfterBack() = folded { vm, fixture ->
        goHome(vm)
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val disk = CoroutineScope(Dispatchers.IO).launch { app.cache.edit { held.complete(Unit); release.await() } }
        try {
            runBlocking { withTimeout(10_000) { held.await() } }
            compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Half a thought")) }
            await { shown("history-row:chat-b") }
            compose.onNodeWithTag("history-row:chat-b").performScrollTo().performClick()
            await { !vm.ui.value.showSessions }
            assertEquals("the read was not held", "chat-a", vm.chat.value.sessionId)
            goHome(vm)
            release.complete(Unit)
            await { vm.chat.value.run { sessionId == "chat-b" && projectionReady } }
            compose.waitForIdle()
            assertTrue("the chat came over home without a tap", vm.ui.value.showSessions)
            compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        } finally {
            release.complete(Unit)
            runBlocking { disk.join(); app.cache.delete(fixture.scope.session("chat-a"), "draft") }
        }
    }

    /** Row 147: he taps New chat and goes home before Hermes has made it. */
    @Test fun homeStaysWhenTheNewChatIsMade() = folded { vm, fixture ->
        fixture.holdCreateAcknowledgement = true
        compose.runOnIdle { vm.newChat() }
        await { fixture.hasHeldAcknowledgement() }
        goHome(vm)
        fixture.releaseCreateAcknowledgement()
        homeStaysOverTheNewChat(vm)
    }

    /** Row 147: Hermes makes no chat when he taps New chat. He goes home, and Beacon asks again by itself. */
    @Test fun homeStaysWhenTheNewChatIsAskedForAgain() = folded { vm, fixture ->
        fixture.failNextCreate = 500 to "Synthetic refusal"
        compose.runOnIdle { vm.newChat() }
        await { !vm.ui.value.newChatOpening && vm.ui.value.newChatError.isNotBlank() }
        goHome(vm)
        // As a reconnect does. The timer that waits for the gateway is the first chat's only.
        compose.runOnIdle { vm.retryInitialChat() }
        homeStaysOverTheNewChat(vm)
    }

    /** Row 147: at home he deletes several chats at once, the open one among them. */
    @Test fun homeStaysWhenTheOpenChatIsDeletedWithOthers() = folded { vm, fixture ->
        goHome(vm)
        compose.onNodeWithTag("history-row:chat-a").performScrollTo().performTouchInput { longClick() }
        compose.onNodeWithTag("conversation-select").performScrollTo().performClick()
        await { shown("history-selection") }
        compose.onNodeWithTag("history-row:chat-b").performScrollTo().performClick()
        compose.onNodeWithTag("history-selection-delete").performClick()
        compose.onNodeWithTag("history-selection-delete-confirm").performClick()
        await { !fixture.sessions.containsKey("chat-a") && !fixture.sessions.containsKey("chat-b") }
        homeStaysOverTheNewChat(vm)
    }

    /** Row 147: he turns Private chat on, goes home, looks into Settings and is home again before Hermes has made the chat. The page asks for it once more. */
    @Test fun homeStaysWhenASlowPrivateChatIsMade() = folded { vm, fixture ->
        fixture.holdCreateAcknowledgement = true
        compose.runOnIdle { vm.newPrivateChat() }
        await { fixture.hasHeldAcknowledgement() }
        goHome(vm)
        compose.runOnIdle { vm.more("Notifications") }
        await { vm.ui.value.tab == "More" && !vm.ui.value.showSessions }
        goHome(vm)
        fixture.releaseCreateAcknowledgement()
        homeStaysOverTheNewChat(vm)
        assertTrue("it is the private one", vm.chat.value.privateChat)
    }

    /** Row 147: in a private chat he picks another profile, and goes home while Beacon changes to it. */
    @Test fun homeStaysWhileAPrivateChatChangesItsProfile() = folded { vm, fixture ->
        compose.runOnIdle { vm.newPrivateChat() }
        await { vm.chat.value.run { privateChat && sessionId.startsWith("new-") && projectionReady } && !vm.ui.value.newChatOpening }
        fixture.identityReadDelayMs = 2_000
        compose.runOnIdle { vm.chooseComposerProfile("coder") }
        goHome(vm)
        assertTrue("home before the change is over", vm.composerDestination.value.working)
        await { vm.client?.scope?.profile == "coder" && !vm.composerDestination.value.working }
        homeStaysOverTheNewChat(vm)
        assertTrue("it is the private one", vm.chat.value.privateChat)
    }

    /** Row 147: Bot Mode's Chats button goes back to the chat that was open, not to home. */
    @Test fun leavingBotModeShowsTheChatThatWasOpen() = folded { vm, _ ->
        compose.runOnIdle { vm.toggleBotMode() }
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && shown("bot-mode-leave") }
        compose.onNodeWithTag("bot-mode-leave").performClick()
        await { !vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching }
        compose.waitForIdle()
        assertEquals(Triple("chat-a", "Chat", false), Triple(vm.chat.value.sessionId, vm.ui.value.tab, vm.ui.value.showSessions))
        compose.onNodeWithTag("message-input").assertIsDisplayed()
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
    }

    /** Row 475: the first message of a new chat stays in sight, and the box stays ready to type, while the chat gets its id. */
    @Test fun theFirstMessageOfANewChatNeverLeavesTheScreen() = animations("1") { withFixture(showSessions = false) { vm, fixture ->
        fixture.holdCreateAcknowledgement = true
        try {
            compose.runOnIdle { field(vm, "sourceScope", null); flow<ChatState>(vm, "_chat").value = ChatState(projectionReady = true) }
            compose.onNodeWithTag("message-input").performTextInput("First synthetic words")
            Thread.sleep(600)
            compose.onNodeWithTag("message-send").performClick()
            await { shown("sending-message") }
            compose.waitForIdle()
            Thread.sleep(600)
            fixture.releaseCreateAcknowledgement()
            val missing = mutableListOf<Long>()
            val start = android.os.SystemClock.elapsedRealtime()
            while (android.os.SystemClock.elapsedRealtime() - start < 3_000) {
                val visible = compose.onAllNodesWithText("First synthetic words", useUnmergedTree = true).fetchSemanticsNodes().any { it.boundsInRoot.height > 0f }
                if (!visible || !shown("message-input")) missing += android.os.SystemClock.elapsedRealtime() - start
            }
            assertTrue("the chat has its id", vm.chat.value.sessionId.isNotBlank())
            assertTrue("moments without his words or the box, in ms: $missing", missing.isEmpty())
        } finally { fixture.releaseCreateAcknowledgement() }
    } }

    /** Row 475: the phone folds in the middle of a switch; the new chat is there at the new width. Unfolded, History stands beside the chat. */
    @Test fun foldingInTheMiddleOfASwitchEndsInTheNewChat() = animations("1") { withFixture(showSessions = false) { vm, fixture ->
        fixture.fill("chat-a", *longChat("Garden words")); fixture.fill("chat-b", *longChat("Kitchen words"))
        show(vm, fixture, "chat-a")
        await { shown("conversation-transcript") }
        Thread.sleep(900)
        show(vm, fixture, "chat-b")
        Thread.sleep(100)
        compose.runOnIdle { window.value = narrow }
        Thread.sleep(1_200)
        compose.waitForIdle()
        assertTrue("the new chat is there", compose.onAllNodesWithText("Kitchen words", substring = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue("the old chat is gone", compose.onAllNodes(hasText("Garden words", substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript"))).fetchSemanticsNodes().isEmpty())
    } }

    private fun code(lines: Int, words: String = "synthetic") = "```kotlin\n" + (1..lines).joinToString("\n") { "val $words$it = $it" } + "\n```"

    private fun write(vm: BeaconViewModel, text: String, stream: String = "run-chat-a") = compose.runOnIdle { flow<ChatState>(vm, "_chat").update { it.copy(streamId = stream, liveText = text) } }

    private fun end(vm: BeaconViewModel, text: String) = compose.runOnIdle {
        flow<ChatState>(vm, "_chat").update { it.copy(streamId = "", liveText = "", messages = it.messages + Message("done-${it.messages.size}", "assistant", text, sessionId = it.sessionId)) }
    }

    private fun box(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    /** Row 146: a chat of a question and [answer] in an unfolded window, with the reply [live] being written. */
    private fun wideChat(answer: String = "Synthetic answer", live: String = "", language: String = "en", block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        window.value = sideways
        withFixture(showSessions = false, language = language) { vm, fixture ->
            fixture.fill("chat-a", json("row_id" to 1, "role" to "user", "content" to "Synthetic question"), json("row_id" to 2, "role" to "assistant", "content" to answer))
            show(vm, fixture, "chat-a", live = live)
            await { shown("conversation-transcript") }
            Thread.sleep(600)
            compose.waitForIdle()
            block(vm, fixture)
        }
    }

    private fun assertWholeChat(why: String) {
        compose.waitForIdle()
        assertTrue(why, !shown("workbench-pane"))
        assertTrue("$why: the chat has its full width", box("conversation-transcript").width > compose.onRoot().fetchSemanticsNode().boundsInRoot.width * .9f)
    }

    @Test fun anOldCodeBlockLeavesTheChatItsWidth() = animations("1") { wideChat(answer = code(1)) { vm, fixture ->
        assertWholeChat("one old line")
        fixture.fill("chat-b", json("row_id" to 1, "role" to "user", "content" to "Synthetic question"), json("row_id" to 2, "role" to "assistant", "content" to code(40)))
        show(vm, fixture, "chat-b")
        Thread.sleep(900)
        assertWholeChat("forty old lines")
    } }

    @Test fun fiveNewLinesOpenNothing() = animations("1") { wideChat(live = "Here:") { vm, _ ->
        write(vm, code(5))
        Thread.sleep(600)
        assertWholeChat("five lines being written")
        end(vm, code(5))
        Thread.sleep(600)
        assertWholeChat("five lines of a finished reply")
    } }

    /** Row 146: long new code opens beside the chat, the message box under the chat alone; the end of the reply moves nothing. */
    @Test fun longNewCodeOpensBesideTheChatAndItsMessageBox() = animations("1") { wideChat(live = "Here:") { vm, _ ->
        // As Hermes sends it: the closing fence comes last.
        for (lines in 6..30 step 6) { write(vm, code(lines).removeSuffix("\n```")); Thread.sleep(150) }
        await { shown("workbench-pane") }
        Thread.sleep(900)
        val pane = box("workbench-pane")
        assertTrue("the chat ends at the pane", box("conversation-transcript").right <= pane.left + 1f)
        assertTrue("the message box ends at the pane", box("composer-area").right <= pane.left + 1f)
        assertTrue("the pane goes down beside the message box", pane.bottom >= box("composer-area").bottom - 1f)
        assertEquals("line 10 begins where line 1 does", box("viewer-line:0").left, box("viewer-line:9").left, 1f)
        val first = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag("viewer-line:0", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(first)
        assertTrue("the code has its colours", first.single().layoutInput.text.spanStyles.isNotEmpty())
        val code = box("workbench-code")
        end(vm, code(30))
        repeat(20) {
            assertTrue("the pane is there at the end of the reply", shown("workbench-pane"))
            assertEquals("its code stays in its place", code, box("workbench-code"))
            Thread.sleep(40)
        }
    } }

    @Test fun closeAndBackGiveTheChatItsWidthUntilTheNextNewItem() = animations("1") { wideChat(live = "Here:") { vm, _ ->
        write(vm, code(20))
        await { shown("workbench-pane") }
        Thread.sleep(900)
        compose.onNode(hasContentDescription("Close") and hasAnyAncestor(hasTestTag("workbench-pane")), useUnmergedTree = true).performClick()
        await { !shown("workbench-pane") }
        write(vm, code(25))
        Thread.sleep(600)
        assertWholeChat("closed while it is still being written")
        end(vm, code(25))
        Thread.sleep(600)
        assertWholeChat("closed at the end of the reply")
        write(vm, code(20, "next"), stream = "run-next")
        await { shown("workbench-pane") }
        Thread.sleep(900)
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        await { !shown("workbench-pane") }
        assertWholeChat("closed by Back")
        assertTrue("Back left the app open", !compose.activity.isFinishing)
    } }

    /** Row 146: folded, only what he opened himself is shown, as the full screen view; unfolded again it stands beside the chat. */
    @Test fun aFoldKeepsWhatIsOpen() = animations("1") { wideChat(answer = code(3), live = "Here:") { vm, _ ->
        write(vm, code(20))
        await { shown("workbench-pane") }
        compose.runOnIdle { window.value = narrow }
        Thread.sleep(900)
        assertTrue("one that opened by itself is not laid over the chat", !shown("full-screen-viewer") && !shown("workbench-pane"))
        compose.runOnIdle { window.value = upright }
        await { shown("workbench-pane") }
        end(vm, code(20))
        compose.onAllNodesWithTag("full-screen-open:code").onFirst().performScrollTo().performClick()
        await { vm.workbench.open?.tapped == true }
        compose.runOnIdle { window.value = narrow }
        await { shown("full-screen-viewer") }
        compose.runOnIdle { window.value = sideways }
        await { shown("workbench-pane") && !shown("full-screen-viewer") }
        write(vm, code(20, "next"), stream = "run-next")
        Thread.sleep(600)
        assertEquals("a new item does not take the place of the one he opened", 0,
            compose.onAllNodes(hasText("next", substring = true) and hasAnyAncestor(hasTestTag("workbench-pane")), useUnmergedTree = true).fetchSemanticsNodes().size)
    } }

    /** Row 146: each block opens at its first line, wherever he had scrolled the one before. */
    @Test fun anotherBlockOpensAtItsBeginning() = animations("1") { wideChat(answer = code(90) + "\n\nAnd:\n\n" + code(90, "next")) { _, _ ->
        fun tap(block: Int) = compose.onAllNodes(hasTestTag("full-screen-open:code") and hasAnyAncestor(hasTestTag("conversation-transcript")))[block].performScrollTo().performClick()
        tap(0)
        await { shown("viewer-line:0") }
        compose.onNodeWithTag("viewer-list").performTouchInput { swipeUp() }
        await { !shown("viewer-line:0") }
        tap(1)
        await { compose.onAllNodes(hasTestTag("viewer-line:0") and hasText("val next1 = 1")).fetchSemanticsNodes().isNotEmpty() }
    } }

    @Test fun anotherChatClosesThePane() = animations("1") { wideChat(live = "Here:") { vm, fixture ->
        write(vm, code(20))
        await { shown("workbench-pane") }
        show(vm, fixture, "chat-b")
        await { !shown("workbench-pane") }
        show(vm, fixture, "chat-a")
        Thread.sleep(900)
        assertWholeChat("back in the first chat")
    } }

    /** Row 146: what was open beside a private chat is not drawn beside the next one, not even while its pane would slide away. */
    @Test fun aPrivateChatsCodeIsNeverBesideTheNextChat() = animations("1") { wideChat { vm, fixture ->
        show(vm, fixture, "chat-a", privateChat = true, live = "Here:")
        write(vm, code(20, "secret"))
        await { shown("workbench-pane") }
        Thread.sleep(900)
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            show(vm, fixture, "chat-b")
            repeat(12) { frame ->
                compose.mainClock.advanceTimeByFrame()
                if (frame > 0) assertTrue("frame $frame", !shown("workbench-pane"))
            }
        } finally { compose.mainClock.autoAdvance = true }
        assertWholeChat("the next chat")
    } }

    /** Row 146, S4 of its audit: the menu of one chat does not stay open over the next, where Delete would mean that one. */
    @Test fun theChatMenuClosesWithItsChat() = withFixture(showSessions = false) { vm, fixture ->
        show(vm, fixture, "chat-a")
        await { shown("conversation-transcript") }
        compose.onNode(hasContentDescription("Chat actions"), useUnmergedTree = true).performClick()
        await { shown("conversation-actions-menu") }
        show(vm, fixture, "chat-b")
        await { !shown("conversation-actions-menu") }
    }

    /** Row 21: the Jobs chip opens the pane, X and Back close it, another chat leaves it, and an opened item takes its place. */
    @Test fun theJobsStandBesideTheChatUntilTheyAreClosed() = animations("1") { wideChat(answer = code(3)) { vm, fixture ->
        fun chip() {
            compose.runOnIdle { vm.toggleSessions(true) }
            await { shown("history-folder:jobs") }
            compose.onNodeWithTag("history-folder:jobs").performScrollTo().performClick()
            await { shown("workbench-jobs") }
            await { !vm.ui.value.showSessions }
            Thread.sleep(900)
        }
        chip()
        assertTrue("the message box stands under the chat", box("composer-area").right <= box("workbench-pane").left + 1f)
        assertTrue("the chat keeps its share", box("conversation-transcript").width >= compose.onRoot().fetchSemanticsNode().boundsInRoot.width * .5f)
        show(vm, fixture, "chat-b")
        Thread.sleep(600)
        assertTrue("another chat leaves the jobs", shown("workbench-jobs"))
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        await { !shown("workbench-pane") }
        assertTrue("Back left the app open", !compose.activity.isFinishing)
        chip()
        compose.onNodeWithTag("workbench-close", useUnmergedTree = true).performClick()
        await { !shown("workbench-pane") }
        show(vm, fixture, "chat-a")
        chip()
        compose.onAllNodesWithTag("full-screen-open:code").onFirst().performClick()
        await { shown("workbench-code") && !shown("workbench-jobs") }
    } }

    /** Row 21: unfolded, the chat's running line opens the pane with that work and its buttons on top; folded, the sheet. */
    @Test fun theRunningLineOpensItsWorkAboveTheJobsAndFoldedTheSheet() = animations("1") { wideChat { vm, fixture ->
        assertTrue("no work, no line", !shown("chat-activity-strip"))
        fixture.backgroundReadFixture = true
        fixture.legacyInventory = JSONArray().put(json("id" to "runtime-chat-b", "session_key" to "chat-b", "status" to "idle"))
        show(vm, fixture, "chat-b")
        // At this height the line stands in the chat's header.
        await { shown("chat-activity-header-count") }
        compose.onNodeWithTag("chat-activity-header-count", useUnmergedTree = true).performClick()
        await { shown("workbench-jobs") }
        assertTrue("no sheet as well", !shown("chat-activity-sheet"))
        await { shown("chat-activity-stop-agent:synthetic-helper") }
        compose.onNode(hasText("Synthetic task") and hasAnyAncestor(hasTestTag("workbench-jobs")), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("workbench-close", useUnmergedTree = true).performClick()
        await { !shown("workbench-pane") }
        compose.runOnIdle { window.value = narrow }
        await { shown("chat-activity-strip") }
        compose.onNodeWithTag("chat-activity-strip").performClick()
        await { shown("chat-activity-sheet") }
        assertTrue(shown("chat-activity-stop-agent:synthetic-helper"))
    } }

    /** Row 146, S5 of its audit: Try again takes the reply away, and with it at once what stood open from it. What he opens before Hermes confirms stays. */
    @Test fun tryAgainClosesTheCodeOfTheReplyItTakesAway() = animations("1") { wideChat { vm, fixture ->
        fixture.nativeTurnStatus = "idle"
        fixture.fill("chat-b", json("row_id" to 1, "role" to "user", "content" to "First question"), json("row_id" to 2, "role" to "assistant", "content" to code(2, "older")),
            json("row_id" to 3, "role" to "user", "content" to "Synthetic question"), json("row_id" to 4, "role" to "assistant", "content" to code(3)))
        show(vm, fixture, "chat-b")
        await { compose.onAllNodesWithTag("full-screen-open:code").fetchSemanticsNodes().size == 2 }
        Thread.sleep(600)
        compose.onAllNodesWithTag("full-screen-open:code").onLast().performClick()
        await { shown("workbench-pane") }
        val rewound = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        compose.runOnIdle { vm.replaceStepForTest = { step -> if (step == "rewound") { rewound.complete(Unit); release.await() } } }
        try {
            val again = vm.replaceSavedTurn(fixture.scope.session("chat-b"), 3, 4, "Synthetic question", editing = false)
            await { rewound.isCompleted }
            await { !shown("workbench-pane") }
            compose.onAllNodesWithTag("full-screen-open:code").onFirst().performClick()
            await { shown("workbench-pane") }
            release.complete(Unit)
            await { again.isCompleted }
            Thread.sleep(600)
            assertTrue("the older code he opened meanwhile stays", shown("workbench-pane"))
        } finally {
            release.complete(Unit)
            compose.runOnIdle { vm.replaceStepForTest = null }
        }
    } }

    /** Row 146: Undo takes the reply away too, by the form the menu and a typed /undo open. */
    @Test fun undoClosesTheCodeOfTheReplyItTakesAway() = animations("1") { wideChat(answer = code(3)) { vm, fixture ->
        fixture.nativeTurnStatus = "idle"
        compose.onAllNodesWithTag("full-screen-open:code").onFirst().performClick()
        await { shown("workbench-pane") }
        compose.runOnIdle { vm.openUndoForm(); vm.submitForm() }
        await { vm.form.value == null }
        await { !shown("workbench-pane") }
    } }

    /** Row 21: the jobs belong to no reply, so taking one away leaves them. */
    @Test fun undoLeavesTheJobsBesideTheChat() = animations("1") { wideChat { vm, fixture ->
        fixture.nativeTurnStatus = "idle"
        compose.runOnIdle { vm.workbench.showJobs(all = false) }
        await { shown("workbench-jobs") }
        compose.runOnIdle { vm.openUndoForm(); vm.submitForm() }
        await { vm.form.value == null }
        Thread.sleep(600)
        assertTrue("Undo closed the jobs", shown("workbench-jobs"))
    } }

    /** Row 147: a reconnect opens Beacon's chat again under home; nobody asked to leave home. */
    @Test fun homeStaysWhenBeaconsChatOpensAgainUnderIt() {
        window.value = narrow
        withFixture(showSessions = false) { vm, fixture ->
            beaconsChatIs(vm, fixture, "chat-b")
            show(vm, fixture, "chat-b")
            await { shown("conversation-transcript") }
            compose.runOnIdle { vm.toggleSessions(true) }
            await { vm.navigationLayout.value == NavigationLayout.Page }
            var opening: kotlinx.coroutines.Job? = null
            compose.runOnIdle { opening = vm.openBeacon() }
            await { opening?.isCompleted == true }
            Thread.sleep(600)
            assertEquals("chat-b", vm.chat.value.sessionId)
            assertTrue("home closed by itself", vm.ui.value.showSessions)
        }
    }

    /** Row 146, S3 of its audit: the call history of Beacon's chat does not come back when he returns to it from another chat. */
    @Test fun callHistoryStaysClosedAfterAnotherChat() = withFixture(showSessions = false) { vm, fixture ->
        beaconsChatIs(vm, fixture, "chat-b")
        show(vm, fixture, "chat-b")
        await { shown("conversation-transcript") }
        compose.onNode(hasContentDescription("Chat actions"), useUnmergedTree = true).performClick()
        await { shown("call-history-open") }
        compose.onNodeWithTag("call-history-open").performClick()
        await { shown("call-history-close") }
        compose.runOnIdle { flow<AppState>(vm, "_ui").update { it.copy(tab = "Chat") } }
        show(vm, fixture, "chat-a")
        await { !shown("call-history-close") }
        beaconsChatIs(vm, fixture, "chat-b")
        show(vm, fixture, "chat-b")
        Thread.sleep(900)
        assertTrue("the call history came back", !shown("call-history-close"))
    }

    @Test fun inArabicThePaneStandsOnTheLeft() = animations("1") { wideChat(live = "Here:", language = "ar") { vm, _ ->
        write(vm, code(20))
        await { shown("workbench-pane") }
        Thread.sleep(900)
        assertTrue("the pane ends where the chat begins", box("workbench-pane").right <= box("conversation-transcript").left + 1f)
        assertTrue("the message box stands under the chat", box("workbench-pane").right <= box("composer-area").left + 1f)
    } }

    /** Where [word] begins its line, unclipped; null when it is not composed. */
    private fun lineOf(word: String): Float? = transcriptTexts().firstNotNullOfOrNull { (top, layout) ->
        layout.layoutInput.text.text.indexOf("$word ").takeIf { it >= 0 }?.let { top + layout.getLineTop(layout.getLineForOffset(it)) }
    }

    private fun transcriptTexts() = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true)
        .fetchSemanticsNodes().mapNotNull { node -> mutableListOf<TextLayoutResult>().also { node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) }.firstOrNull()?.let { node.positionInRoot.y to it } }

    /** He reads further up in a chat of long messages; answers with the first word of the line at the top edge. */
    private fun readFurtherUp(vm: BeaconViewModel, fixture: NativeExperienceFixture): String {
        fixture.fill("chat-a", *Array(16) { row -> json("row_id" to 500 + row, "role" to if (row % 2 == 0) "user" else "assistant",
            "content" to (if (row % 4 == 1) "**Plan** " else "") + (0..160).joinToString(" ") { "w${row}n$it" } + if (row % 4 == 3) "\n\n${code(6)}\n\nAnd then." else "") })
        show(vm, fixture, "chat-b")
        Thread.sleep(600)
        show(vm, fixture, "chat-a", live = "Here:")
        Thread.sleep(900)
        repeat(4) { compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown(durationMillis = 300) }; Thread.sleep(700) }
        return firstWord()
    }

    /** He scrolls on a little until a word begins at the top edge. */
    private fun firstWord(): String {
        var swipes = 0
        while (wordAtTheTop() == null && swipes++ < 12) {
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp(startY = height * .6f, endY = height * .6f - viewConfiguration.touchSlop - 30.dp.toPx(), durationMillis = 600) }
            Thread.sleep(500)
        }
        return wordAtTheTop()!!
    }

    /** Null while code stands at the top edge, or the last line of a text that the edge cuts. */
    private fun wordAtTheTop(): String? {
        val edge = box("conversation-transcript").top
        val (top, layout) = transcriptTexts().filter { (top, layout) -> top + layout.size.height > edge + 40f }.minBy { it.first }
        val line = (0 until layout.lineCount).firstOrNull { top + layout.getLineTop(it) >= edge } ?: return null
        return Regex("w\\d+n\\d+").find(layout.layoutInput.text.text, layout.getLineStart(line))?.value
    }

    private fun assertFirst(word: String, why: String) {
        Thread.sleep(900)
        val line = transcriptTexts().firstOrNull { "$word " in it.second.layoutInput.text.text }?.second?.getLineBottom(0) ?: 0f
        assertEquals("$word $why", box("conversation-transcript").top + line / 2, lineOf(word) ?: -1f, line / 2 + 1f)
    }

    /** Row 146: a fold changes the width and the chat's window; the line he reads is still the first one, and a chat opened again shows it too. */
    @Test fun theLineBeingReadIsStillFirstAfterAFold() = animations("1") { wideChat { vm, fixture ->
        val first = readFurtherUp(vm, fixture)
        repeat(2) { time ->
            compose.runOnIdle { window.value = narrow }
            assertFirst(first, "when folded, ${time + 1}")
            compose.runOnIdle { window.value = sideways }
            assertFirst(first, "when unfolded, ${time + 1}")
        }
        // As the chat stands after he moved it himself, opened again at the same width and, folded meanwhile, at another.
        val again = readFurtherUp(vm, fixture)
        val stood = lineOf(again)!!
        val saved = vm.chat.value
        for (size in listOf(sideways, narrow)) {
            show(vm, fixture, "chat-b")
            Thread.sleep(600)
            compose.runOnIdle { window.value = size; flow<ChatState>(vm, "_chat").value = saved }
            Thread.sleep(900)
            if (size == sideways) assertEquals("$again when opened again", stood, lineOf(again) ?: -1f, .5f)
            else assertFirst(again, "when opened again, folded")
        }
    } }

    /** Row 146: near the end of a long message, read folded: unfolded the message is so much shorter that the saved pixels lie past its end. */
    @Test fun theLineReadFoldedIsStillFirstWhenUnfolded() = animations("1") { wideChat { vm, fixture ->
        compose.runOnIdle { window.value = narrow }
        fixture.fill("chat-b", *Array(8) { row -> json("row_id" to 700 + row, "role" to if (row % 2 == 0) "user" else "assistant", "content" to (0..400).joinToString(" ") { "w${row}n$it" }) })
        show(vm, fixture, "chat-b")
        await { shown("conversation-transcript") }
        Thread.sleep(900)
        var word = ""
        var swipes = 0
        do {
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown(startY = height * .35f, endY = height * .75f, durationMillis = 600) }
            Thread.sleep(500)
            word = firstWord()
        } while ((word.substringAfter("n").toInt() !in 280..390 || word.startsWith("w7")) && swipes++ < 40)
        assertTrue("$word is in the last third of its message", word.substringAfter("n").toInt() in 280..390)
        compose.runOnIdle { window.value = sideways }
        assertFirst(word, "when unfolded")
    } }

    /** Row 146: opened at its unread messages, he reads on below the mark; a fold keeps his line there too. */
    @Test fun theLineReadBelowTheUnreadMarkIsStillFirstAfterAFold() = animations("1") { wideChat { vm, fixture ->
        val scope = fixture.scope.session("chat-b")
        val seen = 1_700_000_100_000L
        val glances = ChatGlances(account = scope.copy(profile = "", session = "").key, base = mapOf(scope.profile to seen - 60_000L),
            rows = mapOf("${scope.profile}:chat-b" to ChatGlance(seen = seen, preview = "Older line", role = "assistant", at = seen)))
        try {
            // The chat page has read this phone's saved ones when it opened.
            await { scope.profile in flow<Set<String>>(vm, "_glanceLoadedProfiles").value }
            compose.runOnIdle {
                flow<ChatGlances>(vm, "_glances").update(glances::merged)
                flow<AppState>(vm, "_ui").update { it.copy(sessions = listOf(json("session_id" to "chat-b", "profile" to scope.profile, "title" to "Synthetic unread chat",
                    "message_count" to 16, "started_at" to (seen - 60_000L) / 1000.0, "last_active" to (seen + 9_000L) / 1000.0))) }
                field(vm, "sourceScope", scope)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-b", title = "chat-b", raw = fixture.snapshot("chat-b").apply { remove("runtime_session_id") }, projectionReady = true,
                    messages = List(16) { row -> Message("unread-$row", if (row % 2 == 0) "assistant" else "user", (0..160).joinToString(" ") { "w${row}n$it" }, sessionId = "chat-b", recordedAt = seen + (row - 7) * 1_000L) })
            }
            await { shown("unread-divider") }
            Thread.sleep(900)
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp(startY = height * .75f, endY = height * .25f, durationMillis = 600) }
            Thread.sleep(900)
            val word = firstWord()
            for (size in listOf(narrow, sideways)) {
                compose.runOnIdle { window.value = size }
                assertFirst(word, "at ${size.width}")
            }
        } finally { runBlocking { app.cache.delete(scope.copy(session = ""), "chat-glances") } }
    } }

    private fun replyWords(last: Int) = (0..last).joinToString(" ") { "w99n$it" }

    /** He reads up to word [from] or later of a long reply while it is written. */
    private fun readInTheReplyBeingWritten(vm: BeaconViewModel, fixture: NativeExperienceFixture, from: Int): String {
        readFurtherUp(vm, fixture)
        write(vm, replyWords(900))
        fun at() = wordAtTheTop()?.takeIf { it.startsWith("w99n") }?.substringAfter("n")?.toInt() ?: -1
        var swipes = 0
        while (at() < from && swipes++ < 60) {
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp(startY = height * .8f, endY = height * .3f, durationMillis = 500) }
            Thread.sleep(200)
        }
        Thread.sleep(700)
        assertTrue("${wordAtTheTop()} is of the reply being written", at() >= from)
        return firstWord()
    }

    /** The saved reply is a tool step and an answer, two rows where the reply being written was one, and the oldest rows leave the page: the next turn leaves the list alone. */
    @Test fun aPlaceInAReplyThatIsSavedDoesNotMoveInTheNextTurn() = animations("1") { wideChat(live = "Here:") { vm, fixture ->
        readInTheReplyBeingWritten(vm, fixture, from = 200)
        val chat = flow<ChatState>(vm, "_chat")
        val rows = chat.value.messages.size
        assertTrue("the place is in the reply being written", chat.value.run { isAfterRow(anchorId) && anchor >= rows && anchorLetter >= 0 })
        compose.runOnIdle { chat.update { it.copy(streamId = "", liveText = "", messages = it.messages.drop(3) +
            Message.from(json("row_id" to 600, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-1", "function" to json("name" to "terminal", "arguments" to "{\"command\":\"synthetic\"}")))), rows, "chat-a") +
            Message.from(json("row_id" to 601, "role" to "assistant", "content" to replyWords(900)), rows + 1, "chat-a")) } }
        Thread.sleep(900)
        // Nothing is drawn while the test sleeps: the saved reply stands before the frames are counted.
        compose.waitForIdle()
        val list = TranscriptScrollProbe.state!!
        val seen = java.util.Collections.synchronizedList(mutableListOf<Int>())
        compose.runOnUiThread {
            chat.update { it.copy(streamId = "run-next", liveText = "Next:", messages = it.messages + Message("asked", "user", "And then?", sessionId = "chat-a")) }
            val frames = android.view.Choreographer.getInstance()
            frames.postFrameCallback(object : android.view.Choreographer.FrameCallback {
                override fun doFrame(now: Long) {
                    seen += list.firstVisibleItemIndex
                    // The sent message gets the id Hermes saved it under.
                    if (seen.size == 10) chat.update { it.copy(messages = it.messages.dropLast(1) + it.messages.last().copy(id = "602")) }
                    if (seen.size < 40) frames.postFrameCallback(this)
                }
            })
        }
        await { seen.size >= 40 }
        assertEquals("the first row in view, frame by frame: $seen", 1, seen.distinct().size)
    } }

    /** The reply he reads in is saved while [leaving] of the oldest rows leave the page, as in a chat longer than the page Hermes sends: his line stays where it was. With a [step], a tool step of the same turn was saved above it before. */
    private fun theLineReadStandsWhenTheReplyIsSaved(leaving: Int, step: Boolean = false) = animations("1") { wideChat(live = "Here:") { vm, fixture ->
        val word = readInTheReplyBeingWritten(vm, fixture, from = 200)
        val before = lineOf(word)!!
        val list = TranscriptScrollProbe.state!!
        if (step) {
            compose.runOnIdle { flow<ChatState>(vm, "_chat").update { it.copy(messages = it.messages +
                Message.from(json("row_id" to 600, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-1", "function" to json("name" to "terminal", "arguments" to "{\"command\":\"synthetic\"}")))), it.messages.size, "chat-a")) } }
            Thread.sleep(600)
            assertEquals("$word when the step is saved", before, lineOf(word) ?: -1f, 3f)
        }
        val row = list.firstVisibleItemIndex
        compose.runOnIdle { flow<ChatState>(vm, "_chat").update { it.copy(streamId = "", liveText = "", messages = it.messages.drop(leaving) +
            Message.from(json("row_id" to 601, "role" to "assistant", "content" to replyWords(900)), it.messages.size, "chat-a")) } }
        Thread.sleep(900)
        assertEquals("$word when the reply is saved, row $row before, ${list.firstVisibleItemIndex} of ${list.layoutInfo.totalItemsCount} now", before, lineOf(word) ?: -1f, 3f)
    } }

    @Test fun theLineReadStandsWhenTheReplyIsSaved() = theLineReadStandsWhenTheReplyIsSaved(leaving = 0)

    @Test fun theLineReadStandsWhenTheReplyIsSavedAndOldRowsLeave() = theLineReadStandsWhenTheReplyIsSaved(leaving = 2)

    @Test fun theLineReadStandsWhenAReplyWithAStepIsSaved() = theLineReadStandsWhenTheReplyIsSaved(leaving = 0, step = true)

    @Test fun theLineReadStandsWhenAReplyWithAStepIsSavedAndOldRowsLeave() = theLineReadStandsWhenTheReplyIsSaved(leaving = 2, step = true)

    /** Row 146: the reply being written has no saved row yet. He has read further up and comes down into it; his place there holds when more words come. */
    @Test fun aPlaceInTheReplyBeingWrittenHolds() = animations("1") { wideChat(live = "Here:") { vm, fixture ->
        // Not its first word: over that the reply's own top stands at the edge.
        val word = readInTheReplyBeingWritten(vm, fixture, from = 100)
        val before = lineOf(word)!!
        write(vm, replyWords(960))
        Thread.sleep(900)
        assertEquals("$word when more words came", before, lineOf(word) ?: -1f, 3f)
        // Built anew at another width, as a fold does it: his place is in the reply, not in the long message before it.
        val saved = vm.chat.value
        show(vm, fixture, "chat-b")
        Thread.sleep(600)
        compose.runOnIdle { window.value = narrow; flow<ChatState>(vm, "_chat").value = saved }
        assertFirst(word, "when folded")
    } }

    /** Row 146: the same, read folded and far down: unfolded the whole reply is shorter than the saved place is deep. */
    @Test fun aPlaceInTheReplyBeingWrittenHoldsWhenUnfolded() = animations("1") { wideChat(live = "Here:") { vm, fixture ->
        compose.runOnIdle { window.value = narrow }
        write(vm, (0..1_000).joinToString(" ") { "w99n$it" })
        Thread.sleep(900)
        fun at() = wordAtTheTop()?.takeIf { it.startsWith("w99n") }?.substringAfter("n")?.toInt() ?: -1
        var swipes = 0
        while (at() < 640 && swipes++ < 60) {
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp(startY = height * .75f, endY = height * .35f, durationMillis = 600) }
            Thread.sleep(400)
        }
        Thread.sleep(500)
        val word = firstWord()
        assertTrue("$word is far down in the reply, not at its end", at() in 640..760)
        val saved = vm.chat.value
        show(vm, fixture, "chat-b")
        Thread.sleep(600)
        val frames = mutableListOf<String>()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { window.value = sideways; flow<ChatState>(vm, "_chat").value = saved }
            repeat(16) {
                compose.mainClock.advanceTimeByFrame()
                Thread.sleep(20)
                val reply = transcriptTexts().firstOrNull { "w99n1 " in it.second.layoutInput.text.text }?.second
                val list = TranscriptScrollProbe.state
                val place = vm.chat.value
                frames += "text ${reply?.size?.width} px, ${reply?.lineCount} lines, ${reply?.layoutInput?.density?.density} px/dp, list ${list?.firstVisibleItemIndex}+${list?.firstVisibleItemScrollOffset}, saved ${place.anchorId} letter ${place.anchorLetter}"
            }
        } finally { compose.mainClock.autoAdvance = true }
        android.util.Log.i("UnfoldFigures", frames.joinToString("; "))
        assertFirst(word, "when unfolded, frame by frame: ${frames.joinToString("; ")};")
    } }

    /** Row 146: the same with the chat open all the while: he unfolds and folds the phone as the reply runs, and words that come after it move nothing. */
    @Test fun aPlaceInTheReplyBeingWrittenHoldsWhileThePhoneIsUnfolded() = animations("1") { wideChat(live = "Here:") { vm, fixture ->
        compose.runOnIdle { window.value = narrow }
        val word = readInTheReplyBeingWritten(vm, fixture, from = 640)
        var words = 900
        for (size in listOf(sideways, narrow, sideways)) {
            compose.runOnIdle { window.value = size }
            assertFirst(word, "at ${size.width}")
            val before = lineOf(word)!!
            repeat(3) { words += 20; write(vm, replyWords(words)); Thread.sleep(300) }
            assertEquals("$word at ${size.width} when more words came", before, lineOf(word) ?: -1f, 3f)
        }
        // A tool step ends the words he reads in: they stand in a bubble of their own now, and new ones come below.
        compose.runOnIdle { flow<ChatState>(vm, "_chat").update { it.copy(liveSealed = listOf(it.liveText), liveText = "w98n0 w98n1") } }
        Thread.sleep(600)
        compose.runOnIdle { window.value = narrow }
        assertFirst(word, "when folded after a tool step")
    } }

    /** Row 146: a reply's plain words stay in every frame while a line break turns it into formatted text. */
    @Test fun aReplyIsNeverEmptyWhenItsFirstLineBreakComes() = animations("1") { wideChat(live = "w5n0 w5n1") { vm, _ ->
        val seen = mutableListOf<Boolean>()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnUiThread { flow<ChatState>(vm, "_chat").update { it.copy(liveText = "w5n0 w5n1\n\nw5n2 **w5n3**") } }
            repeat(12) {
                compose.mainClock.advanceTimeByFrame()
                seen += transcriptTexts().any { (_, layout) -> layout.size.height > 0 && "w5n0 w5n1" in layout.layoutInput.text.text }
                Thread.sleep(20)
            }
            assertTrue("the new line is there too", transcriptTexts().any { (_, layout) -> layout.layoutInput.text.text == "w5n2 w5n3" })
        } finally { compose.mainClock.autoAdvance = true }
        assertTrue("its first words, frame by frame: $seen", seen.all { it })
    } }

    /** Row 146: he scrolls up while a formatted reply is written and jumps back when it has grown: no frame shows it without its words. Without animations: a slow scroll makes the row ready before it is seen. */
    @Test fun aReplyBeingWrittenIsNeverEmptyWhenHeComesBack() = animations("0") { wideChat(answer = (0..400).joinToString(" ") { "w1n$it" }, live = "Here:") { vm, _ ->
        val list = TranscriptScrollProbe.state!!
        write(vm, "**w8n0** w8n1")
        await { transcriptTexts().any { "w8n0 w8n1" in it.second.layoutInput.text.text } }
        Thread.sleep(600)
        fun there() = list.layoutInfo.visibleItemsInfo.any { it.key == "live" }
        var swipes = 0
        while (compose.runOnIdle { there() } && swipes++ < 8) {
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown(durationMillis = 300) }
            Thread.sleep(700)
        }
        assertTrue("the reply is out of view", !compose.runOnIdle { there() })
        write(vm, "**w8n0** w8n1 w8n2")
        val seen = mutableListOf<Boolean>()
        compose.mainClock.autoAdvance = false
        try {
            fun look() { if (compose.runOnUiThread { there() }) seen += transcriptTexts().any { (_, layout) -> layout.size.height > 0 && "w8n0 w8n1" in layout.layoutInput.text.text } }
            compose.onNodeWithTag("scroll-to-latest").performSemanticsAction(SemanticsActions.OnClick)
            // The tap makes the row at once and it is drawn like that; words that are parsed meanwhile come with the next frame.
            compose.mainClock.advanceTimeBy(0, ignoreFrameDuration = true)
            look()
            assertTrue("the reply is back before the first frame", seen.isNotEmpty())
            repeat(12) {
                compose.mainClock.advanceTimeByFrame()
                look()
                Thread.sleep(20)
            }
            assertTrue("the new word is there too", transcriptTexts().any { (_, layout) -> "w8n0 w8n1 w8n2" in layout.layoutInput.text.text })
        } finally { compose.mainClock.autoAdvance = true }
        assertTrue("its words, frame by frame: $seen", seen.isNotEmpty() && seen.all { it })
    } }

    /** Row 146: he follows the reply at the end; when its PDF opens beside the chat while the list still moves to the newest words, no frame shows the last line behind the message box. */
    @Test fun theEndStaysInViewWhenThePaneOpens() = animations("1") { wideChat(answer = (0..400).joinToString(" ") { "w1n$it" }, live = "Here:") { vm, _ ->
        val list = TranscriptScrollProbe.state!!
        val full = list.layoutInfo.viewportSize.width
        val hidden = mutableListOf<Int>()
        val heights = mutableListOf<List<Int>>()
        // Frame by frame: a clock that runs by itself ends the list's own move before the pane opens.
        compose.mainClock.autoAdvance = false
        try {
            fun frame(text: String) {
                compose.runOnUiThread { flow<ChatState>(vm, "_chat").update { it.copy(streamId = "run-chat-a", liveText = text) } }
                compose.mainClock.advanceTimeByFrame()
                Thread.sleep(40)
            }
            fun words(last: Int) = (0..last).joinToString(" ") { "w2n$it" }
            for (last in 10..60 step 10) frame(words(last))
            var frames = 0
            while (hidden.size < 20 && frames++ < 120) {
                frame(words(60) + "\n\nMEDIA:C:/synthetic-workspace/list.pdf\n")
                compose.runOnUiThread {
                    val seen = list.layoutInfo
                    heights += seen.visibleItemsInfo.takeLast(2).map { it.size }
                    if (seen.viewportSize.width < full) hidden += seen.visibleItemsInfo.last().let { if (it.index < seen.totalItemsCount - 1) Int.MAX_VALUE else it.offset + it.size - (seen.viewportEndOffset - seen.afterContentPadding) }
                }
            }
        } finally { compose.mainClock.autoAdvance = true }
        assertEquals("frames with the pane beside the chat", 20, hidden.size)
        assertTrue("pixels behind the message box, frame by frame: $hidden; heights of the last two rows from the file on: $heights", hidden.all { it <= 2 })
    } }

    /** Opens a chat of long messages, does [first] there, and finds the one word that stands above a piece of code. */
    private fun findOrchid(vm: BeaconViewModel, fixture: NativeExperienceFixture, first: () -> Unit = {}) {
        fixture.fill("chat-b", *Array(16) { row -> json("row_id" to 800 + row, "role" to if (row % 2 == 0) "user" else "assistant",
            "content" to if (row == 7) "The orchid stands here.\n\n${code(6)}" else (0..160).joinToString(" ") { "w${row}n$it" }) })
        show(vm, fixture, "chat-b")
        await { shown("chat-header-title") }
        Thread.sleep(900)
        first()
        compose.onNodeWithContentDescription("Search in chat").performClick()
        await { shown("find-in-conversation") }
        compose.onNodeWithTag("find-in-conversation").performTextInput("orchid")
        await { lineOf("orchid") != null }
        Thread.sleep(1_200)
        // On a folded phone this wide page is drawn so small that the keyboard leaves no room for the chat.
        compose.runOnIdle { compose.activity.window.run { WindowCompat.getInsetsController(this, decorView) }.hide(WindowInsetsCompat.Type.ime()) }
        await { !keyboardUp() }
        compose.onAllNodesWithTag("full-screen-open:code").onFirst().performScrollTo()
        Thread.sleep(600)
    }

    private fun keyboardUp() = ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true

    /** The code beside the match, tapped where it is seen. */
    private fun openFoundCode() {
        val button = compose.onAllNodesWithTag("full-screen-open:code").onFirst()
        val spot = button.fetchSemanticsNode().run { Rect(positionInRoot, size.toSize()) }
        val chat = box("conversation-transcript"); val find = box("find-in-conversation")
        val where = "button $spot, chat $chat, Find $find, keyboard ${keyboardUp()}"
        assertTrue("the button is on the screen: $where", spot.top >= chat.top && spot.bottom <= chat.bottom && !spot.overlaps(find))
        button.performClick()
        assertTrue("the tap opens the pane: $where", runCatching { await { shown("workbench-pane") } }.isSuccess)
    }

    /** Row 146: Find only pauses the following. Code that opens and closes beside the match leaves it in its place. */
    @Test fun aFoundWordStaysWhenThePaneOpens() = animations("1") { wideChat { vm, fixture ->
        findOrchid(vm, fixture)
        val before = lineOf("orchid")!!
        openFoundCode()
        Thread.sleep(900)
        assertEquals("the match when the pane opened", before, lineOf("orchid") ?: -1f, 3f)
        compose.onNodeWithTag("workbench-close", useUnmergedTree = true).performClick()
        await { !shown("workbench-pane") }
        Thread.sleep(900)
        assertEquals("the match when the pane closed", before, lineOf("orchid") ?: -1f, 3f)
    } }

    /** Row 146: he stopped further up before Find. Code that opens and closes beside a match far from there does not take his place. */
    @Test fun hisPlaceBeforeFindIsBackWhenFindCloses() = animations("1") { wideChat { vm, fixture ->
        var word: String? = null
        findOrchid(vm, fixture) {
            var swipes = 0
            while (word == null && swipes++ < 6) {
                compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeDown(startY = height * .35f, endY = height * .75f, durationMillis = 600) }
                Thread.sleep(900)
                word = wordAtTheTop()
            }
        }
        assertTrue("the match is far above $word", word!!.substring(1).substringBefore("n").toInt() - TranscriptScrollProbe.state!!.firstVisibleItemIndex >= 3)
        openFoundCode()
        Thread.sleep(900)
        compose.onNodeWithTag("workbench-close", useUnmergedTree = true).performClick()
        await { !shown("workbench-pane") }
        Thread.sleep(900)
        compose.onNodeWithContentDescription("Close search").performClick()
        await { !shown("find-in-conversation") }
        assertFirst(word!!, "when Find closed")
    } }

    /** Row 100: the reply he follows fits the whole chat, but no longer beside the pane: it stands at its first line, and more words do not move it. */
    @Test fun aReplyTooLongBesideThePaneStandsAtItsFirstLine() = animations("1") { wideChat(live = "Here:") { vm, _ ->
        val list = TranscriptScrollProbe.state!!
        fun live() = compose.runOnIdle { list.layoutInfo.let { seen -> seen.visibleItemsInfo.first { it.key == "live" } to seen.viewportEndOffset - seen.afterContentPadding } }
        var words = 20
        fun text() = (0..words).joinToString(" ") { "w2n$it" }
        while (live().let { (row, room) -> row.size < room * .75f }) { assertTrue("the reply grows", words < 2_000); words += 10; write(vm, text()); Thread.sleep(250) }
        assertTrue("he follows the reply at its end", compose.runOnIdle { !list.canScrollForward })
        val pdf = "\n\nMEDIA:C:/synthetic-workspace/list.pdf\n"
        write(vm, text() + pdf)
        await { shown("workbench-pane") }
        Thread.sleep(900)
        assertTrue("the reply is longer than the chat beside the pane", live().let { (row, room) -> row.size > room })
        assertEquals("the first line is at the top", 0f, live().first.offset.toFloat(), 2f)
        write(vm, text() + pdf + "\nAnd ${text()}")
        Thread.sleep(900)
        assertEquals("the first line when more words came", 0f, live().first.offset.toFloat(), 2f)
    } }

    /** Row 146: a code card fills the view, with paragraphs above it that take more lines beside the pane. The card stays where it is. */
    @Test fun theCodeCardHeLooksAtStaysWhenThePaneOpens() = animations("1") {
        fun words(row: Int) = (0..60).joinToString(" ") { "w${row}n$it" }
        wideChat(answer = "${words(1)}\n\n${words(2)}\n\nThe list:\n\n${code(60)}", live = "Here:") { vm, _ ->
            val transcript = compose.onNodeWithTag("conversation-transcript")
            transcript.performTouchInput { swipeDown(durationMillis = 300) }
            Thread.sleep(700)
            compose.onNode(hasText("Show all lines", substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript"))).performScrollTo().performClick()
            await { lineOf("synthetic22") != null }
            fun away() = lineOf("synthetic22")!! - box("conversation-transcript").center.y
            var swipes = 0
            while (kotlin.math.abs(away()) > 120f && swipes++ < 12) {
                val by = Offset(0f, away().coerceIn(-300f, 300f) / 2)
                transcript.performTouchInput { swipe(center + by, center - by, durationMillis = 600) }
                Thread.sleep(500)
            }
            val view = box("conversation-transcript")
            val before = lineOf("synthetic22")!!
            assertTrue("the card fills the view $view: first line ${lineOf("synthetic1")}, last ${lineOf("synthetic60")}", lineOf("synthetic1")!! < view.top && lineOf("synthetic60")!! > view.bottom)
            write(vm, code(20, "next"))
            await { shown("workbench-pane") }
            Thread.sleep(900)
            assertEquals("the card when the pane opened", before, lineOf("synthetic22") ?: -1f, 3f)
            compose.onNodeWithTag("workbench-close", useUnmergedTree = true).performClick()
            await { !shown("workbench-pane") }
            Thread.sleep(900)
            assertEquals("the card when the pane closed", before, lineOf("synthetic22") ?: -1f, 3f)
        }
    }

    /** Row 146: he reads further up while the reply is written; the pane opens and closes around the line he reads. */
    @Test fun theLineBeingReadKeepsItsPlace() = animations("1") { wideChat(live = "Here:") { vm, fixture ->
        val word = readFurtherUp(vm, fixture)
        val before = lineOf(word)!!
        write(vm, code(20))
        await { shown("workbench-pane") }
        Thread.sleep(900)
        assertEquals("$word when the pane opened", before, lineOf(word) ?: -1f, 3f)
        compose.onNodeWithTag("workbench-close", useUnmergedTree = true).performClick()
        await { !shown("workbench-pane") }
        Thread.sleep(900)
        assertEquals("$word when the pane closed", before, lineOf(word) ?: -1f, 3f)
        // With his finger on the list it stands where he holds it, whatever comes beside the chat.
        compose.onNodeWithTag("conversation-transcript").performTouchInput { down(center); moveBy(Offset(0f, 120f)) }
        val held = transcriptTexts().first { "$word " in it.second.layoutInput.text.text }.first
        write(vm, code(20, "next"), stream = "run-next")
        await { shown("workbench-pane") }
        Thread.sleep(900)
        assertEquals("nothing scrolls under his finger", held, transcriptTexts().first { "$word " in it.second.layoutInput.text.text }.first, 3f)
        compose.onNodeWithTag("conversation-transcript").performTouchInput { up() }
    } }

    /** S4: the pane comes and goes beside the same chat, so what he opened in it stays open. */
    @Test fun anOpenedStepStaysOpenWhenThePaneComes() = animations("1") { wideChat(live = "Here:") { vm, fixture ->
        fixture.fill("chat-b", json("row_id" to 1, "role" to "user", "content" to "Synthetic question"),
            json("row_id" to 2, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-1", "function" to json("name" to "terminal", "arguments" to "{\"command\":\"synthetic\"}")))),
            json("row_id" to 3, "role" to "tool", "tool_name" to "terminal", "tool_call_id" to "call-1", "content" to "Synthetic result"),
            json("row_id" to 4, "role" to "assistant", "content" to "Synthetic answer"), json("row_id" to 5, "role" to "user", "content" to "And the code?"))
        show(vm, fixture, "chat-b")
        await { shown("tool-card") }
        Thread.sleep(600)
        compose.onNodeWithTag("tool-card").performTouchInput { click(topCenter + Offset(0f, 24.dp.toPx())) }
        await { shown("tool-card-details") }
        write(vm, code(20), stream = "run-b")
        await { shown("workbench-pane") }
        Thread.sleep(900)
        assertTrue("the step he opened is open beside the pane", shown("tool-card-details"))
        compose.onNodeWithTag("workbench-close", useUnmergedTree = true).performClick()
        await { !shown("workbench-pane") }
        assertTrue("and after it closed", shown("tool-card-details"))
    } }

    private fun picture(name: String) = java.io.File(requireNotNull(app.getExternalFilesDir("workbench")), "$name.png").outputStream().use {
        compose.waitForIdle()
        assertTrue(compose.onRoot().captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
    }

    private fun pictures(name: String) = listOf(sideways, upright).forEach { size -> listOf(true, false).forEach { night ->
        compose.runOnIdle { window.value = size; dark.value = night }
        Thread.sleep(900)
        picture("$name-${size.width.value.toInt()}-${if (night) "dark" else "light"}")
    } }

    /** Row 146: the owner's two unfolded windows, dark and light, in German; the reply has just ended. */
    @Test fun thePaneIsPictured() = animations("1") { wideChat(live = "Hier:", language = "de") { vm, fixture ->
        fixture.fill("chat-b", json("row_id" to 1, "role" to "user", "content" to "Schreib mir bitte ein Skript, das meine Urlaubsfotos nach Aufnahmemonat in Ordner sortiert."))
        show(vm, fixture, "chat-b", live = "Gerne.")
        val answer = """Gerne. Das Skript liest das Aufnahmedatum jeder Datei und verschiebt sie in den passenden Monatsordner:

```python
from datetime import datetime
from pathlib import Path
from shutil import move

SOURCE = Path("Urlaubsfotos")
TARGET = Path("Nach Monat")
ENDINGS = {".jpg", ".jpeg", ".png", ".heic"}


def month_of(photo: Path) -> str:
    taken = datetime.fromtimestamp(photo.stat().st_mtime)
    return taken.strftime("%Y-%m")


def sort_photos() -> int:
    moved = 0
    for photo in sorted(SOURCE.rglob("*")):
        if photo.suffix.lower() not in ENDINGS:
            continue
        folder = TARGET / month_of(photo)
        folder.mkdir(parents=True, exist_ok=True)
        move(photo, folder / photo.name)
        moved += 1
    return moved


if __name__ == "__main__":
    print(f"{sort_photos()} Fotos sortiert")
```

Führe es einmal mit einer Kopie des Ordners aus, dann siehst du vorher, ob die Benennung der Monatsordner für dich passt."""
        write(vm, answer.substringBeforeLast("```"), stream = "run-chat-b")
        Thread.sleep(900)
        end(vm, answer)
        Thread.sleep(900)
        pictures("code")
        assertTrue("the code is beside the chat", shown("workbench-code"))
    } }

    /** Row 146: a page opens beside the chat when its block is complete. */
    @Test fun aNewPageOpensAndIsPictured() = animations("1") { wideChat(live = "Hier:", language = "de") { vm, _ ->
        val answer = """Hier ist die Seite für euren Wochenplan:

```html
<!doctype html><html lang="de"><meta name="viewport" content="width=device-width"><style>
body{font:16px sans-serif;margin:24px;background:#fffaf0;color:#243} h1{font-size:24px} li{margin:10px 0}</style>
<h1>Wochenplan</h1><ul><li>Montag: Einkaufen</li><li>Mittwoch: Schwimmen</li><li>Freitag: Kino</li></ul></html>
```"""
        write(vm, answer.substringBeforeLast("```"))
        Thread.sleep(600)
        assertWholeChat("half a page")
        write(vm, answer)
        await { shown("workbench-page") }
        end(vm, answer)
        Thread.sleep(1_500)
        pictures("page")
        assertTrue("the page is beside the chat", shown("workbench-page"))
        // The page itself, not the box it scrolls in; its bubble may draw a small one too.
        fun pages(view: android.view.View): List<Int> = if (view is android.webkit.WebView) listOf(view.height) else (view as? android.view.ViewGroup)?.let { group -> (0 until group.childCount).flatMap { pages(group.getChildAt(it)) } }.orEmpty()
        val high = compose.runOnIdle { pages(compose.activity.window.decorView).max() }
        assertTrue("the page fills the pane: $high of ${box("workbench-pane").height}", high > box("workbench-pane").height * .75f)
    } }

    /** Row 146: a PDF Hermes delivers opens at its page; a name too long for the pane is cut before the X. */
    @Test fun aNewPdfOpensAtItsPage() = animations("1") { wideChat(live = "Hier:", language = "de") { vm, fixture ->
        val path = "C:/synthetic-workspace/Reisekostenabrechnung-Geschaeftsreise-Muenchen-Dezember-2026-Endfassung.pdf"
        fixture.downloads[path] = java.io.ByteArrayOutputStream().also { out ->
            android.graphics.pdf.PdfDocument().apply {
                val page = startPage(android.graphics.pdf.PdfDocument.PageInfo.Builder(595, 842, 1).create())
                val ink = android.graphics.Paint().apply { textSize = 26f }
                page.canvas.drawText("Reisekostenabrechnung", 60f, 90f, ink)
                ink.textSize = 14f
                listOf("Bahnfahrt" to "128,00", "Hotel, zwei Nächte" to "246,00", "Verpflegung" to "56,00", "Summe" to "430,00").forEachIndexed { row, (what, sum) ->
                    page.canvas.drawText(what, 60f, 150f + row * 28f, ink); page.canvas.drawText("$sum €", 440f, 150f + row * 28f, ink)
                }
                finishPage(page); writeTo(out); close()
            }
        }.toByteArray()
        write(vm, "Die Abrechnung ist fertig.\n\nMEDIA:$path\n")
        await { shown("workbench-pdf") }
        end(vm, "Die Abrechnung ist fertig.\n\nMEDIA:$path")
        await { compose.onAllNodes(hasTestTag("pdf-page-box") and hasAnyAncestor(hasTestTag("workbench-pdf")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("one page has nothing to turn to", !shown("pdf-next"))
        pictures("pdf")
        val pane = box("workbench-pane"); val close = box("workbench-close")
        assertTrue("the name is cut", mutableListOf<TextLayoutResult>().also { compose.onNodeWithTag("workbench-title", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(it) }.single().hasVisualOverflow)
        assertTrue("the X stands in the pane", close.right <= pane.right && box("workbench-title").right <= close.left + 1f)
    } }

    private fun beaconsChatIs(vm: BeaconViewModel, fixture: NativeExperienceFixture, id: String) = compose.runOnIdle {
        BeaconViewModel::class.java.getDeclaredMethod("writeBeaconSessionHandle", Scope::class.java, String::class.java).apply { isAccessible = true }.invoke(vm, fixture.scope, id)
        flow<AppState>(vm, "_ui").update { it.copy(tab = "Beacon") }
    }

    private fun bothChatsShowInAFrame(leavingPrivate: Boolean = false, toBeacon: Boolean = false): Boolean {
        var both = false
        withFixture(showSessions = false) { vm, fixture ->
            show(vm, fixture, "chat-a", privateChat = leavingPrivate)
            await { compose.onAllNodesWithTag("conversation-transcript").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            Thread.sleep(800)
            compose.waitForIdle()
            val area = compose.onNodeWithTag("conversation-transcript").fetchSemanticsNode().boundsInRoot
            // The first and the last quarter of the transcript, every fourth pixel.
            fun quarters(): List<IntArray> {
                val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                return listOf(0f, .75f).map { from ->
                    val left = (area.left + area.width * from).toInt()
                    val xs = left until (left + area.width / 4).toInt().coerceAtMost(bitmap.width) step 4
                    (area.top.toInt() until area.bottom.toInt().coerceAtMost(bitmap.height) step 4).flatMap { y -> xs.map { x -> bitmap.getPixel(x, y) } }.toIntArray()
                }
            }
            fun differs(a: IntArray, b: IntArray) = a.indices.count { at ->
                listOf(0, 8, 16).any { shift -> kotlin.math.abs((a[at] shr shift and 0xFF) - (b[at] shr shift and 0xFF)) > 40 }
            }
            compose.mainClock.autoAdvance = false
            try {
                val old = quarters()
                if (toBeacon) beaconsChatIs(vm, fixture, "chat-b")
                show(vm, fixture, "chat-b")
                val frames = (1..45).map { compose.mainClock.advanceTimeByFrame(); quarters() }
                val new = frames.last()
                val changed = (0..1).map { differs(new[it], old[it]) }
                assertTrue("the two chats must look different on both sides: $changed", changed.all { it > 20 })
                both = frames.any { differs(it[0], new[0]) * 3 < changed[0] && differs(it[1], old[1]) * 3 < changed[1] }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
        return both
    }

    @Test fun modelChipOpensTheGlassPickerScene() = withFixture(showSessions = false) { vm, _ ->
        await { compose.onAllNodesWithTag("composer-model-effort").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-model-effort").performClick()
        await { compose.onAllNodesWithTag("composer-choose-model").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-choose-model").performClick()
        await { vm.catalog.value == "Model & provider" && compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(compose.onAllNodesWithText("Model & provider").fetchSemanticsNodes().isNotEmpty())
        compose.onNodeWithContentDescription("Close picker").performClick()
        await { vm.catalog.value.isBlank() && compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty() }
        await { compose.onAllNodesWithTag("composer-model-effort").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Row 116: the chip's menu hangs over the message box, so a card that grows with the answer moves its first row up from under the finger. */
    @Test fun theModelChipsMenuStandsStillWhenItsChoicesArrive() = withFixture(showSessions = false) { vm, _ ->
        // The levels are asked for when the menu opens.
        openModelMenu()
        await { vm.data.value["picker:reasoning"]?.optJSONArray("options")?.let { it.length() > 1 } == true }
        val answer = vm.data.value.getValue("picker:reasoning")
        fun row() = with(compose.density) { compose.onNodeWithTag("composer-choose-model").fetchSemanticsNode().positionOnScreen.y.toDp().value }
        compose.runOnIdle { vm.storeData("picker:reasoning", org.json.JSONObject(answer.toString()).apply { remove("options") }) }
        await { compose.onAllNodesWithTag("composer-effort-slider").fetchSemanticsNodes().isEmpty() }
        compose.waitForIdle(); Thread.sleep(700)
        val waiting = row()
        compose.runOnIdle { vm.storeData("picker:reasoning", answer) }
        await { compose.onAllNodesWithTag("composer-effort-slider").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle(); Thread.sleep(700)
        assertEquals("dp on the screen of the row Model & provider", waiting, row(), .5f)
    }

    /** Row 475: from the tap on "Model & provider" to the standing panel, frame by frame: one line of title, no menu over it, out of the chip's place. */
    @Test fun theModelPanelGrowsOutOfItsChipWithoutTheMenuOverIt() = withFixture(showSessions = false) { vm, _ ->
        val chip = openModelMenu()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithTag("composer-choose-model").performClick()
            val panels = (1..40).mapNotNull { frame ->
                compose.mainClock.advanceTimeByFrame()
                if (compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty()) return@mapNotNull null
                assertTrue("frame $frame: the menu lies over the panel", compose.onAllNodesWithTag("glass-menu-surface").fetchSemanticsNodes().isEmpty())
                assertEquals("frame $frame: the title's lines", 1, titleLines())
                panelBox().takeIf { it.width > 0f }
            }
            val end = panels.last()
            assertTrue("it grows: ${panels.map { it.width }}", panels.count { it.width < end.width * .9f } >= 3)
            for (box in panels) {
                assertEquals("its lower edge stands still", end.bottom, box.bottom, 2f)
                val size = box.width / end.width
                // The one point that does not move while the panel grows.
                if (size in .1f..0.8f) assertEquals("it comes out of the chip", chip, (box.center.x - end.center.x * size) / (1f - size), 12f)
            }
            compose.onNodeWithContentDescription("Close picker").performClick()
            repeat(5) { compose.mainClock.advanceTimeByFrame() }
            assertTrue("X turns it round", panelBox().width < end.width)
        } finally {
            compose.mainClock.autoAdvance = true
        }
        await { vm.catalog.value.isBlank() && compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun theModelPanelStandsInItsFirstFrameWithStillAnimations() = animations("0") {
        withFixture(showSessions = false) { _, _ ->
            openModelMenu()
            compose.mainClock.autoAdvance = false
            try {
                compose.onNodeWithTag("composer-choose-model").performClick()
                val panels = (1..20).mapNotNull {
                    compose.mainClock.advanceTimeByFrame()
                    if (compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty()) null else panelBox()
                }
                assertEquals("the first frame is the last one", panels.last(), panels.first())
                assertTrue("and it has its size", panels.first().width > 200f)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /** Opens the chip's menu; the chip's middle, from the left. */
    private fun openModelMenu(): Float {
        await { compose.onAllNodesWithTag("composer-model-effort").fetchSemanticsNodes().isNotEmpty() }
        val chip = box("composer-model-effort").center.x
        compose.onNodeWithTag("composer-model-effort").performClick()
        await { compose.onAllNodesWithTag("composer-choose-model").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        return chip
    }

    /** As it is drawn: getUnclippedBoundsInRoot has the size before the scale. */
    private fun panelBox() = box("glass-model-sheet")

    private fun titleLines() = mutableListOf<TextLayoutResult>().also { found ->
        compose.onNode(hasText("Model & provider") and hasAnyAncestor(hasTestTag("glass-model-sheet")), useUnmergedTree = true)
            .fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(found) }.single().lineCount

    @Test fun historyRowOpensItsChatWithStillAnimations() = animations("0") {
        withFixture(showSessions = true) { vm, _ ->
            await { compose.onAllNodesWithTag("history-row:chat-b").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("history-row:chat-b").performScrollTo().performClick()
            await { vm.chat.value.sessionId == "chat-b" }
            compose.waitForIdle()
            await { compose.onAllNodesWithTag("chat-header-title").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("chat-header-title").assertTextContains("Reading list")
        }
    }

    @Test fun activitySheetRevealsItsTitleAndFirstEntryRows() {
        val activity = BackgroundActivitySummary(
            agents = 1, available = true,
            items = listOf(
                BackgroundActivityItem("agent:scene-1", "agent", "Synthetic helper", "Running", steps = 1, lastTool = "web_search"),
                BackgroundActivityItem("process:scene-2", "process", "Synthetic process", "Running"),
            ),
        )
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    BeaconScene(Modifier.fillMaxSize()) {
                        ChatActivitySheet(activity = activity, onDismiss = {})
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("chat-activity-title").assertIsDisplayed()
        compose.onNodeWithText("Synthetic helper").assertExists()
        compose.onNodeWithText("Synthetic process").assertExists()
        assertTrue("the synthetic sheet uses a real window", compose.onAllNodesWithContentDescription("Close background activity").fetchSemanticsNodes().isNotEmpty())
    }
}

