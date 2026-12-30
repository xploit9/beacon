package dev.hermes.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.sessionRowId
import org.json.JSONObject

@Composable internal fun EmptyPinnedChats(
    rows: List<JSONObject>,
    onOpen: (JSONObject) -> Unit,
    onPin: (JSONObject) -> Unit,
    modifier: Modifier = Modifier,
    rowContent: @Composable (JSONObject, Modifier) -> Unit,
) {
    Column(modifier.fillMaxWidth().padding(vertical = 8.dp).testTag("empty-pinned-chats")) {
        Text(uiText("No pinned chats"), Modifier.padding(horizontal = 16.dp, vertical = 10.dp).semantics { heading() },
            style = MaterialTheme.typography.titleMedium)
        if (rows.isNotEmpty()) Text(uiText("Pin a recent chat."), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        rows.take(3).forEach { row ->
            val id = sessionRowId(row)
            Row(Modifier.fillMaxWidth().heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
                val rowModifier = Modifier.weight(1f).clickable { onOpen(row) }.testTag("empty-pinned-row:$id")
                rowContent(row, rowModifier)
                IconButton(onClick = { onPin(row) }, modifier = Modifier.padding(end = 8.dp).testTag("empty-pinned-pin:$id")) {
                    Icon(Icons.Rounded.PushPin, uiText("Pin"))
                }
            }
        }
    }
}
