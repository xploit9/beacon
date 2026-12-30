package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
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

/** One row in every state, so Hermes' answer moves nothing under a finger; the project's sheet opens, changes or removes it. */
@Composable internal fun ConversationProjectItem(vm: BeaconViewModel, id: String, onAdd: () -> Unit, onDone: () -> Unit, enabled: Boolean = true) {
    val data by vm.data.collectAsStateWithLifecycle()
    val pending by vm.conversationPending.collectAsStateWithLifecycle()
    LaunchedEffect(id) { vm.loadConversationProject(id, quiet = true) }
    val record = data["project-of:$id"]
    val none = record?.has("project") == true && chatProjectOf(record, id) == null
    DropdownMenuItem({ Text(uiText(if (none) "Add to project…" else "Project"), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }, enabled = enabled && !projectChangePending(vm, id, pending),
        leadingIcon = { Icon(if (none) Icons.Rounded.CreateNewFolder else Icons.Rounded.Folder, null) }, modifier = Modifier.testTag("conversation-project"),
        onClick = { onDone(); onAdd() })
}

/** The long-press menu of a conversation in history: pin, read state, rename, project, archive, delete. */
@Composable internal fun ConversationMenuItems(
    vm: BeaconViewModel, row: JSONObject, onDone: () -> Unit, onRename: () -> Unit, onProject: () -> Unit, onDelete: () -> Unit,
    onPin: (() -> Unit)? = null, onArchive: (() -> Unit)? = null, onSelect: (() -> Unit)? = null,
) {
    val id = sessionRowId(row)
    val activeProfile = vm.ui.collectAsStateWithLifecycle().value.profile
    val profile = row.string("profile", activeProfile)
    val pending by vm.conversationPending.collectAsStateWithLifecycle()
    val targetKey = vm.client?.scope?.copy(profile = profile, session = id)?.key
    val busy = pending.any { it.startsWith("$targetKey|") }
    val pinned = nativeSessionFlag(row, "pinned")
    val archived = row.optBoolean("archived")
    val glances by vm.glances.collectAsStateWithLifecycle()
    val isUnread = sessionUnread(row, glances, activeProfile, open = false)
    DropdownMenuItem({ Text(conversationMenuTitle(uiText(if (pinned) "Unpin" else "Pin"))) }, leadingIcon = { Icon(Icons.Rounded.PushPin, null) }, modifier = Modifier.testTag("conversation-pin"),
        enabled = !busy, onClick = { onDone(); (onPin ?: { vm.conversationAction(id, "/api/session/pin", json("pinned" to !pinned), profile = profile) })() })
    DropdownMenuItem({ Text(conversationMenuTitle(uiText(if (isUnread) "Mark read" else "Mark unread"))) }, leadingIcon = { Icon(if (isUnread) Icons.Rounded.MarkEmailRead else Icons.Rounded.MarkEmailUnread, null) },
        enabled = !busy, modifier = Modifier.testTag("conversation-unread"),
        onClick = { onDone(); vm.setChatUnread(profile, id, unread = !isUnread) })
    DropdownMenuItem({ Text(conversationMenuTitle(uiText("Rename"))) }, enabled = !busy, leadingIcon = { Icon(Icons.Rounded.Edit, null) }, onClick = { onDone(); onRename() })
    if (profile == activeProfile) ConversationProjectItem(vm, id, onAdd = onProject, onDone = onDone, enabled = !busy)
    if (onSelect != null) DropdownMenuItem({ Text(conversationMenuTitle(uiText("Select"))) }, leadingIcon = { Icon(Icons.Rounded.CheckCircle, null) },
        modifier = Modifier.testTag("conversation-select"), onClick = { onDone(); onSelect() })
    DropdownMenuItem({ Text(conversationMenuTitle(uiText(if (archived) "Unarchive" else "Archive"))) }, leadingIcon = { Icon(if (archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive, null) },
        enabled = !busy, modifier = Modifier.testTag("conversation-archive"), onClick = { onDone(); (onArchive ?: { vm.conversationAction(id, "/api/session/archive", json("archived" to !archived), if (archived) "Unarchived" else "Archived", profile) })() })
    DropdownMenuItem({ Text(conversationMenuTitle(uiText("Delete")), color = MaterialTheme.colorScheme.error) }, leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = MaterialTheme.colorScheme.error) },
        enabled = !busy, modifier = Modifier.testTag("conversation-delete"), onClick = { onDone(); onDelete() })
}

@Composable internal fun RenameConversationDialog(vm: BeaconViewModel, rename: HistoryRename, onDismiss: () -> Unit) {
    var field by rename.field
    val name = field.text
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(rename.id) { runCatching { focus.requestFocus() } }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(uiText("Rename")) },
        text = { OutlinedTextField(field, { field = if (it.text.length <= 200) it else androidx.compose.ui.text.input.TextFieldValue(it.text.take(200), androidx.compose.ui.text.TextRange(200)) }, singleLine = true,
            modifier = Modifier.focusRequester(focus).testTag("conversation-rename-field")) },
        confirmButton = { TextButton(onClick = { onDismiss(); vm.conversationAction(rename.id, "/api/session/rename", json("title" to name.trim()), profile = rename.profile) }, enabled = name.isNotBlank() && name.trim() != rename.title) { Text(uiText("Save")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("Cancel")) } })
}

@Composable internal fun DeleteConversationDialog(vm: BeaconViewModel, id: String, profile: String, title: String, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(uiText("Delete chat?")) }, text = { Text(title.ifBlank { uiText("Untitled chat") } + "\n\n" + uiText("This deletes it and its calls from Hermes on every device. It can’t be undone.")) },
        confirmButton = { TextButton(onClick = { onDismiss(); vm.conversationAction(id, "/api/session/delete", profile = profile) }, modifier = Modifier.testTag("conversation-delete-confirm")) { Text(uiText("Delete"), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("Cancel")) } })
}

/** Row 237: asks once before the chats picked in History go. */
@Composable internal fun DeleteChatsDialog(count: Int, onDelete: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(uiText(if (count == 1) "Delete chat?" else "Delete chats?")) },
        text = { Text(uiText(if (count == 1) "This deletes it and its calls from Hermes on every device. It can’t be undone." else "This deletes them and their calls from Hermes on every device. It can’t be undone.")) },
        confirmButton = { TextButton(onClick = { onDismiss(); onDelete() }, modifier = Modifier.testTag("history-selection-delete-confirm")) { Text(uiText("Delete") + " ($count)", color = MaterialTheme.colorScheme.error) } },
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
