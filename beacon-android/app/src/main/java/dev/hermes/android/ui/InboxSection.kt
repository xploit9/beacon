package dev.hermes.android.ui

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Inbox
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.INITIAL_CREATE_FAILED
import dev.hermes.android.core.*
import dev.hermes.android.data.NativeInbox
import dev.hermes.android.data.NativeInboxItem
import dev.hermes.android.data.NativeInboxPage
import dev.hermes.android.data.EarlyRead
import dev.hermes.android.data.earlyReadShows
import dev.hermes.android.data.appErrorText
import dev.hermes.android.tasks.scheduleNextRunAt
import dev.hermes.android.tasks.scheduleRunLive
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

internal const val INBOX_DATA_KEY = "inbox"
private const val INBOX_LOAD_ERROR = "Couldn't load results. Check your network, then retry."
private const val INBOX_READ_ERROR = "Couldn't update this result. Check your connection."

/** The Schedules tile's unread results count, with the count in its accessible description. It stands over the tile's ring, so its [ground] is solid. */
@Composable internal fun InboxCountMark(count: Int, ground: Color, modifier: Modifier = Modifier) {
    val shown = if (count > 9) "9+" else "$count"
    val description = uiText("Unread results: {0}").replace("{0}", shown)
    Surface(
        shape = CircleShape, color = MaterialTheme.colorScheme.primary.copy(alpha = BeaconStateFill).compositeOver(ground).compositeOver(MaterialTheme.colorScheme.background),
        modifier = modifier.testTag("navigation-inbox-count").semantics(mergeDescendants = true) { contentDescription = description },
    ) {
        Text(
            text = shown, modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
            style = beaconLiveNumbers(MaterialTheme.typography.labelSmall).copy(fontWeight = FontWeight.Medium, fontSize = 10.sp),
            color = MaterialTheme.colorScheme.primary, maxLines = 1,
        )
    }
}

internal fun inboxJson(page: NativeInboxPage): JSONObject = json(
    "items" to JSONArray(page.items.map { item ->
        json(
            "session_id" to item.sessionId, "job_id" to item.jobId, "job_name" to item.jobName,
            "delivered_at" to item.deliveredAt, "preview" to item.preview, "unread" to item.unread, "running" to item.running,
        )
    }),
    "unread_count" to page.unreadCount,
)

internal fun inboxPage(value: JSONObject?): NativeInboxPage? {
    if (value == null || !value.has("items") && !value.has("unread_count")) return null
    return runCatching {
        val rows = value.optJSONArray("items") ?: JSONArray()
        val items = (0 until rows.length()).mapNotNull { index ->
            val row = rows.optJSONObject(index) ?: return@mapNotNull null
            val delivered = row.opt("delivered_at") as? Number ?: return@mapNotNull null
            NativeInboxItem(
                sessionId = row.optString("session_id", "").takeUnless { row.isNull("session_id") }.orEmpty(),
                jobId = row.optString("job_id", "").takeUnless { row.isNull("job_id") }.orEmpty(),
                jobName = row.optString("job_name", "").takeUnless { row.isNull("job_name") }.orEmpty(),
                deliveredAt = delivered.toDouble().takeIf { it.isFinite() && it >= 0 } ?: 0.0,
                preview = row.optString("preview", "").takeUnless { row.isNull("preview") }.orEmpty(),
                unread = row.optBoolean("unread", false),
                running = row.optBoolean("running", false),
            )
        }
        NativeInboxPage(items, value.optInt("unread_count", 0).coerceAtLeast(0))
    }.getOrNull()
}

/** Inbox rows are schedule deliveries: show their short schedule copy in one line, even when Hermes cut the preview inside the label or name.
 *  The row's heading names the schedule, so the line below does not name it again. */
internal fun inboxPreviewText(item: NativeInboxItem, translate: (String) -> String = { it }): String =
    chatPreviewText(if (item.jobName.isBlank()) item.preview else previewCronBody(item.preview), translate, cronDelivery = true)

