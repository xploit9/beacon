package dev.hermes.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** The running-turn composer's small local side-question action; no usable draft means no button. [asking]: his tap is on its way. */
@Composable internal fun AskOnSideButton(enabled: Boolean, asking: Boolean = false, onClick: () -> Unit) {
    if (!enabled) return
    OutlinedIconButton(onClick = onClick, enabled = !asking, shape = CircleShape,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.minimumInteractiveComponentSize().size(composerActionSize).testTag("ask-on-side")) {
        Icon(Icons.Rounded.ChatBubbleOutline, uiText("Ask on the side"), Modifier.size(composerActionIconSize),
            tint = if (asking) LocalContentColor.current else MaterialTheme.colorScheme.primary)
    }
}
