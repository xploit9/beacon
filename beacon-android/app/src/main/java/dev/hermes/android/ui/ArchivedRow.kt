package dev.hermes.android.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Archive
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.Scope
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import org.json.JSONObject

data class ArchiveUndo(
    val target: Scope,
    val archived: Boolean,
    val row: JSONObject? = null,
    val index: Int = 0,
    /** The chats that were archived with this one: one Undo brings all of them back. */
    val others: List<ArchiveUndo> = emptyList(),
)

internal fun archiveUndoAvailable(notice: String): Boolean = notice == "Archived" || notice == "Unarchived"

/** An archived row on its way out: where it sat, the row itself, and whether its exit animation has finished. */
internal data class DepartingArchiveRow(val index: Int, val row: JSONObject, val departed: Boolean = false)

@Composable internal fun ArchivedRow(
    id: String,
    leaving: Boolean,
    modifier: Modifier = Modifier,
    onUnarchive: () -> Unit,
    onDeparted: () -> Unit = {},
    content: @Composable (Modifier) -> Unit,
) {
    val motion = rememberNativeMotionEnabled()
    val state = remember(id) { MutableTransitionState(true) }
    state.targetState = !leaving
    LaunchedEffect(leaving, motion) {
        if (!leaving) return@LaunchedEffect
        if (motion) snapshotFlow { state.isIdle && !state.currentState }.filter { it }.first()
        onDeparted()
    }
    AnimatedVisibility(
        visibleState = state,
        enter = EnterTransition.None,
        exit = if (motion) slideOutHorizontally(tween(BeaconMotion.Standard)) { -it } + fadeOut(tween(BeaconMotion.Standard)) else ExitTransition.None,
        modifier = modifier,
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 72.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f).graphicsLayer { alpha = .62f }) { content(Modifier.fillMaxWidth()) }
            Icon(Icons.Rounded.Archive, uiText("Archived"), Modifier.padding(horizontal = 2.dp).size(18.dp).testTag("archived-glyph:$id"),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { if (!leaving) onUnarchive() },
                modifier = Modifier.heightIn(min = 48.dp).testTag("history-unarchive:$id")) { Text(uiText("Unarchive")) }
        }
    }
}