internal fun inboxUnreadCount(value: JSONObject?): Int = value?.optInt("unread_count", 0)?.coerceAtLeast(0) ?: 0

internal fun inboxDeliveredMillis(value: Double): Long {
    if (!value.isFinite() || value <= 0.0) return 0L
    return if (value < 100_000_000_000.0) (value * 1000.0).toLong() else value.toLong()
}

/** Marks one delivered row read in the stored page and lowers the shared badge once. */
internal fun inboxMarkedRead(value: JSONObject, sessionId: String): JSONObject {
    if (sessionId.isBlank()) return value.shallowCopy()
    val rows = value.optJSONArray("items") ?: return value.shallowCopy()
    val updated = JSONArray()
    var found = false
    var wasUnread = false
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index)
        if (row != null && row.optString("session_id") == sessionId) {
            found = true
            wasUnread = row.optBoolean("unread", false)
            updated.put(row.shallowCopy().put("unread", false))
        } else updated.put(rows.opt(index))
    }
    val count = value.optInt("unread_count", 0).coerceAtLeast(0)
    return value.shallowCopy().put("items", updated).put("unread_count", if (found && wasUnread) (count - 1).coerceAtLeast(0) else count)
}

private val inboxRefreshes = mutableSetOf<String>()

/** The Inbox's loading and error rows: a saved page stands, a connecting app waits without a copy, and only an ended attempt shows red. */
internal data class InboxLoadState(val loading: Boolean, val error: String)
internal fun inboxLoadState(hasCopy: Boolean, stored: JSONObject?, restoredOwner: Boolean, connecting: Boolean, hasClient: Boolean): InboxLoadState {
    val waiting = !hasCopy && earlyReadShows(restoredOwner, hasSavedCopy = false, connecting) == EarlyRead.Waiting
    val ended = !hasCopy && !hasClient && !connecting
    return InboxLoadState(
        loading = !ended && (stored == null || stored.optBoolean("_loading") || waiting),
        error = when {
            waiting -> ""
            ended -> INBOX_LOAD_ERROR
            else -> stored?.string("_error").orEmpty()
        },
    )
}

/** A job may send only its failed runs into the Inbox, and Hermes takes the name in any case. */
private fun inboxJobs(crons: JSONObject?) = crons?.rows("jobs").orEmpty().filter { "${it.string("deliver")},${it.string("failure_deliver")}".split(',').any { lane -> lane.trim().equals("inbox", ignoreCase = true) } }

/** Hermes ends a run first and then files its result, a failure's too, from a queue: until that is done the outcome is "queued". */
private fun deliveryOutcome(job: JSONObject): String = job.optJSONObject("latest_execution")?.string("delivery_outcome").orEmpty()

/** The last runs of the schedules that file into the Inbox: other words than at the last read mean that a result came in since. */
internal fun inboxRuns(crons: JSONObject?): String = inboxJobs(crons).joinToString { it.string("id") + it.string("last_run_at") + deliveryOutcome(it) + scheduleRunLive(it) }

/** Whether a result for the Inbox is on its way. */
internal fun inboxRunsNow(crons: JSONObject?): Boolean = inboxJobs(crons).any { scheduleRunLive(it) || deliveryOutcome(it) == "queued" }

/** When the next result can come into the Inbox. */
internal fun nextInboxRun(crons: JSONObject?): Instant? = inboxJobs(crons).mapNotNull { scheduleInstant(scheduleNextRunAt(it)) }.minOrNull()

