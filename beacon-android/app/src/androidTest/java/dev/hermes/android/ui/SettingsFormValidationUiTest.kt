package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.showPage
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Rule
import org.junit.Test

/**
 * 287 and 288 on a device (Should 8 of the S3 review gave them their own Compose tests): Save opens the first field at fault and
 * shows its sentence under that field, and leaving an edited form asks before it throws the change away.
 */
class SettingsFormValidationUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val server = ActionForm("MCP server", "/api/mcp/servers/alpha",
        listOf(Field("name", "Name", required = true), Field("url", "URL"), Field("command", "Command")),
        seed = json("name" to "alpha", "url" to "", "command" to ""))

    private fun open(vm: BeaconViewModel) {
        compose.showPage {
            val form by vm.form.collectAsState()
            form?.let { NativeForm(vm, it) }
        }
        compose.runOnIdle { vm.openForm(server) }
        compose.waitForIdle()
        compose.onNodeWithText("MCP server").assertIsDisplayed()
    }

    @Test fun saveOpensTheFirstFieldAtFaultAndShowsItsSentenceUnderIt() = withClientlessVm(compose) { vm ->
        open(vm)
        compose.onNodeWithTag("form-field:name").performTextReplacement("")
        compose.onNodeWithText("Save").performClick()
        // The sentence is a text field's supporting text, which merges into the field's own node, so its tag is read unmerged.
        compose.onNodeWithTag("form-error:name", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("Required").assertIsDisplayed()
        compose.onNodeWithTag("form-field:name").assertIsFocused()
        // Nothing reached Hermes: the form is still open, with the sentence under the bad field.
        compose.onNodeWithText("MCP server").assertIsDisplayed()
    }

    @Test fun leavingAnEditedFormAsksBeforeItDiscardsTheChange() = withClientlessVm(compose) { vm ->
        open(vm)
        compose.onNodeWithTag("form-field:url").performTextReplacement("https://example.com")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
        compose.onNodeWithText("Keep editing").performClick()
        compose.onNodeWithText("Discard changes?").assertDoesNotExist()
        compose.onNodeWithText("MCP server").assertIsDisplayed()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithTag("form-discard").performClick()
        compose.waitUntil(5_000) { vm.form.value == null }
    }

    @Test fun aClearedSavedValueCountsAsAnEditAndAsksToo() = withClientlessVm(compose) { vm ->
        open(vm)
        // The name came from the server; clearing it is a change the owner must be asked about (Should 2 of the S3 review).
        compose.onNodeWithTag("form-field:name").performTextReplacement("")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("Discard changes?").assertIsDisplayed()
    }
}
