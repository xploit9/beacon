package dev.hermes.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.hermes.android.Message

internal fun ownMessageIndices(messages: List<IndexedValue<Message>>, prefix: Int): List<Int> =
    messages.mapIndexedNotNull { position, entry -> (position + prefix).takeIf { isOwnMessage(entry.value) } }

internal fun ownMessageTarget(indices: List<Int>, current: Int, older: Boolean): Int? =
    if (older) indices.lastOrNull { it < current } else indices.firstOrNull { it > current }

@Composable
internal fun BoxScope.OwnMessageRail(bottom: Dp, onOlder: () -> Unit, onNewer: () -> Unit, onClose: () -> Unit) {
    val title = uiText("Your messages")
    val older = uiText("Older message")
    val newer = uiText("Newer message")
    val close = uiText("Close")
    Surface(
        Modifier.align(Alignment.BottomEnd).padding(start = 16.dp, end = 16.dp, bottom = bottom).testTag("own-message-rail"),
        shape = RoundedCornerShape(BeaconCorners.Bubble),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.primary,
    ) {
        Row(Modifier.padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelLarge, maxLines = 1)
            IconButton(onOlder, Modifier.testTag("own-message-older").semantics { contentDescription = older }) {
                Icon(Icons.Rounded.KeyboardArrowUp, null)
            }
            IconButton(onNewer, Modifier.testTag("own-message-newer").semantics { contentDescription = newer }) {
                Icon(Icons.Rounded.KeyboardArrowDown, null)
            }
            IconButton(onClose, Modifier.testTag("own-message-close").semantics { contentDescription = close }) {
                Icon(Icons.Rounded.Close, null)
            }
        }
    }
}