/** Reads the shared inbox page, unless [force] is off and nothing came in since the last read; cached rows stay on screen while a refresh runs or after it fails. */
internal suspend fun refreshInbox(vm: BeaconViewModel, force: Boolean = true) {
    val current = vm.data.value[INBOX_DATA_KEY]
    val cached = current?.takeIf { it.has("items") || it.has("unread_count") }
    val runs = inboxRuns(vm.data.value["crons"])
    if (!force && cached != null && cached.optString("_runs") == runs) return
    val client = vm.client
    if (client == null) {
        if (cached == null) {
            val waiting = earlyReadShows(vm.restoredScope() != null, hasSavedCopy = false, connecting = vm.ui.value.loading || vm.ui.value.restoringSession) == EarlyRead.Waiting
            vm.storeData(INBOX_DATA_KEY, if (waiting) json("_loading" to true) else json("_error" to INBOX_LOAD_ERROR))
        }
        return
    }
    // A profile switch keeps its old page; track the running read by scope so an abandoned loading flag never blocks a later one.
    val key = listOf(client.scope.origin, client.scope.owner, client.scope.profile).joinToString("\u0000")
    if (!inboxRefreshes.add(key)) return
    vm.storeData(INBOX_DATA_KEY, (cached?.shallowCopy() ?: JSONObject()).apply { remove("_error"); put("_loading", true) })
    try {
        val page = NativeInbox(client).list()
        if (vm.client !== client) return
        vm.storeData(INBOX_DATA_KEY, inboxJson(page).put("_runs", runs))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (vm.client !== client) return
        val currentPage = vm.data.value[INBOX_DATA_KEY]
        if (currentPage?.optBoolean("_loading") == true) {
            vm.storeData(INBOX_DATA_KEY, (cached?.shallowCopy() ?: JSONObject()).apply { remove("_loading"); put("_error", appErrorText(e)) })
        }
    } finally {
        inboxRefreshes.remove(key)
    }
    // A schedule that ran while this read was on its way was asked for in vain: its result is read now.
    if (vm.client === client && inboxRuns(vm.data.value["crons"]) != runs) refreshInbox(vm, force = false)
}

