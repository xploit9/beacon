package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hermes.android.data.TeachAction
import dev.hermes.android.data.TeachProgress
import dev.hermes.android.data.TeachStage

/** Fixed words the teach control shows through uiText, for the translation checks. */
internal val AgentPhoneTeachStrings = listOf(
    "Saving…", "Saved", "Couldn't save", "Turn the phone on first.",
    "Teach", "Recording", "Recording stopped", "1 step", "{0} steps", "Starting…", "Finish", "Cancel", "Cancelling…", "Cancelled",
    "No steps recorded", "Couldn't read the screen", "Check Skills", "Not saved", "Updating…", "Offline",
    "Name this errand", "Save", "Retry",
)

/** What the plugin accepts of the owner's own name for the errand (`agent_phone_teach.NAME_MAX`). */
internal const val TEACH_NAME_MAX = 27

@Composable
internal fun AgentPhoneTeachControls(
    progress: TeachProgress,
    available: Boolean,
    enabled: Boolean,
    onTeach: (TeachAction, String) -> Unit,
) {
    val stage = progress.stage
    var naming by remember { mutableStateOf(false) }
    var errand by remember { mutableStateOf("") }
    if (!available && stage == TeachStage.Idle) return
    val status = when (stage) {
        TeachStage.Idle -> null
        TeachStage.Starting -> uiText("Starting…")
        TeachStage.Recording -> {
            val count = uiText(if (progress.steps == 1) "1 step" else "{0} steps").replace("{0}", progress.steps.toString())
            // A recording that reached its end stops where it is: the skill says so, and the owner is told, not promised a save
            joinDots(uiText(if (progress.reason == "full") "Recording stopped" else "Recording"), count)
        }
        TeachStage.Saving -> uiText("Saving…")
        TeachStage.Cancelling -> uiText("Cancelling…")
        TeachStage.Saved -> uiText("Saved")
        TeachStage.Cancelled -> uiText("Cancelled")
        TeachStage.Failed -> uiText(when (progress.reason) {
            "off" -> "Turn the phone on first."
            "update" -> "Updating…"
            "offline" -> "Offline"
            "unknown" -> "Check Skills"
            "empty" -> "No steps recorded"
            "unreadable" -> "Couldn't read the screen"
            "interrupted", "removed", "replaced" -> "Not saved"
            else -> "Couldn't save"
        })
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        status?.let {
            // A screen that could not be read is a hint under the count, and says nothing about the steps recorded so far.
            val detail = if (stage == TeachStage.Recording && progress.steps == 0) when (progress.reason) {
                "empty" -> uiText("No steps recorded")
                "unreadable" -> uiText("Couldn't read the screen")
                else -> null
            } else null
            Text(listOfNotNull(it, detail).joinToString("\n"),
                Modifier.semantics { liveRegion = LiveRegionMode.Polite }.testTag("agent-phone-teach-progress"),
                style = MaterialTheme.typography.bodyMedium)
        }
        if (available) {
            if (stage == TeachStage.Recording) Row(Modifier.fillMaxWidth()) {
                // Finish asks what the errand is called: Hermes shows the skill by that name, and never by the screen's words.
                TextButton(onClick = { errand = ""; naming = true }, enabled = enabled,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("agent-phone-teach-finish")) { Text(uiText("Finish")) }
                TextButton(onClick = { onTeach(TeachAction.Cancel, "") }, enabled = enabled,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("agent-phone-teach-cancel")) { Text(uiText("Cancel")) }
            } else if (!stage.inSession) Row(Modifier.fillMaxWidth()) {
                // A save Hermes refused keeps its steps: Retry sends Finish again, and the plugin's Finish keeps the name it was
                // given. Teach beside it always starts a new, empty recording.
                if (progress.retryable) TextButton(onClick = { onTeach(TeachAction.Finish, "") }, enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("agent-phone-teach-retry")) { Text(uiText("Retry")) }
                TextButton(onClick = { onTeach(TeachAction.Start, "") }, enabled = enabled,
                    modifier = Modifier.heightIn(min = 48.dp).testTag("agent-phone-teach-start")) { Text(uiText("Teach")) }
            }
        }
    }
    if (naming) {
        AlertDialog(
            onDismissRequest = { naming = false },
            title = { Text(uiText("Name this errand")) },
            // The name opens with the keyboard up: the request sits in the dialog's own composition, where the field is attached, so
            // the owner taps Finish and types at once instead of tapping the field first.
            text = {
                val focus = remember { FocusRequester() }
                val keyboard = LocalSoftwareKeyboardController.current
                LaunchedEffect(Unit) { runCatching { focus.requestFocus() }; keyboard?.show() }
                OutlinedTextField(errand, { errand = it.take(TEACH_NAME_MAX) }, singleLine = true,
                    modifier = Modifier.focusRequester(focus).testTag("agent-phone-teach-name"))
            },
            confirmButton = { TextButton(onClick = { naming = false; onTeach(TeachAction.Finish, errand.trim()) },
                modifier = Modifier.testTag("agent-phone-teach-save")) { Text(uiText("Save")) } },
            dismissButton = { TextButton(onClick = { naming = false }) { Text(uiText("Cancel")) } })
    }
}
