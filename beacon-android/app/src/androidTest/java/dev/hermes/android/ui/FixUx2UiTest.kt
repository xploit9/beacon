package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.hermes.android.core.json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test

/** fix-ux2 (REVIEW-FIXUX-129 #2 and #5): what the owner reads on the clarify card and in the background sheet. */
class FixUx2UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val fruit = "Which fruit do you prefer?"
    private val notice = "No reply came in time."
    private fun clarify(outcome: String, notice: String? = null, answer: String? = null) = json("name" to "clarify", "status" to "completed", "tool_call_id" to "call-clarify-2",
        "args" to json("questions" to JSONArray().put(json("question" to fruit))),
        "result" to json("responses" to JSONArray().put(json("question" to fruit, "choices_offered" to JSONArray(listOf("Apple", "Mango")),
            "status" to if (answer == null) "unanswered" else "answered", "user_response" to (answer ?: JSONObject.NULL))), "outcome" to outcome)
            .apply { notice?.let { put("notice", it) } }.toString())

    /** A wait that timed out is not a success: no "Completed" tick, and the folded card says so with Hermes' own notice. */
    @Test fun aClarifyThatTimedOutShowsNoSuccessTickAndSaysWhy() {
        compose.setContent { MaterialTheme { ToolCard(clarify("timed_out", notice)) } }
        compose.onNodeWithTag("tool-card-status", useUnmergedTree = true).assertContentDescriptionEquals("Not answered")
        compose.onNodeWithTag("tool-card-answer").assertTextEquals("Not answered · $notice")
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithText("Not answered").assertIsDisplayed()
        compose.onNodeWithText(notice).assertIsDisplayed()
    }

    @Test fun aClarifyThatWasCancelledSaysNotAnsweredWithNothingAfterIt() {
        compose.setContent { MaterialTheme { ToolCard(clarify("cancelled")) } }
        compose.onNodeWithTag("tool-card-status", useUnmergedTree = true).assertContentDescriptionEquals("Not answered")
        compose.onNodeWithTag("tool-card-answer").assertTextEquals("Not answered")
    }

    @Test fun aSubmittedClarifyStillReadsCompletedWithTheAnswer() {
        compose.setContent { MaterialTheme { ToolCard(clarify("submitted", answer = "Mango")) } }
        compose.onNodeWithTag("tool-card-status", useUnmergedTree = true).assertContentDescriptionEquals("Completed")
        compose.onNodeWithTag("tool-card-answer").assertTextEquals("You answered: Mango")
    }

    private fun processes(vararg rows: Pair<String, String?>) = conversationBackgroundActivity(json("subagents" to JSONArray()),
        json("processes" to JSONArray().apply { rows.forEachIndexed { i, (status, reason) ->
            put(json("session_id" to "process-$i", "command" to "synthetic build $i", "status" to status, "completion_reason" to reason,
                "exit_code" to if (reason == "completed") 0 else 1, "started_epoch" to 110, "exited_at" to 140))
        } }), 150)

    @Test fun theSheetCountsCompletedRowsAndTheStripHides() {
        val activity = processes("exited" to "completed")
        org.junit.Assert.assertEquals("Completed", activity.items.single().status)
        val look = fixUx3bLook()
        compose.setContent { FixUx3bTheme(look) { Column { ChatActivityStrip(activity) {}; ChatActivitySheet(activity, onDismiss = {}) } } }
        fixUxShot("fixux3b-background-completed")
        compose.onAllNodesWithTag("chat-activity-strip").assertCountEquals(0)
        compose.onNodeWithText("${backgroundLabel(look)} · 1").assertIsDisplayed()
        compose.onNodeWithText("synthetic build 0").assertIsDisplayed()
    }

    /** After a failed status read a row's status is unknown: it may still run, so the count keeps it instead of claiming 0. */
    @Test fun theBackgroundCountKeepsARowWhoseStatusIsUnknown() {
        val unknown = reconcileBackgroundActivity(processes("running" to null), BackgroundActivitySummary(available = false))
        compose.setContent { MaterialTheme { ChatActivitySheet(unknown, onDismiss = {}) } }
        compose.onNodeWithText("Background · 1").assertIsDisplayed()
        compose.onNodeWithText("Status unknown", substring = true).assertIsDisplayed()
    }

    @Test fun theStripCountsOnlyRunningRows() {
        val activity = processes("running" to null, "exited" to "killed")
        val look = fixUx3bLook()
        compose.setContent { FixUx3bTheme(look) { ChatActivityStrip(activity) {} } }
        compose.onNodeWithTag("chat-activity-strip").assertIsDisplayed()
        if (look.language == "en") compose.onNodeWithText("1 process").assertIsDisplayed()
        fixUxShot("fixux3b-background-running-strip")
    }

    @Test fun theSheetCountsAStoppedRowBesideARunningOne() {
        val look = fixUx3bLook()
        compose.setContent { FixUx3bTheme(look) { ChatActivitySheet(processes("running" to null, "exited" to "killed"), onDismiss = {}) } }
        fixUxShot("fixux3b-background-running-sheet")
        compose.onNodeWithText("${backgroundLabel(look)} · 2").assertIsDisplayed()
    }

    private fun backgroundLabel(look: FixUx3bLook): String {
        val app = compose.activity.application as dev.hermes.android.BeaconApplication
        return translateUi(app.readTranslations().optJSONObject(look.language) ?: EmptyUiStrings, "Background")
    }
}
