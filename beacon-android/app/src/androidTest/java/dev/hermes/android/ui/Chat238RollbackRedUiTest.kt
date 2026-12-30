package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** CHAT 238 device reds: they use only what the apps before this row have too, and check what the owner sees, not the wording. */
class Chat238RollbackRedUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun numberOnTheRow(): String? = compose.onNodeWithTag("file-changes-row").fetchSemanticsNode()
        .config[SemanticsProperties.Text].joinToString(" ") { it.text }.let { Regex("\\d+").find(it)?.value }

    @Test fun oneReplyThreeSnapshotsUndoShowsTheOldestThreeChangedFiles() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.undoUntilRow(session)
        assertEquals("3", numberOnTheRow())
    }

    @Test fun anEarlierRepliesFilesDoNotRaiseTheUndoneRepliesThreeFileCount() = withRollbackFixture(
        compose, rowsWithEarlierReply(), threePoints() + earlierPoint(), listOf("src/a.kt", "src/b.kt", "src/c.kt", "src/d.kt"),
    ) { session ->
        compose.undoUntilRow(session)
        assertEquals("3", numberOnTheRow())
    }

    @Test fun sendingANewMessageAfterUndoClearsTheRow() = withRollbackFixture(compose, rowsWithEarlierReply()) { session ->
        compose.undoUntilRow(session)
        compose.onNodeWithTag("message-input").performTextInput("A new question")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { session.fixture.requests.any { it.string("method") == "prompt.submit" } }
        compose.waitForNoTag("file-changes-row")
    }

    @Test fun anEmptyRestoreIsNotCalledRestored() = withRollbackFixture(
        compose, rowsForOneReply(), restoreAnswer = json("success" to true, "restored_files" to JSONArray(), "skipped_user_edits" to JSONArray().put("src/a.kt")),
    ) { session ->
        compose.openRollbackSheet(session)
        compose.onNodeWithTag("checkpoint-restore:step1").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithText("restored", substring = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("Hermes put no file back", compose.onAllNodesWithText("Checkpoint restored").fetchSemanticsNodes().isEmpty())
    }

    @Test fun theFirstRestoreButtonIsThePointBeforeThatMessage() = withRollbackFixture(compose, rowsForOneReply()) { session ->
        compose.openRollbackSheet(session)
        assertEquals("step1", compose.restoreButtons().first())
    }
}
