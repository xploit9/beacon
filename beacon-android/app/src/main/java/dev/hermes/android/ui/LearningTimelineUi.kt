@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.NativeLearningNode
import dev.hermes.android.data.deleteLearningNode
import dev.hermes.android.data.loadLearningNode
import dev.hermes.android.data.refusalReason
import dev.hermes.android.data.restoreLearningSkill
import dev.hermes.android.data.saveLearningNode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date

internal val LearningTimelineStrings = listOf(
    "Timeline", "Constellation", "Date unknown", "Content", "Delete {0}",
    "Delete this memory?", "This cannot be undone.", "Skill deleted", "Memory deleted",
    "Couldn't load content", "Couldn't save changes", "Couldn't delete. Refresh and try again.", "Couldn't undo. Refresh and try again.",
    "Loading...",
)

@Composable internal fun LearningViewSwitch(timeline: Boolean, onTimeline: () -> Unit, onConstellation: () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        FilterChip(
            selected = timeline,
            onClick = onTimeline,
            label = { Text(uiText("Timeline")) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("learning-view-timeline"),
        )
        FilterChip(
            selected = !timeline,
            onClick = onConstellation,
            label = { Text(uiText("Constellation")) },
            modifier = Modifier.heightIn(min = 48.dp).testTag("learning-view-constellation"),
        )
    }
}

@Composable internal fun LearningTimelineSection(
    nodes: List<NativeLearningNode>,
    onEdit: (NativeLearningNode) -> Unit,
    onDelete: (NativeLearningNode) -> Unit,
) {
    SettingsSection(title = uiText("Timeline"), testTag = "learning-timeline") {
        nodes.forEachIndexed { index, node ->
            if (index > 0) SettingsDivider(16.dp)
            LearningTimelineRow(node, onEdit, onDelete)
        }
    }
}

@Composable private fun LearningTimelineRow(
    node: NativeLearningNode,
    onEdit: (NativeLearningNode) -> Unit,
    onDelete: (NativeLearningNode) -> Unit,
) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val toward = if (rtl) 1f else -1f
    val threshold = 96.dp.value * androidx.compose.ui.platform.LocalDensity.current.density
    val swipe = remember(node.id) { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val locale = uiLocale()
    val date = remember(node.timestamp, locale) {
        node.timestamp?.let { SimpleDateFormat(nativeDayPattern(locale, withYear = true, withWeekday = false), locale).format(Date(it * 1_000L)) }
    }
    val deleteLabel = uiText("Delete {0}").replace("{0}", node.label)
    Row(
        Modifier.fillMaxWidth()
            .graphicsLayer { translationX = swipe.value }
            .heightIn(min = SettingsKit.RowMinHeightTwoLine)
            .clickable(role = Role.Button, onClickLabel = uiText("Edit")) { onEdit(node) }
            .pointerInput(node.id, rtl) {
                detectHorizontalDragGestures(
                    onDragEnd = {
                        val armed = swipe.value * toward > threshold
                        scope.launch {
                            swipe.snapTo(0f)
                            if (armed) onDelete(node)
                        }
                    },
                    onDragCancel = { scope.launch { swipe.snapTo(0f) } },
                ) { change, amount ->
                    val next = (swipe.value + amount).let {
                        if (toward < 0f) it.coerceIn(-threshold * 1.35f, 0f) else it.coerceIn(0f, threshold * 1.35f)
                    }
                    change.consume()
                    scope.launch { swipe.snapTo(next) }
                }
            }
            .padding(start = 16.dp, end = 6.dp, top = 12.dp, bottom = 12.dp)
            .testTag("learning-timeline-row-${node.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                node.label,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (node.kind == "memory") uiText("Memory") else uiText("Skill"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    date ?: uiText("Date unknown"),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        TextButton(
            onClick = { onDelete(node) },
            modifier = Modifier
                .heightIn(min = SettingsKit.TouchMin)
                .semantics { contentDescription = deleteLabel }
                .testTag("learning-timeline-delete-${node.id}"),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) { Text(uiText("Delete"), color = MaterialTheme.colorScheme.error) }
    }
}

/** The one delete that asks: a note can't be put back. */
@Composable internal fun LearningDeleteConfirm(
    note: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(uiText("Delete this memory?")) },
        text = { Text(note + "\n\n" + uiText("This cannot be undone.")) },
        confirmButton = {
            TextButton(
                onClick = onConfirm,
                modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("learning-delete-confirm"),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) { Text(uiText("Delete")) }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("learning-delete-cancel"),
            ) { Text(uiText("Cancel")) }
        },
    )
}

