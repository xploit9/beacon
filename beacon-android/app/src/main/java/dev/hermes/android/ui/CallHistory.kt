package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallMade
import androidx.compose.material.icons.automirrored.rounded.CallReceived
import androidx.compose.material.icons.automirrored.rounded.PhoneCallback
import androidx.compose.material.icons.automirrored.rounded.PhoneMissed
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.DoNotDisturbOn
import androidx.compose.material.icons.rounded.EventRepeat
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.MarkEmailUnread
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.Message
import dev.hermes.android.beaconOwnerSetupMessage
import dev.hermes.android.isMissingBeaconPluginRoute
import dev.hermes.android.core.Scope
import dev.hermes.android.core.recordedMessageTime
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.push.EMAIL_FEEDBACK_PATH
import dev.hermes.android.push.validOpaque
import dev.hermes.android.voice.CallTranscript
import dev.hermes.android.voice.CallToolReceipt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class CallHistoryEntry(
    val id: String,
    val direction: String,
    val state: String,
    val startedAt: Long,
    val durationSeconds: Long?,
    val provider: String?,
    val conversationId: String,
    val reason: String?,
    val emailNoticeId: String?,
    val hasTranscript: Boolean = false,
    val receipts: List<CallToolReceipt> = emptyList(),
    /** When each tool of the call began, in ms; empty from a plugin that does not say. */
    val toolTimes: List<Long> = emptyList(),
) {
    companion object {
        fun from(value: JSONObject) = CallHistoryEntry(
            id = value.string("id"),
            direction = value.string("direction"),
            state = value.string("state"),
            startedAt = value.optLong("started_at"),
            durationSeconds = (value.opt("duration_s") as? Number)?.toLong()?.takeIf { it >= 0 },
            provider = value.string("provider").takeIf(String::isNotBlank),
            conversationId = value.string("conversation_id"),
            reason = value.string("reason").takeIf(String::isNotBlank),
            emailNoticeId = value.string("email_notice_id").takeIf(::validOpaque),
            hasTranscript = value.optBoolean("has_transcript"),
            receipts = value.rows("tool_receipts").mapNotNull { CallToolReceipt.from(it, saved = true) },
            toolTimes = value.rows("tool_receipts").mapNotNull { row -> recordedMessageTime(row.opt("created_at")).takeIf { it > 0 } },
        ).takeIf { it.id.isNotBlank() && it.conversationId.isNotBlank() && it.startedAt > 0 }
    }
}

/** How a call is described when it has no reason and no words of its own. */
internal enum class CallDirection { Missed, Declined, Failed, InProgress, Incoming, Outgoing }

internal fun callDirectionOf(state: String, incoming: Boolean): CallDirection = when (state) {
    "missed" -> CallDirection.Missed
    "declined" -> CallDirection.Declined
    "failed" -> CallDirection.Failed
    "active" -> if (incoming) CallDirection.Incoming else CallDirection.InProgress
    else -> if (incoming) CallDirection.Incoming else CallDirection.Outgoing
}

/** The glyph a call history row leads with (round 3, idea 403): the call's reason first, then its direction. */
internal enum class CallHistoryGlyph { CheckIn, WatchAlert, CallBack, Missed, Incoming, Outgoing }

internal fun callHistoryGlyphOf(call: CallHistoryEntry): CallHistoryGlyph {
    val reason = call.reason.orEmpty()
    return when {
        reason == "Owner-requested check-up" -> CallHistoryGlyph.CheckIn
        reason.startsWith("Missed scheduled callback") -> CallHistoryGlyph.CallBack
        call.emailNoticeId != null -> CallHistoryGlyph.WatchAlert
        call.state == "missed" -> CallHistoryGlyph.Missed
        call.direction == "incoming" -> CallHistoryGlyph.Incoming
        else -> CallHistoryGlyph.Outgoing
    }
}

@Composable
private fun callDirectionText(direction: CallDirection): String = when (direction) {
    CallDirection.Missed -> uiText("Missed call")
    CallDirection.Declined -> uiText("Declined call")
    CallDirection.Failed -> uiText("Call failed")
    CallDirection.InProgress -> uiText("Call in progress")
    CallDirection.Incoming -> uiText("Incoming call")
    CallDirection.Outgoing -> uiText("Outgoing call")
}

private val whitespaceRun = Regex("\\s+")

