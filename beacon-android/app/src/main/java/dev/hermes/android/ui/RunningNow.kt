package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.historyChatPresence
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeBoardCard
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.data.nativeBoardCards
import dev.hermes.android.data.nativeBoardChoices
import dev.hermes.android.tasks.scheduleRunLive
import dev.hermes.android.tasks.scheduleState
import org.json.JSONObject

internal const val RUNNING_NOW_REFRESH_MS = 15_000L
internal const val RUNNING_NOW_IDLE_REFRESH_MS = 60_000L

/**
 * 19: one chat (or board task) with work in flight, and how many things run in it. [chat] is the drawer row it opens, or null
 * for a board task, which opens the Kanban tab.
 */
internal data class RunningNowEntry(val key: String, val title: String, val work: Int, val chat: JSONObject? = null)

/**
 * The chats whose work is running now — one that is replying, and a thread with a scheduled run Hermes says is live — plus the
 * board tasks Hermes' own records show running. Only rows the drawer already holds are named, so nothing is invented for a chat
 * this list cannot show; the order is the drawer's own.
 */
internal fun runningNowEntries(
    rows: List<JSONObject>,
    profile: String,
    working: Map<String, Map<String, String>>,
    schedules: Map<String, JSONObject>,
    boards: List<Pair<String, NativeBoardCard>> = emptyList(),
): List<RunningNowEntry> = rows.mapNotNull { row ->
    val id = sessionRowId(row)
    val rowProfile = row.string("profile", profile)
    // The row's own dot reads this same presence, so the group names exactly the chats that show one.
    val presence = historyChatPresence(working[rowProfile], id, row.string("active_stream_id"))
    val replying = if (presence == BeaconPresence.Idle) 0 else 1
    val work = replying + liveScheduledRuns(schedules[rowProfile]?.rows("jobs").orEmpty(), id)
    if (work > 0) RunningNowEntry("chat:${historyRowKey(row, profile)}", row.string("title"), work, chat = row) else null
} + boards.filter { it.second.status == "running" }.map { (board, card) ->
    RunningNowEntry("kanban:$board:${card.id}", card.title, 1)
}

/** 19: the row's dot names the same work the group lists, so a chat whose only work is a live scheduled run shows one too. */
internal fun historyRowPresence(inventory: Map<String, String>?, id: String, activeStreamId: String, scheduledRuns: Int): BeaconPresence =
    historyChatPresence(inventory, id, activeStreamId).let { if (it == BeaconPresence.Idle && scheduledRuns > 0) BeaconPresence.Thinking else it }

/** How many of this thread's jobs Hermes reports live now; an old due time without a live execution is not a run. */
internal fun liveScheduledRuns(jobs: List<JSONObject>, threadId: String): Int =
    threadJobs(jobs, threadId).count { job ->
        // Hermes keeps the last run's status until the current one ends, and a paused job can still own a run. live_execution is the live signal.
        if (job.optJSONObject("live_execution") != null) return@count true
        val state = scheduleState(job)
        if (state in setOf("Paused", "Completed", "Failed")) return@count false
        scheduleRunLive(job)
    }

/** The boards whose latest Hermes counts say at least one task is running. Missing counts fail open as none. */
internal fun runningBoardSlugs(boards: JSONObject?): Set<String> =
    boards?.let { runCatching { nativeBoardChoices(it).first }.getOrNull() }.orEmpty()
        .filter { (it.counts["running"] ?: 0) > 0 }.mapTo(linkedSetOf()) { it.slug }

/** Board cards for the drawer only from boards the latest board-count read still says are running. */
internal fun runningBoardCards(boards: JSONObject?, documents: Map<String, JSONObject>): List<Pair<String, NativeBoardCard>> =
    runningBoardSlugs(boards).sorted().flatMap { board ->
        documents[kanbanBoardKey(board)]?.let { runCatching { nativeBoardCards(it) }.getOrNull() }.orEmpty().map { board to it }
    }

/** Row 19 poll: boards whose counts changed, and a board document only when its latest Hermes event moved. */
internal fun changedRunningBoards(current: Map<String, JSONObject>, incoming: Map<String, JSONObject>): Map<String, JSONObject> =
    incoming.filter { (key, value) ->
        val previous = current[key]
        when {
            previous == null -> true
            key == KANBAN_BOARDS_KEY -> previous.toString() != value.toString()
            else -> {
                val event = value.optLong("latest_event_id", -1L)
                if (event >= 0L) previous.optLong("latest_event_id", -1L) != event else previous.toString() != value.toString()
            }
        }
    }

/** The drawer's "Running now" heading with its count; [reportedWork] is Settings' Hermes-wide count, so work outside the drawer still shows. */
internal fun runningNowOutsideWork(entries: Int, reported: Int): Int = (reported - entries).coerceAtLeast(0)

internal fun runningNowHeadingCount(entries: Int, reported: Int): Int = maxOf(entries, reported)

internal fun LazyListScope.runningNowItems(entries: List<RunningNowEntry>, reportedWork: Int = 0, onJobs: () -> Unit, onOpen: (RunningNowEntry) -> Unit) {
    val outside = runningNowOutsideWork(entries.size, reportedWork)
    if (entries.isEmpty() && outside == 0) return
    item(key = "running-now", contentType = "running-now") { RunningNowHeader(runningNowHeadingCount(entries.size, reportedWork), onJobs) }
    items(entries, key = { "running-now:${it.key}" }, contentType = { "running-now-row" }) { entry ->
        RunningNowRow(entry, onOpen)
    }
    if (outside > 0) item(key = "running-now-outside", contentType = "running-now-outside") {
        Text(uiText("Working outside your chats"), Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("history-running-outside"),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Row 23: the heading opens the jobs list. */
@Composable private fun RunningNowHeader(count: Int, onJobs: () -> Unit) {
    Text(joinDots(uiText("Running now"), "$count"), Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = uiText("Jobs"), onClick = onJobs)
        .padding(horizontal = 16.dp).wrapContentHeight()
        .testTag("history-running-now").semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** A dot per thing running, the chat's title and the count: the drawer's answer to what is busy, without opening anything. */
@Composable private fun RunningNowRow(entry: RunningNowEntry, onOpen: (RunningNowEntry) -> Unit) {
    val count = uiText("{0} running").replace("{0}", "${entry.work}")
    // A board task is not a chat: the row says which list it came from before its count.
    val detail = if (entry.chat == null) joinDots(uiText("Kanban"), count) else count
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .clickable { onOpen(entry) }
        .padding(horizontal = 16.dp, vertical = 8.dp).testTag("running-now-row:${entry.key}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(entry.work.coerceAtMost(3)) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary))
        }
        Text(entry.title.ifBlank { uiText("Untitled chat") }, Modifier.weight(1f).padding(start = 2.dp),
            style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(detail, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}
