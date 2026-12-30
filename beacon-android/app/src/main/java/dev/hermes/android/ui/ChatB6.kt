package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.isNoteCompletion
import dev.hermes.android.core.NativeReference
import dev.hermes.android.core.Scope
import dev.hermes.android.core.isSteeringText
import dev.hermes.android.core.mediaTags
import dev.hermes.android.data.MessageReaction
import dev.hermes.android.data.NativeMediaBytes
import dev.hermes.android.data.RollbackCheckpoint
import dev.hermes.android.data.RollbackDiff
import dev.hermes.android.data.RollbackRestoreResult
import dev.hermes.android.data.TimelineStep
import dev.hermes.android.data.browserScreenshotPath
import dev.hermes.android.data.downloadReceivedFile
import dev.hermes.android.data.failureTimeline
import dev.hermes.android.data.rollbackShortensChat
import dev.hermes.android.data.rollbackTimestampMillis
import dev.hermes.android.data.toolPicturePath
import dev.hermes.android.phone.isolateBidi
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Row 213: the failure card's one fix. The queued held row carries the schedule and its cancel. */
@Composable
internal fun SendAtAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(onClick = onClick, modifier = modifier.testTag("send-at-button")) { Text(label) }
}

/** What Hermes last answered for this message's reactions, else what its history row says. */
@Composable
internal fun liveReactions(vm: BeaconViewModel?, messageId: String, history: List<MessageReaction>): List<MessageReaction> {
    val live = if (vm != null) vm.messageReactions.collectAsState().value else emptyMap()
    val key = vm?.authenticatedScope()?.key?.let { it + "\u0000" + messageId } ?: messageId
    return live[key] ?: history
}

