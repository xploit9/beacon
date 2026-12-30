package dev.hermes.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One bottom-end create control. Screens with one create use the tap directly; screens with several use its menu. */
internal data class BeaconCreateAction(val label: String, val onClick: () -> Unit, val testTag: String = "", val enabled: Boolean = true)

@Composable
internal fun BeaconCreateFab(
    label: String,
    onClick: () -> Unit = {},
    modifier: Modifier = Modifier,
    testTag: String = "beacon-create",
    enabled: Boolean = true,
    actions: List<BeaconCreateAction> = emptyList(),
    contentDescription: String = label,
    expanded: Boolean = true,
) {
    var open by remember { mutableStateOf(false) }
    val menu = actions.size > 1
    LaunchedEffect(enabled) { if (!enabled) open = false }
    Box(modifier) {
        val motion = rememberNativeMotionEnabled()
        key(expanded.takeUnless { motion }) {
            ExtendedFloatingActionButton(
                onClick = click@ { if (!enabled) return@click; if (menu) open = true else onClick() },
                modifier = Modifier.heightIn(min = 56.dp).testTag(testTag).semantics(mergeDescendants = true) {
                    this.contentDescription = contentDescription
                    if (!enabled) disabled()
                },
                shape = MaterialTheme.shapes.large,
                containerColor = if (enabled) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
                contentColor = if (enabled) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = .38f),
                expanded = expanded,
                icon = { Icon(Icons.Rounded.Add, null) },
                text = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            )
        }
        if (menu) GlassDropdownMenu(open && enabled, { open = false }) {
            actions.forEach { action ->
                DropdownMenuItem(
                    { Text(action.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = { open = false; action.onClick() },
                    enabled = action.enabled,
                    modifier = if (action.testTag.isBlank()) Modifier else Modifier.testTag(action.testTag),
                )
            }
        }
    }
}
