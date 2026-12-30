package dev.hermes.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** A failed voice note stays beside its waveform with the two choices that can finish it. */
@Composable
internal fun VoiceNoteRetryStrip(retry: VoiceNoteRetry, onRetry: () -> Unit, onDiscard: () -> Unit, modifier: Modifier = Modifier) {
    // At large text the two buttons would leave the reason no room beside them.
    val below = isLargeText(LocalDensity.current.fontScale)
    val buttons: @Composable () -> Unit = {
        TextButton(onClick = onRetry, modifier = Modifier.testTag("voice-retry-action")) { Text(uiText("Retry")) }
        TextButton(onClick = onDiscard, modifier = Modifier.testTag("voice-retry-discard")) { Text(uiText("Discard")) }
    }
    Surface(modifier.testTag("voice-retry"), shape = RoundedCornerShape(BeaconCorners.Field), color = MaterialTheme.colorScheme.surfaceContainerHigh) { Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            VoiceWaveform(retry.waveform, Modifier.width(52.dp).height(22.dp))
            Text(uiText(retry.message), Modifier.weight(1f).testTag("voice-retry-message"), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (!below) buttons()
        }
        if (below) Row(Modifier.align(Alignment.End)) { buttons() }
    } }
}
