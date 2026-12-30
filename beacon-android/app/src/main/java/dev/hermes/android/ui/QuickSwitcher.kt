package dev.hermes.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
/** The quick switcher popup: Beacon plus the recent chats, most-recent first. Selecting an entry opens that chat. */
@Composable internal fun QuickSwitcher(
    entries: List<QuickSwitchEntry>,
    onSelect: (QuickSwitchEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    if (entries.isEmpty()) return
    // Focusable, so Back closes it and not the chat behind it.
    Popup(onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        Surface(
            modifier = Modifier.testTag("quick-switcher").fillMaxWidth(0.8f),
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.surfaceContainer,
            tonalElevation = 6.dp,
        ) {
            Column(Modifier.padding(vertical = 8.dp)) {
                entries.forEachIndexed { index, entry ->
                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 16.dp))
                    TextButton(
                        onClick = { onDismiss(); onSelect(entry) },
                        modifier = Modifier.fillMaxWidth().testTag("quick-switch:${entry.id}"),
                    ) {
                        Icon(
                            if (entry.isBeacon) Icons.Rounded.SmartToy else Icons.Rounded.ChatBubbleOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            plainTitle(entry.title),
                            modifier = Modifier.padding(start = 12.dp).weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
