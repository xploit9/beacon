package dev.hermes.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.Message

/** One rendered transcript row: its LazyColumn key and the messages it paints (a call group paints all its events). */
internal data class RenderedUnreadRow(val key: String, val messages: List<Message>)

/** The LazyColumn key of a rendered row: a call's events share one grouped row. */
internal fun transcriptRowKey(message: Message, callGroupsByFirstMessageId: Map<String, CallTranscriptGroup>): String =
    callGroupsByFirstMessageId[message.id]?.let { "call:${it.callId}" } ?: message.transcriptKey

/** The first row that is the owner's own send this visit ([ownSend]): the acknowledged prompt row, or a row carrying his send after what he has seen; -1 when none. */
internal fun ownSendRowIndex(visible: List<IndexedValue<Message>>, ownSend: String, acknowledgedRowId: String?, seenThrough: Long): Int =
    visible.indexOfFirst { (_, message) ->
        message.id == acknowledgedRowId || ownSend.isNotBlank() && ownSend in message.submissions && epochMillis(message.recordedAt) > seenThrough
    }

/**
 * The rendered row key of the first transcript row that paints a message newer than what the phone has seen, when the
 * History row marks this chat unread. A shared speaker's display name leaves authorship unknown, so only Hermes' replies and notices count.
 * Null when nothing new is known by time, so the chat opens at its usual place.
 */
internal fun firstUnreadRowKey(rows: List<RenderedUnreadRow>, unread: Boolean, seenThrough: Long): String? {
    if (!unread) return null
    return rows.firstOrNull { row ->
        row.messages.any { message ->
            val notice = message.displayKind == "cron_delivery" || message.displayKind == "internal_notification"
            (message.role == "assistant" || notice && message.submissions.isEmpty()) &&
                message.displayKind !in setOf("learning", "hidden") && epochMillis(message.recordedAt) > seenThrough
        }
    }?.key
}

/** Drawn above the first unread message; stays for this open even after the glance is marked seen. */
@Composable
internal fun UnreadDivider(modifier: Modifier = Modifier) {
    Row(
        modifier.fillMaxWidth().padding(top = 4.dp, bottom = 6.dp).testTag("unread-divider"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.primary.copy(alpha = .55f))
        Text(uiText("New messages"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.primary.copy(alpha = .55f))
    }
}
