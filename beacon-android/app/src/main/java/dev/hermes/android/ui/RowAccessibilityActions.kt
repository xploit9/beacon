package dev.hermes.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.nativeSessionFlag
import org.json.JSONObject

internal data class RowAccessibilityAction(val label: String, val enabled: Boolean = true, val onClick: () -> Unit)

/** A row asks Hermes for its project only for a TalkBack user of the active profile, so a sighted History opens no per-row reads. */
internal fun rowProjectPrefetch(profile: String, activeProfile: String, touchExploration: Boolean): Boolean =
    profile == activeProfile && touchExploration

internal fun Modifier.rowAccessibilityActions(actions: List<RowAccessibilityAction>): Modifier {
    val enabled = actions.filter { it.enabled && it.label.isNotBlank() }
    if (enabled.isEmpty()) return this
    return semantics {
        customActions = enabled.map { action ->
            CustomAccessibilityAction(action.label) {
                action.onClick()
                true
            }
        }
    }
}

@Composable internal fun conversationRowAccessibilityActions(
    vm: BeaconViewModel,
    row: JSONObject,
    activeProfile: String,
    busy: Boolean,
    changingProject: Boolean,
    projectRecord: JSONObject?,
    touchExploration: Boolean,
    unread: Boolean,
    onPin: () -> Unit,
    onUnread: () -> Unit,
    onRename: () -> Unit,
    onProject: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit,
): List<RowAccessibilityAction> {
    val id = sessionRowId(row)
    val profile = row.string("profile", activeProfile)
    // A TalkBack user can reach project actions without opening the long-press menu first; sighted users read on menu open.
    if (rowProjectPrefetch(profile, activeProfile, touchExploration)) LaunchedEffect(id, profile, touchExploration) { vm.loadConversationProject(id, force = false, quiet = true) }
    val pin = conversationMenuTitle(uiText(if (nativeSessionFlag(row, "pinned")) "Unpin" else "Pin"))
    val unreadLabel = conversationMenuTitle(uiText(if (unread) "Mark read" else "Mark unread"))
    val rename = conversationMenuTitle(uiText("Rename"))
    val archive = conversationMenuTitle(uiText(if (row.optBoolean("archived")) "Unarchive" else "Archive"))
    val delete = conversationMenuTitle(uiText("Delete"))
    // A known project stays actionable while a quiet refresh fails.
    val known = projectRecord?.takeIf { it.string("session_id") == id && it.has("project") }
    val project = known?.optJSONObject("project")
    val projectError = known == null && projectRecord?.has("_error") == true
    val projectRetry = uiText("Couldn’t load project. Try again")
    val empty = uiText("Untitled")
    val projectName = project?.string("name").orEmpty().ifBlank { empty }
    val openProject = uiText("Open") + " " + projectName
    val moveProject = uiText("Move to another project…")
    val addProject = uiText("Add to project…")
    val removeProject = uiText("Remove from {0}").replace("{0}", projectName)
    val removed = uiText("Removed from {0}").replace("{0}", projectName)
    return buildList {
        if (!busy) add(RowAccessibilityAction(pin, onClick = onPin))
        if (!busy) add(RowAccessibilityAction(unreadLabel, onClick = onUnread))
        add(RowAccessibilityAction(rename, enabled = !busy, onClick = onRename))
        if (profile == activeProfile && (!busy || changingProject)) when {
            projectError -> add(RowAccessibilityAction(projectRetry, onClick = { vm.loadConversationProject(id) }))
            project != null -> {
                add(RowAccessibilityAction(openProject) { vm.toggleSessions(false); openProjectFromChat(vm, project.string("id")) })
                if (!changingProject) add(RowAccessibilityAction(moveProject, onClick = onProject))
                if (!changingProject) add(RowAccessibilityAction(removeProject) { removeChatFromProject(vm, id, project, removed) })
            }
            known == null -> Unit
            !changingProject -> add(RowAccessibilityAction(addProject, onClick = onProject))
        }
        add(RowAccessibilityAction(archive, enabled = !busy, onClick = onArchive))
        add(RowAccessibilityAction(delete, enabled = !busy, onClick = onDelete))
    }
}
