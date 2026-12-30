package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Computer
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.string
import java.util.Locale
import org.json.JSONObject

internal enum class HistorySourceBadge { Web, Terminal, Desktop, Helper, Generic }

// The phone's own chats, the hidden schedule sessions and threads carry no source corner.
private val historyOwnSources = setOf("android", "local", "cli", "cron", "schedule")

// Hermes keeps the owner's own chats as "local", with the place they started in created_source.
internal fun historyRowSource(row: JSONObject): String = historyRowSource(row.string("source"), row.string("created_source"))

internal fun historyRowSource(source: String, createdSource: String): String =
    if (source == "local") createdSource.ifBlank { source } else source

internal fun historySourceBadge(source: String): HistorySourceBadge? {
    val s = source.trim().lowercase(Locale.ROOT)
    if (s.isBlank() || s in historyOwnSources || isThreadSource(s)) return null
    return when (s) {
        "web", "webui", "browser" -> HistorySourceBadge.Web
        "tui", "terminal" -> HistorySourceBadge.Terminal
        "desktop" -> HistorySourceBadge.Desktop
        "subagent", "helper" -> HistorySourceBadge.Helper
        else -> HistorySourceBadge.Generic
    }
}

internal fun historyAvatarLabelDescription(badgeLabel: String?, profileLabel: String): String? =
    listOfNotNull(badgeLabel?.trim()?.takeIf(String::isNotBlank), profileLabel.trim().takeIf(String::isNotBlank))
        .joinToString(", ").takeIf(String::isNotBlank)

@Composable private fun sourceBadgeGlyph(badge: HistorySourceBadge): ImageVector = when (badge) {
    HistorySourceBadge.Web -> HermesGlyphs.tool(HermesGlyphs.ToolFamily.Web)
    HistorySourceBadge.Terminal -> HermesGlyphs.tool(HermesGlyphs.ToolFamily.Terminal)
    HistorySourceBadge.Helper -> HermesGlyphs.noun(HermesGlyphs.Noun.Helper)
    HistorySourceBadge.Desktop -> Icons.Rounded.Computer
    // Telegram and every other place a chat comes from: a chat, not a browser (row 354).
    HistorySourceBadge.Generic -> Icons.Rounded.ChatBubbleOutline
}

@Composable internal fun HistoryAvatarBadges(
    title: String,
    id: String,
    source: String,
    thread: Boolean,
    profileLabel: String,
    profileId: String,
    modifier: Modifier = Modifier,
    size: Dp = 48.dp,
) {
    val badge = if (thread) null else historySourceBadge(source)
    val word = badge?.let { if (it == HistorySourceBadge.Web) uiText("Web chat") else uiText(historySourceLabel(source)) }
    val description = historyAvatarLabelDescription(word, profileLabel)
    val scheme = MaterialTheme.colorScheme
    Box(modifier.size(size).testTag("history-avatar").clearAndSetSemantics { if (description != null) contentDescription = description }) {
        ChatAvatar(title, id, modifier = Modifier.matchParentSize(), size = size, thread = thread)
        if (badge != null) {
            Box(Modifier.align(Alignment.BottomEnd).size(19.dp).clip(CircleShape).background(scheme.surface)
                .border(1.dp, scheme.outlineVariant, CircleShape).testTag("history-source-badge:${badge.name.lowercase(Locale.ROOT)}"), contentAlignment = Alignment.Center) {
                Icon(sourceBadgeGlyph(badge), null, Modifier.size(12.dp), tint = scheme.primary)
            }
        }
        if (profileLabel.isNotBlank()) {
            Box(Modifier.align(Alignment.TopStart).size(19.dp).clip(CircleShape).background(scheme.surface)
                .border(1.dp, scheme.outlineVariant, CircleShape).testTag("history-profile-badge"), contentAlignment = Alignment.Center) {
                ChatAvatar(profileLabel, profileId, size = 17.dp)
            }
        }
    }
}
