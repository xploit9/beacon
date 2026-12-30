package dev.hermes.android.ui

import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onChildren
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.phone.isolateBidi
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream

/** CHAT 238 device tests on the fixed app: the row, the sheet, and a restore the owner can trust. The old-app reds have their own class. */
class Chat238RollbackUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** What Hermes lists once the chat stands in another folder. */
    private val otherFolder = listOf(RollbackPoint("other1", "before patch", "2026-12-20T09:59:00+04:00", listOf("lib/x.kt")))

    private fun tap(tag: String) {
        val node = compose.onNodeWithTag(tag)
        if (tag.startsWith("checkpoint-restore:")) node.performClick() else node.performScrollTo().performClick()
        compose.waitForIdle()
    }
    private fun close() { compose.onNodeWithTag("file-changes-close").performClick(); compose.waitForNoTag("file-changes-sheet") }
    private fun shows(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** Nothing changed or nothing to ask: Hermes was asked with both bounds, and no row and no diff follow. */
    private fun assertNoRow(session: RollbackSession) {
        compose.runOnIdle { submitUndoForm(session.vm, session.scope.session) }
        compose.waitUntil(15_000) { session.listRequests.isNotEmpty() && session.vm.rollbackReviews.value.isEmpty() }
        compose.waitForIdle()
        val listed = session.listRequests.first()
        assertTrue("both undo bounds are sent together", listed.has("undo_since") && listed.has("undo_message_id"))
        assertTrue("no review row", !compose.has("file-changes-row"))
        assertTrue("no diff is fetched", session.diffRequests.isEmpty())
    }

    @Test fun undoneReplyThatChangedNothingShowsNoRow() =
        withRollbackFixture(compose, rowsForOneReply(), listOf(earlierPoint()), hintedFiles = emptyList(), block = ::assertNoRow)

    @Test fun checkpointsOffShowsNoRow() = withRollbackFixture(compose, rowsForOneReply(), enabled = false, block = ::assertNoRow)

    /** Row 238: a turn from another device that this phone does not show yet is never the one Undo takes. */
    @Test fun undoLeavesATurnFromAnotherDeviceAlone() = undoLeavesHermesAlone(listOf(
        json("row_id" to 203, "role" to "user", "content" to "Written on another device", "text" to "Written on another device"),
        json("row_id" to 204, "role" to "assistant", "content" to "Answered there", "text" to "Answered there")))

    @Test fun undoWaitsForATurnRunningOnAnotherDevice() = undoLeavesHermesAlone(emptyList())

    private fun undoLeavesHermesAlone(newer: List<JSONObject>) = withRollbackFixture(compose, rowsForOneReply()) { session ->
        fun saved() = session.fixture.sessions.getValue("chat-a").rows("messages").map { it.getInt("row_id") }
        val all = listOf(201, 202) + newer.map { it.getInt("row_id") }
        compose.runOnIdle {
            session.fixture.sessions.getValue("chat-a").put("messages", JSONArray(rowsForOneReply() + newer))
            if (newer.isEmpty()) session.fixture.nativeTurnStatus = "working"
            session.vm.openUndoForm(); session.vm.submitForm()
        }
        compose.waitUntil(15_000) { session.vm.submittingForm.value.isBlank() }
        assertEquals("Hermes keeps every turn", all, saved())
        assertEquals("The chat changed. Try again.", session.vm.ui.value.error)
        assertEquals("the form with the old end is closed", null, session.vm.form.value)
        if (newer.isEmpty()) return@withRollbackFixture
        compose.waitUntil(15_000) { session.vm.chat.value.messages.lastOrNull()?.id == "204" }
        compose.runOnIdle { session.vm.openUndoForm(); session.vm.submitForm() }
        compose.waitUntil(15_000) { saved() == listOf(201, 202) }
    }

    @Test fun typedUndoAndUndoThreeOpenTheSameUndoFormLeaveTheBoxAndNeverCallCommandsExec() = withRollbackFixture(
        compose, rowsForOneReply(), extraCommands = listOf("/undo" to "Undo last message"),
    ) { session ->
        compose.waitUntil(15_000) {
            session.vm.data.value["slash:catalog"]?.rows("commands")?.any { it.string("name") == "undo" } == true
        }
        compose.waitForIdle()
        fun assertUndoForm() {
            compose.waitUntil(15_000) { session.vm.form.value?.path == "/api/session/undo" }
            compose.waitForIdle()
            assertEquals("Undo last message", session.vm.form.value?.title)
            assertTrue(session.vm.form.value?.fields?.isEmpty() == true)
            assertEquals("the command left the message box", "", session.vm.composer.value.text)
            assertTrue(session.fixture.requests.none { it.string("method") in setOf("slash.exec", "command.dispatch") })
        }
        compose.onNodeWithTag("message-input").performTextInput("/undo")
        compose.onNodeWithTag("message-send").performClick()
        assertUndoForm()
        assertTrue("the command list closes with the emptied box", !compose.has("slash-suggestions"))
        compose.runOnIdle { session.vm.submitForm() }
        compose.waitForTag("file-changes-row")
        compose.onNodeWithTag("file-changes-row").assertIsDisplayed().assertTextContains("3 files changed since that message · Review")
        // /undo 3 opens the same single-turn form and never reaches /api/commands/exec.
        compose.runOnIdle { session.vm.composer(TextFieldValue("/undo 3")) }
        compose.waitForIdle()
        compose.onNodeWithTag("message-send").performClick()
        assertUndoForm()
        compose.runOnIdle { session.vm.dismissForm() }
    }

    @Test fun sheetShowsThatPointsOwnFilesAndReadsOlderPointsOnTap() = withRollbackFixture(
        compose, rowsWithEarlierReply(), threePoints() + earlierPoint(), listOf("src/a.kt", "src/b.kt", "src/c.kt", "src/d.kt"),
    ) { session ->
        compose.openRollbackSheet(session)
        compose.waitUntil(15_000) { compose.has("checkpoint-file:step1:0") }
        assertEquals("read for the row, and again when the sheet opens", listOf("step1", "step1"), session.diffRequests.toList())
        compose.onNodeWithText("Before that message").assertIsDisplayed()
        compose.onNodeWithTag("rollback-selected-time").assertIsDisplayed().assertTextContains(isolateBidi("synthetic-workspace") + " ·").assertTextContains(":", substring = true)
        assertEquals(listOf("src/a.kt", "src/b.kt", "src/c.kt"), (0..2).map {
            compose.onNodeWithTag("checkpoint-file-name:step1:$it").fetchSemanticsNode()
                .config[SemanticsProperties.Text].single().text.removePrefix("\u2068").removeSuffix("\u2069")
        })
        assertEquals(listOf("+1 -0", "+1 -0", "+1 -0"), (0..2).map {
            compose.onNodeWithTag("checkpoint-file-count:step1:$it").fetchSemanticsNode().config[SemanticsProperties.Text].single().text
        })
        assertTrue("a file the earlier reply wrote is not this point's",
            compose.onAllNodesWithText("src/d.kt", substring = true).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("checkpoint-restore:step1").assertIsDisplayed().assertTextContains("Restore files")
            .assertContentDescriptionContains("Before that message, synthetic-workspace, ", substring = true)
        fun top(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.y
        assertTrue("both warnings stand above the button",
            maxOf(top("rollback-other-chats:step1"), top("rollback-one-way:step1")) < top("checkpoint-restore:step1"))
        tap("older-restore-points-toggle")
        compose.onNodeWithTag("checkpoint-expand:prev1").performScrollTo().assertIsDisplayed().assertTextContains(":", substring = true)
        assertEquals("the folded section reads nothing by itself", 2, session.diffRequests.size)
        tap("checkpoint-expand:prev1")
        compose.waitForTag("checkpoint-file:prev1:0")
        assertEquals(listOf("step1", "step1", "prev1"), session.diffRequests.toList())
        compose.onNodeWithTag("checkpoint-restore:prev1").performScrollTo().assertTextContains("Restore files and shorten chat")
    }

    @Test fun olderRestorePointsNamesNoNewerPoint() = withRollbackFixture(compose, rowsWithEarlierReply(), threePoints() + earlierPoint()) { session ->
        compose.openRollbackSheet(session)
        tap("older-restore-points-toggle")
        compose.waitForTag("checkpoint-expand:prev1")
        assertEquals("the steps after that point are newer", emptyList<String>(), listOf("step2", "step3").filter { compose.has("checkpoint-expand:$it") })
    }

    @Test fun anOlderPointWhoseChangesDidNotLoadHasNoButtonAndIsReadAgain() = withRollbackFixture(
        compose, rowsWithEarlierReply(), threePoints() + earlierPoint(),
    ) { session ->
        session.unreadable += "prev1"
        compose.openRollbackSheet(session)
        tap("older-restore-points-toggle")
        tap("checkpoint-expand:prev1")
        compose.waitUntil(15_000) { "prev1" in session.diffRequests && !shows("Loading diff") }
        compose.waitForIdle()
        assertEquals("nothing to read, nothing to restore", listOf("step1"), compose.restoreButtons())
        assertTrue(shows("Couldn't load content"))
        session.unreadable -= "prev1"
        tap("checkpoint-expand:prev1")
        tap("checkpoint-expand:prev1")
        compose.waitForTag("checkpoint-file:prev1:0")
        compose.onNodeWithTag("checkpoint-restore:prev1").performScrollTo().assertIsEnabled()
    }

    @Test fun aFullListThatEndsAtThatPointDoesNotSayBeforeThatMessage() = withRollbackFixture(
        compose, rowsForOneReply(), (0 until 20).map { at ->
            RollbackPoint("p$at", "before write_file", "2026-12-20T10:00:${30 - at}+04:00", if (at == 19) listOf("src/a.kt", "src/b.kt", "src/c.kt") else listOf("src/c.kt"))
        },
    ) { session ->
        compose.openRollbackSheet(session, until = "checkpoint-restore:p19")
        assertTrue("Hermes may have dropped the points before it", !shows("Before that message"))
        assertTrue(compose.onAllNodesWithContentDescription("Before that message", substring = true).fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("rollback-list-shortened").assertTextContains("Shortened")
    }

    @Test fun restoreWithEmptyRestoredFilesShowsNothingRestored() = withRollbackFixture(
        compose, rowsForOneReply(), restoreAnswer = json("success" to true, "restored_files" to JSONArray(), "skipped_user_edits" to JSONArray().put("src/a.kt")),
    ) { session ->
        compose.openRollbackSheet(session)
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertIsDisplayed()
            .assertTextContains("Nothing restored. Hermes only takes back files it wrote itself.", substring = true)
            .assertTextContains("1 file kept: \u2068src/a.kt\u2069", substring = true)
        assertEquals("step1", session.restoreRequests.single().string("hash"))
    }

    @Test fun theFirstFrameHasTheWholeReviewButWaitsForConfirmation() = withRollbackFixture(
        compose, rowsWithEarlierReply(), threePoints() + earlierPoint(),
    ) { session ->
        compose.undoUntilRow(session)
        session.fixture.holdSnapshotReads = true
        compose.onNodeWithTag("file-changes-row").performClick()
        compose.waitUntil(15_000) { session.fixture.hasHeldAcknowledgement() && session.listRequests.size == 2 && session.diffRequests.size == 2 }
        compose.waitForTag("file-changes-sheet")
        val restore = compose.onNodeWithTag("checkpoint-restore:step1")
        restore.assertIsNotEnabled()
        compose.onNodeWithTag("rollback-selected-time").assertTextContains("synthetic-workspace", substring = true)
        fun positions() = listOf("before-that-message", "rollback-selected-time", "checkpoint-file:step1:0",
            "older-restore-points-toggle", "checkpoint-restore:step1").map { compose.onNodeWithTag(it).fetchSemanticsNode().positionInRoot }
        val before = positions()
        val cached = checkNotNull(session.vm.rollbackReviews.value.getValue(session.scope.session).selectedDiff)
        compose.runOnIdle { session.vm.restoreRollback(session.scope.session, "step1", cached) }
        assertTrue(session.vm.rollbackReviews.value.getValue(session.scope.session).restoring.isEmpty())
        session.fixture.holdSnapshotReads = false
        session.fixture.releaseHeldOnly()
        compose.waitUntil(15_000) { session.vm.rollbackReviews.value[session.scope.session]?.reading == false }
        restore.assertIsEnabled()
        assertEquals(before, positions())
        assertEquals(listOf("step1", "step1"), session.diffRequests.toList())
        session.fixture.holdSnapshotReads = true
        restore.performClick()
        compose.waitUntil(15_000) { session.fixture.hasHeldAcknowledgement() && session.listRequests.size == 3 && session.diffRequests.size == 3 }
        assertTrue(session.restoreRequests.isEmpty())
        session.fixture.holdSnapshotReads = false
        session.fixture.releaseHeldOnly()
        compose.waitForNoTag("file-changes-sheet")
        assertEquals(1, session.restoreRequests.size)
    }

    @Test fun aFullRestoreClosesTheSheetAndSaysItOnce() = withRollbackFixture(
        compose, rowsForOneReply(), restoreAnswer = json("success" to true, "restored_files" to JSONArray(threePoints().last().files),
            "skipped_user_edits" to JSONArray(), "skipped_oversize" to JSONArray()),
    ) { session ->
        compose.openRollbackSheet(session)
        tap("checkpoint-restore:step1")
        compose.waitForNoTag("file-changes-sheet")
        compose.waitUntil(15_000) { session.vm.ui.value.notice == "3 files restored" }
        assertTrue(!compose.has("file-changes-row"))
        compose.runOnIdle { session.vm.clearMessage() }
        session.fold()
        assertTrue(session.vm.ui.value.notice != "3 files restored")
        assertEquals(1, session.restoreRequests.size)
    }

    @Test fun aLostAnswerStaysUnconfirmedOnReopenWithoutAnotherRead() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        session.fixture.loseNextAnswerOf = "rollback.restore"
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        val reads = session.listRequests.size to session.diffRequests.size
        close()
        compose.onNodeWithTag("file-changes-row").performClick()
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertTextContains("Couldn't confirm the restore. Check the files on your computer.")
        assertTrue(compose.restoreButtons().isEmpty())
        assertEquals(reads, session.listRequests.size to session.diffRequests.size)
        assertEquals(1, session.restoreRequests.size)
    }

    private fun uncertain(answer: () -> JSONObject) = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        session.restore = answer
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertTextContains("Couldn't confirm the restore. Check the files on your computer.")
        assertTrue(compose.restoreButtons().isEmpty())
    }

    @Test fun aRefusedRewindAfterRestoreCanMeanFilesAreBack() = uncertain { throw IllegalArgumentException("session_busy") }
    @Test fun aRestartDuringRewindCanMeanFilesAreBack() = uncertain { throw IllegalArgumentException("runtime_draining") }
    @Test fun aFailedCheckoutMayHaveChangedFiles() = uncertain {
        json("success" to false, "error" to "Restore failed: error: unable to unlink old 'src/a.kt': Permission denied")
    }

    @Test fun anUnenumeratedRestoreLeavesTheResultAndClose() = withRollbackFixture(
        compose, rowsForOneReply(), restoreAnswer = json("success" to true, "restored_to" to "01234567", "directory" to "/project"),
    ) { session ->
        compose.openRollbackSheet(session)
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertTextContains("Files restored. Newer files are still there.")
        assertTrue(compose.restoreButtons().isEmpty())
        close()
        compose.waitForNoTag("file-changes-row")
    }

    @Test fun aFreshEmptyDiffKeepsTheSheetAndRetriesWithoutWriting() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        val points = session.points
        session.points = points.dropLast(1) + points.last().copy(files = emptyList())
        val reads = session.diffRequests.count { it == "step1" }
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertTextContains("Files changed. Review them again.")
        compose.waitForTag("checkpoint-unread:step1")
        compose.onNodeWithText("No changes found").assertExists()
        assertTrue(compose.restoreButtons().isEmpty())
        assertEquals(reads + 1, session.diffRequests.count { it == "step1" })
        assertTrue(session.restoreRequests.isEmpty())
        session.points = points
        tap("checkpoint-unread:step1")
        compose.waitForTag("checkpoint-restore:step1")
        compose.onNodeWithTag("checkpoint-restore:step1").assertIsEnabled()
        assertEquals(reads + 2, session.diffRequests.count { it == "step1" })
        assertTrue(session.restoreRequests.isEmpty())
        close()
    }

    @Test fun openingAnEmptyPointOffersRetry() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.undoUntilRow(session)
        val points = session.points
        session.points = points.dropLast(1) + points.last().copy(files = emptyList())
        compose.onNodeWithTag("file-changes-row").performClick()
        compose.waitForTag("checkpoint-unread:step1")
        compose.onNodeWithText("No changes found").assertExists()
        assertTrue(compose.restoreButtons().isEmpty())
        session.points = points
        tap("checkpoint-unread:step1")
        compose.waitForTag("checkpoint-restore:step1")
        compose.onNodeWithTag("checkpoint-restore:step1").assertIsEnabled()
        assertTrue(session.restoreRequests.isEmpty())
        close()
    }

    @Test fun anOlderPointRetriesAfterAnEmptyPreviewAndAfterAnEmptyPreflight() = withRollbackFixture(
        compose, rowsWithEarlierReply(), threePoints() + earlierPoint(),
    ) { session ->
        compose.openRollbackSheet(session)
        val empty = threePoints() + earlierPoint().copy(files = emptyList())
        val restored = threePoints() + earlierPoint().copy(files = listOf("later.md"))
        fun retryThenShowRestore() {
            compose.waitForTag("checkpoint-unread:prev1")
            compose.onNodeWithText("No changes found").assertExists()
            compose.onNodeWithTag("checkpoint-restore:prev1").assertDoesNotExist()
            assertTrue(session.restoreRequests.isEmpty())
            session.points = restored
            tap("checkpoint-unread:prev1")
            compose.waitForTag("checkpoint-restore:prev1")
            compose.onNodeWithTag("checkpoint-restore:prev1").assertIsEnabled()
        }
        session.points = empty
        tap("older-restore-points-toggle")
        tap("checkpoint-expand:prev1")
        retryThenShowRestore()
        session.points = empty
        fun restoreOlder() { compose.onNodeWithTag("checkpoint-restore:prev1").performScrollTo().performClick() }
        restoreOlder()
        retryThenShowRestore()
        assertTrue(session.restoreRequests.isEmpty())
        restoreOlder()
        compose.waitForNoTag("file-changes-sheet")
        assertEquals("prev1", session.restoreRequests.single().string("hash"))
    }

    @Test fun samePointsButAnotherFileRequiresReviewBeforeWriting() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        val point = session.points.last()
        session.points = session.points.dropLast(1) + point.copy(files = point.files + "extra.md")
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertTextContains("Files changed. Review them again.")
        compose.onNodeWithTag("checkpoint-file-name:step1:3").assertTextContains("extra.md", substring = true)
        compose.onNodeWithTag("checkpoint-restore:step1").assertIsEnabled()
        assertTrue(session.restoreRequests.isEmpty())
        tap("checkpoint-restore:step1")
        compose.waitForNoTag("file-changes-sheet")
        assertEquals("step1", session.restoreRequests.single().string("hash"))
    }

    @Test fun theOlderButtonChecksItsOwnPreviewAgain() = withRollbackFixture(
        compose, rowsWithEarlierReply(), threePoints() + earlierPoint(),
    ) { session ->
        compose.openRollbackSheet(session)
        tap("older-restore-points-toggle")
        tap("checkpoint-expand:prev1")
        compose.waitForTag("checkpoint-restore:prev1")
        session.points = threePoints() + earlierPoint().copy(files = listOf("later.md"))
        fun restore() { compose.onNodeWithTag("checkpoint-restore:prev1").performScrollTo().performClick() }
        restore()
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("checkpoint-file-name:prev1:0").assertTextContains("later.md", substring = true)
        assertTrue(session.restoreRequests.isEmpty())
        restore()
        compose.waitForNoTag("file-changes-sheet")
        assertEquals("prev1", session.restoreRequests.single().string("hash"))
    }

    @Test fun aPointThatLeftTheListIsNotRestoredAndNewIdsAreFoundAgain() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        session.points = otherFolder
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        assertTrue("a restore would change files in the new folder", session.restoreRequests.isEmpty())
        compose.onNodeWithTag("rollback-result").assertTextContains("These restore points changed. Close and open this again.")
        assertEquals("no button is left for points of another folder", emptyList<String>(), compose.restoreButtons())
        // Hermes had only dropped old points, which gives every other one a new id; the time and the reason stay.
        session.points = threePoints().map { it.copy(hash = it.hash + "-new") }
        tap("checkpoint-unread:step1")
        compose.waitForNoTag("rollback-result")
        compose.waitForTag("checkpoint-restore:step1-new")
        assertEquals(listOf("step1", "step1-new"), session.diffRequests.takeLast(2))
        tap("checkpoint-restore:step1-new")
        compose.waitForNoTag("file-changes-sheet")
        assertEquals("step1-new", session.restoreRequests.single().string("hash"))
    }

    @Test fun retryDoesNotSelectAMatchingCheckpointInADifferentFolder() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        session.fixture.sessions.getValue("chat-a").getJSONObject("info").put("cwd", "C:/synthetic-workspace/another")
        session.points = threePoints().map { it.copy(hash = it.hash + "-other") }
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        tap("checkpoint-unread:step1")
        compose.waitForNoTag("rollback-result")
        compose.waitForTag("checkpoint-unread:step1")
        assertTrue(!compose.has("older-restore-points-toggle"))
        compose.onNodeWithTag("rollback-selected-time").assertTextContains("synthetic-workspace", substring = true)
        assertTrue(compose.restoreButtons().isEmpty())
        assertTrue(session.restoreRequests.isEmpty())
    }

    @Test fun aChangeMadeWhileTheSheetIsOpenIsNotTakenBackUnseen() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        // Another chat in this folder wrote a file: every shown id is still there, and a restore would take that file back too.
        session.points = listOf(RollbackPoint("newer1", "before write_file", "2026-12-20T10:05:00+04:00", listOf("src/z.kt"))) + threePoints()
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertTextContains("These restore points changed. Close and open this again.")
        assertTrue(session.restoreRequests.isEmpty())
    }

    /** The sheet's folder and time, for a chat in that folder at that text size. "--arg picture=1" also hands back a picture. */
    private fun folderAndTime(
        name: String, textSize: Float, direction: LayoutDirection = LayoutDirection.Ltr, check: (folder: SemanticsNode, time: SemanticsNode) -> Unit,
    ) = withRollbackFixture(compose, rowsForOneReply(), direction = direction) { session ->
        session.fixture.sessions.getValue("chat-a").getJSONObject("info").put("cwd", "C:/synthetic-workspace/$name")
        // Taken back at the end: the next test's activity may share these resources.
        val resources = compose.activity.resources
        val own = resources.configuration.fontScale
        @Suppress("DEPRECATION")
        fun use(size: Float) = compose.runOnUiThread { resources.updateConfiguration(Configuration(resources.configuration).apply { fontScale = size }, resources.displayMetrics) }
        use(textSize)
        try {
            compose.openRollbackSheet(session)
            compose.waitUntil(15_000) { compose.has("checkpoint-file:step1:0") }
            if (InstrumentationRegistry.getArguments().containsKey("picture")) reportPicture()
            val (folder, time) = compose.onNodeWithTag("rollback-selected-time", useUnmergedTree = true).onChildren().fetchSemanticsNodes()
            assertTrue("the time is whole", whole(time))
            check(folder, time)
            // Last, so that an app without the dot is still judged by what can be read.
            compose.onNodeWithTag("rollback-selected-time").assertIsDisplayed().assertTextContains(isolateBidi(name) + " ·")
        } finally { use(own) }
    }

    /** Not hasVisualOverflow: Compose reports the row's whole room as the text's width, so that says "cut" for every shorter text. */
    private fun whole(text: SemanticsNode) = drawn(text).run { !isLineEllipsized(0) && getLineEnd(0, visibleEnd = true) == layoutInput.text.length }

    @Test fun aLongFolderNameCanStillBeReadAtTwiceTheText() {
        val name = "a-folder-name-" + "that-no-phone-shows-in-one-line-".repeat(5) + "end"
        folderAndTime(name, 2f) { folder, _ ->
            // Android keeps hidden letters in the text without any width; the first of them carries the "…", so one letter alone proves nothing.
            fun readable(letter: Int) = drawn(folder).getBoundingBox(letter + 1).width > 1f // the text begins with the invisible isolate
            assertTrue("the name's start can be read", (0..3).all(::readable))
            assertTrue("the name's end can be read", (name.length - 4 until name.length).all(::readable))
            assertTrue("only its middle gives way", !readable(name.length / 2))
        }
    }

    @Test fun aShortFolderNameIsWholeAtTwiceTheText() = folderAndTime("beacon", 2f) { folder, _ -> assertTrue("the name is whole", whole(folder)) }

    @Test fun aShortFolderNameAndTheTimeShareOneLine() = folderAndTime("beacon", 1f) { folder, time ->
        assertTrue("the name is whole", whole(folder))
        assertEquals("both stand on one line", folder.positionInRoot.y, time.positionInRoot.y, 0.5f)
    }

    /** Where the dot stands shows only in the picture: Compose hands tests a copy of the text, laid out for the phone's language and not for this direction. */
    @Test fun rightToLeftTheTimeFollowsTheNameAndTheChangesStayInOrder() = folderAndTime(".beacon", 1f, LayoutDirection.Rtl) { folder, time ->
        assertTrue("the time follows on the left", time.positionInRoot.x < folder.positionInRoot.x)
        val file = compose.onNodeWithTag("checkpoint-file-name:step1:0")
        val line = compose.onNodeWithTag("checkpoint-inline-diff:step1:0-line:0")
        for (text in listOf(file, line)) assertEquals(TextDirection.Ltr, drawn(text.fetchSemanticsNode()).layoutInput.style.textDirection)
        val files = compose.onNodeWithTag("checkpoint-stat:step1").fetchSemanticsNode()
        val changes = compose.onNodeWithTag("checkpoint-diff:step1").fetchSemanticsNode()
        assertEquals("the files and the changes begin at the same left edge", files.positionInRoot.x, changes.positionInRoot.x, 0.5f)
    }

    @Test fun aFailedFolderReadPreservesThePreviewHeadingWithoutAllowingRestore() = withRollbackFixture(
        compose, rowsWithEarlierReply(), threePoints() + earlierPoint(),
    ) { session ->
        compose.undoUntilRow(session)
        session.fixture.sessions.getValue("chat-a").getJSONObject("info").remove("cwd")
        compose.onNodeWithTag("file-changes-row").performClick()
        compose.waitForTag("checkpoint-unread:step1")
        compose.onNodeWithTag("before-that-message").assertExists()
        compose.onNodeWithTag("rollback-selected-time").assertTextContains("synthetic-workspace", substring = true)
        compose.onNodeWithTag("older-restore-points-toggle").assertIsNotEnabled()
        compose.onNodeWithTag("checkpoint-file-name:step1:2").assertTextContains("src/c.kt", substring = true)
        assertTrue(compose.restoreButtons().isEmpty())
        assertTrue(session.restoreRequests.isEmpty())
    }

    @Test fun unreadAtTheTapKeepsFilesUntilRetrySucceeds() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        session.unreadable += "step1"
        tap("checkpoint-restore:step1")
        compose.waitForTag("checkpoint-unread:step1")
        compose.onNodeWithTag("checkpoint-file-name:step1:2").assertTextContains("src/c.kt", substring = true)
        assertTrue(compose.restoreButtons().isEmpty())
        assertTrue(session.restoreRequests.isEmpty())
        session.unreadable -= "step1"
        compose.onNodeWithTag("checkpoint-unread:step1").performClick()
        compose.waitUntil(15_000) { session.vm.rollbackReviews.value["chat-a"]?.canRestore == true }
        compose.onNodeWithTag("checkpoint-restore:step1").assertIsEnabled()
    }

    @Test fun aSheetOpenedAfterTheFolderChangedHasNoRestoreButton() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.undoUntilRow(session)
        session.points = otherFolder
        compose.onNodeWithTag("file-changes-row").performClick()
        compose.waitUntil(15_000) { session.vm.rollbackReviews.value["chat-a"]?.reading == false && shows("Couldn't load content") }
        assertEquals("the phone cannot tell the chat still stands in that point's folder", emptyList<String>(), compose.restoreButtons())
        assertTrue(!compose.has("older-restore-points-toggle"))
    }

    @Test fun nothingIsRestoredIntoAFolderTheSheetDidNotName() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        val info = session.fixture.sessions.getValue("chat-a").getJSONObject("info")
        compose.openRollbackSheet(session)
        // Another device moved the chat; the points alone would not show it.
        info.put("cwd", "C:/elsewhere")
        tap("checkpoint-restore:step1")
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertTextContains("These restore points changed. Close and open this again.")
        assertEquals(emptyList<String>(), compose.restoreButtons())
        close()
        // Hermes does not say which folder it is.
        info.remove("cwd")
        compose.onNodeWithTag("file-changes-row").performClick()
        compose.waitUntil(15_000) { session.vm.rollbackReviews.value["chat-a"]?.reading == false && shows("Couldn't load content") }
        assertEquals("no folder, no button", emptyList<String>(), compose.restoreButtons())
        assertTrue(session.restoreRequests.isEmpty())
    }

    @Test fun movingTheChatToAnotherFolderEndsTheReview() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        fun move(folder: String) = compose.runOnIdle {
            session.vm.conversationAction(session.scope.session, "/api/projects/assign", json("profile_default" to true, "path" to folder))
        }.let { job -> compose.waitUntil(15_000) { job.isCompleted }; compose.waitForIdle() }
        // The undone chat is empty, and an empty chat goes by its folder: here no project owns that folder.
        session.fixture.projects.clear()
        compose.undoUntilRow(session)
        move("C:/synthetic-workspace")
        assertTrue("the same folder changes nothing", compose.has("file-changes-row"))
        move("C:/synthetic-workspace/research")
        compose.waitForNoTag("file-changes-row")
    }

    @Test fun aFoldKeepsTheRowTheSheetAndAnOpenedOlderPoint() = withRollbackFixture(compose, rowsWithEarlierReply(), threePoints() + earlierPoint()) { session ->
        compose.openRollbackSheet(session)
        tap("older-restore-points-toggle")
        tap("checkpoint-expand:prev1")
        compose.waitForTag("checkpoint-file:prev1:0")
        session.fold()
        compose.waitForTag("file-changes-row")
        compose.waitForTag("file-changes-sheet")
        compose.onNodeWithTag("checkpoint-restore:step1").assertIsDisplayed().assertIsEnabled()
        compose.waitForTag("checkpoint-file:prev1:0")
    }

    @Test fun aFoldDuringAPartialRestoreKeepsOnlyTheResult() = withRollbackFixture(
        compose, rowsForOneReply(), restoreAnswer = json("success" to true, "restored_files" to JSONArray().put("src/a.kt"),
            "skipped_user_edits" to JSONArray().put("src/b.kt"), "failed_deletes" to JSONArray().put("src/c.kt")),
    ) { session ->
        session.fixture.holdRestoreAcknowledgement = true
        compose.openRollbackSheet(session)
        tap("checkpoint-restore:step1")
        compose.waitUntil(15_000) { session.fixture.hasHeldAcknowledgement() }
        session.fold()
        compose.waitForTag("file-changes-sheet")
        compose.onNodeWithTag("rollback-working").assertIsDisplayed()
        compose.onNodeWithTag("checkpoint-restore:step1").assertIsNotEnabled()
        session.fixture.releaseHeldOnly()
        compose.waitForTag("rollback-result")
        compose.onNodeWithTag("rollback-result").assertIsDisplayed().assertTextContains("1 file restored", substring = true)
            .assertTextContains("2 files kept", substring = true)
        assertTrue(compose.restoreButtons().isEmpty())
        assertTrue(!compose.has("checkpoint-diff:step1"))
        assertEquals(1, session.restoreRequests.size)
        session.fold()
        compose.waitForTag("rollback-result")
        assertTrue("the sheet said it, so no notice does", session.vm.ui.value.notice != "1 file restored")
    }

    @Test fun aRestoreThatEndsWithTheSheetClosedIsSaidOnceAsANotice() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        session.fixture.holdRestoreAcknowledgement = true
        compose.openRollbackSheet(session)
        tap("checkpoint-restore:step1")
        compose.waitUntil(15_000) { session.fixture.hasHeldAcknowledgement() }
        close()
        session.fold()
        session.fixture.releaseHeldOnly()
        compose.waitUntil(15_000) { session.vm.ui.value.notice == "1 file restored" }
        compose.waitForNoTag("file-changes-row")
        compose.runOnIdle { session.vm.clearMessage() }
        session.fold()
        assertTrue("said once", session.vm.ui.value.notice != "1 file restored")
    }

    @Test fun anotherChatEndsTheRowAndTheResultWaitsForItsOwnChat() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        fun open(chat: String) {
            compose.runOnIdle { session.vm.selectSession(chat) }
            compose.waitUntil(15_000) { session.vm.chat.value.sessionId == chat }
            compose.waitForIdle()
        }
        session.fixture.holdRestoreAcknowledgement = true
        compose.openRollbackSheet(session)
        tap("checkpoint-restore:step1")
        compose.waitUntil(15_000) { session.fixture.hasHeldAcknowledgement() }
        close()
        open("chat-b")
        session.fixture.releaseHeldOnly()
        compose.waitUntil(15_000) { session.vm.rollbackReviews.value["chat-a"]?.result != null }
        compose.waitForIdle()
        assertTrue("the other chat does not say it", session.vm.ui.value.notice != "1 file restored")
        open("chat-a")
        compose.waitUntil(15_000) { session.vm.ui.value.notice == "1 file restored" }
        assertTrue("opening another chat ended the row", !compose.has("file-changes-row"))
        assertTrue(session.vm.rollbackReviews.value.isEmpty())
    }
}

/** The screen as it is, through the run's own output: no file to fetch from a shared phone. In small parts with a pause, or a full buffer ends that output. */
internal fun reportPicture() {
    val instrumentation = InstrumentationRegistry.getInstrumentation()
    fun report(key: String, value: String) = instrumentation.sendStatus(2, Bundle().apply { putString(key, value) })
    Thread.sleep(500) // the last motion on the screen
    val picture = checkNotNull(instrumentation.uiAutomation.takeScreenshot())
    report("picture_size", "${picture.width}x${picture.height}")
    val bytes = ByteArrayOutputStream().also { picture.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    Base64.encodeToString(bytes, Base64.NO_WRAP).chunked(12_000).forEachIndexed { at, part -> report("picture_$at", part); Thread.sleep(30) }
}
