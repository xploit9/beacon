package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.text.style.TextDirection
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import dev.hermes.android.data.MessageReaction
import dev.hermes.android.data.RollbackCheckpoint
import dev.hermes.android.data.RollbackDiff
import dev.hermes.android.data.RollbackRestoreResult
import dev.hermes.android.data.TimelineStep
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** CHAT B6 Compose checks for rows 213, 231, 238, 239, 292 and 294. */
class ChatB6UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun sendAtOffersTheResetTimeOnce() {
        var clicks = 0
        val offered = mutableStateOf(true)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Column {
                    if (offered.value) SendAtAction("Send at 09:30", onClick = { clicks++; offered.value = false })
                }
            } }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("send-at-button").assertIsDisplayed()
        compose.onNodeWithText("Send at 09:30").assertIsDisplayed()
        compose.onNodeWithTag("send-at-button").performClick()
        compose.waitForIdle()
        assertEquals(1, clicks)
        assertTrue("the queue row carries the schedule after the tap", compose.onAllNodesWithTag("send-at-button").fetchSemanticsNodes().isEmpty())
    }

    @Test fun scheduledQueueRowShowsSendTimeAndCancel() = withClientlessVm(compose) { vm ->
        val row = QueuedMessage("Later prompt", id = "scheduled-row", sendAtMs = System.currentTimeMillis() + 3_600_000L)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            QueueStack(vm, listOf(row), replying = false, maySteer = true, departing = emptySet(), head = row.id, onRemove = {})
        } } }
        compose.waitForIdle()
        compose.onNodeWithTag("queue-held:${row.id}", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Sends at", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("queue-remove:${row.id}").assertIsDisplayed()
        assertTrue("the scheduled row has no duplicate Send action", compose.onAllNodesWithTag("queue-send:${row.id}").fetchSemanticsNodes().isEmpty())
    }

    @Test fun reactionsShowTheHistoryEmojiAndNothingForAnEmptyRow() {
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Column {
                    MessageReactionsRow("m1", listOf(MessageReaction("👍"), MessageReaction("😂", "agent")), vm = null, own = false)
                    MessageReactionsRow("m2", emptyList(), vm = null, own = false)
                }
            } }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("reactions:m1").assertIsDisplayed()
        compose.onNodeWithText("👍").assertIsDisplayed()
        compose.onNodeWithText("😂").assertIsDisplayed()
        assertTrue("an empty reaction list draws no row", compose.onAllNodesWithTag("reactions:m2").fetchSemanticsNodes().isEmpty())
    }

    private fun point(hash: String, message: String, timestamp: String) = RollbackCheckpoint(hash, message, timestamp)
    /** The sheet as ChatFileChanges draws it; [diff] is what a tap on an older point reads. */
    private fun showRollbackSheet(review: MutableState<BeaconViewModel.RollbackReviewUi>, diff: RollbackDiff? = null, onLoad: (String) -> Unit = {}, onRestore: (String) -> Unit = {}, onDismiss: () -> Unit = {}, fontScale: Float = 1f) {
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                RollbackSheet(review.value, loadDiff = { onLoad(it); diff }, onRestore = { hash, _ -> onRestore(hash) }, onDismiss = onDismiss)
            }
        } } }
        compose.waitForIdle()
    }

    @Test fun anUnreadDiffKeepsTheFileCountAndCanBeRetriedBeforeRestore() {
        val selected = point("sel1", "before write_file", "2026-12-20T10:00:00+04:00")
        val review = mutableStateOf(BeaconViewModel.RollbackReviewUi(files = 2, undoneRow = 7, selected = selected))
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            RollbackSheet(review.value, loadDiff = { null }, onRestore = { _, _ -> }, onDismiss = {}, retrySelected = {
                review.value = review.value.copy(selectedDiff = RollbackDiff("2 files changed", "+fixed"))
            })
        } } }
        compose.onNodeWithText("File changes (2)").assertIsDisplayed()
        compose.onNodeWithText("Couldn't load content").assertIsDisplayed()
        compose.onNodeWithTag("checkpoint-restore:sel1").assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithTag("checkpoint-restore:sel1").assertIsDisplayed()
    }

    @Test fun failedConfirmationLeavesTheFilesAndDialogInPlaceAtDoubleText() {
        val selected = point("sel1", "before write_file", "2026-12-20T10:00:00+04:00")
        val review = mutableStateOf(BeaconViewModel.RollbackReviewUi(files = 1, selected = selected, reading = true,
            selectedDiff = RollbackDiff("a.kt | 1 +\n 1 file changed", "+change"), checkpoints = listOf(selected), selectedFolder = "/project"))
        showRollbackSheet(review, fontScale = 2f)
        fun bounds() = listOf("file-changes-sheet", "rollback-scroll", "checkpoint-file:sel1:0").map {
            compose.onNodeWithTag(it).fetchSemanticsNode().let { node -> node.positionInRoot to node.size }
        }
        compose.onNodeWithTag("checkpoint-restore:sel1").assertIsNotEnabled()
        val before = bounds()
        compose.runOnIdle { review.value = review.value.failedRead() }
        compose.onNodeWithTag("checkpoint-restore:sel1").assertDoesNotExist()
        compose.onNodeWithTag("checkpoint-unread:sel1").assertIsDisplayed().assertIsEnabled()
            .assertTextContains("Couldn't load content").assertTextContains("Try again")
        assertEquals(before, bounds())
    }

    @Test fun rollbackSheetShowsSelectedPointAndLoadsAnOlderDiffOnTap() {
        var restored = ""
        val loaded = mutableListOf<String>()
        val selected = point("sel1", "before write_file", "2026-12-20T10:00:00+04:00")
        val review = mutableStateOf(BeaconViewModel.RollbackReviewUi(files = 3, undoneRow = 7, selected = selected,
            selectedDiff = RollbackDiff(" a.kt | 1 +\n b.kt | 1 +\n c.kt | 1 +\n 3 files changed, 3 insertions(+)", "diff --git a/a b/a\n+line"),
            folder = "/project", selectedFolder = "/project",
            checkpoints = listOf(point("new1", "before patch", "2026-12-20T10:00:05+04:00"), selected, point("old1", "before terminal: rm -rf build/", "2026-12-19T10:00:00+04:00")),
            keptRows = listOf(json("row_id" to 1, "role" to "user", "timestamp" to "2026-12-20T09:59:00+04:00", "content" to "newest kept ask"))))
        showRollbackSheet(review, RollbackDiff(" a.kt | 1 +\n 1 file changed, 1 insertion(+)", "+old"), onLoad = { loaded += it }, onRestore = { restored = it })
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("checkpoint-file:sel1:0").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Before that message").assertIsDisplayed()
        compose.onNodeWithTag("rollback-selected-time").assertIsDisplayed()
        compose.onNodeWithText("File changes (3)").assertIsDisplayed()
        compose.onNodeWithTag("checkpoint-stat:sel1").assertExists()
        compose.onNodeWithTag("checkpoint-file-name:sel1:0").assertTextContains("a.kt", substring = true)
        compose.onNodeWithTag("checkpoint-file-name:sel1:1").assertTextContains("b.kt", substring = true)
        compose.onNodeWithTag("checkpoint-file-name:sel1:2").assertTextContains("c.kt", substring = true)
        compose.onNodeWithTag("checkpoint-file-count:sel1:0").assertTextEquals("+1 -0")
        compose.onNodeWithTag("checkpoint-inline-diff:sel1:0-line:0").assertTextEquals("+line")
        assertTrue("git's diff header never reaches the sheet",
            compose.onAllNodesWithText("diff --git", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        assertTrue("git's hunk heading never reaches the sheet",
            compose.onAllNodesWithText("@@", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("checkpoint-restore:sel1").assertIsDisplayed().assertTextContains("Restore files")
            .assertContentDescriptionContains("Before that message", substring = true)
        val close = compose.onNodeWithTag("file-changes-close").fetchSemanticsNode()
        val restore = compose.onNodeWithTag("checkpoint-restore:sel1").fetchSemanticsNode()
        assertEquals("the dialog actions stand beside one another", close.positionInRoot.y, restore.positionInRoot.y, 1.5f)
        assertTrue("Close comes before the confirming restore action", close.positionInRoot.x < restore.positionInRoot.x)
        fun top(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
        assertTrue("both warnings stand above the button",
            maxOf(top("rollback-other-chats:sel1"), top("rollback-one-way:sel1")) < top("checkpoint-restore:sel1"))
        assertTrue("older points start folded", compose.onAllNodesWithTag("checkpoint-expand:old1").fetchSemanticsNodes().isEmpty())
        val older = compose.onNodeWithTag("older-restore-points-toggle").performScrollTo()
        val olderLabel = compose.onNodeWithText("Older restore points", useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(compose.onNodeWithTag("before-that-message").fetchSemanticsNode().positionInRoot.x, olderLabel.positionInRoot.x, 0.5f)
        assertTrue(older.fetchSemanticsNode().size.height >= 48)
        older.performClick()
        compose.waitForIdle()
        assertTrue("a newer point is not an older one", compose.onAllNodesWithTag("checkpoint-expand:new1").fetchSemanticsNodes().isEmpty())
        assertTrue("no older diff is fetched before its row is tapped", loaded.isEmpty())
        assertEquals("the reason keeps its order on an Arabic phone too", TextDirection.Content,
            drawn(compose.onNodeWithText("before terminal: rm -rf build/").fetchSemanticsNode()).layoutInput.style.textDirection)
        compose.onNodeWithTag("checkpoint-expand:old1").performScrollTo().performClick()
        compose.waitForIdle()
        assertEquals(listOf("old1"), loaded)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("checkpoint-file:old1:0").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("checkpoint-inline-diff:old1:0-line:0").assertTextEquals("+old")
        compose.onNodeWithTag("checkpoint-restore:old1").assertTextContains("Restore files and shorten chat")
            .assertContentDescriptionContains("Restore files and shorten chat", substring = true)
        compose.onNodeWithTag("checkpoint-restore:sel1").assertIsDisplayed().performClick()
        compose.waitForIdle()
        assertEquals("sel1", restored)
        // A kept message from the point's own second: Hermes may take that turn out too, so this button says so as well.
        compose.runOnIdle { review.value = review.value.copy(keptRows = listOf(json("role" to "user", "timestamp" to "2026-12-20T10:00:00.4+04:00", "content" to "newest kept ask"))) }
        compose.waitForIdle()
        compose.onNodeWithTag("checkpoint-restore:sel1").assertTextContains("Restore files and shorten chat")
    }

    @Test fun rollbackSheetSaysWhenTheListOrADiffIsCut() {
        val points = (0 until 20).map { point("p$it", "before write_file", "2026-12-20T09:${59 - it}:00+04:00") }
        val review = mutableStateOf(BeaconViewModel.RollbackReviewUi(files = 1, undoneRow = 7, selected = points[10], folder = "/project", selectedFolder = "/project",
            selectedDiff = RollbackDiff("1 file changed", "+" + "x".repeat(4000)), checkpoints = points))
        showRollbackSheet(review)
        compose.onNodeWithText("Before that message").assertExists()
        compose.onNodeWithTag("checkpoint-diff-shortened:p10").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("rollback-list-shortened").performScrollTo().assertIsDisplayed()
        // The list ends at this point: Hermes may have dropped the first ones after the message, so nothing says "before".
        compose.runOnIdle { review.value = review.value.copy(selected = points.last()) }
        compose.waitForIdle()
        compose.onNodeWithTag("rollback-list-shortened").assertTextContains("Shortened")
        assertTrue(compose.onAllNodesWithText("Before that message").fetchSemanticsNodes().isEmpty())
        assertTrue(compose.onAllNodesWithContentDescription("Before that message", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun rollbackSheetWordsFileStatesAndBinaryWithoutGitHeaders() {
        val selected = point("sel1", "before write_file", "2026-12-20T10:00:00+04:00")
        val stat = """
             new.txt | 1 +
             gone.txt | 1 -
             old.txt => newname.txt | 0
             image.bin | Bin 0 -> 12 bytes
             4 files changed, 2 insertions(+), 1 deletion(-)
        """.trimIndent()
        val diff = """
            diff --git a/new.txt b/new.txt
            new file mode 100644
            --- /dev/null
            +++ b/new.txt
            @@ -0,0 +1 @@
            +fresh
            diff --git a/gone.txt b/gone.txt
            deleted file mode 100644
            --- a/gone.txt
            +++ /dev/null
            @@ -1 +0,0 @@
            -gone
            diff --git a/old.txt b/newname.txt
            similarity index 100%
            rename from old.txt
            rename to newname.txt
            diff --git a/image.bin b/image.bin
            new file mode 100644
            index 0000000..1111111
            Binary files /dev/null and b/image.bin differ
        """.trimIndent()
        val review = mutableStateOf(BeaconViewModel.RollbackReviewUi(files = 4, undoneRow = 7, selected = selected,
            selectedDiff = RollbackDiff(stat, diff), checkpoints = listOf(selected)))

        showRollbackSheet(review)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("checkpoint-file:sel1:3").fetchSemanticsNodes().isNotEmpty() }

        compose.onNodeWithTag("checkpoint-file-kind:sel1:0").assertTextEquals("New file")
        compose.onNodeWithTag("checkpoint-file-kind:sel1:1").assertTextEquals("Deleted")
        compose.onNodeWithTag("checkpoint-file-kind:sel1:2").assertTextEquals("Renamed")
        compose.onNodeWithTag("checkpoint-file-kind:sel1:3").assertTextEquals("New file")
        compose.onNodeWithTag("checkpoint-preview-unavailable:sel1:3").assertTextEquals("Can't show this preview.")
        compose.onNodeWithTag("checkpoint-file-count:sel1:0").assertTextEquals("+1 -0")
        compose.onNodeWithTag("checkpoint-file-count:sel1:1").assertTextEquals("+0 -1")
        compose.onNodeWithTag("checkpoint-file-count:sel1:2").assertTextEquals("+0 -0")
        compose.onNodeWithTag("checkpoint-inline-diff:sel1:1-line:0").assertTextEquals("-gone")
        assertTrue("git headers and binary markers stay out of the sheet", compose.onAllNodesWithText("diff --git", substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithText("Binary files", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    @Test fun rollbackSheetShowsItsWarningsAndEveryResultAtTwiceTextOverALongDiff() {
        var closed = false
        val selected = point("sel1", "before write_file", "2026-12-20T10:00:00+04:00")
        val review = mutableStateOf(BeaconViewModel.RollbackReviewUi(files = 1, undoneRow = 7, selected = selected,
            folder = "/project", selectedFolder = "/project",
            selectedDiff = RollbackDiff("1 file changed", ("+line\n").repeat(600)), checkpoints = listOf(selected)))
        showRollbackSheet(review, onDismiss = { closed = true }, fontScale = 2f)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("checkpoint-file:sel1:0").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("rollback-other-chats:sel1").assertIsDisplayed()
        assertTrue("the selected restore stays outside the scrolling list", compose.onAllNodes(hasTestTag("checkpoint-restore:sel1") and hasAnyAncestor(hasTestTag("rollback-scroll")), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        fun shows(result: RollbackRestoreResult, vararg lines: String, again: Boolean = false) {
            // Restore is tapped from the end of the list: its answer is seen without a swipe.
            compose.onNodeWithTag("rollback-scroll").performTouchInput { repeat(3) { swipeUp() } }
            compose.runOnIdle { review.value = review.value.copy(restoring = "", result = result) }
            compose.waitForIdle()
            compose.onNodeWithTag("rollback-result").assertIsDisplayed()
            lines.forEach { compose.onNodeWithTag("rollback-result").assertTextContains(it, substring = true) }
            if (result.success || result.unconfirmed) {
                compose.onNodeWithTag("checkpoint-restore:sel1").assertDoesNotExist()
                compose.onNodeWithTag("checkpoint-diff:sel1").assertDoesNotExist()
            } else compose.onNodeWithTag("checkpoint-restore:sel1").assertIsDisplayed().apply { if (again) assertIsEnabled() else assertIsNotEnabled() }
        }
        shows(RollbackRestoreResult(error = "Nested git repositories block this restore"), "Nested git repositories block this restore", again = true)
        shows(RollbackRestoreResult(), "Couldn't restore. Try again.", again = true)
        shows(RollbackRestoreResult(unconfirmed = true), "Couldn't confirm the restore. Check the files on your computer.")
        shows(RollbackRestoreResult(true, listOf("a.kt", "b.kt"), listOf("c.kt")), "2 files restored", "1 file kept: \u2068c.kt\u2069")
        shows(RollbackRestoreResult(true, listOf("a.kt", "b.kt"), listOf("c.kt", "d.kt", "e.kt", "f.kt")),
            "2 files restored", "4 files kept:", "\u2068c.kt\u2069", "\u2068d.kt\u2069", "\u2068e.kt\u2069", "and 1 more")
        shows(RollbackRestoreResult(true, emptyList(), listOf("hand.kt")), "Nothing restored. Hermes only takes back files it wrote itself.", "1 file kept: \u2068hand.kt\u2069")
        shows(RollbackRestoreResult(true, null), "Files restored. Newer files are still there.")
        compose.runOnIdle { review.value = review.value.copy(restoring = "sel1", result = null) }
        compose.waitForIdle()
        compose.onNodeWithTag("rollback-working").assertIsDisplayed()
        compose.onNodeWithTag("checkpoint-restore:sel1").assertIsNotEnabled()
        compose.onNodeWithTag("file-changes-close").performClick()
        compose.runOnIdle { assertTrue("a running restore does not lock the sheet", closed) }
    }

    @Test fun rollbackReviewStaysUntilANewMessageOrAnotherChat() = withClientlessVm(compose) { vm ->
        val reviews = vm.stateFlowNamed<Map<String, BeaconViewModel.RollbackReviewUi>>("_rollbackReviews")
        val shown = mutableStateOf(true)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            Column { if (shown.value) ChatFileChanges(vm, "session-1") }
        } } }
        fun rows() = compose.onAllNodesWithTag("file-changes-row").fetchSemanticsNodes().size
        fun undone(files: Int) {
            compose.runOnIdle { reviews.value = mapOf("session-1" to BeaconViewModel.RollbackReviewUi(files = files, undoneRow = 7,
                selected = point("abc1234", "before write_file", "2026-12-20T10:00:00+04:00"))) }
            compose.waitForIdle()
        }
        undone(2)
        compose.onNodeWithTag("file-changes-row").assertIsDisplayed().assertTextContains("2 files changed since that message · Review")
        compose.runOnIdle { shown.value = false }
        compose.waitForIdle()
        compose.runOnIdle { shown.value = true }
        compose.waitForIdle()
        assertEquals("the row is still there when the chat page is drawn again", 1, rows())
        compose.runOnIdle { vm.clearRollbackReview("session-1") }
        compose.waitForIdle()
        assertEquals("a sent message ends the review", 0, rows())
        undone(1)
        compose.onNodeWithTag("file-changes-row").assertTextContains("1 file changed since that message · Review")
        compose.runOnIdle { vm.openSyntheticChat("session-2") }
        compose.waitForIdle()
        assertEquals("another chat ends the review", 0, rows())
    }

    @Test fun catchMeUpChipShowsOnlyWhenTheSwitchIsOn() = withClientlessVm(compose) { vm ->
        val enabled = mutableStateOf(false)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            ChatCatchMeUp(vm, "session-1", canAsk = true, input = "User: Unknown question", enabled = enabled.value)
        } } }
        compose.waitForIdle()
        assertTrue("the chip is off by default", compose.onAllNodesWithTag("catch-me-up-button").fetchSemanticsNodes().isEmpty())
        compose.runOnIdle { enabled.value = true }
        compose.waitForIdle()
        compose.onNodeWithTag("catch-me-up-button").assertIsDisplayed()
    }

    @Test fun catchMeUpCardShowsThreeLinesAndCloses() {
        var closed = false
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            CatchMeUpResultCard(listOf("Line one", "Line two", "Line three"), "", onClose = { closed = true })
        } } }
        compose.waitForIdle()
        compose.onNodeWithTag("catch-me-up-card").assertIsDisplayed()
        compose.onNodeWithTag("catch-me-up-line:0").assertIsDisplayed()
        compose.onNodeWithTag("catch-me-up-line:2").assertIsDisplayed()
        compose.onNodeWithText("Line three").assertIsDisplayed()
        compose.onNodeWithTag("catch-me-up-close").performClick()
        compose.waitForIdle()
        assertTrue(closed)
    }

    @Test fun failureTimelineShowsStepsAndSharesOnlyTheRedactedCopy() {
        var shared = ""
        val steps = listOf(TimelineStep("You sent", "Synthetic question.", "09:41"), TimelineStep("Why it stopped", "Hermes couldn't answer.", "09:42"))
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) {
            FailureTimelineSheet(steps, "redacted copy", onShare = { shared = it }, onDismiss = {})
        } } }
        compose.waitForIdle()
        compose.onNodeWithTag("failure-timeline").assertIsDisplayed()
        compose.onNodeWithText("You sent · 09:41").assertIsDisplayed()
        compose.onNodeWithText("Hermes couldn't answer.").assertIsDisplayed()
        compose.onNodeWithTag("failure-timeline-share").performClick()
        compose.waitForIdle()
        assertEquals("redacted copy", shared)
    }

    @Test fun screenshotImageDrawsOnlyWhenABitmapLoaded() {
        val bitmap = mutableStateOf<ImageBitmap?>(null)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { ScreenshotImage(bitmap.value) } } }
        compose.waitForIdle()
        assertTrue("a refused or unloaded screenshot draws nothing", compose.onAllNodesWithTag("browser-screenshot").fetchSemanticsNodes().isEmpty())
        compose.runOnIdle { bitmap.value = ImageBitmap(2, 2) }
        compose.waitForIdle()
        compose.onNodeWithTag("browser-screenshot").assertIsDisplayed()
    }

    /** The chips are kept between draws: a result that arrives later, with the messages before it unchanged, must still add its chip. */
    @Test fun aLateToolResultStillAddsItsOutcomeChip() = withClientlessVm(compose) { vm ->
        val id = "message-late-result"
        val rows = listOf(
            json("id" to "ask", "row_id" to 1, "role" to "user", "content" to "Save it.", "timestamp" to "2026-12-20T09:41:00Z"),
            json("id" to "save", "row_id" to 2, "role" to "assistant", "content" to "Saving.", "timestamp" to "2026-12-20T09:41:20Z",
                "tool_calls" to JSONArray().put(json("id" to "call-1", "function" to json("name" to "write_file", "arguments" to "{\"path\":\"a.txt\"}")))),
        )
        compose.runOnIdle {
            vm.openSyntheticChat(id, "Late result", json("messages" to JSONArray(rows)), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = rows.mapIndexed { index, row -> Message.from(row, index, id) })
        }
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = false) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } } } }
        compose.waitForIdle()
        compose.onAllNodesWithTag("outcome-chip").assertCountEquals(0)
        compose.runOnIdle {
            val result = json("id" to "save-result", "row_id" to 3, "role" to "tool", "tool_call_id" to "call-1", "content" to "{\"bytes_written\":3}", "timestamp" to "2026-12-20T09:41:30Z")
            vm.chatFlow.value = vm.chatFlow.value.let { it.copy(messages = it.messages + Message.from(result, 2, id), raw = json("messages" to JSONArray(rows + result))) }
        }
        compose.waitForIdle()
        compose.onAllNodesWithTag("outcome-chip").assertCountEquals(1)
    }

    @Test fun longPressOffersTheReactionAndTheFailedTurnsTimeline() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            val rows = listOf(
                json("id" to "prompt", "row_id" to 1, "role" to "user", "content" to "Synthetic question.", "timestamp" to "2026-12-20T09:41:00Z",
                    "display_metadata" to json("reactions" to JSONArray().put(json("emoji" to "👍", "author" to "user", "at" to 1_700_000_000.0)))),
                json("id" to "step", "row_id" to 2, "role" to "assistant", "content" to "", "timestamp" to "2026-12-20T09:41:20Z",
                    "tool_calls" to JSONArray().put(json("id" to "call-1", "function" to json("name" to "execute_code", "arguments" to "{}")))),
                json("id" to "step-result", "row_id" to 3, "role" to "tool", "tool_call_id" to "call-1", "content" to "ok", "timestamp" to "2026-12-20T09:41:30Z"),
                json("id" to "failed", "row_id" to 4, "role" to "assistant", "content" to "The model failed.", "display_kind" to "failed_turn",
                    "timestamp" to "2026-12-20T09:42:00Z",
                    "display_metadata" to json("error_surface" to json("layer" to "gateway", "code" to "server_error", "retryable" to true, "message" to "Server error"))),
            )
            val id = "message-b6-synthetic"
            vm.openSyntheticChat(id, "B6 synthetic", json("messages" to JSONArray(rows)), scoped = true)
            vm.chatFlow.value = vm.chatFlow.value.copy(messages = rows.mapIndexed { index, row -> Message.from(row, index, id) })
        }
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = false) { Surface(Modifier.fillMaxSize()) { ChatScreen(vm) } } } }
        compose.waitForIdle()
        compose.onNodeWithTag("reactions:prompt").assertIsDisplayed()
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:prompt"))
        compose.onNodeWithTag("message-bubble:prompt").performTouchInput { longClick() }
        compose.onNodeWithTag("message-react:👍:prompt").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("message-actions:prompt").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("conversation-transcript").performScrollToNode(hasTestTag("message-bubble:failed"))
        compose.onNodeWithTag("message-bubble:failed").performTouchInput { longClick() }
        compose.onNodeWithTag("message-what-happened:failed").assertIsDisplayed().performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("failure-timeline").assertIsDisplayed()
        fun inSheet(words: String) = compose.onAllNodes(hasText(words, substring = true) and hasAnyAncestor(hasTestTag("failure-timeline")), useUnmergedTree = true)
        inSheet("Synthetic question.").assertCountEquals(1)
        inSheet("Run code").assertCountEquals(1)
        inSheet("server_error").assertCountEquals(0)
        inSheet("gateway").assertCountEquals(0)
        compose.onNodeWithTag("failure-timeline-share").assertIsDisplayed()
        compose.onNodeWithTag("failure-timeline-close").performClick()
        compose.waitForIdle()
        assertTrue("closing the sheet removes the timeline", compose.onAllNodesWithTag("failure-timeline").fetchSemanticsNodes().isEmpty())
    }
}
