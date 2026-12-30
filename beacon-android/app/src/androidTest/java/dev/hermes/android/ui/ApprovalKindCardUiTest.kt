package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.uiux.gaps.withClientlessVm
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Row 343 on the phone: the card filled as a real chat fills it (`gateway/session_pending_controls.py`: command, description, choices,
 * and `edit` for an editor's file change; never a `pattern_key`). Only a command says "Run a command" and has "shell" over its box. Dark and
 * light PNGs land under the app's external files `approval-kind`, before anything is checked. The VM is clientless, so nothing reaches Hermes.
 */
class ApprovalKindCardUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun aCommandSaysRunACommand() = shows("command", "Run a command", card("rm -rf ./synthetic-scratch", "recursive delete"))

    @Test fun computerUseSaysApprovalNeeded() = shows("computer-use", "Approval needed",
        card("computer_use: click element 3", "Allow computer_use to perform `click`?"))

    @Test fun anMcpToolSaysApprovalNeeded() = shows("mcp", "Approval needed",
        card("MCP tool 'send' on UNTRUSTED server 'synthetic' wants to run. This tool is write-capable (no readOnlyHint=true annotation) and may modify external state.",
            "Server 'synthetic' is configured 'trust: untrusted'. Approve to run 'send' once, for this session, or always, or deny to block it."))

    @Test fun aFileChangeSaysApprovalNeeded() = shows("file-change", "Approval needed",
        card("Edit synthetic/notes.txt", "Approve proposed file change", "once", "deny")
            .put("edit", JSONObject().put("path", "synthetic/notes.txt").put("old_text", "one").put("new_text", "two")))

    @Test fun aScheduleSaysScheduleThisJob() = shows("schedule", "Schedule this job?",
        card("<cronjob_manage> (schedule \"Morning brief\")", "Schedule \"Morning brief\": every day at 8", "once", "deny")
            .put("approval_kind", "schedule")
            .put("jobs", JSONArray().put(JSONObject().put("index", 1).put("name", "Morning brief").put("summary", "First"))),
        code = false) {
        compose.onNodeWithText("Schedule \"Morning brief\": every day at 8").assertIsDisplayed()
        compose.onNodeWithText("Morning brief").assertIsDisplayed()
    }

    @Test fun aJobChangeSaysChangeThisJob() = shows("schedule-edit", "Change this job?",
        card("<cronjob_manage> (change \"Water reminder\")", "Change \"Water reminder\": schedule: every 2h -> every 3h", "once", "deny")
            .put("approval_kind", "schedule_edit"), code = false) {
        compose.onNodeWithText("Change \"Water reminder\": schedule: every 2h -> every 3h").assertIsDisplayed()
    }

    private fun card(command: String, description: String, vararg choices: String = arrayOf("once", "deny", "session", "always")) =
        JSONObject().put("kind", "approval").put("prompt_id", "synthetic-prompt").put("command", command).put("description", description)
            .put("choices", JSONArray(choices.toList()))

    private fun shows(name: String, title: String, prompt: JSONObject, code: Boolean = true, verify: () -> Unit = {}) = withClientlessVm(compose) { vm ->
        val dark = mutableStateOf(true)
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = dark.value, skin = "default") {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                        Column(Modifier.padding(12.dp)) { ApprovalPromptCard(vm, prompt, null, motionEnabled = false) }
                    }
                }
            }
        }
        for (look in listOf("dark", "light")) {
            compose.runOnIdle { dark.value = look == "dark" }
            capture("$name-$look")
        }
        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onAllNodesWithText("shell").assertCountEquals(if (title == "Run a command") 1 else 0)
        compose.onAllNodesWithText("Code").assertCountEquals(0)
        if (code) compose.onNodeWithContentDescription("Copy code").assertIsDisplayed() else compose.onNodeWithContentDescription("Copy code").assertDoesNotExist()
        verify()
    }

    private fun capture(name: String) {
        compose.waitForIdle()
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        automation.waitForIdle(400, 4000)
        val bitmap = requireNotNull(automation.takeScreenshot()) { "No screenshot" }
        val shots = File(requireNotNull(ApplicationProvider.getApplicationContext<BeaconApplication>().getExternalFilesDir(null)), "approval-kind").apply { mkdirs() }
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }
}
