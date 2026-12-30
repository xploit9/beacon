package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.core.awaitForegroundTurn
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.KANBAN_LOG_TAIL_BYTES
import dev.hermes.android.data.NativeBoards
import dev.hermes.android.data.NativeBoardCard
import dev.hermes.android.data.NativeTaskDetail
import dev.hermes.android.data.NativeTaskLog
import dev.hermes.android.data.NativeTaskRun
import dev.hermes.android.data.boardStatuses
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// A list may omit an archived task. Keep its board and header until the detail endpoint answers.
@Composable internal fun rememberTaskDetail(cards: List<NativeBoardCard> = emptyList()) =
    rememberSaveable(stateSaver = Saver(
        save = { task: ProjectTask? -> task?.card?.let { arrayListOf(task.board, it.id, it.title, it.status, it.assignee) } },
        restore = { row -> ProjectTask(row[0], cards.firstOrNull { it.id == row[1] }
            ?: NativeBoardCard(row[1], row[2], "", row[3], row[4], 0)) },
    )) { mutableStateOf<ProjectTask?>(null) }

internal fun Throwable.taskGone(id: String) = this is ApiFailure && status == 404 && detail == "task $id not found"

/** How often an open task detail reads Hermes again while Follow is on. */
internal const val KANBAN_FOLLOW_POLL_MS = 2_000L
/** While following, read just the new end of the log instead of the whole board-sized tail. */
internal const val KANBAN_FOLLOW_LOG_TAIL_BYTES = 16 * 1024

/**
 * Row 242: one Kanban task's full detail. Worker log tail, Follow, comment box, Stop run for an active run, and the two
 * triage actions while the task is in Triage. Every write reloads the detail and refreshes the board behind it.
 */
