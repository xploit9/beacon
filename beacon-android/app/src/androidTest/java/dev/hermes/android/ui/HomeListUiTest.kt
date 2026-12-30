package dev.hermes.android.ui

import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.DeferredChat
import dev.hermes.android.Message
import dev.hermes.android.core.json
import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/** Row 147: the chat list as the folded phone's home page. */
class HomeListUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val start = System.currentTimeMillis() / 1000 - 600

    private fun show(vm: BeaconViewModel, width: Float = 360f, height: Float = 740f, cold: Boolean = false) = compose.setContent {
        CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width, height)) {
            NativeLocalization("en") { BeaconTheme(dark = true) { Box(Modifier.requiredSize(width.dp, height.dp)) { BeaconRoot(vm, coldStart = cold) } } }
        }
    }

    /** One saved chat with these replies, the newest [age] seconds after [start]. */
    private fun chat(vm: BeaconViewModel, age: Long, vararg replies: String) {
        vm.chatFlow.update { it.copy(projectionReady = true, messages = replies.mapIndexed { i, text -> Message("row-$i", "assistant", text, sessionId = "home-chat", recordedAt = start + i) }) }
        vm.appFlow.update { it.copy(sessions = listOf(json("session_id" to "home-chat", "title" to "Synthetic trip", "profile" to "default", "source" to "android",
            "message_count" to replies.size, "started_at" to start.toDouble(), "last_active" to (start + age).toDouble()))) }
    }

    private fun unread() = compose.onAllNodes(hasTestTag("unread-dot") and hasAnyAncestor(hasTestTag("history-row:home-chat")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun withHome(width: Float = 360f, height: Float = 740f, test: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("home-chat", "Synthetic trip", scoped = true)
            vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = true, restoringSession = false, launchRestore = false) }
        }
        chat(vm, 0, "First reply")
        show(vm, width, height)
        compose.waitUntil(10_000) { "default" in vm.glanceLoadedProfiles.value }
        // As on a phone in use: everything after its first start counts as new.
        compose.runOnIdle { vm.stateFlowNamed<ChatGlances>("_glances").update { it.copy(base = it.base + ("default" to 1L), rows = emptyMap()) } }
        test(vm)
    }

    @Test fun aChatUnderTheListStaysUnreadUntilItIsOnScreen() = withHome { vm ->
        fun seen() = vm.glances.value.rows["default:home-chat"]?.seen ?: 0L
        compose.waitUntil(10_000) { unread() }
        compose.mainClock.advanceTimeBy(1_000)
        assertEquals("nobody has looked at it", 0L, seen())

        compose.runOnIdle { vm.toggleSessions(false) }
        compose.waitUntil(10_000) { seen() >= start * 1_000 }
        compose.runOnIdle { vm.toggleSessions(true) }
        compose.waitUntil(10_000) { !unread() }

        // Hermes moves the row's time a little after the reply: still read.
        chat(vm, 3, "First reply")
        compose.waitUntil(10_000) { seen() >= (start + 3) * 1_000 }
        compose.waitForIdle()
        assertTrue("a chat just read turned unread", !unread())

        chat(vm, 60, "First reply", "Second reply")
        compose.waitUntil(10_000) { unread() }
        assertEquals("only what was on screen is read", (start + 3) * 1_000, seen())
        compose.waitUntil(10_000) { vm.glances.value.rows["default:home-chat"]?.preview == "Second reply" }
        compose.onNodeWithTag("history-folder:unread").assert(hasText("1", substring = true) or hasAnyDescendant(hasText("1", substring = true)))

        // Read, then answered again in the very same words: a new reply all the same.
        compose.runOnIdle { vm.toggleSessions(false) }
        compose.waitUntil(10_000) { seen() >= (start + 60) * 1_000 }
        compose.runOnIdle { vm.toggleSessions(true) }
        compose.waitUntil(10_000) { !unread() }
        chat(vm, 120, "First reply", "Second reply", "Second reply")
        compose.waitUntil(10_000) { unread() }
        assertEquals("the repeated reply counts as read", (start + 60) * 1_000, seen())
    }

    /** The list goes with the tap, the other chat stands there a moment later: what came out in between was not read. */
    @Test fun aTapOnAnotherChatLeavesTheOneUnderTheListUnread() = withHome { vm ->
        val app = compose.activity.applicationContext as dev.hermes.android.BeaconApplication
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        compose.waitUntil(10_000) { unread() }
        val store = CoroutineScope(Dispatchers.IO).launch { app.cache.edit { held.complete(Unit); release.await() } }
        try {
            compose.waitUntil(5_000) { held.isCompleted }
            compose.runOnIdle { vm.openConversation(json("session_id" to "other-chat", "title" to "Another trip", "profile" to "default")) }
            compose.waitUntil(5_000) { !vm.ui.value.showSessions }
            compose.mainClock.advanceTimeBy(1_000)
            assertEquals("the switch is held", "home-chat", vm.chat.value.sessionId)
            assertEquals("nobody has read it", 0L, vm.glances.value.rows["default:home-chat"]?.seen ?: 0L)
        } finally { release.complete(Unit); runBlocking { store.join() } }
        compose.waitUntil(10_000) { vm.chat.value.sessionId == "other-chat" }
        compose.runOnIdle { vm.toggleSessions(true) }
        compose.waitUntil(10_000) { unread() }
        assertEquals("nobody has read it", 0L, vm.glances.value.rows["default:home-chat"]?.seen ?: 0L)
    }

    private fun back() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }

    private fun assertHome(vm: BeaconViewModel) {
        compose.waitUntil(5_000) { vm.ui.value.showSessions && vm.ui.value.tab in setOf("Chat", "Beacon") }
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        compose.onNodeWithTag("message-input").assertIsNotDisplayed()
        assertFalse("Back at home leaves Beacon", compose.runOnIdle { compose.activity.onBackPressedDispatcher.hasEnabledCallbacks() })
    }

    @Test fun aChatOpensFromHomeAndItsArrowAndBackReturnThere() = withHome { vm ->
        assertHome(vm)
        repeat(2) { time ->
            compose.onNodeWithTag("history-row:home-chat").performClick()
            compose.waitUntil(5_000) { !vm.ui.value.showSessions }
            compose.onNodeWithTag("message-input").assertIsDisplayed()
            compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
            compose.onNode(hasContentDescription("Back") and hasAnyAncestor(hasTestTag("navigation-toggle")), useUnmergedTree = true).assertExists()
            if (time == 0) compose.onNodeWithTag("navigation-toggle").performClick() else back()
            assertHome(vm)
        }
    }

    /** The list shows under the swiped chat; a swipe taken back leaves nothing of it. */
    @Test fun aSwipeBackShowsHomeUnderTheChat() = withHome { vm ->
        compose.runOnIdle { vm.toggleSessions(false) }
        compose.waitForIdle()
        val dispatcher = compose.activity.onBackPressedDispatcher
        fun swipe(progress: Float) = BackEventCompat(progress * 300f, 300f, progress, BackEventCompat.EDGE_LEFT)
        val rest = compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left
        repeat(2) { time ->
            compose.runOnIdle { dispatcher.dispatchOnBackStarted(swipe(0f)) }
            compose.runOnIdle { dispatcher.dispatchOnBackProgressed(swipe(.4f)) }
            compose.waitForIdle()
            compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
            // Only the centre of the avatar: the presence ring stays visible even without the mark.
            val mark = compose.onNode(hasTestTag("beacon-presence-mark") and hasAnyAncestor(hasTestTag("navigation-beacon")),
                useUnmergedTree = true).captureToImage().asAndroidBitmap()
            assertTrue("the Beacon mark shows while Back is held", (mark.height / 3 until 2 * mark.height / 3).any { y ->
                (mark.width / 3 until 2 * mark.width / 3).any { x -> android.graphics.Color.red(mark.getPixel(x, y)) > 160 }
            })
            assertTrue("the chat follows the finger", compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left > rest + 100.dp)
            if (time == 0) {
                compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
                compose.waitForIdle()
                compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
                assertEquals(rest.value, compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left.value, 1f)
            } else back()
        }
        assertHome(vm)
        compose.runOnIdle { vm.toggleSessions(false) }
        compose.waitForIdle()
        assertEquals("the chat comes back to its place", rest.value, compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left.value, 1f)
    }

    /** The swipe that opened the drawer goes home now; a short one, and one that a wide block takes, do not. */
    @Test fun aSwipeRightInsideAChatGoesHome() = withHome { vm ->
        chat(vm, 0, "First reply", "```\n" + "a wide line ".repeat(30) + "\n```")
        compose.runOnIdle { vm.toggleSessions(false) }
        compose.waitForIdle()
        fun swipe(from: Float, to: Float, millis: Long) {
            // Above the messages, which stand at the bottom: on one of them the swipe is a reply.
            compose.onNodeWithTag("beacon-tab-body").performTouchInput { swipe(percentOffset(from, .3f), percentOffset(to, .3f), millis) }
            compose.waitForIdle()
        }
        val rest = compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left
        swipe(.3f, .45f, 1_000)
        assertFalse("a short, slow swipe", vm.ui.value.showSessions)
        assertEquals("and the chat is back in its place", rest.value, compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left.value, 1f)
        // The list behind the chat has the same words in its row, and the line itself is far wider than the screen.
        fun swipeBlock(from: Float, to: Float) {
            val seen = compose.onNode(hasText("a wide line", substring = true) and hasAnyAncestor(hasTestTag("conversation-transcript")), useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            val body = compose.onNodeWithTag("beacon-tab-body").fetchSemanticsNode().boundsInRoot
            fun at(part: Float) = androidx.compose.ui.geometry.Offset(seen.left + seen.width * part, seen.center.y) - body.topLeft
            compose.onNodeWithTag("beacon-tab-body").performTouchInput { swipe(at(from), at(to), 200) }
            compose.waitForIdle()
        }
        swipeBlock(.9f, .1f)
        swipeBlock(.1f, .9f)
        assertFalse("the block scrolled", vm.ui.value.showSessions)
        swipe(.2f, .9f, 900)
        assertHome(vm)
        compose.runOnIdle { vm.toggleSessions(false) }
        compose.waitForIdle()
        assertEquals(rest.value, compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left.value, 1f)
    }

    /** What takes a swipe itself keeps it to its end, also where it has nothing left to scroll. */
    @Test fun aTableAStripOfFilesAndSwipeToReplyWinOverTheSwipeHome() = withHome { vm ->
        val columns = 1..8
        chat(vm, 0, "A reply to quote", columns.joinToString("|", "|", "|") { "Column number $it" } + "\n" + columns.joinToString("|", "|", "|") { "---" } + "\n" + columns.joinToString("|", "|", "|") { "Cell number $it" })
        compose.runOnIdle {
            vm.stateFlowNamed<List<org.json.JSONObject>>("_attachments").value = (1..6).map { json("name" to "Synthetic notes $it.pdf", "mime" to "application/pdf") }
            vm.toggleSessions(false)
        }
        compose.waitForIdle()
        val rest = compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left
        fun swipeOver(tag: String) {
            compose.onNodeWithTag(tag, useUnmergedTree = true).performTouchInput {
                val from = androidx.compose.ui.geometry.Offset(minOf(40.dp.toPx(), width / 2f), height / 2f)
                swipe(from, from + androidx.compose.ui.geometry.Offset(260.dp.toPx(), 0f), 400)
            }
            compose.waitForIdle()
            assertFalse("$tag keeps its swipe", vm.ui.value.showSessions)
            assertEquals("and the chat did not move for $tag", rest.value, compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left.value, 1f)
        }
        swipeOver("table-cell:1:0")
        compose.onNodeWithTag("reply-bar").assertDoesNotExist()
        swipeOver("composer-attachments")
        swipeOver("message-row:row-0")
        compose.onNodeWithTag("reply-bar").assertIsDisplayed()
    }

    /** What the owner sees half way: the chat still there for a chat, gone at once for a private one. */
    @Test fun aPrivateChatIsNotInTheMoveHome() = withHome { vm ->
        assumeTrue("only with motion", android.animation.ValueAnimator.areAnimatorsEnabled())
        fun chatThereHalfWay(): Boolean {
            compose.runOnIdle { vm.toggleSessions(false) }
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.mainClock.advanceTimeBy(128)
                compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
                return runCatching { compose.onNodeWithTag("message-input").assertIsDisplayed() }.isSuccess
            } finally { compose.mainClock.autoAdvance = true }
        }
        assertTrue(chatThereHalfWay())
        vm.chatFlow.update { it.copy(privateChat = true) }
        assertFalse(chatThereHalfWay())
    }

    /** Row 147: a private chat has no row of its own in the list, so home leads back to it while it holds something. */
    @Test fun homeLeadsBackToAPrivateChat() = withHome { vm ->
        val row = hasText("Private chat") and hasClickAction() and hasAnyAncestor(hasTestTag("navigation-menu"))
        compose.onNode(row).assertDoesNotExist()
        vm.chatFlow.update { it.copy(privateChat = true, title = "Synthetic secret", messages = emptyList()) }
        compose.waitForIdle()
        compose.onNode(row).assertDoesNotExist()
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue("Synthetic words")) }
        compose.waitForIdle()
        compose.onNode(row).assertIsDisplayed()
        compose.runOnIdle { vm.composer(androidx.compose.ui.text.input.TextFieldValue()) }
        vm.chatFlow.update { it.copy(messages = listOf(Message("secret", "assistant", "Synthetic private reply", sessionId = "home-chat", recordedAt = start))) }
        compose.waitForIdle()
        compose.onNode(row).assertIsDisplayed().assertTextEquals("Private chat").assertHeightIsAtLeast(48.dp)
        assertTrue("it is the first thing of the list", compose.onNode(row).getUnclippedBoundsInRoot().bottom <= compose.onNodeWithTag("navigation-new-chat").getUnclippedBoundsInRoot().top)
        compose.onNode(row).performClick()
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
        compose.waitForIdle()
        compose.onNodeWithTag("message-input").assertIsDisplayed()
        back()
        compose.waitUntil(5_000) { vm.ui.value.showSessions }
        vm.chatFlow.update { it.copy(privateChat = false) }
        compose.waitForIdle()
        compose.onNode(row).assertDoesNotExist()
    }

    private fun started(width: Float, paused: Boolean = false, cold: Boolean = false, saved: Boolean = true, test: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("home-chat", "Synthetic trip", scoped = true)
            vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = false, restoringSession = false, launchRestore = false) }
            if (saved) chat(vm, 0, "First reply")
            vm.startsHome = true
        }
        if (paused) compose.mainClock.autoAdvance = false
        try { show(vm, width, 740f, cold); test(vm) } finally { compose.mainClock.autoAdvance = true }
    }

    private fun restoringHome(test: (BeaconViewModel) -> Unit) = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("home-chat", "Synthetic trip", scoped = true)
            vm.appFlow.update { it.copy(authenticated = false, connected = true, setupWizard = false, setupComplete = true,
                tab = "Chat", restoringSession = true, launchRestore = true) }
            vm.startsHome = true
        }
        show(vm, cold = true)
        test(vm)
    }

    private fun finishRestore(vm: BeaconViewModel) = compose.runOnIdle {
        vm.appFlow.update { it.copy(authenticated = true, restoringSession = false, initialChatReady = true) }
    }

    @Test fun anIconStartShowsHomeBeforeRowsAndRowsBeforeTheCoveredChat() = restoringHome { vm ->
        compose.onNodeWithTag("session-restore").assertDoesNotExist()
        compose.onNodeWithTag("navigation-new-chat").assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithTag("beacon-card-call").assertIsEnabled()
        compose.onNodeWithTag("navigation-tiles").assertIsDisplayed()
        compose.onNodeWithTag("navigation-beacon").assertIsDisplayed()
        compose.onNodeWithTag("history-search-toggle").assertIsDisplayed()
        compose.onNodeWithText("No chats here").assertDoesNotExist()
        compose.onNodeWithTag("beacon-offline-banner").assertDoesNotExist()
        compose.onNodeWithTag("message-input").assertDoesNotExist()
        chat(vm, 0, "First reply")
        compose.onNodeWithTag("history-row:home-chat").assertIsDisplayed().performClick()
        compose.onNodeWithTag("message-input").assertDoesNotExist()
        finishRestore(vm)
        compose.onNodeWithTag("message-input").assertIsDisplayed()
        assertEquals("home-chat", vm.chat.value.sessionId)
    }

    @Test fun aTileTappedDuringRestoreOpensWhenTheAccountIsReady() = restoringHome { vm ->
        compose.onNodeWithTag("navigation-settings").performClick()
        assertTrue(vm.ui.value.showSessions)
        finishRestore(vm)
        compose.waitUntil(5_000) { vm.ui.value.tab == "More" && !vm.ui.value.showSessions }
    }

    @Test fun aSearchTypedBeforeTheSavedRowsSurvivesRestore() = restoringHome { vm ->
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.onNodeWithTag("history-search").performTextInput("trip")
        chat(vm, 0, "First reply")
        finishRestore(vm)
        compose.onNodeWithTag("history-search").assertTextContains("trip")
    }

    @Test fun aQueuedHomeActionRunsOnceAndDoesNotSurviveSignOut() = restoringHome { vm ->
        var taps = 0
        compose.runOnIdle { vm.afterHomeRestore { taps += 100 } }
        back()
        compose.runOnIdle { assertTrue(vm.homeTap == null) }
        compose.runOnIdle {
            vm.afterHomeRestore { taps += 10 }
            repeat(2) { vm.afterHomeRestore { taps++ } }
        }
        assertEquals(0, taps)
        finishRestore(vm)
        compose.runOnIdle {
            assertEquals(1, taps)
            vm.appFlow.update { it.copy(restoringSession = true, launchRestore = true) }
            vm.afterHomeRestore { taps++ }
            vm.appFlow.update { it.copy(connected = false, authenticated = false, restoringSession = false, setupWizard = true) }
        }
        compose.runOnIdle { assertEquals(1, taps) }
    }

    @Test fun aStartFromTheIconOpensOnHomeOnce() = started(360f) { vm ->
        assertHome(vm)
        assertTrue("its live reads wait for the start's own", vm.startReading.value)
        compose.runOnIdle { vm.toggleSessions(false); vm.startHome(folded = true) }
        assertFalse("the lock or a turned phone does not go home again", vm.ui.value.showSessions)
    }

    private fun present(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun framesUntil(tag: String) = compose.waitUntil(10_000) {
        present(tag).also { if (!it) compose.mainClock.advanceTimeByFrame() }
    }

    @Test fun aColdOpeningShowsTheRowBeforeTheCoveredChat() = started(360f, paused = true, cold = true) { _ ->
        assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        compose.onNodeWithTag("beacon-opening").assertExists()
        val title = compose.onNode(hasText("Synthetic trip") and hasAnyAncestor(hasTestTag("history-row:home-chat")),
            useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val frame = compose.onRoot().captureToImage().asAndroidBitmap()
        // Capture the whole window so an opaque sibling would hide the bright title.
        assertTrue("the saved title shows through the opening", (title.top.toInt() until title.bottom.toInt()).any { y ->
            (title.left.toInt() until title.right.toInt()).any { x -> android.graphics.Color.green(frame.getPixel(x, y)) > 120 }
        })
        compose.waitUntil(5_000) {
            compose.onNodeWithTag("message-input").assertDoesNotExist()
            val opening = present("beacon-opening")
            if (opening) compose.mainClock.advanceTimeByFrame()
            !opening
        }
        framesUntil("message-input")
    }

    @Test fun aTapThroughTheColdOpeningOpensTheRow() = started(360f, paused = true, cold = true) { vm ->
        assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        compose.onNodeWithTag("beacon-opening").assertExists()
        compose.onNodeWithTag("message-input").assertDoesNotExist()
        compose.onNodeWithTag("history-row:home-chat").performTouchInput { click() }
        compose.mainClock.advanceTimeByFrame()
        assertFalse(vm.ui.value.showSessions)
        compose.onNodeWithTag("message-input").assertIsDisplayed()
    }

    @Test fun theCoveredChatKeepsItsCompositionWhenShown() {
        var covered by mutableStateOf(true)
        var builds = 0
        compose.setContent {
            DeferredChat(covered, ready = true) {
                val instance = remember { ++builds }
                Box(Modifier.fillMaxSize().testTag("chat-$instance"))
            }
        }
        compose.onNodeWithTag("chat-1").assertExists()
        compose.runOnIdle { covered = false }
        compose.onNodeWithTag("chat-1").assertIsDisplayed()
        assertEquals(1, builds)
    }

    @Test fun aColdUnfoldedStartShowsTheChatThroughTheOpening() = started(724f, paused = true, cold = true) { _ ->
        assumeTrue(android.animation.ValueAnimator.areAnimatorsEnabled())
        compose.onNodeWithTag("beacon-opening").assertExists()
        compose.onNodeWithTag("message-input").assertIsDisplayed()
    }

    @Test fun anEmptyHomeStillBuildsItsChat() = started(360f, paused = true, saved = false) { _ ->
        compose.onNodeWithTag("history-row:home-chat").assertDoesNotExist()
        framesUntil("message-input")
    }

    @Test fun aStartFromTheIconDrawsHomeBeforeBuildingItsCoveredChat() = started(360f, paused = true) { _ ->
        framesUntil("history-row:home-chat")
        compose.onNodeWithTag("history-row:home-chat").assertIsDisplayed()
        compose.onNodeWithTag("message-input").assertDoesNotExist()
        framesUntil("message-input")
        compose.onNodeWithTag("message-input").assertExists()
    }

    @Test fun aTapOnAHomeRowBeforeTheDeferredChatBuildsOpensIt() = started(360f, paused = true) { vm ->
        framesUntil("history-row:home-chat")
        compose.mainClock.advanceTimeByFrame() // Let the drawn list start the paused slot.
        compose.onNodeWithTag("message-input").assertDoesNotExist()
        compose.onNodeWithTag("history-row:home-chat").performClick()
        compose.mainClock.advanceTimeByFrame()
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
        compose.onNodeWithTag("message-input").assertIsDisplayed()
    }

    /** Behind Beacon's lock the app connects first: what the list waits for has ended, and nothing would tell it so. */
    @Test fun aStartWhoseReadsHaveEndedDoesNotHoldTheListsOwn() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            BeaconViewModel::class.java.getDeclaredField("startupJob").apply { isAccessible = true }.set(vm, kotlinx.coroutines.Job().apply { complete() })
            vm.startsHome = true
            vm.startHome(folded = true)
        }
        assertTrue(vm.ui.value.showSessions)
        assertFalse("the live reads would never start", vm.startReading.value)
    }

    @Test fun unfoldedAStartOpensTheChat() = started(724f) { vm ->
        compose.waitForIdle()
        assertFalse(vm.ui.value.showSessions)
        assertFalse(vm.startReading.value)
    }

    @Test fun setupEndsInTheFirstChatNotAtHome() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.appFlow.update { it.copy(authenticated = false, setupWizard = true, restoringSession = false, launchRestore = false) }
            vm.startsHome = true
        }
        show(vm)
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
    }

    @Test fun homeStaysHomeWhenThePhoneIsTurned() = withHome(740f, 360f) { vm ->
        assertHome(vm)
        assertTrue("lines stay short", compose.onNodeWithTag("home-list").getUnclippedBoundsInRoot().run { right - left } <= 640.dp)
    }

    @Test fun backFromAPageGoesWhereItWasOpened() = withHome { vm ->
        for (tile in listOf("settings", "schedules")) {
            compose.onNodeWithTag("navigation-$tile").performClick()
            compose.waitUntil(5_000) { !vm.ui.value.showSessions && vm.ui.value.tab !in setOf("Chat", "Beacon") }
            back()
            assertHome(vm)
        }
        for (tab in listOf("Chat", "Beacon")) for (page in listOf("Spaces", "Tasks", "Providers & models", "A page of an older Beacon")) {
            val pageTab = if (page in setOf("Spaces", "Tasks")) page else "More"
            compose.runOnIdle { vm.tab(tab); if (pageTab == "More") vm.more(page) else vm.tab(page) }
            compose.waitUntil(5_000) { vm.ui.value.tab == pageTab }
            compose.waitForIdle()
            back()
            try { compose.waitUntil(5_000) { vm.ui.value.tab == tab } }
            catch (e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("Back from $page opened in $tab stays on ${vm.ui.value.tab}/${vm.ui.value.morePage}, list ${vm.ui.value.showSessions}", e) }
            assertFalse("$page was opened inside $tab", vm.ui.value.showSessions)
        }
    }

    /** Signed out, home stays the root: Back from a page leads there, and the open chat is one tap away with its unsent words. */
    @Test fun signedOutBackGoesHomeAndTheOpenChatOpens() = withHome { vm ->
        compose.runOnIdle { vm.appFlow.update { it.copy(authenticated = false, connected = false, signInLapsed = true) } }
        compose.runOnIdle { vm.tab("Tasks") }
        compose.waitForIdle()
        back()
        assertHome(vm)
        compose.onNodeWithTag("history-row:home-chat").performClick()
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
        assertEquals("home-chat", vm.chat.value.sessionId)
        compose.onNodeWithTag("message-input").assertIsDisplayed()
    }

    @Test fun whatIsOpenInACoveredChatDoesNotTakeBack() = withHome { vm ->
        compose.runOnIdle { vm.toggleSessions(false) }
        compose.onNodeWithTag("message-input").performClick()
        compose.onNodeWithTag("message-input").performTextInput("/")
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("composer-command-list").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("navigation-toggle").performClick()
        assertHome(vm)
    }

    /** Beacon lives on through a fold, so the list's old and new places meet for a moment. */
    @Test fun unfoldingAndFoldingAtHomeAndInAChatKeepsBeacon() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("home-chat", "Synthetic trip", scoped = true)
            vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = true, restoringSession = false, launchRestore = false) }
        }
        chat(vm, 0, "First reply")
        var size by androidx.compose.runtime.mutableStateOf(360f to 740f)
        compose.setContent {
            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(size.first, size.second)) {
                NativeLocalization("en") { BeaconTheme(dark = true) { Box(Modifier.requiredSize(size.first.dp, size.second.dp)) { BeaconRoot(vm) } } }
            }
        }
        for (open in listOf("home", "search", "chat", "page")) for (wide in listOf(724f to 784f, 1300f to 900f)) {
            compose.runOnIdle { vm.tab("Chat"); vm.toggleSessions(true) }
            compose.waitForIdle()
            when (open) {
                "search" -> { compose.onNodeWithTag("history-search-toggle").performScrollTo().performClick(); compose.onNodeWithTag("history-search").performTextInput("trip") }
                "chat" -> compose.runOnIdle { vm.toggleSessions(false) }
                "page" -> compose.runOnIdle { vm.tab("Tasks") }
            }
            compose.waitForIdle()
            for (next in listOf(wide, 360f to 740f)) {
                compose.runOnIdle { size = next }
                compose.waitForIdle()
                val lists = compose.onAllNodesWithTag("navigation-menu").fetchSemanticsNodes().size
                assertTrue("$lists lists at $next with $open", lists <= 1)
                assertEquals("$open at $next", "home-chat", vm.chat.value.sessionId)
                assertEquals("$open at $next", if (open == "page") "Tasks" else "Chat", vm.ui.value.tab)
                if (open == "chat" || open == "page") assertFalse("the list came over the $open at $next", vm.ui.value.showSessions)
            }
            // The words stay through both folds, and Back clears them; an empty search closes with its field.
            if (open == "search") { compose.onNodeWithTag("history-search").assertTextContains("trip"); back(); compose.waitForIdle() }
        }
    }

    /** A real fold makes the screen anew: where they were in the list, and what they searched for, is still there. */
    @Test fun foldingAndUnfoldingAtHomeKeepsThePlaceInTheListAndTheSearch() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("home-chat", "Synthetic trip", scoped = true)
            vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = true, restoringSession = false, launchRestore = false,
                sessions = List(40) { n -> json("session_id" to "trip-$n", "title" to "Synthetic trip $n", "profile" to "default", "source" to "android", "message_count" to 1,
                    "started_at" to (start - n * 60).toDouble(), "last_active" to (start - n * 60).toDouble()) }) }
        }
        var folded = true
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val (width, height) = if (folded) 360f to 740f else 724f to 784f
            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width, height)) {
                NativeLocalization("en") { BeaconTheme(dark = true) { Box(Modifier.requiredSize(width.dp, height.dp)) { BeaconRoot(vm) } } }
            }
        }
        fun turn() { folded = !folded; restoration.emulateSavedInstanceStateRestore(); compose.waitForIdle() }
        compose.onNodeWithTag("navigation-menu").performScrollToNode(hasTestTag("history-row:trip-30"))
        repeat(2) {
            turn()
            compose.onNodeWithTag("history-row:trip-30").assertIsDisplayed()
        }
        compose.onNodeWithTag("navigation-menu").performScrollToNode(hasTestTag("history-search-toggle"))
        compose.onNodeWithTag("history-search-toggle").performClick()
        compose.onNodeWithTag("history-search").performTextInput("trip 7")
        repeat(2) {
            turn()
            compose.onNodeWithTag("history-search").assertTextContains("trip 7")
        }
        back()
        compose.waitForIdle()
        compose.onNodeWithTag("history-search").assertDoesNotExist()
        assertFalse("Back in the search left Beacon", compose.activity.isFinishing)
    }

    /** The chats stand beside Settings on a wide screen: after folding, Settings is still there. */
    @Test fun foldingKeepsThePageBesideThePinnedList() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("home-chat", "Synthetic trip", scoped = true)
            vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "More", morePage = "", showSessions = true, restoringSession = false, launchRestore = false) }
        }
        var folded = false
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            val (width, height) = if (folded) 360f to 740f else 1300f to 900f
            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width, height)) {
                NativeLocalization("en") { BeaconTheme(dark = true) { Box(Modifier.requiredSize(width.dp, height.dp)) { BeaconRoot(vm) } } }
            }
        }
        compose.waitForIdle()
        assertEquals(NavigationLayout.Beside, vm.navigationLayout.value)
        folded = true
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertEquals("More", vm.ui.value.tab)
        assertFalse(vm.ui.value.showSessions)
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
    }

    /** Row 149: held half open, the list and the chat have a page each until the owner sends the list away or opens the phone. */
    @Test fun heldHalfOpenTheListStandsBesideTheChat() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("home-chat", "Synthetic trip", scoped = true)
            vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = false, restoringSession = false, launchRestore = false) }
        }
        chat(vm, 0, "First reply")
        val hold = FoldHold()
        compose.setContent {
            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(724f, 784f), LocalFoldHold provides hold) {
                NativeLocalization("en") { BeaconTheme(dark = true) { Box(Modifier.requiredSize(724.dp, 784.dp)) { BeaconRoot(vm) } } }
            }
        }
        fun hold() = compose.runOnIdle { hold.spine = 362 * compose.density.density; hold.flat(); hold.angle(110f, 0); hold.rest(900) }
        fun assertBook() {
            compose.waitForIdle()
            val list = compose.onNodeWithTag("beacon-persistent-navigation").getUnclippedBoundsInRoot()
            assertEquals("the list has its page", 362f, (list.right - list.left).value, 1f)
            assertTrue("the chat has the other", compose.onNodeWithTag("message-input").getUnclippedBoundsInRoot().left >= list.right)
        }
        fun assertPlain() { compose.waitForIdle(); compose.onNodeWithTag("beacon-persistent-navigation").assertDoesNotExist(); compose.onNodeWithTag("message-input").assertExists() }
        assertPlain()
        val words = androidx.compose.ui.text.input.TextFieldValue("Half a line")
        compose.runOnIdle { vm.composer(words) }

        hold(); assertBook()
        back(); assertPlain()
        assertFalse("the list went, no drawer came", vm.ui.value.showSessions)
        hold(); assertBook()
        compose.onNodeWithTag("navigation-toggle").performClick(); assertPlain()

        hold(); assertBook()
        compose.runOnIdle { vm.tab("Projects") }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-persistent-navigation").assertDoesNotExist()
        compose.runOnIdle { vm.tab("Chat") }
        assertBook()
        compose.runOnIdle { hold.angle(170f, 2_000) }
        assertPlain()
        assertFalse(vm.ui.value.showSessions)
        assertEquals("the same words", words.text, vm.composer.value.text)
        assertEquals("home-chat", vm.chat.value.sessionId)
    }

    /** The list closes at the tap, before the tapped chat is read: its box must not grow with the chat opened before it inside. */
    @Test fun theBoxOfATappedRowStaysEmptyUntilItsChatStandsInIt() {
        val handoff = ChatSceneHandoff().apply { shown = "before" }
        var home by mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        compose.setContent {
            CompositionLocalProvider(LocalHomeList provides true) {
                val turn = rememberHomeTurn(home, "Chat", false, handoff)
                val back = rememberPredictiveBackState(false, {})
                Box(Modifier.requiredSize(200.dp, 400.dp).background(Color.Blue).testTag("turn")) {
                    Box(Modifier.fillMaxSize().homeTurn(turn, home = false, back, false, handoff).background(Color.Red))
                    Box(Modifier.fillMaxSize().homeTurn(turn, home = true, back, false, handoff)) {
                        Box(Modifier.offset(y = 150.dp).fillMaxWidth().height(60.dp).chatPlace(handoff, "row"))
                    }
                }
            }
        }
        fun chatDrawn() = compose.onNodeWithTag("turn").captureToImage().toPixelMap().let { it[it.width / 2, it.height * 180 / 400] == Color.Red }
        compose.mainClock.advanceTimeByFrame()
        compose.runOnUiThread { handoff.begin("row", "tapped"); handoff.left = "before"; home = false }
        compose.mainClock.advanceTimeBy(BeaconMotion.Emphasis / 2L)
        assertFalse("the chat before stood in the tapped row's box", chatDrawn())
        compose.runOnUiThread { handoff.shown = "tapped" }
        compose.mainClock.advanceTimeByFrame()
        assertTrue("the tapped chat did not show while its box still grew", chatDrawn())
        compose.runOnUiThread { handoff.shown = "before" }
        compose.mainClock.advanceTimeBy(BeaconMotion.Emphasis * 2L)
        assertFalse("the chat before stood on the page after the move", chatDrawn())
        // A chat that does not open leaves the page as it was, not empty.
        compose.runOnUiThread { handoff.left = null }
        compose.mainClock.advanceTimeByFrame()
        assertTrue("the page stayed empty after the opening had ended", chatDrawn())
    }

    /** Beacon has no language setting: Android keeps one for the app, and the lists' days and clocks follow it. */
    @Test fun theListsTimesAreInTheLanguageAndroidKeepsForBeacon() {
        assumeTrue("Android 13 keeps a language per app", android.os.Build.VERSION.SDK_INT >= 33)
        val app = compose.activity.applicationContext
        val before = app.getSystemService(android.app.LocaleManager::class.java).applicationLocales.toLanguageTags()
        fun language(tags: String) = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
            .executeShellCommand("cmd locale set-app-locales ${app.packageName} --user current --locales $tags").use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText() }
        try {
            language("ar")
            compose.waitUntil(10_000) { java.util.Locale.getDefault().language == "ar" }
            val threeDaysAgo = System.currentTimeMillis() - 3 * 86_400_000L
            assertEquals(java.text.SimpleDateFormat("EEE", java.util.Locale.forLanguageTag("ar")).format(java.util.Date(threeDaysAgo)), chatListTime(threeDaysAgo, locale = java.util.Locale.forLanguageTag("ar")))
            val clock = messageTimeLabel(System.currentTimeMillis() / 1000, java.util.TimeZone.getDefault(), java.util.Locale.forLanguageTag("ar")).orEmpty()
            assertTrue(clock, clock.isNotEmpty() && clock.none { it in 'A'..'Z' })
        } finally { language(before) }
    }

    private class Look(val key: String, val dark: Boolean = true, val language: String = "en", val fontScale: Float = 1f)

    /** For the owner's eye: home, the chat it opens and, unfolded, the drawer and the book. The PNGs go to the app's external files, `home-list`. */
    @Test fun picturesOfHome() = withClientlessVm(compose) { vm ->
        val app = compose.activity.applicationContext as dev.hermes.android.BeaconApplication
        kotlinx.coroutines.runBlocking { app.readTranslations("ar") }
        val now = System.currentTimeMillis() / 1000
        val titles = listOf("Weekend in the mountains", "Reading list", "Kitchen shelves", "Invoice from the printer", "Learning to swim", "Garden in spring")
        fun row(i: Int, id: String) = json("session_id" to id, "title" to titles[i], "profile" to "default", "source" to "android", "pinned" to (i == 1), "preview" to "A synthetic last line of this chat",
            "message_count" to 4, "started_at" to (now - 90_000.0 * i - 900), "last_active" to (now - 80_000.0 * i - 300))
        compose.runOnIdle {
            vm.openSyntheticChat("home-chat", titles[0], scoped = true)
            vm.chatFlow.update { it.copy(projectionReady = true, messages = listOf(Message("q", "user", "Which path is best with children?", sessionId = "home-chat", recordedAt = now - 400),
                Message("a", "assistant", "The lake path. It is flat, takes two hours and has shade most of the way.", sessionId = "home-chat", recordedAt = now - 300))) }
            vm.appFlow.update { it.copy(setupWizard = false, setupComplete = true, initialChatReady = true, tab = "Chat", showSessions = true, restoringSession = false, launchRestore = false,
                sessions = titles.indices.map { i -> row(i, if (i == 0) "home-chat" else "synthetic-$i") }) }
        }
        val hold = FoldHold()
        var look by androidx.compose.runtime.mutableStateOf(Look("dark"))
        var size by androidx.compose.runtime.mutableStateOf(360f to 740f)
        compose.setContent {
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                val (width, height) = size
                // Any width fits on this phone: only the size of a dp changes.
                val density = minOf(constraints.maxWidth / width, constraints.maxHeight / height)
                CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density, look.fontScale), LocalFoldHold provides hold,
                    androidx.compose.ui.platform.LocalLayoutDirection provides if (look.language == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr) {
                    CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(width, height, density)) {
                        NativeLocalization(look.language) { BeaconTheme(dark = look.dark) { Box(Modifier.requiredSize(width.dp, height.dp).testTag("picture")) { BeaconRoot(vm) } } }
                    }
                }
            }
        }
        val folder = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "home-list").apply { mkdirs() }
        fun picture(name: String) {
            compose.waitForIdle(); Thread.sleep(700); compose.waitForIdle()
            val image = compose.onNodeWithTag("picture").captureToImage().asAndroidBitmap()
            java.io.File(folder, "${size.first.toInt()}-${look.key}-$name.png").outputStream().use { assertTrue(image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        }
        for (next in listOf(360f to 740f, 411f to 891f, 724f to 784f)) for (nextLook in listOf(Look("dark"), Look("light", dark = false), Look("arabic", language = "ar"), Look("arabic-text2", language = "ar", fontScale = 2f), Look("text2", dark = false, fontScale = 2f))) {
            compose.runOnIdle { hold.flat(); size = next; look = nextLook; vm.toggleSessions(true) }
            picture(if (next.first < 600f) "home" else "drawer")
            compose.runOnIdle { vm.toggleSessions(false) }
            picture("chat")
            if (next.first >= 600f) {
                val middle = compose.onNodeWithTag("picture").fetchSemanticsNode().size.width / 2f
                compose.runOnIdle { hold.spine = middle; hold.angle(110f, 0); hold.rest(900) }
                picture("book")
            }
        }
    }

    /** Nothing in the list moves when Bot Mode opens, on a phone wider than a drawer too. */
    @Test fun theTilesStandStillWhenBotModeOpensFromHome() = withHome(412f, 740f) { vm ->
        // The offline bar stands over home, and Bot Mode's drawer covers it.
        compose.runOnIdle { vm.appFlow.update { it.copy(connected = true) } }
        compose.waitForIdle()
        compose.onNodeWithTag("beacon-offline-banner").assertDoesNotExist()
        fun bounds(tile: String) = compose.onNodeWithTag("navigation-${tile.lowercase()}").getUnclippedBoundsInRoot()
        val home = navigationTiles.associateWith(::bounds)
        compose.runOnIdle { vm.appFlow.update { it.copy(botModeEnabled = true) } }
        compose.waitForIdle()
        compose.onNodeWithTag("bot-mode-sidebar").assertIsDisplayed()
        assertEquals(home, navigationTiles.associateWith { bounds(navigationBotTile(it)) })
    }

    /** Held sideways, Bot Mode's list covers the bar that says it, so the line at the bottom does. */
    @Test fun aLostConnectionIsSaidOverBotModesList() = withHome(740f, 360f) { vm ->
        compose.runOnIdle { vm.appFlow.update { it.copy(botModeEnabled = true) } }
        compose.waitForIdle()
        compose.onNodeWithTag("bot-mode-sidebar").assertIsDisplayed()
        compose.runOnIdle { vm.appFlow.update { it.copy(error = APP_CONNECTION_ERROR) } }
        val line = hasText(APP_CONNECTION_ERROR) and hasAnyAncestor(hasTestTag("native-feedback"))
        compose.waitUntil(5_000) { compose.onAllNodes(line).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(line).assertIsDisplayed()
    }

    @Test fun botModeKeepsItsDrawer() = withHome { vm ->
        compose.runOnIdle { vm.appFlow.update { it.copy(botModeEnabled = true) } }
        compose.waitForIdle()
        compose.onNodeWithTag("home-list").assertDoesNotExist()
        compose.onNodeWithTag("bot-mode-sidebar").assertIsDisplayed()
        back()
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
    }
}