/** Row 239: emoji reactions from display_metadata.reactions, with the live answer of a tapback laid over them. */
@Composable
internal fun MessageReactionsRow(messageId: String, history: List<MessageReaction>, vm: BeaconViewModel?, own: Boolean, modifier: Modifier = Modifier, transcriptKey: String = messageId) {
    val reactions = liveReactions(vm, transcriptKey, history)
    // 508: a row without one composes nothing. Its first reaction grows in; one that is there when the row opens does not move.
    val stoodBare = remember(transcriptKey) { booleanArrayOf(false) }
    if (reactions.isEmpty()) { stoodBare[0] = true; return }
    // Made anew after every bare spell: it is only remembered while there is a reaction.
    val entry = remember(transcriptKey) { MutableTransitionState(!stoodBare[0]) }
    entry.targetState = true
    AnimatedVisibility(entry, enter = expandVertically() + scaleIn(), exit = ExitTransition.None) {
        Row(
            modifier.fillMaxWidth().padding(top = 2.dp),
            horizontalArrangement = if (own) Arrangement.End else Arrangement.Start,
        ) {
            Surface(shape = RoundedCornerShape(BeaconCorners.Field), color = MaterialTheme.colorScheme.surfaceContainerHigh, modifier = Modifier.testTag("reactions:" + messageId)) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    reactions.map { it.emoji }.distinct().forEach { emoji -> Text(emoji, style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}

/** Row 238: after an explicit Undo, the files changed since that message and the sheet that can restore them. */
@Composable
internal fun ChatFileChanges(vm: BeaconViewModel, sessionId: String, modifier: Modifier = Modifier) {
    val review = vm.rollbackReviews.collectAsState().value[sessionId] ?: return
    // Whose sheet is open: it survives a fold, and never opens by itself on a later Undo.
    var openFor by rememberSaveable(sessionId) { mutableLongStateOf(0L) }
    val open = review.files > 0 && openFor == review.undoneRow && review.result?.complete != true
    val lookup = uiTextLookup()
    val plural = pluralTextLookup()
    LaunchedEffect(review.result, open) {
        val result = review.result
        if (result != null && vm.tellRollbackResult(sessionId, open) && !open) vm.notice(rollbackNotice(result, lookup, plural))
    }
    if (review.files == 0) return
    TextButton(onClick = { openFor = review.undoneRow; vm.openRollbackReview(sessionId) }, modifier = modifier.testTag("file-changes-row")) {
        Text(plural("{n} files changed since that message · Review", review.files))
    }
    if (open) RollbackSheet(
        review,
        loadDiff = { hash -> vm.rollbackDiff(sessionId, hash) },
        onRestore = { hash, diff -> vm.restoreRollback(sessionId, hash, diff) },
        onDismiss = { openFor = 0L; vm.closeRollbackReview(sessionId) },
        retrySelected = { vm.openRollbackReview(sessionId) },
    )
}

/** Row 238's sheet: the selected restore point first, older points read one at a time on tap, the result above the actions. */
@Composable
internal fun RollbackSheet(
    review: BeaconViewModel.RollbackReviewUi,
    loadDiff: suspend (String) -> RollbackDiff?,
    onRestore: (String, RollbackDiff) -> Unit,
    onDismiss: () -> Unit,
    retrySelected: () -> Unit = {},
) {
    val selected = review.selected ?: return
    val lookup = uiTextLookup()
    val plural = pluralTextLookup()
    val clock = rememberB6Clock()
    fun timeText(row: RollbackCheckpoint): String = rollbackTimestampMillis(row.timestamp).takeIf { it > 0L }?.let(clock) ?: row.timestamp
    var olderOpen by rememberSaveable(selected.hash) { mutableStateOf(false) }
    var expanded by rememberSaveable(selected.hash) { mutableStateOf(emptySet<String>()) }
    // A failed read keeps the preview heading, but cannot offer points from a stale list.
    val shownFolder = review.folder.ifBlank { review.selectedFolder }
    val place = review.place
    val older = review.older
    // Hermes keeps 20 points per folder: when the list ends at this one, the first ones after that message may be gone.
    val cut = place >= ROLLBACK_LIST_LIMIT - 1 && older.isEmpty()
    val title = if (place < 0 || cut) "" else lookup("Before that message")
    val folder = folderLabel(shownFolder)
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val selectedTime = timeText(selected)
    val selectedSpoken = listOf(title, folder, selectedTime)
    val pointsReady = !review.reading && review.folder.isNotBlank() && place >= 0
    val changedOlder = review.changedHash.takeIf { it.isNotBlank() && it != selected.hash }
    val sheetTitle = if (review.finished || review.selectedDiff?.empty == true) lookup("File changes")
        else lookup("File changes ({0})").replace("{0}", review.files.toString())
    val short = currentWindowHeightDp() < 480f
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("file-changes-sheet"),
        title = if (short) null else { { Text(sheetTitle) } },
        text = {
            val working = review.restoring.isNotBlank()
            val status = if (working) lookup("Working") else if (review.readFailed) "" else review.result?.let { rollbackNotice(it, lookup, plural) }.orEmpty()
            val scroll = rememberScrollState()
            LaunchedEffect(status, changedOlder) {
                if (changedOlder != null) {
                    olderOpen = true
                    expanded = expanded + changedOlder
                } else if (status.isNotBlank()) scroll.animateScrollTo(0)
            }
            Column(Modifier.testTag("rollback-scroll").verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (short) Text(sheetTitle, Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall)
                if (status.isNotBlank() && changedOlder == null) Text(
                    status,
                    Modifier.testTag(if (working) "rollback-working" else "rollback-result").semantics { liveRegion = LiveRegionMode.Polite },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (working || review.result?.success == true) quiet else MaterialTheme.colorScheme.error,
                )
                if (review.finished) return@Column
                Column(Modifier.fillMaxWidth().testTag("rollback-selected"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (title.isNotBlank()) Text(title, Modifier.testTag("before-that-message"), style = MaterialTheme.typography.titleMedium)
                    if (cut) Text(lookup("Shortened"), Modifier.testTag("rollback-list-shortened"), style = MaterialTheme.typography.titleMedium)
                    // Read as one. The time takes a second line when both do not fit, so a name is cut only where a whole line is too short for it.
                    FlowRow(Modifier.testTag("rollback-selected-time").semantics(mergeDescendants = true) {}, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        if (folder.isNotBlank()) Text(isolateBidi(folder) + if (selectedTime.isBlank()) "" else " ·", style = MaterialTheme.typography.bodySmall, color = quiet, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        if (selectedTime.isNotBlank()) Text(selectedTime, style = MaterialTheme.typography.bodySmall, color = quiet)
                    }
                    RollbackPointChanges(selected, review.selectedDiff, review.reading, retrySelected)
                }
                if (older.isNotEmpty()) {
                    TextButton(onClick = { olderOpen = !olderOpen }, enabled = pointsReady, contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("older-restore-points-toggle")) {
                        Text(lookup("Older restore points"))
                    }
                    if (review.checkpoints.size >= ROLLBACK_LIST_LIMIT) Text(lookup("Shortened"), Modifier.testTag("rollback-list-shortened"), style = MaterialTheme.typography.bodySmall, color = quiet)
                    if (olderOpen && (pointsReady || review.readFailed)) older.forEach { row -> key(row.hash) {
                        val time = timeText(row)
                        val isExpanded = row.hash in expanded
                        Column(Modifier.fillMaxWidth().testTag("checkpoint:" + row.hash), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            TextButton(
                                onClick = { expanded = if (isExpanded) expanded - row.hash else expanded + row.hash },
                                contentPadding = PaddingValues(0.dp),
                                modifier = Modifier.heightIn(min = 48.dp).testTag("checkpoint-expand:" + row.hash).semantics {
                                    contentDescription = listOf(time, row.message).filter(String::isNotBlank).joinToString(", ")
                                },
                            ) { Text(time.ifBlank { row.message.ifBlank { row.hash.take(12) } }) }
                            if (row.message.isNotBlank()) Text(row.message, style = MaterialTheme.typography.bodySmall.contentDirection(), color = quiet)
                            if (isExpanded) {
                                if (changedOlder == row.hash) {
                                    val reveal = remember { BringIntoViewRequester() }
                                    Text(status, Modifier.bringIntoViewRequester(reveal).testTag("rollback-result").semantics { liveRegion = LiveRegionMode.Polite },
                                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                    LaunchedEffect(reveal) { reveal.bringIntoView() }
                                }
                                val revised = review.revisedOlder[row.hash]
                                key(revised) {
                                    var attempt by remember { mutableStateOf(0) }
                                    var loading by remember(attempt) { mutableStateOf(revised == null || attempt > 0) }
                                    val diff by produceState(revised, attempt) {
                                        if (loading) value = loadDiff(row.hash)
                                        loading = false
                                    }
                                    RollbackPointChanges(row, diff, loading, { attempt++ }) {
                                        if (!review.readFailed) RollbackRestoreAction(row, diff, review, listOf(folder, time), onRestore)
                                    }
                                }
                            }
                        }
                    } }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, contentPadding = PaddingValues(0.dp), modifier = Modifier.heightIn(min = 48.dp).testTag("file-changes-close")) { Text(lookup("Close")) }
        },
        confirmButton = {
            if (!review.finished && (review.selectedDiff != null || review.reading))
                RollbackRestoreAction(selected, review.selectedDiff, review, selectedSpoken, onRestore, retrySelected)
        },
    )
}

private const val ROLLBACK_LIST_LIMIT = 20

@Composable
private fun RollbackWarnings(hash: String) {
    val lookup = uiTextLookup()
    val small = MaterialTheme.typography.bodySmall
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(lookup("Also takes back later changes in this folder, yours and other chats'."), Modifier.testTag("rollback-other-chats:" + hash), style = small, color = quiet)
        Text(lookup("This can't be undone from the phone."), Modifier.testTag("rollback-one-way:" + hash), style = small, color = quiet)
    }
}

@Composable
private fun RollbackRestoreAction(
    row: RollbackCheckpoint, diff: RollbackDiff?, review: BeaconViewModel.RollbackReviewUi, spoken: List<String>,
    onRestore: (String, RollbackDiff) -> Unit, retry: (() -> Unit)? = null,
) {
    val lookup = uiTextLookup()
    val failed = retry != null && review.readFailed
    if (!failed && diff?.empty == true) return
    val label = lookup(if (rollbackShortensChat(row, review.keptRows)) "Restore files and shorten chat" else "Restore files")
    val tag = if (failed) "checkpoint-unread:" else "checkpoint-restore:"
    TextButton(
        onClick = { if (failed) retry?.invoke() else if (diff != null) onRestore(row.hash, diff) },
        enabled = failed || (review.canRestore && diff != null),
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier.heightIn(min = 48.dp).testTag(tag + row.hash).semantics {
            if (!failed) contentDescription = (listOf(label) + spoken).filter(String::isNotBlank).joinToString(", ")
        },
    ) {
        if (retry == null) Text(label) else {
            // Reserve the same footer for either outcome without exposing a second action.
            Layout(content = {
                Text(label, if (failed) Modifier.clearAndSetSemantics {} else Modifier)
                FlowRow(if (failed) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier.clearAndSetSemantics {},
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(lookup("Couldn't load content"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    Text(lookup("Try again"))
                }
            }) { children, constraints ->
                val restore = children[0].measure(constraints)
                val retryWidth = maxOf(restore.width, minOf(144.dp.roundToPx(), constraints.maxWidth))
                val retryLabel = children[1].measure(constraints.copy(maxWidth = retryWidth))
                val visible = if (failed) retryLabel else restore
                val width = maxOf(restore.width, retryLabel.width)
                val height = maxOf(restore.height, retryLabel.height)
                layout(width, height) {
                    visible.placeRelative((width - visible.width) / 2, (height - visible.height) / 2)
                }
            }
        }
    }
}

/** What one restore point would take back; without the changes there is no list, warnings or button. */
@Composable
private fun RollbackPointChanges(
    row: RollbackCheckpoint,
    diff: RollbackDiff?,
    loading: Boolean,
    onRetry: () -> Unit,
    action: @Composable () -> Unit = {},
) {
    val lookup = uiTextLookup()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall
    if (diff == null || diff.empty) {
        if (loading) Text(lookup("Loading diff"), Modifier.testTag("checkpoint-loading:" + row.hash), style = small, color = quiet)
        else SettingsErrorRow(lookup(if (diff == null) "Couldn't load content" else "No changes found"), onRetry,
            lookup("Try again"), retryTestTag = "checkpoint-unread:" + row.hash)
        return
    }
    val changes = remember(diff.stat, diff.diff) { splitRollbackDiff(diff.stat, diff.diff) }
    Column(Modifier.fillMaxWidth().testTag("checkpoint-diff:" + row.hash), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        RollbackWarnings(row.hash)
        if (diff.diff.length >= ROLLBACK_DIFF_LIMIT) Text(lookup("Shortened"), Modifier.testTag("checkpoint-diff-shortened:" + row.hash), style = small, color = quiet)
        Column(Modifier.fillMaxWidth().testTag("checkpoint-stat:" + row.hash), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            changes.forEachIndexed { index, file ->
                key(index, file.path) {
                    Column(Modifier.fillMaxWidth().testTag("checkpoint-file:" + row.hash + ":" + index), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        if (file.path.isNotBlank() || file.added != null && file.removed != null) FlowRow(
                            Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            if (file.path.isNotBlank()) Text(
                                isolateBidi(file.path),
                                Modifier.padding(end = 6.dp).testTag("checkpoint-file-name:" + row.hash + ":" + index),
                                style = small.codeDirection(), color = MaterialTheme.colorScheme.onSurface,
                            )
                            val added = file.added
                            val removed = file.removed
                            if (added != null && removed != null) Text(
                                "+$added -$removed",
                                Modifier.testTag("checkpoint-file-count:" + row.hash + ":" + index),
                                style = small, color = quiet,
                            )
                        }
                        val kind = when (file.kind) {
                            RollbackChangeKind.NEW -> lookup("New file")
                            RollbackChangeKind.DELETED -> lookup("Deleted")
                            RollbackChangeKind.RENAMED -> lookup("Renamed")
                            RollbackChangeKind.MODIFIED -> ""
                        }
                        if (kind.isNotBlank()) Text(
                            kind,
                            Modifier.testTag("checkpoint-file-kind:" + row.hash + ":" + index),
                            style = small, color = quiet,
                        )
                        if (file.binary) Text(
                            lookup("Can't show this preview."),
                            Modifier.testTag("checkpoint-preview-unavailable:" + row.hash + ":" + index),
                            style = small, color = quiet,
                        ) else InlineDiffLinesView(
                            file.lines,
                            stateKey = (row.hash + ":" + index + ":" + file.path).hashCode(),
                            tag = "checkpoint-inline-diff:" + row.hash + ":" + index,
                        )
                    }
                }
            }
        }
        action()
    }
}

private fun rollbackNotice(result: RollbackRestoreResult, lookup: (String) -> String, plural: (String, Int) -> String): String {
    if (result.unconfirmed) return lookup("Couldn't confirm the restore. Check the files on your computer.")
    if (!result.success) return lookup(result.error.ifBlank { "Couldn't restore. Try again." })
    val restored = result.restoredFiles
    val main = when {
        restored == null -> lookup("Files restored. Newer files are still there.")
        restored.isEmpty() -> lookup("Nothing restored. Hermes only takes back files it wrote itself.")
        else -> plural("{n} files restored", restored.size)
    }
    if (result.keptFiles.isEmpty()) return main
    val shown = result.keptFiles.take(3).joinToString(", ") { isolateBidi(it) }
    val more = result.keptFiles.size.takeIf { it > 3 }?.let { " " + lookup("and {0} more").replace("{0}", (it - 3).toString()) }.orEmpty()
    return main + "\n" + plural("{n} files kept", result.keptFiles.size) + ": " + shown + more
}

/** Row 292: Catch me up asks Hermes' llm.oneshot and shows at most three short lines; the transcript is untouched. */
@Composable
internal fun ChatCatchMeUp(vm: BeaconViewModel, sessionId: String, canAsk: Boolean, input: String = "", enabled: Boolean = false, modifier: Modifier = Modifier) {
    if (sessionId.isBlank() || !enabled) return
    val state = vm.catchUp.collectAsState().value.takeIf { it.sessionId == sessionId }
    val loading = state?.loading == true
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (input.isNotBlank() && (canAsk || loading)) TextButton(
            onClick = { vm.catchMeUp(sessionId, input) },
            enabled = !loading && input.isNotBlank(),
            modifier = Modifier.testTag("catch-me-up-button"),
        ) { Text(uiText("Catch me up")) }
        if (state != null && (state.lines.isNotEmpty() || state.failure.isNotBlank())) CatchMeUpResultCard(state.lines, state.failure) { vm.dismissCatchUp() }
    }
}

@Composable
internal fun CatchMeUpResultCard(lines: List<String>, failure: String, onClose: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().testTag("catch-me-up-card"),
        shape = RoundedCornerShape(BeaconCorners.Card),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            lines.forEachIndexed { i, line -> Text(line, Modifier.testTag("catch-me-up-line:" + i), style = MaterialTheme.typography.bodyMedium) }
            if (failure.isNotBlank()) Text(uiText(failure), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onClose, modifier = Modifier.testTag("catch-me-up-close")) { Text(uiText("Close")) }
        }
    }
}

/** A steer and Hermes' own notes stand inside a turn; a schedule or a finished helper begins one. */
private fun beginsATurn(row: Message) = row.isNoteCompletion || row.role == "user" && row.displayKind != "hidden" && !isSteerMessage(row) && !isSteeringText(row.text)

/** Row 294: the turn that ended in [failed]: the owner's own words that began it, if they did, and every tool Hermes ran after them. */
internal fun failedTurnTimeline(messages: List<Message>, failed: Message, reason: String, translate: (String) -> String, clock: (Long) -> String): List<TimelineStep> {
    val before = messages.takeWhile { it.id != failed.id }
    val start = before.indexOfLast(::beginsATurn)
    val prompt = before.getOrNull(start)?.takeIf(::isOwnMessage)
    val sent = prompt?.let { bubbleDisplayText(it.role, it.text, it.displayKind).ifBlank { it.media.joinToString(", ") { file -> file.name }.ifBlank { translate("Attachment") } } }.orEmpty()
    // Without the message that began the turn, earlier turns' tools cannot be told from this one's.
    val tools = if (start < 0) emptyList() else before.drop(start + 1).flatMap { it.tools }.filterNot { it.rawToolName() in toolLookupNames }
    return failureTimeline(sent, prompt?.recordedAt ?: 0L, runCatching { JSONObject(failed.failure) }.getOrNull(),
        tools.map { toolCardName(it, translate("and {0} more"), translate) }, reason, failed.recordedAt, translate, clock)
}

/** Row 294: What happened? on a failed bubble, with Share sending a redacted copy. */
@Composable
internal fun FailureTimelineSheet(steps: List<TimelineStep>, shareText: String, onShare: (String) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("failure-timeline"),
        title = { Text(uiText("What happened?")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                steps.forEachIndexed { i, step ->
                    Column(Modifier.testTag("timeline-step:" + i)) {
                        Text(if (step.time.isBlank()) step.label else joinDots(step.label, step.time), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(step.detail, style = MaterialTheme.typography.bodySmall.contentDirection())
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onShare(shareText) }, modifier = Modifier.testTag("failure-timeline-share")) { Text(uiText("Share")) } },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("failure-timeline-close")) { Text(uiText("Close")) } },
    )
}

private fun samePicture(path: String) = path.replace('\\', '/')

/** Row 231: the pictures [message]'s steps made or looked at, in order. */
internal fun picturesHermesSaw(message: Message, results: Map<String, FoldedToolResult>): List<String> =
    (listOfNotNull(browserScreenshotPath(message.text)) + message.tools.mapNotNull { tool ->
        results[toolCallResultId(tool)]?.takeUnless { it.isError }?.let { toolPicturePath(tool.rawToolName(), jsonObjectOf(tool.argumentsValue()), it.content) }
    }).distinctBy(::samePicture)

/** Row 231: [pictures] of [message]'s steps without the ones its own turn shows already: a reply's `MEDIA:` tag, a sent photo. An earlier turn's is an earlier picture, but a photo the owner sent never changes. */
internal fun picturesNotYetInTurn(pictures: List<String>, chat: List<Message>, message: String): List<String> {
    val at = chat.indexOfFirst { it.id == message }
    val start = (at downTo 0).firstOrNull { beginsATurn(chat[it]) } ?: 0
    val end = (at + 1 until chat.size).firstOrNull { beginsATurn(chat[it]) } ?: chat.size
    val shown = (chat.subList(start, end) + chat.filter { it.role == "user" }).flatMapTo(HashSet()) { row -> (row.media.map { it.path } + if (row.role == "assistant") mediaTags(row.text).map { it.path } else emptyList<String>()).map(::samePicture) }
    return pictures.filterNot { samePicture(it) in shown }
}

/** Row 231: those pictures side by side. shortcut: the newest 8 of one run of steps, a grid when somebody needs all of a longer run. */
@Composable
internal fun PicturesHermesSaw(vm: BeaconViewModel, scope: Scope?, message: String, paths: List<String>) {
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        paths.takeLast(8).forEach { path -> key(scope?.key, message, path) { HermesPicture(vm, scope, message, path, Modifier.padding(vertical = 4.dp).clip(RoundedCornerShape(BeaconCorners.Field))) } }
    }
}

private const val HERMES_PICTURE_EDGE = 720

/** Row 231: one picture, loaded through /api/fs/download; a refused path renders nothing. A tap opens it in the viewer a received or sent picture opens in. */
@Composable
private fun HermesPicture(vm: BeaconViewModel, scope: Scope?, message: String, path: String, modifier: Modifier) {
    if (scope == null || scope.session.isBlank()) return
    val reference = remember(path, scope.key) { NativeReference.LocalMedia(path, scope.session, null, "/api/fs/download") }
    var viewing by rememberSaveable(reference) { mutableStateOf(false) }
    val client = vm.client
    // Kept in memory like a sent picture, so a row that comes back stands at its height in the first frame. Each message keeps its own:
    // Hermes can save a new picture under the same name.
    val file = remember(reference, message) { MediaKey(scope.key, reference to message) }
    val drawn = remember(file) { file.copy(width = HERMES_PICTURE_EDGE) }
    // With the bytes it was drawn from, held while the row is on the page: the viewer shows, saves and shares those, whatever the path holds by then.
    val picture by produceState(remember(file) { MediaCache.payloads.get(file)?.let { kept -> MediaCache.picture(drawn, kept.bytes)?.let { kept to it.asImageBitmap() } } }, client, file) {
        if (value != null) return@produceState
        val kept = MediaCache.payloads.get(file)
        val payload = kept ?: (client ?: return@produceState).let { hermes -> runCatching {
            val out = java.io.ByteArrayOutputStream()
            hermes.downloadReceivedFile(reference, out, limit = PHOTO_THUMBNAIL_BYTES)
            withContext(Dispatchers.Default) { NativeMediaBytes(out.toByteArray()) }
        }.getOrNull() } ?: return@produceState
        val decoded = withContext(Dispatchers.Default) { decodeBoundedBitmap(payload.bytes, HERMES_PICTURE_EDGE) } ?: return@produceState
        if (kept == null) MediaCache.payloads.put(file, payload, payload.bytes.size.toLong())
        MediaCache.putPicture(drawn, payload.bytes, decoded)
        value = payload to decoded.asImageBitmap()
    }
    ScreenshotImage(picture?.second, modifier.clickable(onClickLabel = uiText("View full screen"), role = Role.Button) { viewing = true })
    if (viewing) AttachmentViewer(vm, scope, reference, path.substringAfterLast('/').substringAfterLast('\\'), shown = picture?.first) { viewing = false }
}

@Composable
internal fun ScreenshotImage(bitmap: ImageBitmap?, modifier: Modifier = Modifier) {
    val shown = bitmap ?: return
    Image(shown, contentDescription = uiText("Image"), modifier = modifier.testTag("browser-screenshot").heightIn(max = 220.dp), contentScale = ContentScale.Fit)
}

/** The phone's clock, formatted the way chats and lists show it. */
@Composable
internal fun rememberB6Clock(): (Long) -> String {
    val locale = uiLocale()
    val is24 = phoneIs24Hour()
    return remember(locale, is24) {
        { at: Long ->
            val zone = ZoneId.systemDefault()
            val time = Instant.ofEpochMilli(at).atZone(zone)
            val sameDay = time.toLocalDate() == LocalDate.now(zone)
            val pattern = if (sameDay) nativeClockPattern(locale, is24) else nativeDayPattern(locale, withYear = false, withWeekday = true) + " " + nativeClockPattern(locale, is24)
            time.format(DateTimeFormatter.ofPattern(pattern, locale))
        }
    }
}
