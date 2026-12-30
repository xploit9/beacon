package dev.hermes.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.ui.BeaconCorners

/**
 * Closing a terminal tab ends the card, not necessarily the underlying process.
 *
 * A running process of a turn is the CompletionCard family's living member: its card, tile, eyebrow and status, the command,
 * the newest line it printed, and its own clock at the right. A tap opens the page with the whole output.
 */
@Composable
internal fun TurnProcessStatus(item: BackgroundActivityItem, onOpen: (() -> Unit)? = null, unavailable: String? = null) {
    val latest = item.outputTail.trimEnd('\r', '\n').substringAfterLast('\n')
    val failed = !item.terminalClosed && item.status == "Failed"
    val unknown = unavailable.forUnconfirmed(item)
    val status = uiText(if (item.terminalClosed) "Ended" else unknown ?: item.status)
    val state = when {
        item.terminalClosed -> BeaconEventState.None
        failed -> BeaconEventState.Failed
        item.status == "Completed" -> BeaconEventState.Done
        item.running && unknown == null -> BeaconEventState.Working
        else -> BeaconEventState.None
    }
    val shape = RoundedCornerShape(BeaconCorners.Card)
    Surface(
        Modifier.fillMaxWidth().clip(shape)
            .then(onOpen?.let { open -> Modifier.clickable(onClickLabel = uiText("Open background activity"), role = Role.Button, onClick = open) } ?: Modifier)
            .semantics(mergeDescendants = true) { contentDescription = listOf(item.title, status, latest).filter { it.isNotBlank() }.joinToString(", ") }
            .testTag("turn-process:${item.id}"),
        shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f)),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            EventTile(BeaconEventKind.Process, state)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BeaconEyebrow(uiText("Process"))
                    Text(status, Modifier.testTag("turn-process-status:${item.id}"), style = nativeMetadataStyle(),
                        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(item.title, style = MaterialTheme.typography.bodyMedium.codeDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (latest.isNotBlank()) Text(latest, style = nativeMetadataStyle().codeDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (item.running && !item.terminalClosed) ProcessElapsed(item, live = unknown == null)
        }
    }
}

/** The card's own clock: the seconds are read here, so the card around it is not drawn again each second. */
@Composable
private fun ProcessElapsed(item: BackgroundActivityItem, live: Boolean) {
    val seconds by rememberRunningSeconds(item.startedAtSeconds, running = live)
    val elapsed = seconds ?: item.elapsedSeconds ?: return
    Text(formatCallDuration(elapsed), Modifier.testTag("turn-process-clock:${item.id}"), style = nativeMetadataStyle(),
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
}
