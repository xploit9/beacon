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

    @Test fun aClarifyThatTimedOutShowsNotAnsweredButNeverTheModelNotice() {
        compose.setContent { MaterialTheme { ToolCard(clarify("timed_out", notice)) } }
        compose.onNodeWithTag("tool-card-status", useUnmergedTree = true).assertContentDescriptionEquals("Not answered")
        compose.onNodeWithTag("tool-card-answer").assertTextEquals("Not answered")
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithTag("tool-card-status", useUnmergedTree = true).assertContentDescriptionEquals("Not answered")
        compose.onNodeWithText("Not answered").assertIsDisplayed()
        compose.onNodeWithText(notice, substring = true, useUnmergedTree = true).assertDoesNotExist()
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

    @Test fun aSkippedSubmitIsNotAnsweredAndAPartialSubmitKeepsTheGivenAnswer() {
        val item = androidx.compose.runtime.mutableStateOf(clarify("submitted"))
        compose.setContent { MaterialTheme { ToolCard(item.value) } }
        compose.onNodeWithTag("tool-card-status", useUnmergedTree = true).assertContentDescriptionEquals("Not answered")
        compose.onNodeWithTag("tool-card-answer").assertTextEquals("Not answered")
        compose.runOnIdle {
            item.value = clarify("submitted", answer = "Mango").apply {
                val result = JSONObject(getString("result"))
                result.getJSONArray("responses").put(json("question" to "How many?", "choices_offered" to JSONObject.NULL,
                    "status" to "skipped", "user_response" to JSONObject.NULL))
                put("result", result.toString())
            }
        }
        compose.onNodeWithTag("tool-card-status", useUnmergedTree = true).assertContentDescriptionEquals("Not answered")
        compose.onNodeWithText("You answered: Mango", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Not answered", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithText("Mango").assertIsDisplayed()
        compose.onNodeWithText("Not answered").assertIsDisplayed()
        compose.onNodeWithTag("tool-card-toggle").performClick()
        compose.onNodeWithText("You answered: Mango", substring = true).assertIsDisplayed()
    }

    private fun processes(vararg rows: Pair<String, String?>): BackgroundActivitySummary {
        val now = System.currentTimeMillis() / 1000
        return conversationBackgroundActivity(json("subagents" to JSONArray()),
            json("processes" to JSONArray().apply { rows.forEachIndexed { i, (status, reason) ->
                put(json("session_id" to "process-$i", "command" to "synthetic build $i", "status" to status, "completion_reason" to reason,
                    "exit_code" to if (reason == "completed") 0 else 1, "started_epoch" to now - 40, "exited_at" to now - 10))
            } }), now)
    }

    @Test fun theSheetCountsCompletedRowsAndTheStripHides() {
        val activity = processes("exited" to "completed")
        org.junit.Assert.assertEquals("Completed", activity.items.single().status)
        val look = fixUx3bLook()
        compose.setContent { FixUx3bTheme(look) { Column { ChatActivityStrip(activity) {}; ChatActivitySheet(activity, onDismiss = {}) } } }
        fixUxShot("fixux3b-background-completed")
        compose.onAllNodesWithTag("chat-activity-strip").assertCountEquals(0)
        compose.onNodeWithText("${groupLabel(look, "Done")} · 1").assertIsDisplayed()
        compose.onNodeWithText("synthetic build 0").assertIsDisplayed()
    }

    /** After a failed status read a row's status is unknown: it may still run, so the count keeps it instead of claiming 0. */
    @Test fun theBackgroundCountKeepsARowWhoseStatusIsUnknown() {
        val unknown = reconcileBackgroundActivity(processes("running" to null), BackgroundActivitySummary(available = false))
        compose.setContent { MaterialTheme { ChatActivitySheet(unknown, onDismiss = {}) } }
        compose.onNodeWithText("Running · 1").assertIsDisplayed()
        compose.onNodeWithText("Can't check now").assertIsDisplayed()
    }

    @Test fun theStripCountsOnlyRunningRows() {
        val activity = processes("running" to null, "exited" to "killed")
        val look = fixUx3bLook()
        compose.setContent { FixUx3bTheme(look) { ChatActivityStrip(activity) {} } }
        compose.onNodeWithTag("chat-activity-strip").assertIsDisplayed()
        if (look.language == "en") compose.onNodeWithText("1 running").assertIsDisplayed()
        fixUxShot("fixux3b-background-running-strip")
    }

    @Test fun theSheetCountsAStoppedRowBesideARunningOne() {
        val look = fixUx3bLook()
        compose.setContent { FixUx3bTheme(look) { ChatActivitySheet(processes("running" to null, "exited" to "killed"), onDismiss = {}) } }
        fixUxShot("fixux3b-background-running-sheet")
        compose.onNodeWithText("${groupLabel(look, "Running")} · 1").assertIsDisplayed()
        compose.onNodeWithText("${groupLabel(look, "Done")} · 1").assertIsDisplayed()
    }

    private fun groupLabel(look: FixUx3bLook, label: String): String {
        val app = compose.activity.application as dev.hermes.android.BeaconApplication
        return translateUi(app.readTranslations(look.language), label)
    }
}
