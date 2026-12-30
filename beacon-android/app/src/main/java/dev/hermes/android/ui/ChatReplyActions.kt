package dev.hermes.android.ui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatReplyActions(messageId: String, actions: List<MessageAction>, modifier: Modifier = Modifier) {
    val tags = listOf("message-copy", "message-share", "message-read-aloud", "message-try-again", "message-model-retry")
    val shown = tags.mapNotNull { tag -> actions.firstOrNull { it.tag == "$tag:$messageId" } }
    if (shown.isEmpty()) return
    FlowRow(modifier.testTag("reply-actions:$messageId")) {
        shown.forEach { action ->
            IconButton(onClick = { action.perform() }, modifier = Modifier.size(48.dp).testTag("reply:${action.tag}")) {
                Icon(action.icon, action.label, Modifier.size(19.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
