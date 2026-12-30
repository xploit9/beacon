package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Hermes 1.1.0 packs several proposed schedules into one card; long external names must not move its buttons off screen. */
class ScheduleJobsCardUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun longJobNamesWrapAndLeaveBothButtonsOnScreen() = withClientlessVm(compose) { vm ->
        val longName = "Prepare the quarterly research archive for the northern region with a deliberately long descriptive name that needs to wrap"
        val prompt = json(
            "kind" to "approval",
            "approval_id" to "synthetic-schedule",
            "description" to "Schedule these 2 jobs",
            "choices" to JSONArray().put("once").put("deny"),
            "jobs" to JSONArray()
                .put(json("index" to 1, "name" to longName, "summary" to "First"))
                .put(json("index" to 2, "name" to "A second job stays visible", "summary" to "Second")),
        )
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                        ApprovalPromptCard(vm, prompt, promptScope = null, motionEnabled = false)
                    }
                }
            }
        }
        compose.onNodeWithTag("approval-job:0").assertIsDisplayed()
        compose.onNodeWithTag("approval-job:1").assertIsDisplayed()
        val longBounds = compose.onNodeWithTag("approval-job:0").fetchSemanticsNode().boundsInRoot
        val shortBounds = compose.onNodeWithTag("approval-job:1").fetchSemanticsNode().boundsInRoot
        assertTrue("the long job name wraps onto more than one line", longBounds.height > shortBounds.height * 1.5f)
        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        for (label in listOf("Allow once", "Deny")) {
            val button = compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            assertTrue("$label stays within the card's width", button.left >= root.left && button.right <= root.right + 0.5f)
            assertTrue("$label stays on screen", button.bottom <= root.bottom + 0.5f)
        }
    }

    /** PLUGIN-S3: on a new-job card Hermes' always is the grant for new jobs that only message the person (approval/schedule_card.py). */
    @Test fun aNewJobsCardsAlwaysSaysItAllowsNewJobs() = withClientlessVm(compose) { vm ->
        val prompt = json(
            "kind" to "approval",
            "approval_kind" to "schedule",
            "approval_id" to "synthetic-schedule-always",
            "description" to "Schedule: Nightly",
            "choices" to JSONArray().put("once").put("session").put("always").put("deny"),
            "jobs" to JSONArray().put(json("index" to 1, "name" to "Nightly", "summary" to "Every night")),
        )
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                        ApprovalPromptCard(vm, prompt, promptScope = null, motionEnabled = false)
                    }
                }
            }
        }
        compose.onNodeWithText("Schedule this job?").assertIsDisplayed()
        compose.onNodeWithText("Always allow new jobs").assertIsDisplayed()
        compose.onNodeWithText("Always allow").assertDoesNotExist()
    }
}