@Composable internal fun KanbanTaskDetailDialog(
    repo: NativeBoards,
    board: String,
    card: NativeBoardCard,
    label: @Composable (String) -> String,
    onDismiss: () -> Unit,
    onRefreshBoard: () -> Unit,
) {
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    val locale = uiLocale()
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var detail by remember(card.id, board) { mutableStateOf(NativeTaskDetail(card)) }
    var loaded by remember(card.id, board) { mutableStateOf(false) }
    var loading by remember(card.id, board) { mutableStateOf(true) }
    var error by remember(card.id, board) { mutableStateOf(false) }
    var log by remember(card.id, board) { mutableStateOf<NativeTaskLog?>(null) }
    var logError by remember(card.id, board) { mutableStateOf(false) }
    var follow by rememberSaveable(card.id, board) { mutableStateOf(false) }
    var gone by rememberSaveable(card.id, board) { mutableStateOf(false) }
    var comment by rememberSaveable(card.id, board) { mutableStateOf("") }
    // How many comments said the same when he tapped Comment. One more means it arrived, also when a fold or the network took Hermes' yes.
    var sameBefore by rememberSaveable(card.id, board) { mutableIntStateOf(-1) }
    var busy by remember(card.id, board) { mutableStateOf(if (sameBefore >= 0) "comment" else "") }
    var notice by remember(card.id, board) { mutableStateOf("") }
    var refreshTick by remember(card.id, board) { mutableIntStateOf(0) }

    val commentFailed = uiText("Couldn't add the comment. Try again.")
    val stopFailed = uiText("Couldn't stop this run. Refresh and try again.")
    val specifyFailed = uiText("Couldn't flesh out this task. Try again.")
    val decomposeFailed = uiText("Couldn't split this task. Try again.")
    val loadFailed = uiText("Couldn't load this task. Check your connection and try again.")
    val logLoadFailed = uiText("Couldn't load the worker log.")

    suspend fun refresh(quiet: Boolean, tail: Int = KANBAN_LOG_TAIL_BYTES) {
        if (gone) return
        if (!quiet) { loading = true; error = false; logError = false }
        val fresh = try { repo.taskDetail(board, card.id) } catch (e: CancellationException) { throw e } catch (e: Exception) {
            if (e.taskGone(card.id)) {
                gone = true
                follow = false
                loading = false
                error = false
                return
            }
            null
        }
        if (gone) return
        // The task stands before its log is read.
        if (fresh != null) {
            detail = fresh
            if (sameBefore >= 0 && fresh.comments.count { it.body == comment.trim() } > sameBefore) { comment = ""; sameBefore = -1; notice = "" }
            loaded = true
            error = false
        } else if (!quiet) error = true
        val freshLog = try { repo.log(board, card.id, tail) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        if (gone) return
        if (freshLog != null) {
            log = freshLog
            logError = false
        } else if (!quiet) logError = true
        if (!quiet) loading = false
    }

    LaunchedEffect(card.id, board, refreshTick) { refresh(quiet = false) }
    // A fold took the answer to a comment that may still be on its way: Comment waits for a second look, or the words could go twice.
    LaunchedEffect(card.id, board) { if (sameBefore >= 0) { delay(2_000); refresh(quiet = true); sameBefore = -1; busy = "" } }
    LaunchedEffect(follow, card.id, board) {
        if (!follow || gone) return@LaunchedEffect
        refresh(quiet = true, tail = KANBAN_FOLLOW_LOG_TAIL_BYTES)
        if (gone || detail.activeRun == null) { follow = false; return@LaunchedEffect }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                awaitForegroundTurn(KANBAN_FOLLOW_POLL_MS)
                refresh(quiet = true, tail = KANBAN_FOLLOW_LOG_TAIL_BYTES)
                if (gone || detail.activeRun == null) { follow = false; return@repeatOnLifecycle }
            }
        }
    }

    suspend fun reloadAfterWrite() {
        onRefreshBoard()
        refresh(quiet = true)
    }

    fun close() { onRefreshBoard(); onDismiss() }

    fun sendComment() {
        val text = comment.trim()
        if (gone || text.isEmpty() || busy.isNotBlank()) return
        busy = "comment"; notice = ""
        sameBefore = detail.comments.count { it.body == text }
        scope.launch {
            try {
                if (repo.addComment(board, card.id, text)) {
                    if (!gone) { comment = ""; sameBefore = -1 }
                    reloadAfterWrite()
                } else { sameBefore = -1; notice = commentFailed }
            } catch (e: CancellationException) { throw e } catch (_: Exception) { notice = commentFailed; refresh(quiet = true) } finally { busy = "" }
        }
    }

    fun stopRun(run: NativeTaskRun) {
        if (gone || busy.isNotBlank()) return
        busy = "stop"; notice = ""
        scope.launch {
            try {
                if (repo.terminateRun(board, run.id)) reloadAfterWrite() else notice = stopFailed
            } catch (e: CancellationException) { throw e } catch (_: Exception) { notice = stopFailed } finally { busy = "" }
        }
    }

    fun triage(specify: Boolean) {
        if (gone || busy.isNotBlank()) return
        busy = if (specify) "specify" else "decompose"; notice = ""
        scope.launch {
            try {
                val outcome = if (specify) repo.specify(board, card.id) else repo.decompose(board, card.id)
                if (outcome.ok) reloadAfterWrite()
                else notice = outcome.reason.ifBlank { if (specify) specifyFailed else decomposeFailed }
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                notice = if (specify) specifyFailed else decomposeFailed
            } finally { busy = "" }
        }
    }

    val canAct = !gone && busy.isBlank()
    val message = if (gone) uiText("That task is gone.") else notice
    Dialog(onDismissRequest = ::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize().testTag("kanban-detail"), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(uiText("Task details"), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = { refreshTick++ }, enabled = !loading && canAct, modifier = Modifier.testTag("kanban-detail-refresh")) { Icon(Icons.Rounded.Refresh, uiText("Refresh")) }
                    IconButton(onClick = ::close, modifier = Modifier.testTag("kanban-detail-close")) { Icon(Icons.Rounded.Close, uiText("Close")) }
                }
                if (error) ReadErrorRow(loadFailed, { refreshTick++ }, "kanban-detail-retry")
                // Above the scrolling page: the button he tapped may stand at its very end.
                if (message.isNotBlank()) Text(message, Modifier.fillMaxWidth().padding(vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag("kanban-detail-notice"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    TaskSummary(detail, label)
                    // The board already knows the task itself; what only the full read brings follows.
                    if (!gone && loading && !loaded) {
                        Glass(Modifier.fillMaxWidth()) { SettingsSkeletonRows(3) }
                        return@Column
                    }
                    if (detail.task.status == "triage") SettingsSection(uiText("Triage"), testTag = "kanban-triage-actions") {
                        Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { triage(true) }, enabled = canAct, modifier = Modifier.weight(1f).testTag("kanban-specify")) { Text(uiText("Flesh out")) }
                            OutlinedButton(onClick = { triage(false) }, enabled = canAct, modifier = Modifier.weight(1f).testTag("kanban-decompose")) { Text(uiText("Split into tasks")) }
                        }
                    }
                    detail.activeRun?.let { run ->
                        SettingsSection(uiText("Run"), testTag = "kanban-active-run") {
                            Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    StatusDot(BeaconState.Working, live = true, label = uiText("Running"))
                                    val runLine = listOfNotNull(run.profile.takeIf { it.isNotBlank() }?.let { uiText("Bot: {0}").replace("{0}", label(it)) },
                                        run.startedAt?.let { chatListTime(it * 1000L, locale = locale, is24Hour = is24Hour) }).joinDots()
                                    if (runLine.isNotBlank()) Text(runLine, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Button(onClick = { stopRun(run) }, enabled = canAct, colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error), modifier = Modifier.testTag("kanban-stop-run")) {
                                    Text(uiText(if (busy == "stop") "Stopping…" else "Stop run"))
                                }
                            }
                        }
                    }
                    SettingsSection(uiText("Comments ({0})").replace("{0}", "${detail.comments.size}"), testTag = "kanban-comments") {
                        if (detail.comments.isEmpty()) SettingsEmpty(uiText("No comments"), Icons.Rounded.ChatBubbleOutline)
                        detail.comments.forEach { entry ->
                            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("kanban-comment:${entry.id}"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                val author = entry.author.ifBlank { uiText("Hermes") }
                                val time = entry.createdAt.takeIf { it > 0 }?.let { chatListTime(it * 1000L, locale = locale, is24Hour = is24Hour) }.orEmpty()
                                Text(listOf(author, time).filter(String::isNotBlank).joinDots(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(entry.body, style = MaterialTheme.typography.bodyMedium)
                            }
                            SettingsDivider(start = 16.dp)
                        }
                        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(comment, { comment = it.take(16_000); sameBefore = -1 }, Modifier.weight(1f).testTag("kanban-comment-input"), label = { Text(uiText("Add comment")) }, maxLines = 4, readOnly = gone, enabled = gone || busy.isBlank())
                            TextButton(onClick = ::sendComment, enabled = canAct && comment.isNotBlank(), modifier = Modifier.testTag("kanban-comment-send")) { Text(uiText("Comment")) }
                        }
                    }
                    if (!gone || log != null) SettingsSection(uiText("Worker log"), testTag = "kanban-worker-log", trailing = {
                        TextButton(onClick = { follow = !follow }, enabled = !gone && detail.activeRun != null, modifier = Modifier.testTag("kanban-follow")) { Text(uiText(if (follow) "Following" else "Follow")) }
                    }) {
                        val shownLog = log
                        when {
                            logError && !gone -> ReadErrorRow(logLoadFailed, { refreshTick++ }, "kanban-log-retry")
                            shownLog == null -> GoldThread(true, Modifier.fillMaxWidth())
                            !shownLog.exists || shownLog.content.isBlank() -> SettingsEmpty(uiText("No worker log yet"), Icons.Rounded.Terminal)
                            else -> SelectionContainer {
                                Text(shownLog.content, Modifier.fillMaxWidth().padding(12.dp).testTag("kanban-log-content"),
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace).codeDirection())
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun TaskSummary(detail: NativeTaskDetail, label: @Composable (String) -> String) {
    SettingsSection(testTag = "kanban-detail-summary") {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(detail.task.title, style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsBadge(uiText(boardStatuses[detail.task.status] ?: detail.task.status), testTag = "kanban-detail-status")
                if (detail.task.assignee.isNotBlank()) Text(label(detail.task.assignee), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            if (detail.task.body.isNotBlank()) Text(detail.task.body, style = MaterialTheme.typography.bodyMedium)
            val result = detail.result.ifBlank { detail.task.summary }
            if (result.isNotBlank()) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(uiText("Result"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(result, Modifier.testTag("kanban-detail-result"), style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