@Composable internal fun InboxSection(
    vm: BeaconViewModel,
    modifier: Modifier = Modifier,
    /** The page already says, with Retry, that Schedules could not be read. That Retry reads this list too, so it does not say it again. */
    schedulesFailed: Boolean = false,
    markRead: suspend (String) -> JSONObject = { sessionId ->
        val client = vm.client ?: error("Offline")
        NativeInbox(client).markRead(sessionId, true)
    },
) {
    val stored = vm.dataValue(INBOX_DATA_KEY)
    // A result that comes in while the page is open stands there too: the list of schedules is read again after a run.
    val crons = vm.dataValue("crons")
    val runs = remember(crons) { inboxRuns(crons) }
    LaunchedEffect(runs) { if (vm.client != null) vm.viewModelScope.launch { refreshInbox(vm, force = false) } }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val page = remember(stored) { inboxPage(stored) }
    val items = page?.items.orEmpty()
    val state = inboxLoadState(page != null, stored, vm.restoredScope() != null, ui.loading || ui.restoringSession, vm.client != null)
    val loading = state.loading
    val error = state.error
    if (schedulesFailed && error.isNotBlank() && items.isEmpty()) return
    val uiWords = uiTextLookup()
    val is24Hour = DateFormat.is24HourFormat(LocalContext.current)
    fun open(item: NativeInboxItem) {
        if (item.sessionId.isBlank()) return
        val before = vm.data.value[INBOX_DATA_KEY]
        val optimistic = before?.let { inboxMarkedRead(it, item.sessionId) }
        if (optimistic != null) vm.storeData(INBOX_DATA_KEY, optimistic)
        fun account() = vm.client?.scope ?: vm.restoredScope()
        val owner = account()
        vm.goToChat(item.sessionId)
        // The Chat tab disposes Schedules, so the read must outlive this screen.
        vm.viewModelScope.launch {
            val taken = try { markRead(item.sessionId); true } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            // After a switch the list that stands here is another profile's.
            if (account() != owner) return@launch
            val now = vm.data.value[INBOX_DATA_KEY]
            // The list may have been read before this tap and answered after it.
            if (taken) { if (optimistic != null && now != null && now !== optimistic) vm.storeData(INBOX_DATA_KEY, inboxMarkedRead(now, item.sessionId)) }
            else {
                // A list read since then stays.
                if (before != null && now === optimistic) vm.storeData(INBOX_DATA_KEY, before)
                vm.notice(INBOX_READ_ERROR)
            }
        }
    }
    fun ask(item: NativeInboxItem) {
        val shown = inboxPreviewText(item, uiWords)
        vm.viewModelScope.launch {
            val account = vm.client?.scope
            var opened = ""
            vm.newChat(onOpened = { opened = it }).join()
            vm.awaitSelection()
            // The new chat could not open: his words wait in the box of its page, beside the card.
            val here = vm.chat.value.run { sessionId == opened && (opened.isNotBlank() || !privateChat && vm.canComposeInitialChat()) }
            if (shown.isNotBlank() && here && vm.client?.scope == account) {
                vm.quoteInReply(shown)
            } else if (item.preview.isNotBlank() && account != null && vm.client?.scope == account && vm.ui.value.newChatError.isBlank()) vm.notice(INITIAL_CREATE_FAILED)
        }
    }
    Column(modifier.fillMaxWidth().testTag("inbox-section"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(uiText("Inbox"), Modifier.semantics { heading() }.testTag("inbox-title"), style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        }
        if (error.isNotBlank() && !schedulesFailed) ReadErrorRow(error, { vm.viewModelScope.launch { refreshInbox(vm, force = true) } }, "inbox-retry", saved = items.isNotEmpty()) { Glass(Modifier.fillMaxWidth()) { it() } }
        if (loading && items.isEmpty() && error.isBlank()) Glass(Modifier.fillMaxWidth().testTag("inbox-loading")) { SettingsSkeletonRows(2) }
        if (loading && items.isNotEmpty()) GoldThread(true, Modifier.fillMaxWidth())
        if (page != null && items.isEmpty() && !loading && error.isBlank()) Glass(Modifier.fillMaxWidth().testTag("inbox-empty")) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(Icons.Rounded.Inbox, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(uiText("Nothing yet"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        items.forEach { item ->
            key(item.sessionId, item.jobId) {
                InboxRow(item, is24Hour, onOpen = { open(item) }, onAsk = { ask(item) })
            }
        }
    }
}

@Composable private fun InboxRow(item: NativeInboxItem, is24Hour: Boolean, onOpen: () -> Unit, onAsk: () -> Unit) {
    val locale = uiLocale()
    val time = remember(item.deliveredAt, is24Hour, locale) { chatListTime(inboxDeliveredMillis(item.deliveredAt), locale = locale, is24Hour = is24Hour) }
    val uiWords = uiTextLookup()
    val preview = remember(item.preview, uiWords, item.jobName) { inboxPreviewText(item, uiWords) }
    val interactive = if (item.sessionId.isNotBlank()) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier
    Glass(Modifier.fillMaxWidth().testTag("inbox-row:${item.sessionId}").then(interactive)) {
        Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item.jobName.ifBlank { uiText("Untitled schedule") }, Modifier.weight(1f).wrapContentWidth(Alignment.Start).testTag("inbox-name:${item.sessionId}"),
                    style = MaterialTheme.typography.titleSmall.contentDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (time.isNotBlank()) Text(time, Modifier.testTag("inbox-time:${item.sessionId}"), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            if (preview.isNotBlank()) Text(preview, Modifier.testTag("inbox-preview:${item.sessionId}"),
                style = MaterialTheme.typography.bodyMedium.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.running) StatusDot(BeaconState.Working, live = true, label = uiText("Running"))
                if (item.unread) Text(uiText("Unread"), Modifier.testTag("inbox-unread:${item.sessionId}"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onAsk, modifier = Modifier.heightIn(min = 48.dp).testTag("inbox-ask:${item.sessionId}")) {
                    Text(uiText("Ask about this"), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
