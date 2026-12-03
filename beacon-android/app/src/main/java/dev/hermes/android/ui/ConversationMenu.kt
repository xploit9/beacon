package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.DriveFileMove
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.nativeSessionFlag
import dev.hermes.android.core.*
import org.json.JSONObject

/** "Add to project…" or "Remove from <project>", from where Hermes files the conversation; [onOpen] adds a way to the project itself. */
@Composable internal fun ConversationProjectItem(vm: BeaconViewModel, id: String, onAdd: () -> Unit, onDone: () -> Unit, onOpen: ((String) -> Unit)? = null) {
    val data by vm.data.collectAsStateWithLifecycle()
    val pending by vm.conversationPending.collectAsStateWithLifecycle()
    val changingProject = projectChangePending(vm, id, pending)
    LaunchedEffect(id) { vm.loadConversationProject(id, quiet = true) }
    // A known answer stays shown while it refreshes, so the item does not flicker.
    val record = data["project-of:$id"]?.takeIf { it.string("session_id") == id && it.has("project") }
    val project = record?.optJSONObject("project")
    when {
        // A read that failed leaves no answer to wait for: offer another try rather than a dead item.
        record == null && data["project-of:$id"]?.has("_error") == true -> DropdownMenuItem({ Text(uiText("Couldn’t load project. Try again")) }, { vm.loadConversationProject(id) }, leadingIcon = { Icon(Icons.Rounded.Refresh, null) }, modifier = Modifier.testTag("conversation-project-retry"))
        record == null -> DropdownMenuItem({ Text(uiText("Project…")) }, {}, leadingIcon = { Icon(Icons.Rounded.Folder, null) }, enabled = false)
        project != null -> {
            if (onOpen != null) DropdownMenuItem({ Text(uiText("Open") + " " + project.string("name")) }, leadingIcon = { Icon(Icons.Rounded.FolderOpen, null) }, modifier = Modifier.testTag("conversation-project-open"),
                onClick = { onDone(); onOpen(project.string("id")) })
            DropdownMenuItem({ Text(uiText("Move to another project…")) }, enabled = !changingProject, leadingIcon = { Icon(Icons.AutoMirrored.Rounded.DriveFileMove, null) }, modifier = Modifier.testTag("conversation-project-move"),
                onClick = { onDone(); onAdd() })
            val removedFrom = uiText("Removed from {0}")
            DropdownMenuItem({ Text(uiText("Remove from {0}").replace("{0}", project.string("name"))) }, enabled = !changingProject, leadingIcon = { Icon(Icons.Rounded.FolderOff, null) }, modifier = Modifier.testTag("conversation-project-remove"),
                onClick = { onDone(); removeChatFromProject(vm, id, project, removedFrom) })
        }
        else -> DropdownMenuItem({ Text(uiText("Add to project…")) }, enabled = !changingProject, leadingIcon = { Icon(Icons.Rounded.CreateNewFolder, null) }, modifier = Modifier.testTag("conversation-project-add"),
            onClick = { onDone(); onAdd() })
    }
}

/** The long-press menu of a conversation in history: pin, rename, project, archive, delete. */
@Composable internal fun ConversationMenuItems(vm: BeaconViewModel, row: JSONObject, onDone: () -> Unit, onRename: () -> Unit, onProject: () -> Unit, onDelete: () -> Unit) {
    val id = sessionRowId(row)
    val activeProfile = vm.ui.collectAsStateWithLifecycle().value.profile
    val profile = row.string("profile", activeProfile)
    val pending by vm.conversationPending.collectAsStateWithLifecycle()
    val targetKey = vm.client?.scope?.copy(profile = profile, session = id)?.key
    val busy = pending.any { it.startsWith("$targetKey|") }
    val pinned = nativeSessionFlag(row, "pinned")
    val archived = row.optBoolean("archived")
    DropdownMenuItem({ Text(conversationMenuTitle(uiText(if (pinned) "Unpin" else "Pin"))) }, leadingIcon = { Icon(Icons.Rounded.PushPin, null) }, modifier = Modifier.testTag("conversation-pin"),
        enabled = !busy, onClick = { onDone(); vm.conversationAction(id, "/api/session/pin", json("pinned" to !pinned), if (pinned) "Unpinned" else "Pinned", profile) })
    DropdownMenuItem({ Text(conversationMenuTitle(uiText("Rename"))) }, enabled = !busy, leadingIcon = { Icon(Icons.Rounded.Edit, null) }, onClick = { onDone(); onRename() })
    if (profile == activeProfile && (!busy || projectChangePending(vm, id, pending))) {
        ConversationProjectItem(vm, id, onAdd = onProject, onDone = onDone, onOpen = { vm.toggleSessions(false); openProjectFromChat(vm, it) })
    }
    DropdownMenuItem({ Text(conversationMenuTitle(uiText(if (archived) "Unarchive" else "Archive"))) }, leadingIcon = { Icon(if (archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive, null) },
        enabled = !busy, modifier = Modifier.testTag("conversation-archive"), onClick = { onDone(); vm.conversationAction(id, "/api/session/archive", json("archived" to !archived), if (archived) "Unarchived" else "Archived", profile) })
    DropdownMenuItem({ Text(conversationMenuTitle(uiText("Delete")), color = MaterialTheme.colorScheme.error) }, leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
        enabled = !busy, modifier = Modifier.testTag("conversation-delete"), onClick = { onDone(); onDelete() })
    if (busy) DropdownMenuItem({ Text(uiText("Working…")) }, {}, enabled = false)
}

@Composable internal fun RenameConversationDialog(vm: BeaconViewModel, id: String, profile: String, title: String, onDismiss: () -> Unit) {
    // The name opens ready to edit, with the cursor after it: typed words add to the name, not before it.
    var field by remember(id) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(title, androidx.compose.ui.text.TextRange(title.length))) }
    val name = field.text
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(id) { runCatching { focus.requestFocus() } }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(uiText("Rename")) },
        text = { OutlinedTextField(field, { field = if (it.text.length <= 200) it else androidx.compose.ui.text.input.TextFieldValue(it.text.take(200), androidx.compose.ui.text.TextRange(200)) }, singleLine = true,
            modifier = Modifier.focusRequester(focus).testTag("conversation-rename-field")) },
        confirmButton = { TextButton(onClick = { onDismiss(); vm.conversationAction(id, "/api/session/rename", json("title" to name.trim()), "Renamed", profile) }, enabled = name.isNotBlank() && name.trim() != title) { Text(uiText("Save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("Cancel")) } })
}

@Composable internal fun DeleteConversationDialog(vm: BeaconViewModel, id: String, profile: String, title: String, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(uiText("Delete chat?")) }, text = { Text(title.ifBlank { uiText("Untitled chat") } + "\n\n" + uiText("This deletes it from Hermes on every device. It can’t be undone.")) },
        confirmButton = { TextButton(onClick = { onDismiss(); vm.conversationAction(id, "/api/session/delete", done = "Deleted", profile = profile) }, modifier = Modifier.testTag("conversation-delete-confirm")) { Text(uiText("Delete"), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("Cancel")) } })
}

/** A thin rule with the day between messages from different days. */
@Composable internal fun DayDivider(label: String) {
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth().testTag("day-divider"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
        Text(label, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f))
    }
}