/** The reasons the plugin stores for its own calls, in the words the rest of the app uses; any other reason is shown as it is. [text] translates. */
internal fun callReasonWords(reason: String?, text: (String) -> String = { it }): String? = when {
    reason == "Owner-requested check-up" -> text("Check-in call")
    reason == "Missed scheduled callback" -> text("Missed call back")
    reason != null && reason.startsWith("Missed scheduled callback: ") -> text("Missed call back: {0}").replace("{0}", reason.removePrefix("Missed scheduled callback: "))
    else -> reason
}
/** What a call is called: the reason Hermes gave, else the first thing the user said, else null so the row falls back to its direction. */
internal fun callRowTitle(reason: String?, firstUserLine: String?, text: (String) -> String = { it }): String? =
    listOf(callReasonWords(reason, text), firstUserLine).firstNotNullOfOrNull { it?.replace(whitespaceRun, " ")?.trim()?.take(140)?.takeIf(String::isNotBlank) }

/** The first thing the user said in [callId], from the transcript lines of the open conversation. */
internal fun firstUserCallLine(callId: String, lines: List<CallTranscript>): String? =
    dev.hermes.android.voice.orderCallTranscriptLines(lines.filter { it.eventId.startsWith("$callId:") && it.role == "user" && it.text.isNotBlank() && !it.interrupted })
        .firstOrNull()?.text

/** Each call's first user line, built once for a transcript. */
internal fun firstUserCallLines(lines: List<CallTranscript>): Map<String, String> =
    lines.groupBy { it.eventId.substringBefore(':') }
        .mapNotNull { (callId, own) -> firstUserCallLine(callId, own)?.let { callId to it } }.toMap()

/** A call that ended almost at once, or never connected: the kind that repeats when someone retries. */
internal const val SHORT_ATTEMPT_SECONDS = 20L
private const val ATTEMPT_GAP_SECONDS = 15 * 60L

internal fun isShortAttempt(call: CallHistoryEntry): Boolean =
    call.emailNoticeId == null && !call.hasTranscript && when (call.state) {
        "missed", "declined", "failed" -> true
        "completed" -> (call.durationSeconds ?: 0L) < SHORT_ATTEMPT_SECONDS
        else -> false
    }

private fun sameAttempt(a: CallHistoryEntry, b: CallHistoryEntry) =
    isShortAttempt(a) && isShortAttempt(b) && a.conversationId == b.conversationId && a.direction == b.direction &&
        a.state == b.state && a.reason == b.reason && kotlin.math.abs(a.startedAt - b.startedAt) <= ATTEMPT_GAP_SECONDS

internal sealed interface CallHistoryItem {
    val key: String
    data class Single(val call: CallHistoryEntry) : CallHistoryItem { override val key get() = call.id }
    /** Newest first, like the list it came from. */
    data class Attempts(val calls: List<CallHistoryEntry>) : CallHistoryItem { override val key get() = "attempts:" + calls.first().id }
}

/** Repeated short attempts to the same conversation become one row ("3 attempts"); everything else keeps its own row. */
internal fun groupCallAttempts(calls: List<CallHistoryEntry>): List<CallHistoryItem> {
    val items = mutableListOf<CallHistoryItem>()
    var run = mutableListOf<CallHistoryEntry>()
    fun flush() {
        when (run.size) { 0 -> Unit; 1 -> items += CallHistoryItem.Single(run[0]); else -> items += CallHistoryItem.Attempts(run.toList()) }
        run = mutableListOf()
    }
    for (call in calls) {
        val last = run.lastOrNull()
        if (last == null || !sameAttempt(last, call)) flush()
        run += call
    }
    flush()
    return items
}

/** A call that did not happen is one to make again. */
internal fun offersCallBack(state: String) = state == "missed" || state == "failed"

/**
 * The missed and failed calls whose conversation [belongs] to the open chat ([spoken] are the call ids that left a line), oldest first:
 * each gets a row of its own there. Tries that Call history folds into one are one here too.
 */
