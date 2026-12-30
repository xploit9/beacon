package dev.hermes.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.SESSION_INDEX_WINDOW
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.json.JSONObject

/** Row 108: folder chips above the History list — All, Unread (with a count when there are any), Threads, Pinned, one per profile, Jobs (row 23), Archived while he searches — and the Archived row that ends it. */

internal enum class HistoryFolderKind { All, Unread, Threads, Pinned, Profile, Jobs, Archived }

internal data class HistoryFolder(val kind: HistoryFolderKind, val profile: String = "", val label: String, val count: Int = 0)

/**
 * The folder chips in display order. [profiles] are the profile ids the account has, most-recent first;
 * a profile chip appears only when more than one profile exists.
 */
internal fun historyFolders(
    profiles: List<String>,
    unreadCount: Int,
    name: (String) -> String = ::readableProfileId,
): List<HistoryFolder> = buildList {
    add(HistoryFolder(HistoryFolderKind.All, label = "All"))
    add(HistoryFolder(HistoryFolderKind.Unread, label = "Unread", count = unreadCount))
    add(HistoryFolder(HistoryFolderKind.Threads, label = "Threads"))
    add(HistoryFolder(HistoryFolderKind.Pinned, label = "Pinned"))
    val distinct = profiles.map(String::trim).filter(String::isNotBlank).distinctBy(::historyProfileKey)
    if (distinct.size > 1) {
        for (profile in distinct) add(HistoryFolder(HistoryFolderKind.Profile, profile = profile, label = name(profile)))
    }
    add(HistoryFolder(HistoryFolderKind.Jobs, label = "Jobs"))
}

/** Which rows the Unread folder shows: the same chatUnread truth the row dot uses, minus the open chat. */
internal fun historyUnreadRows(
    rows: List<JSONObject>,
    glances: ChatGlances,
    currentProfile: String,
    openSessionId: String,
    allProfiles: Boolean,
    assistantProfile: String,
    assistantSessionId: String,
): Sequence<JSONObject> {
    val currentKey = historyProfileKey(currentProfile)
    return rows.asSequence().filter { row ->
        if (isAssistantSessionRow(row, currentProfile, assistantProfile, assistantSessionId)) return@filter false
        val here = historyProfileKey(row.string("profile", currentProfile).ifBlank { currentProfile }) == currentKey
        (allProfiles || here) && sessionUnread(row, glances, currentProfile, open = here && sessionRowId(row) == openSessionId)
    }
}

/** How many listed chats are unread; the Unread chip's count and the menu button's gold dot both read this. */
internal fun historyUnreadCount(
    rows: List<JSONObject>,
    glances: ChatGlances,
    currentProfile: String,
    openSessionId: String,
    allProfiles: Boolean,
    assistantProfile: String,
    assistantSessionId: String,
): Int = historyUnreadRows(rows, glances, currentProfile, openSessionId, allProfiles, assistantProfile, assistantSessionId).count()

/** Whether a chat other than the open one is unread: the gold dot on the chat header's menu button. */
internal fun anyOtherChatUnread(
    rows: List<JSONObject>,
    glances: ChatGlances,
    currentProfile: String,
    openSessionId: String,
    assistantProfile: String,
    assistantSessionId: String,
): Boolean = historyUnreadRows(rows, glances, currentProfile, openSessionId, allProfiles = true, assistantProfile, assistantSessionId).any()

/**
 * The (profile, id) pairs Mark all read visits: only chats that are unread, in the relevant profile scope.
 * Already-read chats receive no request.
 */
internal fun markAllReadTargets(
    rows: List<JSONObject>,
    glances: ChatGlances,
    currentProfile: String,
    openSessionId: String,
    allProfiles: Boolean,
    assistantProfile: String,
    assistantSessionId: String,
    profileFilter: String = "",
): List<Pair<String, String>> = historyUnreadRows(
    rows,
    glances,
    currentProfile,
    openSessionId,
    allProfiles || profileFilter.isNotBlank(),
    assistantProfile,
    assistantSessionId,
).filter { profileFilter.isBlank() || historyProfileKey(it.string("profile", currentProfile)) == historyProfileKey(profileFilter) }
    .map { row -> row.string("profile", currentProfile).ifBlank { currentProfile } to sessionRowId(row) }
    .filter { it.second.isNotBlank() }
    .distinct().toList()

/**
 * Row 108: the folder chips above the History list, in one row that scrolls.
 * [isSelected] reports whether a folder is the active filter; [onSelect] applies the folder's filter.
 */
@Composable internal fun FolderChips(
    folders: List<HistoryFolder>,
    isSelected: (HistoryFolder) -> Boolean,
    onSelect: (HistoryFolder) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (folders.isEmpty()) return
    // Row 479: chips that all fit have nothing to scroll, so a sideways swipe that starts on them belongs to the drawer.
    val scroll = rememberScrollState()
    Row(
        modifier.fillMaxWidth().horizontalScroll(scroll, enabled = scroll.canScrollForward || scroll.canScrollBackward).padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        folders.forEach { folder -> FolderChip(folder, isSelected, onSelect) }
    }
}

/** How many archived chats [saved], the phone's copy of that list, holds; null when it has none or the list was cut at its window. */
internal fun archivedCount(saved: JSONObject?): Int? = saved?.optJSONArray("sessions")?.length()?.takeIf { it < SESSION_INDEX_WINDOW }

/** Row 147: a private chat has no row in the list, so while it holds something home leads back to it. */
@Composable internal fun PrivateChatRow(vm: BeaconViewModel) {
    val holds by remember(vm) { combine(vm.chat, vm.composer, vm.attachments) { _, _, _ -> vm.privateChatHolds() }.distinctUntilChanged() }.collectAsStateWithLifecycle(vm.privateChatHolds())
    if (holds) HistoryDoorRow(Icons.Rounded.Lock, uiText("Private chat"), "home-private-chat") { vm.toggleSessions(false) }
}

/** A row that opens a place and is no chat, as Archived, the last row of the chat list (row 108). */
@Composable internal fun HistoryDoorRow(icon: ImageVector, label: String, tag: String, onOpen: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 16.dp, vertical = 8.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, Modifier.size(20.dp), tint = ink)
        Text(label, style = MaterialTheme.typography.bodyMedium, color = ink)
    }
}

@Composable private fun FolderChip(
    folder: HistoryFolder,
    isSelected: (HistoryFolder) -> Boolean,
    onSelect: (HistoryFolder) -> Unit,
) {
    val label = when (folder.kind) {
        HistoryFolderKind.Unread -> uiText(folder.label) + if (folder.count == 0) "" else " (${folder.count})"
        // A profile's name is its own word, never looked up in the catalog.
        HistoryFolderKind.Profile -> folder.label
        else -> uiText(folder.label)
    }
    FilterChip(
        selected = isSelected(folder),
        onClick = { onSelect(folder) },
        label = { Text(label, maxLines = 1) },
        modifier = Modifier.testTag("history-folder:${folder.kind.name.lowercase()}${if (folder.profile.isNotBlank()) ":${folder.profile}" else ""}"),
    )
}
