package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.ui.BeaconCorners

@Composable internal fun AppearancePreview() {
    val colors = MaterialTheme.colorScheme
    // The chat's own bubble shapes, fills and composer pane, so the preview shows what the chat will.
    val own = bubbleShape(own = true, joinedTop = false, tail = true)
    val theirs = bubbleShape(own = false, joinedTop = false, tail = true)
    SettingsSection(uiText("Preview")) {
        Column(Modifier.fillMaxWidth().testTag("appearance-preview").background(colors.background, RoundedCornerShape(BeaconCorners.Card)).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                MessageTextTypography { Text(uiText("Hi"), Modifier.background(colors.primaryContainer, own).padding(horizontal = 12.dp, vertical = 8.dp), color = colors.onPrimaryContainer) }
            }
            MessageTextTypography { Text(uiText("How can I help?"), Modifier.testTag("appearance-preview-bubble").background(colors.surfaceContainerLow, theirs)
                .border(assistantBubbleBorder(colors.background.luminance() < .5f, colors.outlineVariant), theirs).padding(horizontal = 12.dp, vertical = 8.dp), color = colors.onSurface) }
            PreviewComposer {
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(uiText("Message"), Modifier.weight(1f), color = colors.onSurfaceVariant)
                    Text(uiText("Ready"), Modifier.testTag("appearance-preview-chip"), color = colors.primary, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable private fun PreviewComposer(content: @Composable () -> Unit) {
    val modifier = Modifier.fillMaxWidth().testTag("appearance-preview-composer")
    val shape = RoundedCornerShape(BeaconCorners.Panel)
    if (LocalGlassEnabled.current) GlassPanel(modifier, GlassMaterial.Regular, shape) { content() }
    else Surface(modifier, shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh) { content() }
}