internal fun wordlessCalls(calls: List<CallHistoryEntry>, belongs: (String) -> Boolean, spoken: Collection<String>, older: OlderTranscript? = null): List<CallHistoryEntry> =
    groupCallAttempts(calls).mapNotNull { item ->
        val tries = when (item) { is CallHistoryItem.Single -> listOf(item.call); is CallHistoryItem.Attempts -> item.calls }
        tries.first().takeIf { belongs(it.conversationId) && offersCallBack(it.state) &&
            tries.none { one -> one.id in spoken || older?.hasCallRow(one.id) == true } }
    }.distinctBy { it.id }.sortedBy { it.startedAt }

/** Whether a [saved] page read a moment ago holds this chat's calls, so it is not read again. It never holds a private chat's, and a call without words is not missed among [spoken]. */
internal fun savedPageServes(saved: JSONObject, privateChat: Boolean, spoken: Collection<String>) =
    !privateChat && saved.rows("calls").map { it.string("id") }.containsAll(spoken)

/** [rows] with a row for each of [calls] where it happened. These rows exist only in what the chat draws, never in its messages. */
internal fun withWordlessCalls(rows: List<IndexedValue<Message>>, calls: Collection<CallHistoryEntry>): List<IndexedValue<Message>> {
    if (calls.isEmpty()) return rows
    val out = ArrayList(rows)
    for (call in calls) {
        val at = call.startedAt * 1000
        val later = out.indexOfFirst { it.value.recordedAt > at }
        out.add(if (later < 0) out.size else later, IndexedValue(-1, Message("call:${call.id}", "assistant", "", recordedAt = at)))
    }
    return out
}

internal data class CallChatTarget(val account: Scope, val conversationId: String, val callId: String)

/** The last pages this phone loaded, per account and profile, so the sheet opens with them and refreshes behind. */
internal object CallHistoryMemory {
    private var owner: Any? = null
    private var calls = emptyList<CallHistoryEntry>()
    private var next: String? = null
    private var callbacks = emptyList<PendingCallback>()
    private var openTarget: CallChatTarget? = null
    private var readAt = 0L
    @Synchronized fun hasPage(key: Any?) = key != null && key == owner
    /** Whether [key]'s page was read a moment ago, and not before [after] (a call that ended since is not in it). */
    @Synchronized fun readJustNow(key: Any?, after: Long = 0, now: Long = System.currentTimeMillis()) = hasPage(key) && readAt >= maxOf(after, now - 15_000)
    @Synchronized fun calls(key: Any?) = if (key != null && key == owner) calls else emptyList()
    @Synchronized fun next(key: Any?) = if (key != null && key == owner) next else null
    @Synchronized fun callbacks(key: Any?) = if (key != null && key == owner) callbacks else emptyList()
    @Synchronized fun removeCallback(key: Any?, jobId: String) {
        if (key != null && key == owner) callbacks = callbacks.filterNot { it.jobId == jobId }
    }
    @Synchronized fun markCallbackUnconfirmed(key: Any?, jobId: String) {
        if (key != null && key == owner) callbacks = callbacks.map { if (it.jobId == jobId) it.copy(cancelUnconfirmed = true) else it }
    }
    @Synchronized fun remember(key: Any?, calls: List<CallHistoryEntry>, next: String?, callbacks: List<PendingCallback>) {
        if (key == null) return
        owner = key; this.calls = calls; this.next = next; this.callbacks = callbacks; readAt = System.currentTimeMillis()
    }
    /** A receipt card's chat target stays in memory until the matching chat opens it. */
    @Synchronized fun open(account: Scope, conversationId: String, callId: String) {
        if (conversationId.isBlank() || callId.isBlank()) return
        openTarget = CallChatTarget(account.copy(session = ""), conversationId, callId)
    }
    @Synchronized fun pendingFor(account: Any?): CallChatTarget? {
        val scope = account as? Scope ?: return null
        return openTarget?.takeIf { it.account == scope.copy(session = "") }
    }
    @Synchronized fun consume(target: CallChatTarget) { if (openTarget == target) openTarget = null }
    /** Sign-out: the call list leaves memory with the account's other screens. */
    @Synchronized fun clear() { owner = null; calls = emptyList(); next = null; callbacks = emptyList(); openTarget = null }
    @Synchronized fun forget(scope: Scope) {
        if ((owner as? Scope)?.sameAccount(scope) == true) { owner = null; calls = emptyList(); next = null; callbacks = emptyList() }
        if (openTarget?.account?.sameAccount(scope) == true) openTarget = null
    }
}