@Composable internal fun LearningSkillUndoBanner(busy: Boolean, onUndo: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth().testTag("learning-delete-banner"),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                uiText("Skill deleted"),
                Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            TextButton(
                onClick = onUndo,
                enabled = !busy,
                modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("learning-undo"),
            ) { Text(uiText("Undo")) }
        }
    }
}

@Composable internal fun LearningMessageBanner(messageKey: String, error: Boolean) {
    val background = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer
    val ink = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer
    Surface(color = background, modifier = Modifier.fillMaxWidth().testTag("learning-action-banner")) {
        Text(
            uiText(messageKey),
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = ink,
        )
    }
}

@Composable internal fun LearningNodeEditSheet(
    vm: BeaconViewModel,
    node: NativeLearningNode,
    profile: String,
    onDismiss: () -> Unit,
    onSaved: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var loaded by rememberSaveable(node.id) { mutableStateOf(false) }
    var loading by remember(node.id) { mutableStateOf(!loaded) }
    var loadError by remember(node.id) { mutableStateOf(false) }
    var label by rememberSaveable(node.id) { mutableStateOf(node.label) }
    var draft by rememberSaveable(node.id) { mutableStateOf("") }
    var saving by remember(node.id) { mutableStateOf(false) }
    var saveError by remember(node.id) { mutableStateOf("") }
    var retry by remember(node.id) { mutableIntStateOf(0) }

    LaunchedEffect(node.id, retry) {
        // The typed words are back after the lock: reading the note again would write over them.
        if (loaded) return@LaunchedEffect
        loading = true
        loadError = false
        val client = vm.client
        if (client == null) {
            loading = false
            loadError = true
            return@LaunchedEffect
        }
        val detail = try {
            loadLearningNode(client, node.id, profile)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
            null
        }
        if (detail == null) {
            loadError = true
        } else {
            label = detail.label
            draft = detail.content
            loaded = true
        }
        loading = false
    }

    // The text comes after the sheet: one height from the start, and Back closes it at once.
    ModalBottomSheet(onDismissRequest = { if (!saving) onDismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(uiText("Edit"), style = MaterialTheme.typography.titleMedium)
            Text(
                label,
                Modifier.testTag("learning-edit-label"),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            when {
                loading -> Text(
                    uiText("Loading..."),
                    Modifier.testTag("learning-edit-loading"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                loadError -> {
                    Text(
                        uiText("Couldn't load content"),
                        Modifier.testTag("learning-edit-load-error"),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    TextButton(
                        onClick = { retry += 1 },
                        modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("learning-edit-retry"),
                    ) { Text(uiText("Retry")) }
                }
                else -> OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it },
                    modifier = Modifier.fillMaxWidth().testTag("learning-edit-content"),
                    label = { Text(uiText("Content")) },
                    enabled = !saving,
                    minLines = 8,
                    maxLines = 24,
                )
            }
            if (saveError.isNotBlank()) {
                Text(
                    uiText(saveError),
                    Modifier.testTag("learning-edit-error"),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = onDismiss,
                    enabled = !saving,
                    modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("learning-edit-cancel"),
                ) { Text(uiText("Cancel")) }
                FilledTonalButton(
                    onClick = {
                        if (!loaded || saving) return@FilledTonalButton
                        val client = vm.client
                        if (client == null) {
                            saveError = "Couldn't save changes"
                            return@FilledTonalButton
                        }
                        saving = true
                        saveError = ""
                        scope.launch {
                            val refused = try {
                                if (saveLearningNode(client, node.id, profile, draft)) null else "Couldn't save changes"
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Throwable) {
                                refusalReason(error)
                            }
                            saving = false
                            if (refused == null) onSaved() else saveError = refused
                        }
                    },
                    enabled = loaded && !saving && !loading,
                    modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("learning-edit-save"),
                ) { Text(uiText("Save")) }
            }
        }
    }
}

/** Null once Hermes deleted it; else its reason in a few words (372), or the plain line when it gave none. */
internal suspend fun deleteLearningTimelineNode(client: dev.hermes.android.data.BeaconClient, node: NativeLearningNode, profile: String): String? =
    try {
        if (deleteLearningNode(client, node.id, profile)) null else "Couldn't delete. Refresh and try again."
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        refusalReason(error)
    }

internal suspend fun undoLearningSkill(client: dev.hermes.android.data.BeaconClient, id: String): Boolean =
    try {
        restoreLearningSkill(client, id)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        false
    }
