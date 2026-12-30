@file:OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
package dev.hermes.android.ui

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role

@Composable
internal fun BackgroundRunMenu(
    enabled: Boolean,
    onSend: () -> Unit,
    onBackground: () -> Unit,
    sendEnabled: Boolean = true,
    containerColor: Color = MaterialTheme.colorScheme.primary,
    contentColor: Color = MaterialTheme.colorScheme.onPrimary,
    content: @Composable () -> Unit = {},
) {
    var expanded by remember { mutableStateOf(false) }
    LaunchedEffect(enabled) { if (!enabled) expanded = false }
    val label = uiText("Run in background")
    Box {
        Surface(
            modifier = Modifier.minimumInteractiveComponentSize().size(composerActionSize).testTag("message-send")
                .clip(CircleShape)
                .combinedClickable(enabled = sendEnabled || enabled, role = Role.Button, onClick = { if (sendEnabled) onSend() },
                    onLongClickLabel = if (enabled) label else null, onLongClick = { if (enabled) expanded = true }),
            shape = CircleShape,
            color = if (sendEnabled) containerColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
            contentColor = if (sendEnabled) contentColor else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
        ) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { content() } }
        GlassDropdownMenu(expanded && enabled, { expanded = false }) {
            DropdownMenuItem(text = { Text(label) }, onClick = { expanded = false; onBackground() })
        }
    }
}