internal const val CALL_HISTORY_KEY = "call-history"
internal const val CALL_HISTORY_PATH = "/api/plugins/beacon/mobile/calls"

/** The first page needed to paint the list. A detail or transcript added to the response never reaches this cache. */
internal fun callHistoryPage(response: JSONObject): JSONObject {
    require(response.optJSONArray("calls") != null) { "Call history unavailable" }
    val rows = org.json.JSONArray()
    for (item in response.rows("calls").take(50)) {
        if (CallHistoryEntry.from(item) == null) continue
        val row = JSONObject()
        for (name in listOf("id", "direction", "state", "started_at", "duration_s", "provider", "conversation_id", "reason", "email_notice_id", "has_transcript", "tool_receipts")) {
            if (!item.isNull(name)) row.put(name, item.get(name))
        }
        rows.put(row)
    }
    return JSONObject().put("calls", rows).put("next", response.string("next"))
        .put("pending_callbacks", pendingCallbackCache(response))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CallHistorySheet(vm: BeaconViewModel, onOpenCall: (conversationId: String, callId: String) -> Unit, onDismiss: () -> Unit, openRow: JSONObject? = null) {
    val activeClient = vm.client
    val requestScope = activeClient?.scope ?: vm.restoredScope()
    val saved = requestScope?.takeUnless(CallHistoryMemory::hasPage)?.let { vm.screens.exact(it, CALL_HISTORY_KEY)?.value }
    val client = remember(activeClient) { activeClient?.detached() }
    var calls by remember(activeClient, requestScope) { mutableStateOf(CallHistoryMemory.calls(requestScope).ifEmpty { saved?.rows("calls").orEmpty().mapNotNull(CallHistoryEntry::from) }) }
    var next by remember(activeClient, requestScope) { mutableStateOf(CallHistoryMemory.next(requestScope) ?: saved?.string("next")?.ifBlank { null }) }
    var callbacks by remember(activeClient, requestScope) {
        mutableStateOf(if (CallHistoryMemory.hasPage(requestScope)) CallHistoryMemory.callbacks(requestScope) else pendingCallbacks(saved))
    }
    var loading by remember(activeClient, requestScope) { mutableStateOf(false) }
    var error by remember(activeClient, requestScope) { mutableStateOf("") }
    var retryAvailable by remember(activeClient, requestScope) { mutableStateOf(true) }
    var missingPlugin by remember(activeClient, requestScope) { mutableStateOf(false) }
    var feedback by remember(activeClient, requestScope) { mutableStateOf(emptyMap<String, String>()) }
    var picked by remember(activeClient, requestScope) { mutableStateOf(emptyMap<String, String>()) }
    // A Hermes key can mint the token without a phone key; a missing key opens Voice & calls instead of starting.
    val canCall = activeClient != null
    val list = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val chat by vm.chat.collectAsStateWithLifecycle()

    suspend fun load(cursor: String? = null) {
        if (loading || activeClient == null || requestScope == null || client == null) return
        loading = true
        error = ""
        retryAvailable = true
        missingPlugin = false
        try {
            val query = mutableMapOf("profile" to requestScope.profile, "limit" to "50")
            cursor?.let { query["before"] = it }
            val response = client.get(CALL_HISTORY_PATH, query)
            if (vm.client !== activeClient || activeClient.scope != requestScope) return
            if (cursor == null) {
                vm.keepScreen(requestScope, CALL_HISTORY_KEY, callHistoryPage(response))
                callbacks = pendingCallbacks(response)
            }
            val page = response.rows("calls").mapNotNull(CallHistoryEntry::from)
            calls = if (cursor == null) page else calls + page
            next = response.string("next").ifBlank { null }
            CallHistoryMemory.remember(requestScope, calls, next, callbacks)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val ownerSetup = beaconOwnerSetupMessage(failure)
            missingPlugin = ownerSetup == null && isMissingBeaconPluginRoute(failure)
            retryAvailable = ownerSetup == null && !missingPlugin
            error = ownerSetup ?: if (retryAvailable) "Call history unavailable" else ""
        } finally {
            loading = false
        }
    }
    // A tap on Important or Not important opens the rule sheet for that call; the choice is sent from there.
    var emailRule by rememberSaveable(activeClient, requestScope) { mutableStateOf<EmailRuleRequest?>(null) }
    fun chooseEmail(call: CallHistoryEntry, verdict: String) {
        val noticeId = call.emailNoticeId ?: return
        if (feedback[noticeId] != null) return
        picked = picked + (noticeId to verdict)
        emailRule = EmailRuleRequest(noticeId, verdict)
    }
    fun sameScope() = vm.client === activeClient && vm.authenticatedScope()?.copy(session = "") == requestScope
    EmailRuleSheetHost(
        emailRule,
        fetch = { request ->
            val feedbackClient = client?.takeIf { sameScope() } ?: throw IllegalStateException("Reconnect first.")
            feedbackClient.nativeRequest("$PROACTIVE_SETTINGS_PATH/suggestion", "GET", null, mapOf("notice_id" to request.noticeId, "verdict" to request.verdict))
        },
        send = { request, rule ->
            val feedbackClient = client?.takeIf { sameScope() } ?: throw IllegalStateException("Reconnect first.")
            feedbackClient.nativeRequest(EMAIL_FEEDBACK_PATH, "POST", JSONObject().put("notice_id", request.noticeId).put("verdict", request.verdict).apply { if (rule != null) put("rule", rule) })
            check(sameScope()) { "Reconnect first." }
        },
        onChosen = { request ->
            if (sameScope()) { feedback = feedback + (request.noticeId to request.verdict); picked = picked - request.noticeId }
            emailRule = null
        },
        onDismiss = { _ -> emailRule?.let { picked = picked - it.noticeId }; emailRule = null },
    )

    LaunchedEffect(activeClient, requestScope) { load() }
    LaunchedEffect(list, calls.size, next, loading, error) {
        if (next == null || loading || error.isNotBlank()) return@LaunchedEffect
        snapshotFlow { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
            // Rows are grouped, so the end of the list is its own item count, not the number of calls.
            .collectLatest { lastVisible -> if (lastVisible >= list.layoutInfo.totalItemsCount - 1) load(next) }
    }

    val items = remember(calls) { groupCallAttempts(calls) }
    val entryRows = remember(activeClient, requestScope) { mutableMapOf<String, Int>() }
    if (entryRows.isEmpty()) items.forEachIndexed { index, item -> entryRows[item.key] = index }
    val staggered = remember(activeClient, requestScope) { mutableSetOf<String>() }
    val locale = uiLocale()
    val dayStarts = remember(calls, locale) { messageDayStarts(calls.map { it.id to it.startedAt * 1000 }, locale = locale) }
    val lengthFractions = remember(calls) { callHistoryLengthFractions(calls) }
    fun durationFraction(call: CallHistoryEntry): Float? = lengthFractions[call.id]
    fun verdictOf(call: CallHistoryEntry): String? = call.emailNoticeId?.let { feedback[it] ?: picked[it] }
    fun savedOf(call: CallHistoryEntry): Boolean = call.emailNoticeId?.let { feedback[it] != null } == true
    val openTitles = remember(chat.sessionId, chat.callMessages) { chat.sessionId to firstUserCallLines(chat.callMessages) }
    fun titleLine(call: CallHistoryEntry) = openTitles.second[call.id]?.takeIf { callIsInChat(call.conversationId, openTitles.first, openRow) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        DialogEscapeHandler(onDismiss = onDismiss)
        Column(Modifier.fillMaxWidth().fillMaxHeight(.8f).padding(horizontal = 20.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextReveal(uiText("Call history"), textKey = "call-history-title", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss, modifier = Modifier.testTag("call-history-close")) {
                    Icon(Icons.Rounded.Close, uiText("Close call history"))
                }
            }
            // A 2dp bar while the saved calls refresh; the space is always there so the list never jumps.
            Box(Modifier.fillMaxWidth().height(2.dp)) { if (loading && calls.isNotEmpty()) GoldThread(true, Modifier.fillMaxWidth(), testTag = "call-history-refreshing") }
            when {
                missingPlugin -> BeaconLinks { MissingBeaconPluginState(Modifier.weight(1f), compact = true, update = true) }
                error.isNotBlank() && calls.isEmpty() -> Column(Modifier.weight(1f).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                    Text(uiText(error), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (retryAvailable) TextButton(onClick = { coroutineScope.launch { load() } }) { Text(uiText("Retry")) }
                }
                calls.isEmpty() && callbacks.isEmpty() && loading -> SettingsSkeletonRows(4, Modifier.weight(1f))
                calls.isEmpty() && callbacks.isEmpty() -> Column(Modifier.weight(1f).fillMaxWidth().testTag("call-history-empty"), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically)) {
                    BeaconDustMark(56.dp, Modifier.testTag("call-history-empty-mark"))
                    Text(uiText("No calls yet"), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (canCall) Button(onClick = { onDismiss(); vm.callBeacon() }, modifier = Modifier.heightIn(min = 48.dp).testTag("call-history-empty-call")) {
                        Icon(Icons.Rounded.Call, null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(uiText("Call"))
                    }
                }
                else -> LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(bottom = 24.dp)) {
                    if (callbacks.isNotEmpty()) item("call-history-callbacks") {
                        CallingBackRows(
                            callbacks, client,
                            onRemoved = { id -> callbacks = callbacks.filterNot { it.jobId == id }; CallHistoryMemory.removeCallback(requestScope, id) },
                            onUnconfirmed = { id -> callbacks = callbacks.map { if (it.jobId == id) it.copy(cancelUnconfirmed = true) else it }; CallHistoryMemory.markCallbackUnconfirmed(requestScope, id) },
                            onKeepConnected = { vm.setKeepConnectedEnabled(true) },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                        )
                    }
                    if (error.isNotBlank()) item("call-history-error") {
                        ReadErrorRow(error, if (retryAvailable) ({ coroutineScope.launch { load() } }) else null)
                    }
                    itemsIndexed(items, key = { _, item -> item.key }) { _, item ->
                        val stagger = entryRows[item.key]?.takeIf { item.key !in staggered }
                        if (stagger != null) DisposableEffect(item.key) { onDispose { staggered.add(item.key) } }
                        Box(Modifier.fillMaxWidth().then(if (stagger != null) Modifier.beaconStagger(stagger) else Modifier)) {
                            when (item) {
                                is CallHistoryItem.Single -> {
                                    val call = item.call
                                    dayStarts[call.id]?.let { DayDivider(uiText(it)) }
                                    CallHistoryRow(call, titleLine(call), verdictOf(call), durationFraction(call), { chooseEmail(call, it) }, { onOpenCall(call.conversationId, call.id) }, saved = savedOf(call),
                                        canCall = canCall, onCallBack = { onDismiss(); vm.callBeacon() })
                                }
                                is CallHistoryItem.Attempts -> {
                                    dayStarts[item.calls.first().id]?.let { DayDivider(uiText(it)) }
                                    CallAttemptsRows(item, ::titleLine, ::durationFraction, ::verdictOf, ::savedOf, ::chooseEmail, { call -> onOpenCall(call.conversationId, call.id) },
                                        canCall = canCall) { onDismiss(); vm.callBeacon() }
                                }
                            }
                        }
                    }
                    if (next != null && !loading) item("call-history-more") {
                        TextButton(onClick = { coroutineScope.launch { load(next) } }, modifier = Modifier.fillMaxWidth()) { Text(uiText("Load more")) }
                    }
                }
            }
        }
    }
}

@Composable
private fun callDetails(call: CallHistoryEntry): String {
    val locale = uiLocale()
    val clock = nativeClockPattern(locale, android.text.format.DateFormat.is24HourFormat(LocalContext.current))
    return buildList {
        add(SimpleDateFormat(clock, locale).format(Date(call.startedAt * 1000)))
        call.durationSeconds?.let { add(formatCallDuration(it)) }
    }.joinDots()
}

/** The glyph tile for the kind of call, the title, the facts and the length bar; a missed call uses the error tone. */
@Composable
private fun CallRowContent(call: CallHistoryEntry, title: String?, details: String, durationFraction: Float? = null, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    val missed = call.state == "missed"
    val incoming = call.direction == "incoming"
    val icon = when (callHistoryGlyphOf(call)) {
        CallHistoryGlyph.CheckIn -> Icons.Rounded.EventRepeat
        CallHistoryGlyph.WatchAlert -> Icons.Rounded.MarkEmailUnread
        CallHistoryGlyph.CallBack -> Icons.AutoMirrored.Rounded.PhoneCallback
        CallHistoryGlyph.Missed -> Icons.AutoMirrored.Rounded.PhoneMissed
        CallHistoryGlyph.Incoming -> Icons.AutoMirrored.Rounded.CallReceived
        CallHistoryGlyph.Outgoing -> Icons.AutoMirrored.Rounded.CallMade
    }
    val shown = title ?: callDirectionText(callDirectionOf(call.state, incoming))
    Row(modifier.fillMaxWidth().heightIn(min = 64.dp).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsIconTile(icon, modifier = Modifier.testTag("call-history-glyph:${call.id}:${callHistoryGlyphOf(call).name.lowercase()}"), destructive = missed)
        Column(Modifier.weight(1f)) {
            Text(shown, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge,
                color = if (missed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
            Text(details, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (durationFraction != null) BeaconThread(durationFraction.coerceIn(0f, 1f), Modifier.fillMaxWidth().padding(top = 6.dp),
                kind = BeaconMeterKind.Progress, testTag = "call-history-length:${call.id}")
        }
        trailing()
    }
}

@Composable private fun CallFeedbackChip(label: String, icon: ImageVector, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val accent = MaterialTheme.colorScheme.primary
    val tint = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier.clip(RoundedCornerShape(50)).background(if (selected) accent.copy(alpha = .14f) else Color.Transparent)
        .border(1.dp, if (selected) accent.copy(alpha = .35f) else MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(50))
        .clickable(enabled = !selected, role = Role.Button, onClick = onClick).semantics { this.selected = selected }.padding(horizontal = 12.dp, vertical = 7.dp).heightIn(min = 32.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(icon, null, Modifier.size(16.dp), tint = tint)
        Text(label, style = MaterialTheme.typography.labelMedium, color = tint)
    }
}

@Composable private fun FeedbackChoice(visible: Boolean, selected: Boolean, label: String, icon: ImageVector, tag: String, motion: Boolean, onClick: () -> Unit) {
    val chip: @Composable () -> Unit = { CallFeedbackChip(label, icon, selected, onClick, Modifier.testTag(tag)) }
    if (!motion) { if (visible) chip() } else AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(BeaconMotion.Standard)) + expandHorizontally(tween(BeaconMotion.Standard)),
        exit = fadeOut(tween(BeaconMotion.Standard)) + shrinkHorizontally(tween(BeaconMotion.Standard)),
    ) { chip() }
}

@Composable private fun CallFeedbackRow(callId: String, verdict: String?, saved: Boolean, onFeedback: (String) -> Unit) {
    val motion = rememberNativeMotionEnabled()
    Row(Modifier.fillMaxWidth().padding(start = 52.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        FeedbackChoice(verdict == null || verdict == "important", verdict == "important", uiText("Important"), Icons.Rounded.Star,
            if (saved && verdict == "important") "call-history-feedback-sent:$callId" else "call-history-feedback-important:$callId", motion) { onFeedback("important") }
        FeedbackChoice(verdict == null || verdict == "not_important", verdict == "not_important", uiText("Not important"), Icons.Rounded.DoNotDisturbOn,
            if (saved && verdict == "not_important") "call-history-feedback-sent:$callId" else "call-history-feedback-not-important:$callId", motion) { onFeedback("not_important") }
    }
}

@Composable
internal fun CallHistoryRow(call: CallHistoryEntry, firstUserLine: String?, verdict: String?, durationFraction: Float?, onFeedback: (String) -> Unit, onOpen: () -> Unit, saved: Boolean = false, canCall: Boolean = false, onCallBack: () -> Unit = {}) {
    val strings = uiTextLookup()
    val title = callRowTitle(call.reason, firstUserLine, strings)
    Column(Modifier.fillMaxWidth()) {
        CallRowContent(call, title, callDetails(call), durationFraction, Modifier.clickable(role = Role.Button, onClick = onOpen).testTag("call-history-row:${call.id}")) {
            // The label is a promise: it places a call, and it is there only when a call can be placed (review Should 6).
            if (offersCallBack(call.state) && canCall) TextButton(onClick = onCallBack, modifier = Modifier.testTag("call-history-call-back:${call.id}")) {
                Icon(Icons.Rounded.Call, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(uiText("Call back"))
            }
        }
        if (call.state != "active" && call.receipts.isNotEmpty()) {
            CallReceiptChips(call.receipts, Modifier.fillMaxWidth().padding(start = 52.dp, bottom = 10.dp).testTag("call-history-receipts:${call.id}"), onOpen = onOpen)
        }
        if (call.emailNoticeId != null) CallFeedbackRow(call.id, verdict, saved, onFeedback)
    }
}

/** Repeated short attempts: one row ("3 attempts") that opens into the individual attempts. */
@Composable
private fun CallAttemptsRows(
    item: CallHistoryItem.Attempts,
    titleLine: (CallHistoryEntry) -> String?,
    durationFraction: (CallHistoryEntry) -> Float?,
    verdictOf: (CallHistoryEntry) -> String?,
    savedOf: (CallHistoryEntry) -> Boolean,
    onFeedback: (CallHistoryEntry, String) -> Unit,
    onOpen: (CallHistoryEntry) -> Unit,
    canCall: Boolean,
    onCallBack: () -> Unit,
) {
    var expanded by rememberSaveable(item.key) { mutableStateOf(false) }
    val newest = item.calls.first()
    val strings = uiTextLookup()
    val title = callRowTitle(newest.reason, titleLine(newest), strings)
    val count = uiText("{0} attempts").replace("{0}", "${item.calls.size}")
    val state = uiText(if (expanded) "Expanded" else "Collapsed")
    Column(Modifier.fillMaxWidth()) {
        CallRowContent(
            newest, title, joinDots(callDetails(newest).substringBefore(" · "), count), durationFraction(newest),
            Modifier.clickable(role = Role.Button) { expanded = !expanded }.semantics { stateDescription = state }.testTag("call-history-group:${newest.id}"),
        ) {
            Icon(Icons.Rounded.ExpandMore, null, Modifier.rotate(if (expanded) 180f else 0f), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (!expanded && newest.state != "active" && newest.receipts.isNotEmpty()) {
            CallReceiptChips(newest.receipts, Modifier.fillMaxWidth().padding(start = 52.dp, bottom = 10.dp).testTag("call-history-receipts:${newest.id}"), onOpen = { onOpen(newest) })
        }
        if (expanded) item.calls.forEach { call ->
            Column(Modifier.fillMaxWidth().padding(start = 52.dp)) {
                CallRowContent(call, null, callDetails(call), durationFraction(call), Modifier.clickable(role = Role.Button) { onOpen(call) }.testTag("call-history-row:${call.id}")) {
                    if (offersCallBack(call.state) && canCall) TextButton(onClick = onCallBack, modifier = Modifier.testTag("call-history-call-back:${call.id}")) { Text(uiText("Call back")) }
                }
                if (call.state != "active" && call.receipts.isNotEmpty()) {
                    CallReceiptChips(call.receipts, Modifier.fillMaxWidth().padding(bottom = 10.dp).testTag("call-history-receipts:${call.id}"), onOpen = { onOpen(call) })
                }
                if (call.emailNoticeId != null) CallFeedbackRow(call.id, verdictOf(call), savedOf(call)) { onFeedback(call, it) }
            }
        }
    }
}

internal fun formatCallDuration(seconds: Long): String {
    val hours = seconds / 3600
    return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, seconds / 60 % 60, seconds % 60)
    else String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60)
}

/** The calendar day a call started on, as one number, so a length bar compares a call only with its own day (review Must 2). */
internal fun callDayNumber(startedAtSeconds: Long, zone: java.util.TimeZone = java.util.TimeZone.getDefault()): Int =
    java.util.Calendar.getInstance(zone).apply { timeInMillis = startedAtSeconds * 1000 }
        .let { it.get(java.util.Calendar.YEAR) * 1000 + it.get(java.util.Calendar.DAY_OF_YEAR) }

/**
 * How full each call's length bar is, by call id: the call's length over the longest call of the same calendar day. The dividers
 * above the rows only name the first call of a day, so they cannot decide this scale (review Must 2).
 */
internal fun callHistoryLengthFractions(calls: List<CallHistoryEntry>): Map<String, Float> {
    val longestByDay = calls.groupBy { callDayNumber(it.startedAt) }
        .mapValues { (_, day) -> (day.maxOfOrNull { it.durationSeconds ?: 0L } ?: 0L).coerceAtLeast(1L) }
    return calls.mapNotNull { call ->
        call.durationSeconds?.takeIf { it > 0 }?.let { call.id to it / (longestByDay[callDayNumber(call.startedAt)] ?: 1L).toFloat() }
    }.toMap()
}
