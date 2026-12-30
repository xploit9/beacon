package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ChatB4UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show(vm: BeaconViewModel, messages: List<Message>, streamId: String = "", liveText: String = "") {
        val rows = JSONArray().apply {
            messages.forEachIndexed { index, message ->
                put(json("id" to message.id, "row_id" to index + 1, "role" to message.role, "content" to message.text))
            }
        }
        val raw = json("messages" to rows)
        compose.runOnIdle {
            if (vm.chatFlow.value.sessionId != "chat-b4") vm.openSyntheticChat("chat-b4", "Synthetic CHAT B4", raw, scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = messages, raw = raw, projectionReady = true,
                streamId = streamId, liveText = liveText)
        }
    }

    private fun render(vm: BeaconViewModel, content: @Composable () -> Unit = { ChatScreen(vm) }) {
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize()) { content() }
                }
            }
        }
    }

    /** The whole app, for a test that also runs on an older one, whose ChatScreen takes other parameters. */
    private fun renderApp(vm: BeaconViewModel) {
        compose.runOnIdle { vm.appFlow.value = vm.appFlow.value.copy(setupComplete = true, setupWizard = false, restoringSession = false, tab = "Chat", initialChatReady = true, launchRestore = false) }
        render(vm) { BeaconRoot(vm) }
    }

    private fun message(id: String, role: String, text: String, at: Long = 1_700_000_000_000L) =
        Message(id, role, text, sessionId = "chat-b4", recordedAt = at)

    /** Row 99: chips under an answer that searched the web stay while the next message goes out and its turn starts. */
    @Test fun sourceChipsStayWhileTheNextMessageIsSent() = withClientlessVm(compose) { vm ->
        // Long results, as real searches have: reading them again takes several frames.
        fun hits(turn: Int) = json("data" to json("web" to JSONArray().put(json("title" to "Synthetic source $turn", "url" to "https://example.com/$turn", "description" to "x".repeat(100_000))))).toString()
        val rows = (1..20).flatMap { turn -> listOf(
            json("row_id" to turn * 10 + 1, "role" to "user", "content" to "Synthetic question $turn"),
            json("row_id" to turn * 10 + 2, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-$turn", "function" to json("name" to "web_search", "arguments" to "{}")))),
            json("row_id" to turn * 10 + 3, "role" to "tool", "tool_name" to "web_search", "tool_call_id" to "call-$turn", "content" to hits(turn)),
            json("row_id" to turn * 10 + 4, "role" to "assistant", "content" to "Synthetic answer $turn"),
        ) }
        val raw = json("messages" to JSONArray(rows))
        compose.runOnIdle {
            vm.openSyntheticChat("chat-b4", "Synthetic CHAT B4", raw, scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = rows.mapIndexed { index, row -> Message.from(row, index, "chat-b4") }, projectionReady = true)
        }
        renderApp(vm)
        fun chips() = compose.onAllNodesWithText("Synthetic source 20").fetchSemanticsNodes().size
        compose.waitUntil(15_000) { chips() == 1 }
        compose.mainClock.autoAdvance = false
        val gone = mutableListOf<String>()
        fun watch(step: String) = repeat(30) { frame -> compose.mainClock.advanceTimeByFrame(); if (chips() == 0) gone += "$step, frame $frame" }
        val copy = QueuedMessage("Synthetic next question", id = "next", state = "accepted", afterRowId = "204", sentAt = System.currentTimeMillis())
        compose.runOnUiThread { vm.chatFlow.value = vm.chatFlow.value.copy(queued = listOf(copy)) }
        watch("sent")
        compose.runOnUiThread { vm.chatFlow.value = vm.chatFlow.value.copy(streamId = "run-next") }
        watch("its turn runs")
        assertEquals("frames without the source chips", emptyList<String>(), gone)
    }

    /** Row 98: a file sent from another phone or from Hermes Desktop is a card that says its type. */
    @Test fun aSentFileSaysItsType() = withClientlessVm(compose) { vm ->
        val row = json("row_id" to 1, "role" to "user", "content" to "Synthetic notes\n${'@'}file:`/synthetic/workspace/notes.pdf`")
        compose.runOnIdle {
            vm.openSyntheticChat("chat-b4", "Synthetic CHAT B4", json("messages" to JSONArray().put(row)), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = listOf(Message.from(row, 0, "chat-b4")), projectionReady = true)
        }
        renderApp(vm)
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("history-attachment-file").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-attachment-file").assertTextEquals("notes.pdf", "PDF")
    }

    private fun readingStart(node: SemanticsNode): String? =
        node.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()
            ?: node.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text

    @Test fun ownMessageRailOpensFromTheLatestButtonAndJumpsBothWays() = withClientlessVm(compose) { vm ->
        val messages = (0 until 24).map { index ->
            message("m$index", if (index % 2 == 0) "user" else "assistant",
                "Synthetic row $index with enough words to make the transcript scroll on a compact screen.", 1_700_000_000_000L + index * 1000L)
        }
        show(vm, messages)
        render(vm)
        compose.waitUntil(15_000) { (TranscriptScrollProbe.state?.layoutInfo?.totalItemsCount ?: 0) >= messages.size }
        val transcript = compose.onNodeWithTag("conversation-transcript")
        repeat(6) {
            if (compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isEmpty()) {
                transcript.performTouchInput { swipeDown() }
                compose.waitForIdle()
            }
        }
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isNotEmpty() }
        val list = requireNotNull(TranscriptScrollProbe.state)
        val prefix = (list.layoutInfo.totalItemsCount - messages.size).coerceAtLeast(0)
        val ownPositions = messages.mapIndexedNotNull { index, row -> (index + prefix).takeIf { row.role == "user" } }
        assertTrue("the fixture needs own rows on both sides; prefix=$prefix total=${list.layoutInfo.totalItemsCount}", ownPositions.size > 2)
        val middle = ownPositions.size / 2
        val start = ownPositions[middle]
        val olderTarget = ownPositions[middle - 1]
        compose.runOnIdle {
            vm.anchor(start, 0, messages[start].id)
            list.requestScrollToItem(start)
        }
        compose.waitUntil(15_000) { list.firstVisibleItemIndex == start }
        val latest = compose.onNodeWithTag("scroll-to-latest").fetchSemanticsNode()
        assertEquals("Your messages", latest.config.getOrNull(SemanticsActions.OnLongClick)?.label)
        compose.onNodeWithTag("scroll-to-latest").performTouchInput { longClick() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("own-message-rail").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("own-message-older").assertExists()
        compose.onNodeWithTag("own-message-newer").assertExists()
        assertEquals("Older message", compose.onNodeWithTag("own-message-older").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull())
        assertEquals("Newer message", compose.onNodeWithTag("own-message-newer").fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull())
        compose.onNodeWithTag("own-message-older").performClick()
        val olderJumped = runCatching { compose.waitUntil(10_000) { list.firstVisibleItemIndex == olderTarget } }.isSuccess
        assertTrue("older target=$olderTarget actual=${list.firstVisibleItemIndex} start=$start prefix=$prefix", olderJumped)
        val place = messages[olderTarget].id
        assertTrue("the chat opens there again, not at '${vm.chat.value.anchorId}'", runCatching { compose.waitUntil(10_000) { vm.chat.value.anchorId == place } }.isSuccess)
        compose.onNodeWithTag("own-message-newer").performClick()
        val newerJumped = runCatching { compose.waitUntil(10_000) { list.firstVisibleItemIndex == start } }.isSuccess
        assertTrue("newer target=$start actual=${list.firstVisibleItemIndex} older=$olderTarget prefix=$prefix", newerJumped)
        // Keep the rail open at the tail: the latest button must still leave the last bubble above it.
        repeat(12) {
            if (list.canScrollForward) {
                transcript.performTouchInput { swipeUp() }
                compose.waitForIdle()
            }
        }
        compose.waitUntil(15_000) { !list.canScrollForward && !list.isScrollInProgress }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:m${messages.lastIndex}"))
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("message-bubble:m${messages.lastIndex}").fetchSemanticsNodes().isNotEmpty() &&
                compose.onNodeWithTag("message-bubble:m${messages.lastIndex}").fetchSemanticsNode().boundsInRoot.bottom <=
                compose.onNodeWithTag("scroll-to-latest").fetchSemanticsNode().boundsInRoot.top
        }
        compose.onNodeWithTag("own-message-rail").assertExists()
        compose.onNodeWithTag("own-message-close").performClick()
        compose.onAllNodesWithTag("own-message-rail").assertCountEquals(0)
    }

    @Test fun bubbleSemanticsStartWithTheSenderAndAddNoVisibleLabel() = withClientlessVm(compose) { vm ->
        show(vm, listOf(
            message("own", "user", "Plan a quiet synthetic afternoon."),
            message("answer", "assistant", "Start beside the synthetic river."),
        ))
        render(vm)
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("message-bubble:answer").fetchSemanticsNodes().isNotEmpty() }
        // The sender comes first; the time follows after a comma (row 282).
        assertEquals("You", readingStart(compose.onNodeWithTag("message-heading:own", useUnmergedTree = true).fetchSemanticsNode())?.substringBefore(','))
        assertEquals("Beacon", readingStart(compose.onNodeWithTag("message-heading:answer", useUnmergedTree = true).fetchSemanticsNode())?.substringBefore(','))
        compose.onAllNodesWithText("You", useUnmergedTree = true).assertCountEquals(0)
        compose.onAllNodesWithText("Beacon", useUnmergedTree = true).assertCountEquals(0)
    }

    @Test fun onlyTheNewestCompletedReplyGetsAPoliteLiveRegion() = withClientlessVm(compose) { vm ->
        val old = message("old-answer", "assistant", "An older synthetic answer.", 1_700_000_000_000L)
        val prompt = message("new-prompt", "user", "A new synthetic prompt.", 1_700_000_001_000L)
        show(vm, listOf(old, prompt), streamId = "stream-b4", liveText = "A partial new answer")
        render(vm)
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("live-reply").fetchSemanticsNodes().isNotEmpty() }
        val completed = message("new-answer", "assistant", "The complete new synthetic answer.", 1_700_000_002_000L)
        show(vm, listOf(old, prompt, completed))
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasAnyAncestor(hasTestTag("message-bubble:new-answer")), useUnmergedTree = true).fetchSemanticsNodes().any {
                it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
            }
        }
        compose.onAllNodes(hasAnyAncestor(hasTestTag("message-bubble:old-answer")) and
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite), useUnmergedTree = true).assertCountEquals(0)
        assertTrue(compose.onAllNodesWithTag("message-bubble:new-answer").fetchSemanticsNodes().isNotEmpty())
    }

    @Test fun aFastCompletedReplyGetsAPoliteLiveRegionWithoutAPartialFrame() = withClientlessVm(compose) { vm ->
        val old = message("fast-old", "assistant", "An older synthetic answer.", 1_700_000_000_000L)
        val prompt = message("fast-prompt", "user", "A new synthetic prompt.", 1_700_000_001_000L)
        show(vm, listOf(old, prompt), streamId = "stream-fast")
        render(vm)
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("live-reply").fetchSemanticsNodes().isNotEmpty() }
        val completed = message("fast-answer", "assistant", "The complete fast synthetic answer.", 1_700_000_002_000L)
        show(vm, listOf(old, prompt, completed))
        compose.waitUntil(15_000) {
            compose.onAllNodes(hasAnyAncestor(hasTestTag("message-bubble:fast-answer")), useUnmergedTree = true).fetchSemanticsNodes().any {
                it.config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Polite
            }
        }
    }
}
