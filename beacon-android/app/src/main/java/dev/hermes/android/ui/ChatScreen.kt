@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import dev.hermes.android.voice.failedCallConversation
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.data.nativeSessionFlag
import dev.hermes.android.data.nativeSessionFlagOrNull
import dev.hermes.android.data.chatCommandHiddenNotice
import dev.hermes.android.data.isArchivedHistoryRow
import dev.hermes.android.data.isLiveTurnHistoryRow
import dev.hermes.android.data.SearchQuery
import dev.hermes.android.data.SearchText
import dev.hermes.android.data.preferAllWords
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.appErrorText
import dev.hermes.android.data.historyRowId
import dev.hermes.android.data.roomForPictures
import dev.hermes.android.data.MODEL_SIGN_IN_ERROR


import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.content.MediaType
import androidx.compose.foundation.content.ReceiveContentListener
import androidx.compose.foundation.content.contentReceiver
import androidx.compose.foundation.content.consume
import androidx.compose.foundation.content.hasMediaType
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusTarget
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.*
import dev.hermes.android.agentphone.ObscuredTouch
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.NativeMediaBytes
import dev.hermes.android.data.BeaconOffLines
import dev.hermes.android.data.localizedTurnLine
import dev.hermes.android.data.openInBeaconTab
import dev.hermes.android.data.turnLineFix
import dev.hermes.android.data.catchUpContext
import dev.hermes.android.data.catchUpEnabled
import dev.hermes.android.data.PHONE_STORAGE_FULL_ERROR
import dev.hermes.android.data.ServerClock
import dev.hermes.android.tasks.ScheduleWhenWords
import dev.hermes.android.voice.transcriptLabel
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallTranscript
import dev.hermes.android.voice.AGENT_PHONE_TOOL
import dev.hermes.android.voice.wakesCallPrewarm
import dev.hermes.android.agentphone.AgentPhoneLogActivity
import dev.hermes.android.agentphone.PAYMENT_NO_SECURE_LOCK
import dev.hermes.android.agentphone.PaymentConfirmStore
import dev.hermes.android.agentphone.PaymentUnlock
import dev.hermes.android.agentphone.PaymentYesGate
import dev.hermes.android.agentphone.chatApprovalYesGate
import dev.hermes.android.assist.DictationEngine
import dev.hermes.android.assist.DictationEvent
import dev.hermes.android.ui.sphere.resolveSphereState
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.util.Locale

private suspend fun optionalBackgroundRead(read: suspend () -> JSONObject): JSONObject? = try {
    withTimeoutOrNull(8_000L) { read() }
} catch (error: Exception) {
    if (error is CancellationException) throw error
    null
}

/** One scoped read's answer: its rows, or Hermes refusing this runtime (4001) rather than failing to answer. */
private class BackgroundActivityAnswer(val rows: JSONObject? = null, val refused: Boolean = false)

private suspend fun readBackgroundActivityAnswer(read: suspend () -> JSONObject): BackgroundActivityAnswer = try {
    BackgroundActivityAnswer(rows = withTimeoutOrNull(8_000L) { read() })
} catch (error: Exception) {
    if (error is CancellationException) throw error
    // 4001 says this transport no longer holds the runtime (Hermes reaped or evicted it): the stored chat needs resolving again.
    BackgroundActivityAnswer(refused = error is ApiFailure && error.status == 4001)
}

/** The two reads a chat's sheet needs, both under the one runtime that owns it; null means Hermes refused that runtime. */
internal data class BackgroundReads(val agents: Boolean, val processes: Boolean)
internal fun BackgroundReads.or(other: BackgroundReads) = BackgroundReads(agents || other.agents, processes || other.processes)

internal fun backgroundTimedReads(activity: BackgroundActivitySummary?, replying: Boolean, processesVisible: Boolean) =
    BackgroundReads(activity?.agents?.let { it > 0 && !replying } == true,
        activity?.processes?.let { it > 0 && processesVisible } == true)

private suspend fun readChatBackgroundActivity(source: BeaconClient, profile: String, runtime: String, reads: BackgroundReads, previous: BackgroundActivitySummary?): BackgroundActivitySummary? = coroutineScope {
    val session = json("session_id" to runtime, "profile" to profile)
    val roster = async { if (reads.agents) readBackgroundActivityAnswer { source.nativeRead("subagent.list", session.copy()) } else BackgroundActivityAnswer(rows = JSONObject().put("subagents", JSONArray())) }
    val processes = async { if (reads.processes) readBackgroundActivityAnswer { source.nativeRead("process.list", session.copy()) } else BackgroundActivityAnswer(rows = JSONObject().put("processes", JSONArray())) }
    val agents = roster.await()
    val jobs = processes.await()
    if (agents.refused || jobs.refused) null else {
        val current = conversationBackgroundActivity(agents.rows, jobs.rows)
        if (previous == null) current else current.copy(
            agents = if (reads.agents) current.agents else previous.agents,
            processes = if (reads.processes) current.processes else previous.processes,
            available = current.available && (reads.agents && reads.processes || previous.available),
            items = current.items + previous.items.filter { if (it.id.startsWith("process:")) !reads.processes else !reads.agents },
        )
    }
}

/**
 * Confirmed rows and runtimes for one account and profile, shared by replacement connections. A retained
 * legacy runtime skips the inventory until Hermes refuses it.
 */
internal class BackgroundActivityMemory(private val limit: Int = 24) {
    private data class Confirmed(val summary: BackgroundActivitySummary, val at: Long)
    private var stopRevision = 0L
    private val summaries = object : LinkedHashMap<String, Confirmed>(8, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Confirmed>) = size > limit
    }
    private fun key(profile: String, storedSessionId: String) = "$profile\u0000$storedSessionId"
    @Synchronized fun summary(profile: String, storedSessionId: String): BackgroundActivitySummary? =
        if (storedSessionId.isBlank()) null else summaries[key(profile, storedSessionId)]?.summary
    @Synchronized fun snapshot(scope: Scope): BackgroundActivitySnapshot? =
        summaries[key(scope.profile, scope.session)]?.let { BackgroundActivitySnapshot(scope.key, it.at, it.summary) }
    @Synchronized fun runtime(profile: String, storedSessionId: String): String? =
        summary(profile, storedSessionId)?.runtimeSessionId?.takeIf(String::isNotBlank)
    @Synchronized fun remember(profile: String, storedSessionId: String, summary: BackgroundActivitySummary, at: Long = System.currentTimeMillis()) {
        if (storedSessionId.isNotBlank() && summary.available) summaries[key(profile, storedSessionId)] = Confirmed(summary, at)
    }
    @Synchronized fun readRevision() = stopRevision
    @Synchronized fun recordEvent(profile: String, storedSessionId: String, activity: BackgroundActivitySummary, event: JSONObject): BackgroundActivitySummary {
        val latest = summary(profile, storedSessionId) ?: activity
        val updated = if (event.string("event").startsWith("subagent.")) backgroundHelperEvent(latest, event) else backgroundProcessEvent(latest, event)
        if (updated != latest) { stopRevision++; remember(profile, storedSessionId, updated) }
        return updated
    }
    @Synchronized fun applyRead(revision: Long, update: () -> Unit) {
        if (revision == stopRevision) update()
    }
    @Synchronized fun recordStop(
        profile: String, storedSessionId: String, activity: BackgroundActivitySummary,
        item: BackgroundActivityItem, method: String, receipt: JSONObject,
    ): BackgroundActivitySummary {
        val latest = summary(profile, storedSessionId)?.let { reconcileBackgroundActivity(activity, it) } ?: activity
        val settled = backgroundActivityAfterStop(latest, item, method, receipt)
        stopRevision++
        remember(profile, storedSessionId, settled)
        return settled
    }
}

private val backgroundActivityMemories = object : LinkedHashMap<Scope, BackgroundActivityMemory>(8, .75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Scope, BackgroundActivityMemory>) = size > 8
}

private fun backgroundActivityMemory(scope: Scope): BackgroundActivityMemory =
    synchronized(backgroundActivityMemories) { backgroundActivityMemories.getOrPut(scope.copy(session = "")) { BackgroundActivityMemory() } }

internal fun forgetBackgroundActivity(account: Scope) {
    synchronized(backgroundActivityMemories) { backgroundActivityMemories.keys.removeAll { it.sameAccount(account) } }
}

internal fun cachedBackgroundActivity(source: BeaconClient?, profile: String, storedSessionId: String): BackgroundActivitySummary? =
    source?.scope?.takeIf { it.profile == profile }?.session(storedSessionId)?.let { cachedBackgroundActivity(it)?.visible() }

internal fun cachedBackgroundActivity(scope: Scope): BackgroundActivitySnapshot? = backgroundActivityMemory(scope).snapshot(scope)

internal suspend fun fetchBackgroundActivity(source: BeaconClient, profile: String, storedSessionId: String, cacheAnswer: Boolean = true, reads: BackgroundReads = BackgroundReads(true, true), previous: BackgroundActivitySummary? = null): BackgroundActivitySummary = try {
    // Two scoped reads normally; the refused-runtime fallback adds one inventory read and its retry inside this budget.
    withTimeoutOrNull(26_000L) {
        if (source.scope.profile != profile || storedSessionId.isBlank()) return@withTimeoutOrNull BackgroundActivitySummary(available = false)
        val scope = source.scope
        val memory = backgroundActivityMemory(scope)
        val revision = memory.readRevision()
        val remembered = memory.runtime(profile, storedSessionId)
        val canonical = source.nativeSessionAuthority()
        // Inventory resolves the viewed chat without resuming a turn or moving the shared client's binding.
        val runtimeSessionId = source.nativeWireId(storedSessionId).takeIf { canonical } ?: remembered ?: backgroundActivityRuntime(
            optionalBackgroundRead { source.nativeRead("session.active_list", JSONObject()) }, storedSessionId,
        ) ?: return@withTimeoutOrNull BackgroundActivitySummary(available = false)
        if (source.scope != scope) return@withTimeoutOrNull BackgroundActivitySummary(available = false)
        val first = readChatBackgroundActivity(source, profile, runtimeSessionId, reads, previous)
        if (first != null) {
            val current = first.copy(runtimeSessionId = runtimeSessionId)
            if (cacheAnswer && source.scope == scope) memory.applyRead(revision) { memory.remember(profile, storedSessionId, current) }
            return@withTimeoutOrNull current.takeIf { source.scope == scope } ?: BackgroundActivitySummary(available = false)
        }
        // Only a remembered runtime can be stale: one just resolved from Hermes' own inventory is the current one.
        if (canonical || remembered == null) return@withTimeoutOrNull BackgroundActivitySummary(available = false)
        // The remembered runtime was refused. One inventory read says whether it moved; the same id means this transport still cannot answer.
        val resolved = backgroundActivityRuntime(
            optionalBackgroundRead { source.nativeRead("session.active_list", JSONObject()) }, storedSessionId,
        )
        if (resolved == null || resolved == remembered || source.scope != scope) return@withTimeoutOrNull BackgroundActivitySummary(available = false)
        val retry = readChatBackgroundActivity(source, profile, resolved, reads, previous)
        val current = retry?.copy(runtimeSessionId = resolved)?.takeIf { source.scope == scope }
            ?: return@withTimeoutOrNull BackgroundActivitySummary(available = false)
        if (cacheAnswer) memory.applyRead(revision) { memory.remember(profile, storedSessionId, current) }
        current
    } ?: BackgroundActivitySummary(available = false)
} catch (error: Exception) {
    if (error is CancellationException) throw error
    BackgroundActivitySummary(available = false)
}

/**
 * The one place a chat asks for background reads. A request made while a read runs is answered by that read (and
 * coalesced), so opening the sheet never stacks a second read under a slow one; a request while idle wakes the poll.
 */
internal class BackgroundActivityRefresher {
    val requests = Channel<Unit>(Channel.CONFLATED)
    private var reading = false
    private var pending: BackgroundReads? = null
    @Synchronized fun beginRead(): BackgroundReads? { reading = true; requests.tryReceive(); return pending.also { pending = null } }
    @Synchronized fun endRead() { reading = false }
    @Synchronized fun hasPendingRead() = pending?.let { it.agents || it.processes } == true
    @Synchronized fun request(afterRead: Boolean = false, reads: BackgroundReads = BackgroundReads(true, true)) {
        if (!reading || afterRead) {
            pending = pending?.let { it.or(reads) } ?: reads
            requests.trySend(Unit)
        }
    }
    @Synchronized fun takeReads(): BackgroundReads = (pending ?: BackgroundReads(false, false)).also { pending = null }
    @Synchronized fun drain() { requests.tryReceive(); pending = null }
    suspend fun await(cadenceMs: Long): Boolean = withTimeoutOrNull(cadenceMs) { requests.receive(); true } ?: false
    suspend fun await() { requests.receive() }
}

/** What one Stop produced: the refreshed sheet when Hermes accepted it, or the words to show when it did not. */
internal data class BackgroundStopOutcome(val failure: String = "", val activity: BackgroundActivitySummary? = null)

/**
 * Stops one row through the RPC that owns it: `process.kill` for a process this chat owns, or the child's
 * `subagent.interrupt`. The id is the one `process.list` / `subagent.list` gave this chat, never a PID.
 */
internal suspend fun stopBackgroundActivity(
    source: BeaconClient, profile: String, storedSessionId: String, item: BackgroundActivityItem,
    activity: BackgroundActivitySummary = BackgroundActivitySummary(),
): BackgroundStopOutcome {
    if (source.scope.profile != profile || storedSessionId.isBlank()) return BackgroundStopOutcome(backgroundStopFailureMessage(item))
    val scope = source.scope
    return try {
        withTimeoutOrNull(30_000L) {
            // The sheet's runtime is the one it was listed under; the memory covers a caller that lost the sheet, never a fresh listing.
            val runtime = activity.runtimeSessionId.takeIf(String::isNotBlank)
                ?: cachedBackgroundActivity(source, profile, storedSessionId)?.runtimeSessionId?.takeIf(String::isNotBlank)
                ?: (if (source.nativeSessionAuthority()) source.nativeWireId(storedSessionId) else
                    backgroundActivityRuntime(optionalBackgroundRead { source.nativeRpc("session.active_list", JSONObject()) }, storedSessionId))
                ?: return@withTimeoutOrNull BackgroundStopOutcome(backgroundStopFailureMessage(item))
            val request = backgroundStopRequest(item, runtime, profile)
                ?: return@withTimeoutOrNull BackgroundStopOutcome("")
            val result = try {
                source.nativeRpc(request.method, request.params)
            } catch (error: ApiFailure) {
                // 4044 (legacy) or 4001/process_not_found (canonical) is Hermes saying this id is no longer one of the chat's live
                // processes: it finished between polls. A plain 4001 is a stale runtime, not a completed stop.
                if (error.status == 4044 || error.status == 4001 && request.method == PROCESS_KILL_METHOD && error.message.contains("process_not_found")) null else throw error
            }
            if (result != null && !backgroundStopAccepted(request.method, result) && !backgroundStopAlreadyGone(request.method, result))
                return@withTimeoutOrNull BackgroundStopOutcome(backgroundStopFailureMessage(item))
            // Hermes' receipt is the row's answer. The next background poll settles any final words; it is not on this path.
            val after = if (source.scope == scope) backgroundActivityMemory(scope).recordStop(
                profile, storedSessionId, activity, item, request.method, result ?: JSONObject(),
            ) else null
            BackgroundStopOutcome(activity = after)
        } ?: BackgroundStopOutcome(backgroundStopFailureMessage(item))
    } catch (error: Exception) {
        if (error is CancellationException) throw error
        BackgroundStopOutcome(backgroundStopFailureMessage(item))
    }
}

internal suspend fun pollBackgroundActivity(
    profile: String,
    storedSessionId: String,
    client: () -> BeaconClient?,
    isCurrent: () -> Boolean,
    update: (BackgroundActivitySummary) -> Unit,
    pause: suspend (retrySoon: Boolean) -> Unit,
    refresher: BackgroundActivityRefresher? = null,
    expectedScope: Scope? = null,
    restored: () -> BackgroundActivitySnapshot? = { null },
    now: () -> Long = System::currentTimeMillis,
    confirmed: (BackgroundActivitySnapshot) -> Unit = {},
    reads: (BackgroundReads?) -> BackgroundReads = { BackgroundReads(true, true) },
    reconnecting: () -> Boolean = { false },
) {
    var owner = expectedScope?.copy(session = "")
    while (isCurrent()) {
        val source = client()
        if (owner == null) owner = source?.scope
        if (source != null && source.scope != owner) return
        val scope = owner?.session(storedSessionId)
        val memory = scope?.let(::backgroundActivityMemory)
        val revision = memory?.readRevision() ?: 0L
        val requestedReads = refresher?.beginRead()
        val answer = try {
            source?.let { source ->
                val policy = reads(requestedReads)
                fetchBackgroundActivity(source, profile, storedSessionId, cacheAnswer = false,
                    reads = requestedReads?.let { requested -> policy.or(requested) } ?: policy,
                    previous = memory?.summary(profile, storedSessionId) ?: restored()?.takeIf { saved -> saved.scopeKey == scope?.key }?.activity)
            } ?: BackgroundActivitySummary(available = false)
        } finally {
            refresher?.endRead()
        }
        if (!isCurrent()) return
        if (client() !== source || source != null && source.scope != owner) {
            pause(true)
            continue
        }
        val waiting = !answer.available && (if (source == null) reconnecting() else refresher?.hasPendingRead() == true)
        val current = if (waiting) answer.copy(checking = true) else answer
        val at = now()
        var retrySoon = false
        if (scope == null || memory == null) {
            update(current)
        } else memory.applyRead(revision) {
            val previous = memory.snapshot(scope) ?: restored()?.takeIf { it.scopeKey == scope.key }
            if (!current.available && !current.checking && previous?.fresh(at) == true) {
                retrySoon = source != null
                update(previous.activity)
            } else {
                val settled = if (!current.available && previous != null) previous.activity.copy(available = false, checking = current.checking)
                    else reconcileBackgroundActivity(previous?.activity ?: BackgroundActivitySummary(), current)
                if (current.available) {
                    memory.remember(profile, storedSessionId, settled, at)
                    val changed = previous?.activity != settled
                    if (settled.active || changed && (settled.items.isNotEmpty() || previous?.activity?.active == true))
                        confirmed(BackgroundActivitySnapshot(scope.key, at, settled))
                }
                update(if (current.available) current else settled)
            }
        }
        pause(retrySoon)
    }
}

private val toolNamePattern = Regex("[A-Za-z0-9_.:-]{1,80}")

internal data class FoldedToolResult(val messageId: String, val content: String, val isError: Boolean, val historyRow: JSONObject? = null)
internal data class ToolResultFolding(val byCallId: Map<String, FoldedToolResult>, val foldedMessageIds: Set<String>)

internal fun foldToolResults(messages: List<JSONObject>, displayedMessages: List<Message>): ToolResultFolding {
    val callIds = displayedMessages.asSequence()
        .filter { it.role == "assistant" }
        .flatMap { it.tools.asSequence() }
        .map(::toolCallResultId)
        .filter(String::isNotBlank)
        .toSet()
    if (callIds.isEmpty()) return ToolResultFolding(emptyMap(), emptySet())
    val results = messages.withIndex().filter { (_, row) -> row.string("role") in toolResultRoles && row.string("tool_call_id") in callIds }
    if (results.isEmpty()) return ToolResultFolding(emptyMap(), emptySet())
    val messagesById = displayedMessages.associateBy { it.id }
    // A call id shared by several result rows is ambiguous; folding one would hide the others.
    val unique = results.groupingBy { it.value.string("tool_call_id") }.eachCount().filterValues { it == 1 }.keys
    val matched = results.mapNotNull { (index, row) ->
        val callId = row.string("tool_call_id")
        if (callId !in unique) return@mapNotNull null
        val messageId = messageRowId(row, index)
        // The folded card shows text only, so a result with images stays a visible row.
        val message = messagesById[messageId]?.takeIf { it.attachments.isEmpty() } ?: return@mapNotNull null
        callId to FoldedToolResult(message.id, message.text, row.optBoolean("is_error"), row)
    }
    return ToolResultFolding(matched.toMap(), matched.mapTo(LinkedHashSet<String>()) { it.second.messageId })
}

/** A scheduled result Hermes filed in a thread: `[Cron delivery: <job>]`, then the result. It reads as a post, not as the owner's own message. */
internal data class ChannelPost(val job: String, val body: String)

internal fun channelPost(displayKind: String, role: String, text: String): ChannelPost? =
    if (displayKind == "cron_delivery" && role == "user") splitSchedulePost(text) ?: ChannelPost("", text.trim()) else null

/** The owner's own message: a user row, except the posts Hermes files as user rows and the words of another person in a shared chat. */
internal fun isOwnMessage(message: Message): Boolean = message.role == "user" && message.completion == null && message.displayKind != "cron_delivery" && message.sender.isBlank()

/**
 * How a message sits among its neighbours: [startsRun] opens a run of one sender (a bigger gap above it), [joinedTop] means an
 * earlier bubble of the run is right above it, and [tail] marks the run's last bubble. [sender] names another person in a shared chat.
 */
internal data class BubbleGroup(val startsRun: Boolean, val joinedTop: Boolean, val tail: Boolean, val sender: String = "")

/**
 * Runs of consecutive messages from one sender, in display order. A new day, a call transcript ([standaloneIds]) or the other
 * sender ends a run. Messages without a bubble (tool-only rounds) stay in their run but take no corner or tail.
 */
internal fun bubbleGroups(
    messages: List<Message>,
    dayStartIds: Set<String>,
    standaloneIds: Set<String> = emptySet(),
    hasBubble: (Message) -> Boolean = { it.text.isNotBlank() || it.attachments.isNotEmpty() },
): Map<String, BubbleGroup> {
    val runs = ArrayList<List<Message>>()
    var run = ArrayList<Message>()
    for (message in messages) {
        val previous = run.lastOrNull()
        if (previous != null && (message.id in dayStartIds || message.id in standaloneIds || previous.id in standaloneIds || isOwnMessage(previous) != isOwnMessage(message) || previous.sender != message.sender)) {
            runs += run
            run = ArrayList()
        }
        run += message
    }
    if (run.isNotEmpty()) runs += run
    val groups = LinkedHashMap<String, BubbleGroup>()
    for (members in runs) {
        val lastBubble = members.indexOfLast(hasBubble)
        var bubbleAbove = false
        members.forEachIndexed { index, message ->
            val bubble = hasBubble(message)
            groups[message.id] = BubbleGroup(startsRun = index == 0, joinedTop = bubble && bubbleAbove, tail = bubble && index == lastBubble, sender = message.sender)
            if (bubble) bubbleAbove = true
        }
    }
    return groups
}

private val listItemStart = Regex("^\\s*(?:[-+]|\\d+[.)])\\s")
/**
 * Text with nothing for Markdown to do: a short bubble can then shrink to its words, as in Telegram. Anything with marks,
 * links, lists, paragraphs or media keeps the full Markdown renderer.
 */
internal fun isPlainChatText(text: String): Boolean {
    if (text.length > 240) return false
    MediaCache.plainChat.get(text)?.let { return it }
    val plain = '\n' !in text && !namesSessions(text) && text.none { it in "*_`[]#>|$\\<!~=&" } && !text.contains("://") && !text.contains("MEDIA:", ignoreCase = true) &&
        !listItemStart.containsMatchIn(text)
    MediaCache.plainChat.put(text, plain)
    return plain
}

/** The text a saved message's bubble renders, as [MessageRow] derives it. */
internal fun bubbleDisplayText(role: String, text: String, displayKind: String): String {
    val history = safeHistoryMessagePresentation(role, if (role == "user") splitAttachedMedia(text).text else text).text
    return channelPost(displayKind, role, history)?.body ?: history
}

/**
 * R2C: a cold start parses the newest bubbles' Markdown before the chat's first frame (the parse is otherwise started by the bubble itself), so they
 * draw at full height on that frame instead of growing a moment later and moving the list. Call it off the main thread.
 */
internal fun prepareBubbles(texts: List<String>) {
    for (text in texts) if (text.isNotBlank() && !isPlainChatText(text) && !namesSessions(text) && MediaCache.markdown.get(text) == null) MediaCache.markdown.put(text, parseNativeMarkdown(text))
}

/** Hermes stores each tool round of one reply as its own assistant message; show a run of tool-only rounds as one
 *  activity, so its steps fold together instead of stacking card after card above the answer. */
internal fun mergeToolOnlyRuns(messages: List<IndexedValue<Message>>): List<IndexedValue<Message>> {
    fun toolOnly(message: Message) = message.role == "assistant" && message.text.isBlank() && message.attachments.isEmpty() && message.tools.isNotEmpty()
    val merged = ArrayList<IndexedValue<Message>>(messages.size)
    for (entry in messages) {
        val last = merged.lastOrNull()
        if (last != null && toolOnly(last.value) && toolOnly(entry.value)) {
            val reasoning = listOf(last.value.reasoning, entry.value.reasoning).filter(String::isNotBlank).joinToString("\n\n")
            merged[merged.size - 1] = IndexedValue(last.index, last.value.copy(tools = last.value.tools + entry.value.tools, reasoning = reasoning,
                recordedAt = maxOf(last.value.recordedAt, entry.value.recordedAt)))
        } else merged += entry
    }
    return merged
}

internal fun toolCallResultId(tool: JSONObject): String = tool.string("tool_call_id").ifBlank { toolIdentity(tool) }

/** The email draft a `beacon_email_draft` step made: its id comes from the step's result, its fields from the call itself. Null for any other step, and for a draft Hermes refused. */
internal fun emailDraftOf(tool: JSONObject, foldedResult: FoldedToolResult?): EmailDraft? {
    if (tool.rawToolName() != EMAIL_DRAFT_TOOL) return null
    val id = emailDraftId(foldedResult?.content ?: tool.recordedValue("result", "output")?.detailText()) ?: return null
    return EmailDraft.seed(id, tool.argumentsValue())
}

/** Hermes stores the tool that produced a result row as `tool_name`; title the row after it. */
internal fun toolResultTitles(messages: List<JSONObject>, translate: (String) -> String = { it }): Map<String, String> = messages.asSequence()
    .filter { it.string("role") in toolResultRoles && it.string("id").isNotBlank() }
    .mapNotNull { row ->
        row.string("tool_name").takeIf { it.matches(toolNamePattern) }?.let { name ->
            row.string("id") to (toolPlainNames[name]?.let(translate) ?: readableToolName(name))
        }
    }
    .toMap()


/** (own message, width) of the placeholder bubbles a chat shows while its first read is still on the way. */
internal val ChatSkeletonBubbles = listOf(false to .62f, true to .44f, false to .78f, true to .36f, false to .54f)

internal const val CALL_TWO_PANE_WIDTH_DP = 700f

/** The outgoing chat stays composed under the scene wipe; suspend its scroll input so the destination takes the tap. */
private val LocalConversationScrollEnabled = compositionLocalOf { true }
/** When another chat took this chat's place on screen (the phone's real clock); 0 for the first one. */
private val LocalChatTurnedAt = compositionLocalOf { 0L }

/** Half a viewport on each side of the visible rows: one viewport total, shared by the two scroll directions. */
internal const val TRANSCRIPT_CACHE_VIEWPORT_FRACTION = 0.5f
/** The page of older messages is asked for this many rows before its start, so a fling does not wait there. */
private const val OLDER_ROWS_AHEAD = 30

@ExperimentalFoundationApi
internal fun transcriptCacheWindow(): LazyLayoutCacheWindow = LazyLayoutCacheWindow(
    aheadFraction = TRANSCRIPT_CACHE_VIEWPORT_FRACTION,
    behindFraction = TRANSCRIPT_CACHE_VIEWPORT_FRACTION,
)

/** A chat opened with nothing cached yet: message-shaped bars in the settings skeleton's look, in place of a bare spinner. */
@Composable internal fun ChatSkeleton(modifier: Modifier = Modifier) {
    val bar = MaterialTheme.colorScheme.onSurface
    Column(modifier.padding(horizontal = 12.dp, vertical = 12.dp).testTag("chat-skeleton").clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChatSkeletonBubbles.forEach { (own, width) ->
            Box(Modifier.fillMaxWidth(), contentAlignment = if (own) Alignment.CenterEnd else Alignment.CenterStart) {
                Box(Modifier.fillMaxWidth(width).height(if (width > .6f) 64.dp else 44.dp).clip(RoundedCornerShape(BeaconCorners.Card)).background(bar.copy(alpha = if (own) .05f else .08f)))
            }
        }
    }
}

/** Beacon's conversation is opening and nothing is wrong: the chat shows its skeleton and an idle composer rather than a text page. An error or a stalled open keeps its own page with Retry. */
internal fun beaconOpeningSkeletonShown(beacon: Boolean, ready: Boolean, opening: Boolean, error: String): Boolean = beacon && !ready && opening && error.isBlank()

/** The History source filter only offers a choice: two or more sources, or a hidden one that must stay listed to be shown again. */
internal fun historySourceFilterShown(sources: List<String>, hidden: Set<String>): Boolean = sources.size > 1 || hidden.isNotEmpty()

/** The phone's 12/24-hour setting, for the times chats and lists show. */
@Composable internal fun phoneIs24Hour(): Boolean = android.text.format.DateFormat.is24HourFormat(LocalContext.current)

/** The header's live line. At the end of a countdown it says what the reply line says then, by one redraw. */
@Composable private fun headerLiveLine(line: String): String {
    var over by remember(line) { mutableStateOf(false) }
    LaunchedEffect(line) { dev.hermes.android.countdownEnd(line)?.let { delay(it - System.currentTimeMillis()); over = true } }
    return if (over) dev.hermes.android.WAITING_FOR_MODEL else line
}

/**
 * A status or failure line as the owner reads it now: in their language (Hermes' own English sentence only in an English UI), with a limit's reset time drawn at this
 * moment with the phone's 12/24-hour clock (the time today, else the day and time), and only while it is still ahead.
 */
@Composable internal fun turnLineText(line: String): String {
    val translate = uiTextLookup()
    val locale = uiLocale()
    val is24 = phoneIs24Hour()
    // A wait with a running clock (row 211) is redrawn each second while it shows.
    val ticks = dev.hermes.android.waitTicks(line)
    var now by remember(line) { mutableLongStateOf(System.currentTimeMillis()) }
    if (ticks) LaunchedEffect(line) { while (true) { delay(1_000L); now = System.currentTimeMillis() } }
    return localizedTurnLine(line, translate, nowMs = if (ticks) now else System.currentTimeMillis(), clock = { at ->
        val zone = java.time.ZoneId.systemDefault()
        val time = java.time.Instant.ofEpochMilli(at).atZone(zone)
        val sameDay = time.toLocalDate() == java.time.LocalDate.now(zone)
        val pattern = if (sameDay) nativeClockPattern(locale, is24) else nativeDayPattern(locale, withYear = false, withWeekday = true) + " " + nativeClockPattern(locale, is24)
        time.format(java.time.format.DateTimeFormatter.ofPattern(pattern, locale))
    }, english = locale.language == "en")
}

/** The status line repeats the failure that Hermes' newest row already explains (its reason is drawn under it): it is not shown twice. */
internal fun failureShownUnder(newest: dev.hermes.android.Message?, status: String): Boolean = newest != null &&
    dev.hermes.android.data.turnErrorHeadline(status).let { headline -> headline.isNotBlank() && headline == dev.hermes.android.data.turnErrorHeadline(dev.hermes.android.failedTurnReason(newest)) }

internal fun historyRefreshDelay(search: String): Long = if (search.isBlank()) 0L else 250L

/** Between the painted sign-in and Hermes' first answer no list is being read yet: that is loading too. */
internal fun historyRowsLoading(ui: AppState, answered: Boolean) =
    !answered && ui.connected && (ui.restoringHome || ui.historyLoading || ui.bootstrap.length() == 0)

/** What the search shows, kept together so that it changes together. */
private class FoundRows(val rows: List<JSONObject>, val loading: Boolean, val messages: MessageSearch, val saved: List<SearchSection>)

/** [markShown]: as the home page, whether Beacon's card has the mark it shares with the opening and with Beacon's own header; null elsewhere. */
@Composable internal fun SessionList(vm: BeaconViewModel, modifier: Modifier = Modifier, markShown: Boolean? = null, kept: HistoryPlace = remember { HistoryPlace() }, beforeHistory: @Composable () -> Unit = {}) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    // Only the open chat's id matters to the list: a streamed token must not recompose every row.
    val openSessionId by vm.openSessionId.collectAsStateWithLifecycle()
    val chatSceneHandoff = LocalChatSceneHandoff.current
    val persistentNavigation = LocalPersistentNavigation.current
    // The chat under the list is not looked at: once something newer came there it is unread like any other, in its row, the filter and the count.
    val openChatSeen by vm.openChatSeen.collectAsStateWithLifecycle()
    val historyOpenId = openSessionId.takeIf { ui.tab in setOf("Chat", "Beacon") && (persistentNavigation || openChatSeen == it) }.orEmpty()
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val glanceState by vm.glances.collectAsStateWithLifecycle()
    val workingChats by vm.workingChats.collectAsStateWithLifecycle()
    val runningNowAsk by vm.runningNowAsk.collectAsStateWithLifecycle()
    val runningNowReported by vm.runningNowReported.collectAsStateWithLifecycle()
    val historyMarks by vm.historyMarks.collectAsStateWithLifecycle()
    val historyMarksRevision by vm.historyMarksRevision.collectAsStateWithLifecycle()
    val pendingConversations by vm.conversationPending.collectAsStateWithLifecycle()
    val pendingScopeKeys = remember(pendingConversations) { pendingConversations.mapTo(HashSet()) { it.substringBefore('|') } }
    val pendingArchiveScopes = remember(pendingConversations) {
        pendingConversations.filter { it.endsWith("|/api/session/archive") }.mapTo(HashSet()) { it.substringBefore('|') }
    }
    // Another account's glances are not this account's.
    val glances = glanceState.takeIf { it.account == vm.glanceAccountKey() } ?: ChatGlances()
    LaunchedEffect(ui.origin, ui.owner, ui.profile) { vm.loadGlances() }
    val youLabel = uiText("You")
    val oneMessage = uiText("1 message")
    val manyMessages = uiText("{0} messages")
    val is24Hour = phoneIs24Hour()
    val locale = uiLocale()
    val whenWords = rememberScheduleWhen()
    val historyWhen = remember(whenWords) { ScheduleWhenWords(whenWords.due, whenWords.minutes, "{0}", whenWords.tomorrow) }
    val profileCatalog = data["navigation-profiles"]
    val profileRows = remember(profileCatalog) { profileCatalog?.rows("profiles").orEmpty() }
    val assistantProfile = preferences.assistantProfile
    val assistantTitle = LocalAssistantName.current
    val profileLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    var search by kept.search
    var searchExpanded by kept.searchExpanded
    val searchFocusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val windowShortcuts = LocalWindowShortcuts.current
    val motionEnabled = rememberNativeMotionEnabled()
    var archived by kept.archived
    var allProfiles by kept.allProfiles
    var view by kept.view
    // Row 108 MUST 4: folder chips — Unread filters to unread rows, Profile picks a specific profile.
    var unreadOnly by kept.unreadOnly
    var folderProfile by kept.folderProfile
    // Row 23: the jobs of all chats and schedules in the list's place, until a search or another folder.
    var jobsFolder by kept.jobsFolder
    // Settings' Hermes-wide count for this tap, so an empty drawer group still says work exists elsewhere.
    var runningNowOutside by remember(ui.origin, ui.owner, ui.profile) { mutableIntStateOf(0) }
    // 426: the chat calendar, and the day picked in it (as an epoch day), which narrows the list below.
    var calendarOpen by kept.calendarOpen
    var pickedDay by kept.pickedDay
    val day = remember(pickedDay) { pickedDay?.let(java.time.LocalDate::ofEpochDay) }
    val showJobs = { jobsFolder = true; pickedDay = null; unreadOnly = false; archived = false; folderProfile = ""; view = HistoryView.All }
    val showArchived = { jobsFolder = false; unreadOnly = false; archived = true; folderProfile = ""; view = HistoryView.All }
    val loadAllProfiles = allProfiles || (folderProfile.isNotBlank() && historyProfileKey(folderProfile) != historyProfileKey(ui.profile))
    val catalogProfileIds = remember(profileCatalog) { profileCatalogIds(profileCatalog) }
    val naming = NewThreadDraft.from == "history"
    var filtersOpen by remember { mutableStateOf(false) }
    // Long-press menu and the dialogs it opens, for one history row at a time.
    var menuFor by remember { mutableStateOf<String?>(null) }
    var renaming by kept.renaming
    var deleting by remember { mutableStateOf<JSONObject?>(null) }
    var projectFor by remember { mutableStateOf<String?>(null) }
    // Row 237: the rows picked to archive or delete together; null while the list opens chats as usual.
    var picked by kept.picked
    var deletingPicked by remember(picked) { mutableStateOf(false) }
    var departingArchived by remember(ui.origin, ui.owner, ui.profile) { mutableStateOf<Map<String, DepartingArchiveRow>>(emptyMap()) }
    val order = HistoryOrder.of(preferences.historyOrder)
    val hidden = preferences.historyHiddenSources
    var searchFocused by remember { mutableStateOf(false) }
    var historyPaneFocused by remember { mutableStateOf(false) }
    // While searching, the destinations fold away and the field stays on top, so results have the room above the keyboard.
    val searching = searchFocused || search.isNotBlank()
    val restoringHome = ui.restoringHome
    val clearScope = rememberCoroutineScope()
    var clearingEmpty by remember { mutableStateOf(false) }
    // Row 148: the search looks beyond the chats while the list is not narrowed to some of them.
    val searchWide = pickedDay == null && !unreadOnly && view != HistoryView.Pinned
    val searchMessages = searchWide && !loadAllProfiles
    val messageSearch = rememberMessageSearch(vm, search, searchMessages, ui.connected && !restoringHome, view == HistoryView.Threads, archived, hidden, ui.profile)
    val savedSearch = rememberSavedSearch(vm, if (searchWide && !archived && view == HistoryView.All) search else "", data)
    var openGroups by kept.openGroups
    var fingerOnList by remember { mutableStateOf(false) }
    val owner = vm.client?.scope ?: vm.restoredScope()
    val listKey = remember(owner, search, archived, view, hidden, order, loadAllProfiles) {
        owner?.let { vm.historyListKey(it, search, archived, view == HistoryView.Threads, loadAllProfiles) }
    }
    LaunchedEffect(listKey, view, restoringHome, ui.connected) {
        if (restoringHome || !ui.connected) return@LaunchedEffect
        kotlinx.coroutines.delay(historyRefreshDelay(search))
        vm.refreshSessions(search, archived, force = false, threads = view == HistoryView.Threads, allProfiles = loadAllProfiles, titlesOnly = search.isNotBlank() && searchMessages && vm.messagesSearchable)
    }
    val listShown = ui.showSessions || LocalPersistentNavigation.current
    LaunchedEffect(listShown) { if (listShown && !vm.startReading.value) vm.refreshSessions(search, archived, force = !archived, threads = view == HistoryView.Threads, allProfiles = loadAllProfiles) }
    // The rows are worked out once per input, not on every recomposition of the list.
    val scopeKey = owner?.key
    val localDeleted = remember(ui.localDeletedChats, scopeKey, ui.authenticated) {
        ui.localDeletedChats.filter { ui.authenticated && it.string("_scope_key") == scopeKey }
    }
    val loaded = remember(ui.sessions, localDeleted, archived, loadAllProfiles, ui.profile, view, hidden) {
        (localDeleted + ui.sessions).distinctBy { historyRowKey(it, ui.profile) }.filter {
            it.optBoolean("archived") == archived &&
                (loadAllProfiles || historyProfileKey(it.string("profile", ui.profile)) == historyProfileKey(ui.profile)) &&
                (view == HistoryView.Threads || it.string("source") !in hidden)
        }
    }
    val scheduleByProfile = remember(data, ui.profile) { schedulesByProfile(data, ui.profile) }
    val searchData = data["history:search"]
    val matches = remember(searchData, search, scopeKey, archived, view, loadAllProfiles, hidden, order) {
        searchData?.takeIf {
            it.string("query") == search && it.string("scope_key") == scopeKey && it.optBoolean("archived") == archived &&
                it.optBoolean("threads") == (view == HistoryView.Threads) && it.optBoolean("all_profiles") == loadAllProfiles &&
                it.string("hidden_sources") == hidden.sorted().joinToString(",") && it.string("order") == order.key
        }?.rows("sessions") ?: owner?.let {
            vm.screens.exact(it, "history-filter", dev.hermes.android.data.historyFilterRequest(search, archived, view == HistoryView.Threads, hidden.sorted().joinToString(","), order.key, loadAllProfiles))?.value?.rows("sessions")
        }
    }
    // The plain list ends with the way to its archived chats, unless the phone knows there are none.
    val archivedChats = remember(ui.sessions, ui.historyLoading, owner, hidden, order, loadAllProfiles) {
        owner?.let { vm.screens.exact(it, "history-filter", dev.hermes.android.data.historyFilterRequest("", true, false, hidden.sorted().joinToString(","), order.key, loadAllProfiles)) }?.let { archivedCount(it.value) }
    }
    val archivedOffered = archivedChats != 0 && !archived && !unreadOnly && search.isBlank() && day == null && folderProfile.isBlank() && view == HistoryView.All
    val calendarRequest = remember(archived, view, hidden, loadAllProfiles) { dev.hermes.android.data.historyCalendarRequest(archived, view == HistoryView.Threads, hidden.sorted().joinToString(","), loadAllProfiles) }
    val calendar = remember(data[HISTORY_CALENDAR_KEY], calendarRequest, scopeKey, ui.sessions, calendarOpen, day == null) {
        if (calendarOpen || day != null) vm.historyCalendar(calendarRequest) else null
    }
    val dayRows = remember(loaded, calendar, order, ui.profile, calendarOpen, day == null) { if (day == null && !calendarOpen) loaded else historyCalendarRows(loaded, calendar, order, ui.profile) }
    fun viewRows(rows: List<JSONObject>): List<JSONObject> {
        val allRows = historyRows(rows, view, order, ui.profile, assistantProfile = assistantProfile, assistantSessionId = ui.assistantSessionId)
        return if (folderProfile.isBlank()) allRows else allRows.filter { historyProfileKey(it.string("profile", ui.profile)) == historyProfileKey(folderProfile) }
    }
    val zone = java.time.ZoneId.systemDefault()
    val baseRows = remember(loaded, dayRows, day, zone, search, matches, view, order, ui.profile, assistantProfile, ui.assistantSessionId, folderProfile) {
        if (day == null) viewRows(historySearchRows(loaded, search, matches, ui.profile))
        else vm.withoutPrivateChats(viewRows(historySearchRows(dayRows, search, matches, ui.profile)).filter { day in historyRowDays(it) })
    }
    fun unreadRows(rows: List<JSONObject>) = if (unreadOnly) historyUnreadRows(rows, glances, ui.profile, historyOpenId, loadAllProfiles, assistantProfile, ui.assistantSessionId).toList() else rows
    val dayCounts = remember(dayRows, calendarOpen, zone, view, unreadOnly, glances, historyOpenId, ui.profile, assistantProfile, ui.assistantSessionId, folderProfile) {
        if (calendarOpen) historyDayCounts(unreadRows(vm.withoutPrivateChats(viewRows(dayRows)))) else emptyMap()
    }
    val calendarProfiles = remember(folderProfile, loadAllProfiles, catalogProfileIds, calendar, ui.profile) {
        if (folderProfile.isNotBlank()) listOf(folderProfile) else if (!loadAllProfiles) listOf(ui.profile)
        else catalogProfileIds + ui.profile + calendar?.optJSONObject("read")?.keys()?.asSequence()?.toList().orEmpty()
    }
    val rows = remember(baseRows, unreadOnly, glances, ui.profile, historyOpenId, loadAllProfiles, assistantProfile, ui.assistantSessionId) {
        unreadRows(baseRows)
    }
    // Row 108 MUST 4: the folder chips above the History list.
    val folderUnreadCount = remember(baseRows, glances, ui.profile, historyOpenId, loadAllProfiles, assistantProfile, ui.assistantSessionId) {
        if (unreadOnly) rows.size else historyUnreadCount(baseRows, glances, ui.profile, historyOpenId, loadAllProfiles, assistantProfile, ui.assistantSessionId)
    }
    val folderProfiles = remember(profileCatalog, ui.sessions, ui.profile) {
        (catalogProfileIds + ui.sessions.map { it.string("profile", ui.profile) } + ui.profile)
            .map(String::trim).filter(String::isNotBlank).distinctBy(::historyProfileKey)
    }
    val folders = remember(folderProfiles, folderUnreadCount, profileRows, assistantTitle, assistantProfile) {
        historyFolders(folderProfiles, folderUnreadCount) { distinctProfileTitle(it, profileRows, assistantTitle, assistantProfile) }
    }
    val displayRows = remember(rows, departingArchived, ui.profile) {
        if (departingArchived.isEmpty()) rows
        else {
            val shown = rows.map { historyRowKey(it, ui.profile) }.toSet()
            val merged = rows.toMutableList()
            departingArchived.entries.filter { it.key !in shown }.sortedBy { it.value.index }.forEach { (_, departed) ->
                if (merged.none { historyRowKey(it, ui.profile) == historyRowKey(departed.row, ui.profile) }) merged.add(departed.index.coerceIn(0, merged.size), departed.row)
            }
            merged
        }
    }
    // 19: board cards stay listed only while Hermes' latest board counts still say that board is running.
    val boards = data[KANBAN_BOARDS_KEY]
    val runningKeys = remember(boards) { runningBoardSlugs(boards).map(::kanbanBoardKey) }
    val runningDocuments = List(runningKeys.size) { data[runningKeys[it]] } // lint takes a map on what remember returns for a Flow's
    val runningBoards = remember(boards, runningDocuments) { runningBoardCards(boards, data) }
    // What runs now, from the inventory and job list the rows below already read.
    val runningNow = remember(displayRows, ui.profile, workingChats, scheduleByProfile, runningBoards) {
        runningNowEntries(displayRows, ui.profile, workingChats, scheduleByProfile, runningBoards)
    }
    // The soonest run any shown thread row can badge or the Inbox counts; passing it makes History re-read its jobs so the badge comes back.
    val nextThreadRun = remember(displayRows, scheduleByProfile, ui.profile) {
        val threadRuns = displayRows.asSequence()
            .filter { isThreadSource(it.string("source")) }
            .mapNotNull { row ->
                val schedule = scheduleByProfile[row.string("profile", ui.profile)]
                threadNextRunInstant(sessionRowId(row), schedule?.rows("jobs").orEmpty())
            }
        (threadRuns + listOfNotNull(nextInboxRun(scheduleByProfile[ui.profile]))).minOrNull()
    }
    LaunchedEffect(rows, departingArchived, pendingArchiveScopes, ui.profile, owner) {
        if (departingArchived.isEmpty()) return@LaunchedEffect
        val present = rows.mapTo(HashSet()) { historyRowKey(it, ui.profile) }
        val clear = departingArchived.filter { (key, state) ->
            val scopeKey = owner?.copy(profile = state.row.string("profile", ui.profile), session = sessionRowId(state.row))?.key
            val pending = scopeKey != null && scopeKey in pendingArchiveScopes
            !pending && (key in present || state.departed)
        }.keys
        if (clear.isNotEmpty()) departingArchived = departingArchived.filterKeys { it !in clear }
    }
    var sectionNow by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var sectionDay by remember { mutableStateOf(java.time.LocalDate.now()) }
    // A picked day that is not fully read (a profile added, an offline start) says so instead of "No chats here".
    val dayRead = day == null || historyDayRead(day, calendar, calendarProfiles, sectionDay)
    val historyVisible = listShown && markShown != false
    BackHandler(historyVisible && day != null) { pickedDay = null }
    // Only what the list shows now is picked: a filter or a search that hides a row takes it out.
    val pickedRows = remember(picked, displayRows, ui.profile) {
        picked?.let { keys -> displayRows.filter { !it.optBoolean("_local_deleted") && historyRowKey(it, ui.profile) in keys } }.orEmpty()
    }
    val pickedChats = { pickedRows.map { it.string("profile", ui.profile).ifBlank { ui.profile } to sessionRowId(it) } }
    BackHandler(historyVisible && picked != null) { picked = null }
    LaunchedEffect(historyVisible, displayRows, ui.sessions, localDeleted) {
        if (!historyVisible) kept.endVisit()
        else if (renaming != null || picked != null) {
            // A filter or a partial page can hide a live chat. Only an explicit deletion ends its action.
            val deleted = localDeleted.mapTo(HashSet()) { historyRowKey(it, ui.profile) }
            for (row in ui.sessions.asSequence() + displayRows.asSequence()) {
                if (row.optBoolean("_local_deleted")) deleted.add(historyRowKey(row, ui.profile))
            }
            renaming?.let { if ("${it.profile}:${it.id}" in deleted) renaming = null }
            if (deleted.isNotEmpty()) picked = picked?.minus(deleted)?.takeIf { it.isNotEmpty() }
        }
    }
    // Another view (Archived, all profiles) or the next morning has its own reading: the picked day asks for it, the sheet need not be opened again.
    // After a restart the saved copy draws the day at once; it is still read again once.
    val dayFromSaved = day != null && data[HISTORY_CALENDAR_KEY] == null
    LaunchedEffect(dayRead, dayFromSaved, calendarRequest, sectionDay, ui.connected, historyVisible, calendarOpen) {
        if ((!dayRead || dayFromSaved) && ui.connected && historyVisible && !calendarOpen)
            vm.readHistoryCalendar(archived, view == HistoryView.Threads, loadAllProfiles, historyCalendarSince(sectionDay, locale))
    }
    val historyLifecycle = LocalLifecycleOwner.current.lifecycle
    // First entry only: the rows on screen when History first opens take one short stagger; refreshes and cache updates never restart it.
    val historyTier = rememberMotionTier()
    val historyReady = historyVisible && displayRows.isNotEmpty()
    val latestHistoryRows = rememberUpdatedState(displayRows)
    var historyEntryOrder by remember(ui.origin, ui.owner, ui.profile) { mutableStateOf<Map<String, Int>>(emptyMap()) }
    var historyEntered by remember(ui.origin, ui.owner, ui.profile) { mutableStateOf(false) }
    LaunchedEffect(historyReady, ui.origin, ui.owner, ui.profile, historyTier) {
        if (!chatHistoryEntryRuns(historyReady, historyEntered, historyTier)) return@LaunchedEffect
        val order = latestHistoryRows.value.take(6).mapIndexed { index, row -> historyRowKey(row, ui.profile) to index }.toMap()
        if (order.isEmpty()) return@LaunchedEffect
        historyEntered = true
        historyEntryOrder = order
        try {
            delay((beaconStaggerDelay(order.size, historyTier) + BeaconMotion.Standard + 60).toLong())
        } finally {
            historyEntryOrder = emptyMap()
        }
    }
    LaunchedEffect(historyLifecycle, historyVisible) {
        if (!historyVisible) return@LaunchedEffect
        historyLifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                val today = java.time.LocalDate.now()
                if (today != sectionDay) { sectionDay = today; sectionNow = System.currentTimeMillis() }
                kotlinx.coroutines.delay(60_000)
            }
        }
    }
    val dayLayout = remember(displayRows, order, sectionNow) { historyDayLayout(displayRows, order, sectionNow) }
    val pinnedRows = dayLayout.pinned
    val dayGroups = dayLayout.groups
    val emptyPinned = remember(loaded, ui.profile, assistantProfile, ui.assistantSessionId, folderProfile) {
        val scoped = if (folderProfile.isBlank()) loaded else loaded.filter { historyProfileKey(it.string("profile", ui.profile)) == historyProfileKey(folderProfile) }
        pinnedChatSuggestions(historyRows(scoped, HistoryView.All, HistoryOrder.Recent, ui.profile, assistantProfile = assistantProfile, assistantSessionId = ui.assistantSessionId))
    }
    LaunchedEffect(rows, emptyPinned, ui.profile, historyMarksRevision) { vm.loadHistoryDrafts(rows + emptyPinned, ui.profile) }
    // Scope keys hash off the UI thread for every displayed row and pinned suggestion; rows read them from this map.
    val rowScopeKeys: Map<String, String> by produceState<Map<String, String>>(emptyMap(), owner, displayRows, emptyPinned, ui.profile) {
        val base = owner ?: return@produceState
        value = kotlinx.coroutines.withContext(Dispatchers.Default) {
            (displayRows + emptyPinned).associate { row ->
                historyRowKey(row, ui.profile) to base.copy(profile = row.string("profile", ui.profile), session = sessionRowId(row)).key
            }
        }
    }
    @Composable fun HistoryContent(modifier: Modifier, beforeHistory: @Composable () -> Unit) {
        val touchExploration = rememberScreenReader()
        // One ChatListRow state for the History rows and the empty-Pinned suggestions.
        val historyRowContent: @Composable (JSONObject, Modifier, List<RowAccessibilityAction>) -> Unit = { row, base, accessibilityActions ->
            val id = sessionRowId(row)
            val rowProfile = row.string("profile", ui.profile)
            val rowKey = historyRowKey(row, ui.profile)
            val source = historyRowSource(row)
            val local = row.optBoolean("_local_deleted")
            val glance = if (local) null else glances.rows[rowKey]
            val presence = historyRowPresence(workingChats[rowProfile], id, row.string("active_stream_id"),
                liveScheduledRuns(scheduleByProfile[rowProfile]?.rows("jobs").orEmpty(), id))
            val translate = uiTextLookup()
            val baseLine = remember(row, glance, youLabel, manyMessages, translate) { chatPreviewLine(row, glance, youLabel, oneMessage, manyMessages, translate) }
            val line = remember(row, search, baseLine, translate) { historySearchPreview(row, search, baseLine, translate) }
            val previewMatches = remember(row, search) { if (search.isBlank()) emptyList() else historySnippetWords(row.string("snippet"), search) }
            val messageAt = glance?.at ?: rowActivityMillis(row)
            val listedAt = if (dayGroups.isNotEmpty() && day == null && search.isBlank() && !nativeSessionFlag(row, "pinned")) rowGroupingMillis(row) else 0L
            val time = remember(messageAt, is24Hour, listedAt, sectionNow, locale) { chatListTime(messageAt, sectionNow, locale = locale, is24Hour = is24Hour, listedAt = listedAt) }
            val marks = rowScopeKeys[rowKey]?.let(historyMarks::get) ?: ChatListMarks()
            val profileLabel = if (!loadAllProfiles) "" else if (profileLoading) uiText("Loading…")
                else remember(rowProfile, profileRows, assistantTitle, assistantProfile) { distinctProfileTitle(rowProfile, profileRows, assistantTitle, assistantProfile) }
            val thread = isThreadSource(source)
            val schedule = scheduleByProfile[rowProfile]
            val nextRun = if (thread) {
                val now = rememberNowEvery()
                remember(id, schedule, now, is24Hour, locale, historyWhen) {
                    threadNextRunTime(id, schedule?.rows("jobs").orEmpty(), now, is24Hour, locale, words = historyWhen)
                }
            } else ""
            val openHere = historyProfileKey(rowProfile) == historyProfileKey(ui.profile) && id == openSessionId
            // Read outside the `?:` below: inside it Compose made every row anew as picking began or ended.
            val marked = openHere && !LocalHomeList.current
            val sharedRowKey = chatSceneRowKey(rowProfile.ifBlank { ui.profile }, id)
            val sharedOwner = remember(chatSceneHandoff, sharedRowKey) {
                derivedStateOf {
                    val handoffRow = chatSceneHandoff?.rowKey
                    val handoffToHeader = chatSceneHandoff?.toHeader == true
                    chatHistoryRowSharedVisible(handoffRow, handoffToHeader, sharedRowKey) to
                        (handoffRow == sharedRowKey)
                }
            }
            val (sharedVisible, rowCarriesSharedKey) = sharedOwner.value
            ChatListRow(
                id = id, title = hermesPromptLine(row.string("title"), translate).ifBlank { uiText("Untitled chat") },
                preview = if (search.isNotBlank()) line else when (presence) {
                    BeaconPresence.NeedsYou -> uiText("Needs you")
                    BeaconPresence.Thinking -> uiText("Thinking…")
                    else -> line
                },
                time = time, nextRun = nextRun, pinned = nativeSessionFlag(row, "pinned"), thread = thread,
                unread = sessionUnread(row, glances, ui.profile, open = openHere && id == historyOpenId),
                selected = picked?.contains(rowKey) ?: marked, cutOff = "$rowProfile:$id" in ui.lostChats,
                presence = presence, animate = LocalPersistentNavigation.current || ui.showSessions,
                source = source, profileLabel = profileLabel, profileId = rowProfile, allProfiles = loadAllProfiles,
                marks = marks, highlightQuery = search, previewMatchWords = previewMatches, accessibilityActions = accessibilityActions, modifier = base.chatPlace(chatSceneHandoff, sharedRowKey),
                sharedTitleKey = if (rowCarriesSharedKey) chatHistoryTitleKey(sharedRowKey) else null,
                sharedAvatarKey = if (rowCarriesSharedKey) chatHistoryAvatarKey(sharedRowKey) else null,
                sharedVisible = sharedVisible,
            )
        }
        val chips = remember(allProfiles, archived, order, hidden, day, locale) {
            listOfNotNull(day?.let { HistoryFilterChip(HistoryFilterChipKind.Day, it.inWords(nativeDayPattern(locale, withYear = false, withWeekday = true), locale)) }) + historyFilterChips(allProfiles, archived, order, hidden)
        }
        val jobsShown = jobsFolder && search.isBlank()
        val jobs = rememberJobsList(vm, jobsShown && historyVisible, if (allProfiles) catalogProfileIds + ui.profile else listOf(ui.profile), data, scheduleByProfile, profileNamer(vm, profileRows).takeIf { allProfiles })
        // What comes in while a finger is on the list waits until it lifts, so no result moves away under a tap.
        val found = heldWhile(search.isNotBlank() && fingerOnList, remember(displayRows, ui.historyLoading, messageSearch, savedSearch) { FoundRows(displayRows, ui.historyLoading, messageSearch, savedSearch.orEmpty()) })
        // One scroll owner keeps destinations, search, projects and history reachable with the IME.
        // Closing search brings the destinations and New chat back above the list; the list goes back to the top with them instead of staying scrolled past.
        val drawerList = remember(kept) { kept.nextList() }
        LaunchedEffect(runningNowAsk, historyVisible) {
            if (runningNowAsk && historyVisible) {
                runningNowOutside = runningNowReported
                search = ""; searchExpanded = false; searchFocused = false; filtersOpen = false
                archived = false; unreadOnly = false; view = HistoryView.All; folderProfile = ""; allProfiles = false; pickedDay = null; jobsFolder = false
                vm.setHistoryFilters(emptySet(), HistoryOrder.Recent.key)
                drawerList.scrollToItem(0)
                drawerList.scrollToItemKey("running-now")
                vm.runningNowAskSpent()
            }
        }
        LaunchedEffect(historyVisible, runningNowOutside) {
            // Settings' number is from the moment of the tap, and a History pinned beside the chat never closes: it stands for one refresh.
            if (historyVisible && runningNowOutside > 0) delay(RUNNING_NOW_REFRESH_MS)
            runningNowOutside = 0
        }
        DisposableEffect(vm, historyVisible, ui.origin, ui.owner) {
            onDispose { if (historyVisible) vm.endWorkingChatsVisit() }
        }
        val workingProfiles = remember(loadAllProfiles, ui.profile, ui.sessions, assistantProfile, ui.assistantSessionId) {
            if (loadAllProfiles) (listOf(ui.profile) + ui.sessions.map { it.string("profile", ui.profile) }).filter(String::isNotBlank).distinctBy(::historyProfileKey)
            else (listOf(ui.profile) + listOf(assistantProfile).takeIf { ui.assistantSessionId.isNotBlank() }.orEmpty()).filter(String::isNotBlank).distinctBy(::historyProfileKey)
        }
        val startReading by vm.startReading.collectAsStateWithLifecycle()
        val liveReads = historyVisible && ui.connected && !startReading
        LaunchedEffect(vm, liveReads, workingProfiles, owner) {
            if (liveReads && owner != null) historyLifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val watch = vm.startWorkingChats(workingProfiles)
                try { kotlinx.coroutines.awaitCancellation() } finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { watch.cancel(); watch.join() } }
            }
        }
        val runningSchedulesNow = remember(displayRows, scheduleByProfile, ui.profile) {
            inboxRunsNow(scheduleByProfile[ui.profile]) || displayRows.any { row -> liveScheduledRuns(scheduleByProfile[row.string("profile", ui.profile)]?.rows("jobs").orEmpty(), sessionRowId(row)) > 0 }
        }
        val runningBoardsNow = runningNow.any { it.chat == null }
        val latestRunningSchedules by rememberUpdatedState(runningSchedulesNow)
        val latestRunningBoards by rememberUpdatedState(runningBoardsNow)
        val latestWorkingProfiles by rememberUpdatedState(workingProfiles)
        LaunchedEffect(vm, historyLifecycle, liveReads, owner) {
            if (liveReads && owner != null) historyLifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    vm.refreshRunningBoards()
                    // Hermes moves next_run_at before a run starts, so a live schedule must re-read on the poll, not wait for tomorrow.
                    if (latestRunningSchedules) vm.loadThreadSchedules(latestWorkingProfiles, force = true)
                    delay(if (latestRunningBoards || latestRunningSchedules) RUNNING_NOW_REFRESH_MS else RUNNING_NOW_IDLE_REFRESH_MS)
                }
            }
        }
        LaunchedEffect(vm, liveReads, workingProfiles, owner) {
            if (liveReads && owner != null) vm.loadThreadSchedules(workingProfiles)
        }
        // A shown run passing re-reads History's jobs for up to eight resumed visits, never on a frame clock.
        LaunchedEffect(vm, historyLifecycle, liveReads, workingProfiles, owner, nextThreadRun) {
            if (!liveReads || owner == null || nextThreadRun == null) return@LaunchedEffect
            val wait = nextThreadRun.toEpochMilli() - System.currentTimeMillis() + 3_000L
            if (wait > 0) delay(wait)
            refreshSchedulesWhileResumed(historyLifecycle) { vm.loadThreadSchedules(workingProfiles, force = true) }
        }
        LaunchedEffect(vm, owner, historyVisible, drawerList) {
            if (historyVisible) {
                try {
                    snapshotFlow {
                        drawerList.layoutInfo.visibleItemsInfo.mapNotNull { item ->
                            (item.key as? String)?.takeIf { it.startsWith("session:") }?.removePrefix("session:")
                        }
                    }.collect { vm.historyViewport(owner, it) }
                } finally { vm.historyViewport(owner, emptyList()) }
            }
        }
        var wasSearching by remember { mutableStateOf(searching) }
        LaunchedEffect(searching) { if (wasSearching && !searching) drawerList.scrollToItem(0); wasSearching = searching }
        // Other words, other results: they are read from the top. A return from a result keeps its place.
        LaunchedEffect(drawerList) { snapshotFlow { search }.drop(1).collect { openGroups = emptyList(); if (it.isNotBlank()) drawerList.scrollToItem(0) } }
        val historyOwnsKeys = historyPaneFocused || (ui.showSessions && !LocalPersistentNavigation.current)
        val historyUsesKeys = historyVisible || historyOwnsKeys
        // On a compact screen the closed drawer still owns the chat list Ctrl+[ and Ctrl+] walk.
        val drawerSwitchActive = ui.tab in setOf("Chat", "Beacon") && !LocalPersistentNavigation.current
        // 59: Ctrl+[ and Ctrl+] open the chat either side of this one, in the order the drawer shows them.
        fun switchChat(step: Int): Boolean {
            val openKey = displayRows.firstOrNull { sessionRowId(it) == openSessionId && it.string("profile", ui.profile) == ui.profile }?.let { historyRowKey(it, ui.profile) }
            val target = chatSwitchTarget(displayRows.map { historyRowKey(it, ui.profile) }, openKey.orEmpty(), step) ?: return false
            displayRows.firstOrNull { historyRowKey(it, ui.profile) == target }?.let { row -> vm.afterHomeRestore { vm.openConversation(row) } }
            return true
        }
        fun handleShortcut(event: android.view.KeyEvent): Boolean = when (keyboardShortcut(event)) {
            KeyboardShortcut.NewChat -> if (!historyUsesKeys) false else { vm.afterHomeRestore { vm.openNewChat() }; true }
            KeyboardShortcut.FindChat -> if (!historyUsesKeys) false else {
                searchExpanded = true
                runCatching { searchFocusRequester.requestFocus() }
                true
            }
            KeyboardShortcut.PreviousChat -> switchChat(-1)
            KeyboardShortcut.NextChat -> switchChat(1)
            // The chat's own call button and its shortcut live in the chat pane, which is always ahead of the drawer.
            KeyboardShortcut.Call -> false
            KeyboardShortcut.Dismiss -> if (historyOwnsKeys && (searchExpanded || search.isNotBlank())) {
                search = ""
                focusManager.clearFocus()
                searchFocused = false
                searchExpanded = false
                true
            } else false
            null -> false
        }
        val latestShortcut = rememberUpdatedState<(android.view.KeyEvent) -> Boolean> { event -> handleShortcut(event) }
        val shortcutOwner = remember { Any() }
        val shortcutPriority = if (historyOwnsKeys) 30 else 10
        DisposableEffect(windowShortcuts, historyVisible, drawerSwitchActive, shortcutPriority) {
            if (windowShortcuts != null && (historyVisible || drawerSwitchActive)) windowShortcuts.register(shortcutOwner, shortcutPriority) { event -> latestShortcut.value(event) }
            onDispose { windowShortcuts?.unregister(shortcutOwner) }
        }
        // Row 107: recent search chips — most-recent distinct queries, capped at five; tapping one runs it again.
        val recentSearches by vm.recentSearches.collectAsStateWithLifecycle()
        LaunchedEffect(Unit) { vm.loadRecentSearches() }
        LazyColumn(
            modifier.onFocusChanged { historyPaneFocused = it.hasFocus }
                .focusProperties { canFocus = false }.focusTarget()
                .then(if (LocalGlassEnabled.current) Modifier else Modifier.background(MaterialTheme.colorScheme.surfaceContainer)).fingerReport { fingerOnList = it },
            state = drawerList,
            contentPadding = PaddingValues(bottom = 16.dp),
        ) {
            if (!searching) item("destinations", contentType = "destinations") { beforeHistory() }
            // Beacon is the always-there agent: a presence card above History, not a row among the chats. Its tab keeps its conversation.
            if (view != HistoryView.Threads && !archived && (search.isBlank() || assistantTitle.contains(search.trim(), ignoreCase = true))) item("beacon-row", contentType = "beacon") {
                val assistantRow = loaded.firstOrNull { rowIsChat(it, ui.assistantSessionId) && historyProfileKey(it.string("profile", ui.profile)) == historyProfileKey(assistantProfile) }
                val glance = glances.rows["$assistantProfile:${ui.assistantSessionId}"]
                val activity = assistantRow?.let(::rowActivityMillis) ?: glance?.at ?: 0L
                val historyPresence = historyChatPresence(workingChats[assistantProfile], ui.assistantSessionId, assistantRow?.string("active_stream_id").orEmpty())
                val presence = rememberBeaconPresence(vm, ui.assistantSessionId, historyPresence, connected = ui.connected)
                val translate = uiTextLookup()
                val idle = remember(assistantRow, glance, youLabel, oneMessage, manyMessages, translate) {
                    assistantRow?.let { chatPreviewLine(it, glance, youLabel, oneMessage, manyMessages, translate) }
                        ?: glanceLine(glance, youLabel, translate).orEmpty()
                }
                val home = LocalHomeList.current
                val cardCarries = home && chatSceneHandoff?.rowKey == BeaconCardKey
                val cardOwns = chatSceneHandoff?.toHeader != true
                val seenOpen = ui.tab == "Beacon" && (LocalPersistentNavigation.current || openChatSeen == ui.assistantSessionId)
                BeaconPresenceCard(
                    title = assistantTitle,
                    idle = idle.ifBlank { uiText("Chat and calls") },
                    presence = presence,
                    unread = assistantRow?.let { sessionUnread(it, glances, assistantProfile, open = seenOpen) }
                        ?: chatUnread(activity, glance, glances.base[assistantProfile] ?: Long.MAX_VALUE, open = seenOpen),
                    isOpen = ui.tab == "Beacon" && !home,
                    // The drawer stays composed while closed; its halo only moves when it can be seen.
                    animate = LocalPersistentNavigation.current || ui.showSessions,
                    onClick = { vm.afterHomeRestore {
                        val session = vm.ui.value.assistantSessionId
                        if (home && session.isNotBlank()) chatSceneHandoff?.begin(BeaconCardKey, session)
                        vm.navigate("Beacon")
                    } },
                    // Busy while it replies or already talks; the chat's own call button has the same rule.
                    canCall = presence == BeaconPresence.Idle && ui.connected && (restoringHome || voiceCallsOffered(ui.bootstrap)),
                    onCall = { vm.afterHomeRestore(vm::callBeacon) },
                    modifier = Modifier.onGloballyPositioned { LearnedDustFlightBus.host.drawerBounds = it.boundsInRoot() }.chatPlace(chatSceneHandoff, BeaconCardKey),
                    avatarModifier = if (markShown != null) Modifier.beaconOpeningMark(markShown) else Modifier,
                    titleModifier = if (cardCarries) Modifier.beaconShared(chatHistoryTitleKey(BeaconCardKey), visible = cardOwns) else Modifier,
                    helpers = rememberHelpersAtWork(vm, ui.origin, ui.owner, assistantProfile, shown = historyVisible),
                )
            }
            // While he searches the field is the header, with this button beside it.
            val filterMenu: @Composable () -> Unit = {
                val filtered = day != null || allProfiles || archived || hidden.isNotEmpty() || order != HistoryOrder.Recent
                Box {
                    IconButton(
                        onClick = { filtersOpen = true },
                        modifier = Modifier.testTag("history-filter").semantics { if (filtered) selected = true },
                    ) { HistoryFilterIcon(filtered) }
                    GlassDropdownMenu(filtersOpen, { filtersOpen = false }) {
                        Text(uiText("Profiles"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        DropdownMenuItem(
                            text = { Text(uiText("This profile")) },
                            leadingIcon = { RadioButton(!allProfiles && folderProfile.isBlank(), null) },
                            onClick = { allProfiles = false; folderProfile = ""; filtersOpen = false },
                            modifier = Modifier.testTag("history-current-profile"),
                        )
                        DropdownMenuItem(
                            text = { Text(uiText("All profiles")) },
                            leadingIcon = { RadioButton(allProfiles, null) },
                            onClick = { allProfiles = true; folderProfile = ""; filtersOpen = false },
                            modifier = Modifier.testTag("history-all-profiles"),
                        )
                        HorizontalDivider()
                        Text(uiText("Sort by"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        HistoryOrder.entries.forEach { option -> DropdownMenuItem(text = { Text(uiText(option.label)) }, leadingIcon = { RadioButton(option == order, null) }, onClick = { vm.setHistoryFilters(hidden, option.key) }, modifier = Modifier.testTag("history-order:" + option.key)) }
                        val sources = historySources(ui.sessions, hidden)
                        // One source is no choice; a hidden one stays listed so it can be shown again.
                        if (view != HistoryView.Threads && historySourceFilterShown(sources, hidden)) {
                            HorizontalDivider()
                            Text(uiText("Show chats from"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            sources.forEach { source -> DropdownMenuItem(text = { Text(uiText(historySourceLabel(source))) }, leadingIcon = { Checkbox(source !in hidden, null) }, onClick = { vm.setHistoryFilters(if (source in hidden) hidden - source else hidden + source, order.key) }, modifier = Modifier.testTag("history-source:" + source)) }
                        }
                        HorizontalDivider()
                        DropdownMenuItem(text = { Text(uiText("Archived")) }, leadingIcon = { Checkbox(archived, null) }, onClick = { filtersOpen = false; if (archived) archived = false else showArchived() }, modifier = Modifier.testTag("history-filter-archived"))
                        if (filtered) { HorizontalDivider(); DropdownMenuItem(text = { Text(uiText("Reset filters")) }, onClick = { filtersOpen = false; jobsFolder = false; pickedDay = null; allProfiles = false; archived = false; folderProfile = ""; unreadOnly = false; view = HistoryView.All; vm.setHistoryFilters(emptySet(), HistoryOrder.Recent.key) }) }
                        HorizontalDivider()
                        val unreadTargets = markAllReadTargets(ui.sessions, glances, ui.profile, historyOpenId, loadAllProfiles, assistantProfile, ui.assistantSessionId, profileFilter = folderProfile)
                        DropdownMenuItem(text = { Text(uiText("Mark all read")) },
                            leadingIcon = { Icon(Icons.Rounded.MarkEmailRead, null) },
                            enabled = unreadTargets.isNotEmpty(),
                            onClick = { filtersOpen = false; vm.markAllRead(loadAllProfiles, folderProfile) },
                            modifier = Modifier.testTag("history-mark-all-read"))
                        DropdownMenuItem(text = { Text(uiText("Clear empty chats")) },
                            leadingIcon = { if (clearingEmpty) BeaconWorkingCore(24.dp) else Icon(Icons.Rounded.DeleteSweep, null) },
                            enabled = !clearingEmpty,
                            onClick = {
                                if (restoringHome) filtersOpen = false
                                vm.afterHomeRestore {
                                    clearingEmpty = true
                                    clearScope.launch {
                                        try { vm.clearEmptyChats(folderProfile.isBlank() && allProfiles, profile = folderProfile.ifBlank { null }, archived = archived).join() }
                                        finally { clearingEmpty = false; filtersOpen = false }
                                    }
                                }
                            },
                            modifier = Modifier.testTag("history-clear-empty"))
                    }
                }
            }
            if (!searching) item("history-header", contentType = "header") {
                Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(uiText("History"), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    filterMenu()
                    IconButton(onClick = { calendarOpen = true }, modifier = Modifier.testTag("history-calendar")) { Icon(Icons.Rounded.CalendarMonth, uiText("Chat calendar")) }
                    IconButton(
                        onClick = {
                            if (searchExpanded && search.isBlank()) {
                                focusManager.clearFocus()
                                searchExpanded = false
                            } else searchExpanded = true
                        },
                        modifier = Modifier.testTag("history-search-toggle"),
                    ) { Icon(Icons.Rounded.Search, uiText("Search")) }
                }
            }
            stickyHeader("history-search", contentType = "search") {
                if (picked != null && !jobsShown) Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(start = 4.dp, end = 8.dp).testTag("history-selection"), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { picked = null }, modifier = Modifier.testTag("history-selection-close")) { Icon(Icons.Rounded.Close, uiText("Close")) }
                    Text(uiText("Selected") + " " + pickedRows.size, Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleSmall)
                    IconButton(onClick = { vm.archiveChats(pickedChats(), !archived); picked = null }, enabled = pickedRows.isNotEmpty(), modifier = Modifier.testTag("history-selection-archive")) {
                        Icon(if (archived) Icons.Rounded.Unarchive else Icons.Rounded.Archive, uiText(if (archived) "Unarchive" else "Archive"))
                    }
                    IconButton(onClick = { deletingPicked = true }, enabled = pickedRows.isNotEmpty(), modifier = Modifier.testTag("history-selection-delete")) { Icon(Icons.Rounded.DeleteOutline, uiText("Delete")) }
                }
                val historySearchShown = searchExpanded || search.isNotBlank()
                val closeSearch = { search = ""; focusManager.clearFocus(); searchFocused = false; searchExpanded = false }
                // Open from the start, as after a fold, the switch below knows no state to go back to: without this Back would leave Beacon.
                BackHandler(historyVisible && historySearchShown, closeSearch)
                // The field grows out of its icon, at the end of the row above, and goes back into it.
                BeaconSceneSwitch(
                    targetState = historySearchShown,
                    modifier = Modifier.fillMaxWidth(),
                    label = "history-search",
                    direction = { _, shown -> if (shown) -1 else 1 },
                    back = if (historyVisible && historySearchShown) closeSearch else null,
                ) { shown ->
                    if (!shown) {
                        Spacer(Modifier.fillMaxWidth().height(0.dp))
                    } else {
                        // Opened from the search icon: focus once the field is attached (a restored query keeps the keyboard closed).
                        LaunchedEffect(Unit) { if (search.isBlank()) searchFocusRequester.requestFocus() }
                        Row(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceContainer).padding(end = if (searching) 8.dp else 0.dp), verticalAlignment = Alignment.CenterVertically) {
                            SearchWordsField(
                                search,
                                { search = it },
                                // Back out of search from the field itself, as Telegram does.
                                leadingIcon = { IconButton(onClick = closeSearch, modifier = Modifier.testTag("history-search-close")) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText("Close search")) } },
                                trailingIcon = if (search.isBlank()) null else ({ IconButton(onClick = { search = ""; searchFocusRequester.requestFocus() }) { Icon(Icons.Rounded.Close, uiText("Clear search")) } }),
                                placeholder = uiText("Search"),
                                modifier = Modifier.weight(1f).padding(start = 12.dp, end = if (searching) 0.dp else 12.dp, top = 6.dp, bottom = 6.dp).focusRequester(searchFocusRequester)
                                    .onFocusChanged { if (it.isFocused) searchFocused = true else if (searchFocused) { searchFocused = false; if (search.isBlank()) searchExpanded = false } }
                                    .testTag("history-search"),
                            )
                            if (searching) filterMenu()
                        }
                    }
                }
            }
            // Row 107: recent search chips — most-recent distinct queries, capped at five; tapping one runs it again.
            if (recentSearches.isNotEmpty() && search.isBlank()) item("history-recent-searches", contentType = "recent-searches") {
                // Row 479: chips that all fit have nothing to scroll, so a sideways swipe that starts on them belongs to the drawer.
                val scroll = rememberScrollState()
                Row(Modifier.fillMaxWidth().horizontalScroll(scroll, enabled = scroll.canScrollForward || scroll.canScrollBackward).padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    recentSearches.forEach { query ->
                        AssistChip(onClick = { vm.recordRecentSearch(query); search = query; searchExpanded = true },
                            label = { Text(query, style = LocalTextStyle.current.contentDirection(), maxLines = 1) },
                            leadingIcon = { Icon(Icons.Rounded.History, null, Modifier.size(16.dp)) },
                            colors = plainChipColors(iconColor = MaterialTheme.colorScheme.onSurfaceVariant),
                            modifier = Modifier.testTag("history-recent-search:$query"))
                    }
                }
            }
            item("history-folders", contentType = "folders") {
                // Row 108 MUST 4: folder chips — All, Unread(count), Threads, Pinned, per-profile.
                FolderChips(if (searching) folders + HistoryFolder(HistoryFolderKind.Archived, label = "Archived") else folders, isSelected = { folder ->
                    if (jobsFolder) folder.kind == HistoryFolderKind.Jobs else when (folder.kind) {
                        HistoryFolderKind.Jobs -> false
                        HistoryFolderKind.All -> !unreadOnly && !archived && folderProfile.isBlank() && view == HistoryView.All
                        HistoryFolderKind.Unread -> unreadOnly
                        HistoryFolderKind.Archived -> archived
                        HistoryFolderKind.Threads -> !unreadOnly && !archived && view == HistoryView.Threads
                        HistoryFolderKind.Pinned -> !unreadOnly && !archived && view == HistoryView.Pinned
                        HistoryFolderKind.Profile -> folderProfile.isNotBlank() && historyProfileKey(folderProfile) == historyProfileKey(folder.profile)
                    }
                }, onSelect = { folder ->
                    jobsFolder = false
                    when (folder.kind) {
                        HistoryFolderKind.Jobs -> if (vm.workbench.room) {
                            vm.workbench.showJobs(allProfiles)
                            if (!persistentNavigation) vm.toggleSessions(false)
                        } else showJobs()
                        HistoryFolderKind.Archived -> showArchived()
                        HistoryFolderKind.All -> { unreadOnly = false; archived = false; folderProfile = ""; view = HistoryView.All }
                        HistoryFolderKind.Unread -> { unreadOnly = true; archived = false; folderProfile = ""; view = HistoryView.All }
                        HistoryFolderKind.Threads -> { unreadOnly = false; archived = false; folderProfile = ""; view = HistoryView.Threads }
                        HistoryFolderKind.Pinned -> { unreadOnly = false; archived = false; folderProfile = ""; view = HistoryView.Pinned }
                        HistoryFolderKind.Profile -> { allProfiles = false; unreadOnly = false; archived = false; folderProfile = folder.profile; view = HistoryView.All }
                    }
                }, Modifier.fillMaxWidth())
            }
            // Folder chips are the one History view control; the filter menu carries profiles, sort, sources, reset, read-all and empty-chat cleanup.
            // While he searches, Archived is one of the folders.
            val shownChips = if (searching) chips.filter { it.kind != HistoryFilterChipKind.Archived } else chips
            if (shownChips.isNotEmpty()) item("history-filter-chips", contentType = "chips") {
                HistoryFilterChips(shownChips, Modifier.fillMaxWidth().padding(vertical = 4.dp), onRemove = { chip ->
                    when (chip.kind) {
                        HistoryFilterChipKind.Day -> pickedDay = null
                        HistoryFilterChipKind.Archived -> archived = false
                        HistoryFilterChipKind.AllProfiles -> allProfiles = false
                        HistoryFilterChipKind.Sort -> vm.setHistoryFilters(hidden, HistoryOrder.Recent.key)
                        HistoryFilterChipKind.Source -> vm.setHistoryFilters(hidden - chip.source, order.key)
                    }
                })
            }
            if (jobsShown) {
                jobItems(jobs)
                return@LazyColumn
            }
            val answered = vm.shownListKey == listKey
            val loading = historyRowsLoading(ui, answered)
            val unreadable = if (loadAllProfiles) ui.historyUnreadable else emptyList()
            unreadable.forEach { profile -> item("history-unreadable:$profile") {
                HistoryFailedProfileRow(profile, profileNamer(vm, profileRows)(profile), onRetry = { vm.retryHistoryProfile(it) })
            } }
            // The calendar says it in its own place. A lost connection is the whole app's to say while there are chats to show.
            if (ui.historyError.isNotBlank() && !calendarOpen && (rows.isEmpty() || ui.historyError !in LostConnectionErrors)) item("history-error") {
                ReadErrorRow(ui.historyError, { vm.refreshSessions() }, "history-retry", saved = false)
            }
            val unread = unreadable.isNotEmpty() || ui.historyError.isNotBlank()
            // A failed read is not "no conversations". New thread lives once, in the drawer above.
            if (!dayRead) item("history-day-unread") {
                Text(uiText("Not loaded"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("history-day-unread"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else if (rows.isEmpty() && search.isNotBlank()) {
                if (!ui.historyLoading && !unread && ui.query == search && !messageSearch.loading && messageSearch.hits.isEmpty() && !messageSearch.unanswered && savedSearch?.isEmpty() == true) item("empty-history") {
                    Box(Modifier.testTag("history-no-matches").semantics(mergeDescendants = true) {}) {
                        EmptyState(uiText("No matches"), uiText("Try another search."), Icons.Rounded.SearchOff,
                            action = if (archived) "" else uiText("Search archived"), onAction = { archived = true })
                    }
                }
            } else if (rows.isEmpty() && !unread && (loading || answered)) item("empty-history") {
                if (loading) Box(Modifier.testTag("history-loading")) { SettingsSkeletonRows(4) }
                else when (view) {
                    HistoryView.Threads -> EmptyState(uiText("No threads yet"), "", action = uiText("New thread"), onAction = { vm.afterHomeRestore { NewThreadDraft.from = "history" } })
                    HistoryView.Pinned -> EmptyPinnedChats(emptyPinned,
                        onOpen = { row ->
                            val id = sessionRowId(row)
                            val rowProfile = row.string("profile", ui.profile).ifBlank { ui.profile }
                            chatSceneHandoff?.begin(chatSceneRowKey(rowProfile, id), id)
                            vm.openConversation(row)
                        },
                        onPin = { row -> vm.conversationAction(sessionRowId(row), "/api/session/pin", json("pinned" to true), profile = row.string("profile", ui.profile)) },
                        rowContent = { row, base -> historyRowContent(row, base, emptyList()) })
                    HistoryView.All -> EmptyState(uiText("No chats here"), "", action = uiText("New chat"), onAction = { vm.afterHomeRestore { vm.toggleSessions(false); vm.newChat() } })
                }
            }
            val historyRow: @Composable (JSONObject) -> Unit = { row ->
                val id = sessionRowId(row)
                val rowProfile = row.string("profile", ui.profile)
                val rowKey = historyRowKey(row, ui.profile)
                val rowTag = if (loadAllProfiles) rowKey else id
                val local = row.optBoolean("_local_deleted")
                val openHere = historyProfileKey(rowProfile) == historyProfileKey(ui.profile) && id == openSessionId
                val rowScopeKey = rowScopeKeys[rowKey]
                val rowProjectKey = remember(rowScopeKey) { rowScopeKey?.let { "$it|/api/projects/change" } }
                val rowBusy = rowScopeKey != null && rowScopeKey in pendingScopeKeys
                val rowChangingProject = rowProjectKey != null && rowProjectKey in pendingConversations
                val open = { vm.afterHomeRestore {
                    // Row 107: opening a search hit hands the query to the chat's Find bar and records the settled query; a chat found by its name has nothing to find.
                    // Review MUST 3: record on open (a settled query), not on every keystroke via LaunchedEffect(search).
                    if (search.isNotBlank()) {
                        if (row.string("snippet").isNotBlank()) vm.setPendingFind(id, rowProfile.ifBlank { ui.profile }, search.trim())
                        vm.recordRecentSearch(search.trim()); focusManager.clearFocus()
                    }
                    chatSceneHandoff?.begin(chatSceneRowKey(rowProfile.ifBlank { ui.profile }, id), id)
                    vm.openConversation(row)
                } }
                // The chat under the finger starts its read at the press, so the tap opens a saved copy (perf-g, finding 3).
                val pressed = remember(row) { Modifier.pressReport { vm.pressChat(row) } }
                val chosen = picked?.contains(rowKey) == true
                val rowAction = if (local) Modifier.clickable(onClick = open)
                    else if (picked != null) Modifier.toggleable(chosen, role = androidx.compose.ui.semantics.Role.Checkbox) { on -> picked = picked.orEmpty().let { if (on) it + rowKey else it - rowKey }.takeIf { it.isNotEmpty() } }
                    else Modifier.combinedClickable(onLongClickLabel = uiText("Chat actions"), onLongClick = { menuFor = rowKey }, onClick = open)
                // Only a row whose profile list already lost it is leaving; a restored row (Undo or refusal) stays put.
                val leaving = rowKey in departingArchived && ui.sessions.none { historyRowKey(it, ui.profile) == rowKey }
                val pinAction: () -> Unit = {
                    vm.conversationAction(id, "/api/session/pin", json("pinned" to !nativeSessionFlag(row, "pinned")), profile = rowProfile)
                }
                val rowUnread = sessionUnread(row, glances, ui.profile, open = false)
                val unreadAction: () -> Unit = {
                    vm.setChatUnread(rowProfile, id, unread = !rowUnread)
                }
                val archiveAction: () -> Unit = {
                    val wasArchived = row.optBoolean("archived")
                    val displayedIndex = displayRows.indexOf(row)
                    if (wasArchived) departingArchived = departingArchived + (rowKey to DepartingArchiveRow(displayedIndex.coerceAtLeast(0), row))
                    vm.conversationAction(id, "/api/session/archive", json("archived" to !wasArchived),
                        if (wasArchived) "Unarchived" else "Archived", rowProfile,
                        displayedRow = row, displayedIndex = displayedIndex.takeIf { it >= 0 })
                }
                val deleteAction: () -> Unit = {
                    if (openHere) { vm.toggleSessions(false); chatAction(vm, "Delete conversation") } else deleting = row
                }
                val accessibilityActions = if (local) emptyList() else conversationRowAccessibilityActions(
                    vm, row, ui.profile, rowBusy, rowChangingProject, data["project-of:$id"], touchExploration, unread = rowUnread,
                    onPin = pinAction, onUnread = unreadAction, onRename = { renaming = HistoryRename(id, rowProfile, row.string("title")) }, onProject = { projectFor = id }, onArchive = archiveAction, onDelete = deleteAction)
                val marked = openHere && !LocalHomeList.current
                val rowModifier = Modifier.semantics { if (marked) selected = true }.then(if (picked == null) pressed else Modifier).then(rowAction).testTag("history-row:$rowTag")
                val entryIndex = historyEntryOrder[historyRowKey(row, ui.profile)]
                Box(Modifier.then(if (entryIndex != null) Modifier.beaconStagger(entryIndex) else Modifier)) {
                    if (row.optBoolean("archived") && !local) {
                        ArchivedRow(id = rowTag, leaving = leaving, onUnarchive = archiveAction,
                            onDeparted = {
                                val scopeKey = owner?.copy(profile = rowProfile, session = id)?.key
                                departingArchived = if (scopeKey != null && scopeKey in pendingArchiveScopes)
                                    departingArchived.mapValues { (key, state) -> if (key == rowKey) state.copy(departed = true) else state }
                                else departingArchived - rowKey
                            }) { base -> historyRowContent(row, base.then(rowModifier), accessibilityActions) }
                    } else historyRowContent(row, rowModifier, accessibilityActions)
                    if (!local) GlassDropdownMenu(menuFor == rowKey, { menuFor = null }, modifier = Modifier.width(MENU_WIDTH).testTag("history-row-menu")) {
                        ConversationMenuItems(vm, row, onDone = { menuFor = null }, onRename = { renaming = HistoryRename(id, rowProfile, row.string("title")) }, onProject = { projectFor = id },
                            onDelete = deleteAction, onPin = pinAction, onArchive = archiveAction, onSelect = { picked = setOf(rowKey) })
                    }
                    // On the picture's lower corner, so the tint is not the only sign.
                    if (chosen) Icon(Icons.Rounded.CheckCircle, null, Modifier.align(Alignment.CenterStart).padding(start = 44.dp, top = 30.dp).size(20.dp).background(MaterialTheme.colorScheme.surface, CircleShape), tint = MaterialTheme.colorScheme.primary)
                }
            }
            runningNowItems(runningNow, runningNowOutside, onJobs = showJobs) { entry ->
                val row = entry.chat
                vm.afterHomeRestore { if (row != null) vm.openConversation(row) else vm.tab("Kanban") }
            }
            if (search.isNotBlank()) {
                // The keyboard goes with the page he leaves, or it stays over the one that opens.
                fun leaving() { vm.recordRecentSearch(search.trim()); focusManager.clearFocus() }
                val ask: ((String) -> Unit)? = if (ui.connected) ({ words -> leaving(); vm.afterHomeRestore { vm.askHistory(words) } }) else null
                val asking = asksInWords(search)
                if (ask != null && asking) searchAskItem(search.trim(), ask)
                if (found.rows.isNotEmpty()) searchHeading(SearchGroup.Chats)
                items(found.rows, key = { "session:" + historyRowKey(it, ui.profile) }, contentType = { "session" }) { Box(historyRowMotion(motionEnabled)) { historyRow(it) } }
                if (found.loading && found.rows.isEmpty()) item("history-searching") { Box(Modifier.testTag("history-searching")) { HistorySearchSkeleton() } }
                searchGroupItems(search.trim(), found.messages, found.saved, openGroups, motionEnabled, onOpenGroup = { openGroups = openGroups + it.name },
                    onMessage = { hit -> leaving(); vm.afterHomeRestore { vm.openMessage(hit.profile, hit.chat, hit.title, hit.id) } },
                    onRow = { group, row -> leaving(); vm.afterHomeRestore { openSearchRow(vm, group, row) } },
                    onAsk = ask.takeUnless { asking })
            } else if (day == null && order == HistoryOrder.Recent && (pinnedRows.isNotEmpty() || dayGroups.isNotEmpty())) {
                if (pinnedRows.isNotEmpty()) items(pinnedRows, key = { "session:" + historyRowKey(it, ui.profile) }, contentType = { "session" }) {
                    Box(historyRowMotion(motionEnabled)) { historyRow(it) }
                }
                historyDayItems(dayGroups, keyOf = { historyRowKey(it, ui.profile) }, motionEnabled = motionEnabled, rowContent = historyRow)
            } else items(displayRows, key = { "session:" + historyRowKey(it, ui.profile) }, contentType = { "session" }) {
                Box(historyRowMotion(motionEnabled)) { historyRow(it) }
            }
            if (archivedOffered && !restoringHome) item("history-archived", contentType = "archived") {
                HistoryDoorRow(Icons.Rounded.Archive, if (archivedChats == null) uiText("Archived") else joinDots(uiText("Archived"), "$archivedChats"), "history-archived", showArchived)
            }
        }
        if (historyVisible) renaming?.let { RenameConversationDialog(vm, it, onDismiss = { renaming = null }) }
        deleting?.let { row -> DeleteConversationDialog(vm, sessionRowId(row), row.string("profile", ui.profile), row.string("title"), onDismiss = { deleting = null }) }
        if (historyVisible && deletingPicked && pickedRows.isNotEmpty()) DeleteChatsDialog(pickedRows.size, onDelete = { vm.deleteChats(pickedChats()); picked = null }, onDismiss = { deletingPicked = false })
        projectFor?.let { id -> ChatProjectPicker(vm, id, onDismiss = { projectFor = null }) }
        if (calendarOpen) HistoryCalendarSheet(dayCounts, day, sectionDay, isRead = { historyDayRead(it, calendar, calendarProfiles, sectionDay) },
            read = { since -> vm.readHistoryCalendar(archived, view == HistoryView.Threads, loadAllProfiles, since) },
            onPick = { pickedDay = it.toEpochDay(); jobsFolder = false; calendarOpen = false }, onDismiss = { calendarOpen = false })
        if (naming) NewThreadDialog(vm, onDismiss = NewThreadDraft::close, onStarted = { view = HistoryView.Threads })
    }
    HistoryContent(modifier, beforeHistory)
}

/** The New thread dialog's state lives outside any one sidebar: a rotation swaps the drawer for the permanent sidebar, and the dialog and its text must stay open. [from] names the host that shows it. */
internal object NewThreadDraft {
    var from by mutableStateOf("")
    var name by mutableStateOf("")
    var emoji by mutableStateOf("")
    fun close() { from = ""; name = ""; emoji = "" }
}

/** The New thread dialog (a name and an optional emoji), shared by History and the drawer's New thread button. Starting calls `vm.tab("Chat")` then `vm.newThread(title)`. */
@Composable internal fun NewThreadDialog(vm: BeaconViewModel, onDismiss: () -> Unit, onStarted: () -> Unit = {}) {
    var name by NewThreadDraft::name
    var emoji by NewThreadDraft::emoji
    AlertDialog(onDismissRequest = onDismiss, title = { Text(uiText("New thread")) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                ChatAvatar(threadTitle(emoji, name), "new-thread", size = 48.dp, modifier = Modifier.testTag("new-thread-avatar"), thread = true)
                OutlinedTextField(name, { name = it.take(100) }, label = { Text(uiText("Thread name")) }, singleLine = true, modifier = Modifier.weight(1f).testTag("new-thread-name"))
            }
            // Optional: the pick is only the start of the Hermes title.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                threadEmojis.forEach { choice ->
                    val chosen = emoji == choice
                    Box(Modifier.size(48.dp).clip(CircleShape).background(if (chosen) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                        .selectable(chosen, role = androidx.compose.ui.semantics.Role.Button) { emoji = if (chosen) "" else choice }.testTag("new-thread-emoji:$choice"), contentAlignment = Alignment.Center) { Text(choice, style = MaterialTheme.typography.titleLarge) }
                }
            }
            // Row 110: optional Post here presets — create the thread and open its schedule form seeded.
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(uiText("Post here"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ThreadPostPreset.entries.forEach { preset ->
                        OutlinedButton(onClick = {
                            val title = threadTitle(emoji, name)
                            onDismiss()
                            vm.afterHomeRestore { onStarted(); vm.tab("Chat"); vm.newThreadWithPreset(title, preset) }
                        }, enabled = name.isNotBlank(), modifier = Modifier.testTag("new-thread-preset:${preset.name}")) {
                            Text(uiText(preset.label))
                        }
                    }
                }
            }
        } },
        confirmButton = { TextButton(onClick = { val title = threadTitle(emoji, name); onDismiss(); vm.afterHomeRestore { onStarted(); vm.tab("Chat"); vm.newThread(title) } }, enabled = name.isNotBlank(), modifier = Modifier.testTag("new-thread-start")) { Text(uiText("Start thread")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("Cancel")) } })
}


internal data class ChatFindResult(val query: String, val ids: List<String>, val marks: Map<String, List<IntRange>> = emptyMap()) {
    fun barWord(pending: String): String = query.takeIf { pending.isNotBlank() && (ids.isNotEmpty() || query == pending) }.orEmpty()
}

internal suspend fun buildChatFindResult(
    messages: List<IndexedValue<Message>>,
    toolResults: Map<String, FoldedToolResult>,
    callIdByMessageId: Map<String, String>,
    callGroups: List<CallTranscriptGroup>,
    query: String,
    handedOver: Boolean = false,
    prepared: Map<String, PreparedMessage> = emptyMap(),
    toolResultTitles: Map<String, String> = emptyMap(),
    translate: (String) -> String = { it },
): ChatFindResult {
    val context = currentCoroutineContext()
    val terms = SearchQuery(query, handedOver)
    val texts = HashMap<String, SearchText>()
    fun searchable(text: String) = texts.getOrPut(text) { SearchText(text) }
    val callLines = callGroups.associate { it.callId to callRowLines(it.lines) }
    val hits = preferAllWords(handedOver) { every ->
        fun found(text: String) = text.isNotBlank() && terms.matches(searchable(text), every)
        val calls = callLines.filterValues { lines -> lines.any { found(it.text) } }.keys
        messages.map { it.value }.filter { message ->
            context.ensureActive()
            val callId = callIdByMessageId[message.id]
            if (callId != null) callId in calls
            else found(findableText(message, translate)) || message.tools.any { tool -> toolResults[toolCallResultId(tool)]?.content?.let(::found) == true }
        }
    }
    val marks = buildMap {
        fun mark(text: String) {
            if (text.isEmpty() || text in this) return
            terms.ranges(searchable(text)).takeIf { it.isNotEmpty() }?.let { put(text, it) }
        }
        for (message in hits) {
            context.ensureActive()
            val callId = callIdByMessageId[message.id]
            if (callId != null) callLines[callId].orEmpty().forEach { mark(it.text) }
            else if (message.completion == null && !message.automatic) {
                val body = if (message.displayKind == "failed_turn") translate(turnNotice(message.text) ?: message.text) else message.text
                val shown = preparedForDisplay(prepared[message.id], message, body, toolResultTitles[message.id].orEmpty()).displayText
                val text = if (isOwnMessage(message)) generateSequence(shown) { replyQuoteParts(it)?.body?.takeIf(String::isNotEmpty) }.last() else shown
                mark(text)
            }
        }
    }
    return ChatFindResult(query, hits.map { it.id }, marks)
}

/** A Bot Chat speaks as its bot: its reply label and composer hint use the bot's name, not the assistant's. */
internal fun botChatName(activeBotProfile: String?, botSessionId: String, chatSessionId: String, profiles: List<JSONObject>, botTitle: String = ""): String? =
    activeBotProfile?.takeIf { botSessionId.isNotBlank() && botSessionId == chatSessionId }
        ?.let { botName(dev.hermes.android.data.BotModeBot(it, botTitle, ""), profiles) }

internal fun chatAgentName(profile: String, profiles: List<JSONObject>, assistantName: String, assistantProfile: String): String =
    if (profile.isBlank() || profile == assistantProfile) assistantName else profileTitle(profile, profiles, assistantName, assistantProfile)

/**
 * The line under a chat's title: what Hermes is doing while a turn streams, a call in progress, else the model. It says [liveLine], the line under the running
 * turn ([liveStatusLine]), too when that names something (a tool, a wait); the plain working lines keep Telegram's words.
 */
internal fun chatHeaderSubtitle(streaming: Boolean, hasReplyText: Boolean, inCall: Boolean, model: String, assistantChat: Boolean, liveLine: String = ""): String = when {
    // A line about the link is said by the bar or under the reply, never here as well.
    streaming && !dev.hermes.android.lostReplyLine(liveLine) -> liveLine.takeUnless { it.isBlank() || it in WORKING_LINES }?.let { dev.hermes.android.headerWaitLine(it) } ?: if (hasReplyText) "typing…" else "thinking…"
    inCall -> "On a call"
    model.isNotBlank() -> model
    assistantChat -> "Chat and calls"
    else -> ""
}

/** A chat Hermes has saved rows for, even when none of them shows (hidden steering, folded tools): it is not a new chat. */
internal fun savedConversation(loadedRows: Int, recordedCount: Int, listedCount: Int): Boolean = loadedRows > 0 || recordedCount > 0 || listedCount > 0

/** The idle dust sphere is the exact screen the 60 Hz vote belongs to: not an opening, skeleton, or saved empty transcript. */
internal fun idleEmptyChatSphereShown(
    beaconOpening: Boolean,
    beaconUnavailable: Boolean,
    sessionBlank: Boolean,
    beaconOff: Boolean,
    transcriptShown: Boolean,
    hasMessages: Boolean,
    streaming: Boolean,
    sending: Boolean,
    saved: Boolean,
): Boolean = !beaconOpening && !beaconUnavailable &&
    !sending && (sessionBlank || beaconOff || (transcriptShown && !hasMessages && !streaming && !saved))

/** The line under the transcript. While a turn runs the live row speaks; offline, the top banner already says the chat is the saved copy, and connected, only a refresh that failed is news. */
internal fun transcriptStatusShown(status: String, streaming: Boolean, connected: Boolean): Boolean =
    status.isNotBlank() && status != "Sending" && !streaming && (!status.startsWith("Saved copy") || connected && status == "Saved copy · couldn't refresh")

/** Fixed texts the chat shows through variables: tool outcomes and the header's status line. */
internal val ChatStrings get() = ToolOutcome.entries.map(::toolOutcomeLabel) + toolPlainNames.values + listOf("typing…", "thinking…", "On a call",
    // The live status row and the line a turn ends on (TURN-121).
    "Thinking", "Responding", "Finishing", "Working", "Stopping…", dev.hermes.android.TURN_STOPPED, dev.hermes.android.TURN_RESTARTED,
    "Steer", "Queue", "Using {0}", "Writing a file...", "Not sent", "Not confirmed yet", "Delivered", "Answered", "Steer the reply…", "Queue a message…",
    // What Send in the queue box says when it cannot start (they reach the snackbar through a variable).
    "Wait for your last message first.", "Wait for the current reply first.", "Finish the call or answer the request first.", "Turn on", "Retry",
    // Why a box row was not sent (P2-14) and the live row while Hermes waits for the owner (P2-9).
    "Offline", "Upload failed", "Didn’t arrive", "Its chat was deleted", "Waiting for your answer",
    // Hermes' concise wait states (row 211).
    ) + dev.hermes.android.WaitStrings

/**
 * fixrev-menu part 5 (UX-REVIEW-FINAL-129 P1-3): while a Try again / Edit is on its way the old turn is gone, and its prompt stands last, with the words
 * that go, until they leave the box ([standIn]); then the drain's own bubble is theirs.
 */
internal fun replacingTranscript(messages: List<Message>, replacing: dev.hermes.android.BeaconViewModel.ReplacingTurn?, standIn: Boolean): List<Message> {
    replacing ?: return messages
    val at = messages.indexOfFirst { it.id == replacing.prompt.id }
    return (if (at >= 0) messages.take(at) else messages) + listOfNotNull(replacing.prompt.takeIf { standIn })
}

private val WORKING_LINES = setOf("Working", "Thinking", "Responding", "Finishing", "Sending")
/**
 * P2-9: the line under a running reply. While Hermes waits for the owner it says so instead of Working: a question (its card, or the
 * clarify step that asks it, before the card arrives) or an approval. One line for both, so it never repeats the card's own title just below.
 * Any other line (Hermes' own wait line, a lost reply) shows as it is.
 */
internal fun liveStatusLine(chat: dev.hermes.android.ChatState): String {
    // A tool's plain name alone, or the older "Using" line saved before it: both are the turn at work.
    val working = chat.status.isBlank() || chat.status in WORKING_LINES || chat.status.startsWith("Using ") || chat.status in toolPlainNameSet ||
        (" more" in chat.status && chat.status.substringBeforeLast(" and ") in toolPlainNameSet && toolCountAtEnd.containsMatchIn(chat.status))
    return when {
        !working -> chat.status
        chat.clarification != null || chat.approval != null ||
            chat.liveTools.any { it.rawToolName() == "clarify" && toolOutcomeOf(it, streaming = true) in setOf(ToolOutcome.Running, ToolOutcome.Preparing) } -> "Waiting for your answer"
        else -> chat.status.ifBlank { "Working" }
    }
}

/** The message menu is the one menu a long press opens in a bubble: Android's own selection toolbar stays closed. */
private object OneMenuToolbar : androidx.compose.ui.platform.TextToolbar {
    override val status = androidx.compose.ui.platform.TextToolbarStatus.Hidden
    override fun showMenu(rect: androidx.compose.ui.geometry.Rect, onCopyRequested: (() -> Unit)?, onPasteRequested: (() -> Unit)?, onCutRequested: (() -> Unit)?, onSelectAllRequested: (() -> Unit)?) = Unit
    override fun hide() = Unit
}

/**
 * A streamed reply Beacon kept because it could not prove the turn is dropped once the saved history holds the same words as an assistant row of that turn:
 * a row after the newest prompt (a steer is not a prompt). An older reply with the same words ("Done.") never hides a reply that was not saved.
 */
internal fun savedRepliesOnce(retained: List<Message>, saved: List<Message>): List<Message> {
    val thisTurn = saved.drop(saved.indexOfLast { it.isNoteCompletion || it.role == "user" && it.displayKind != "steer" } + 1)
    val words = thisTurn.filter { it.role == "assistant" && it.completion == null && it.displayKind != "unconfirmed_reply" && it.text.isNotBlank() }.map { sameWords(it.text) }.toSet()
    return retained.filterNot { it.text.isNotBlank() && sameWords(it.text) in words }
}

/**
 * The transcript with the streamed replies Beacon kept. A kept reply is bound to the prompt row of its own turn: it is dropped once a saved assistant row of THAT
 * turn (between that prompt and the next one; a steer does not end a turn) has the same words, and otherwise it sits at the end of that turn, above any later
 * question, never at the bottom below it. A reply with no prompt row (kept by an older build, or rebuilt from a history row that went missing) is judged against the newest turn and placed by its time as before.
 * A reply whose prompt is no longer in the loaded history belongs to a turn that is gone and is not shown.
 * A reply that never came leaves no bubble: a copy with no words (reasoning or progress only, kept by an older build) is not shown, and neither is Hermes' own stop copy
 * ("Operation interrupted…", agent/turn_recovery.py, kept by an older build). Real words always stay, also when Hermes closed their turn with its failed_turn row (a turn that
 * failed mid-answer, or one a restart cut): Hermes saved no reply for them, so this copy is the only one of what the owner read. They sit above that row, where they were said.
 */
internal fun placeKeptReplies(shown: List<Message>, kept: List<Pair<Message, String>>): List<Message> {
    if (kept.isEmpty()) return shown
    fun isPrompt(message: Message) = message.isNoteCompletion || message.role == "user" && message.displayKind != "steer"
    val unbound = mutableListOf<Message>()
    val before = mutableMapOf<Int, MutableList<Message>>()
    for ((reply, prompt) in kept) {
        if (reply.text.isBlank() || reply.text.trimStart().startsWith(HERMES_STOP_COPY)) continue
        if (prompt.isBlank()) { unbound += reply; continue }
        val at = shown.indexOfFirst { it.id == prompt && isPrompt(it) }
        if (at < 0) { if (shown.none(::isPrompt)) unbound += reply; continue }
        val turnEnd = (at + 1 until shown.size).firstOrNull { isPrompt(shown[it]) } ?: shown.size
        // Words of a turn Hermes closed with its failed_turn row go above that row: they came before it.
        val end = (at + 1 until turnEnd).firstOrNull { shown[it].role == "assistant" && shown[it].displayKind == "failed_turn" } ?: turnEnd
        val words = sameWords(reply.text)
        // A copy kept by its place in the turn is judged by Hermes' ids and order when history arrives (keptRowsNotSaved), never by its words.
        val answered = !reply.id.startsWith(dev.hermes.android.KEPT_IN_TURN) && reply.text.isNotBlank() && (at + 1 until end).any { shown[it].role == "assistant" && shown[it].displayKind != "unconfirmed_reply" && sameWords(shown[it].text) == words }
        if (!answered) before.getOrPut(end) { mutableListOf() } += reply
    }
    val out = ArrayList<Message>(shown.size + kept.size)
    shown.forEachIndexed { index, message -> before[index]?.let { out += it }; out += message }
    before[shown.size]?.let { out += it }
    val (placedUnbound, noPlace) = unbound.partition { it.id.startsWith(dev.hermes.android.KEPT_IN_TURN) }
    val legacyKept = savedRepliesOnce(noPlace, shown.filterNot { it.displayKind.startsWith("local_input") }) + placedUnbound
    // A copy kept by an older build recorded no time, and sorting that to Long.MAX_VALUE put it under every later message (owner, 25 Nov). It goes back to
    // the place it was said, timed by the message there, so it stays with its own turn and shows a time. A copy that recorded its time keeps today's order.
    val (untimed, timed) = legacyKept.partition { it.recordedAt <= 0 }
    return dev.hermes.android.voice.interleaveCallMessages(withUntimedKept(out, untimed), timed.sortedBy { it.recordedAt })
}

/**
 * [shown] with the kept replies that recorded no time put back where they were said. A reply rebuilt from a saved row names that row in its id, and Hermes'
 * row ids grow with time, so it goes where that row is (or would be) instead of below every newer message.
 */
private fun withUntimedKept(shown: List<Message>, untimed: List<Message>): List<Message> {
    if (untimed.isEmpty()) return shown
    val slots = Array(shown.size + 1) { mutableListOf<Message>() }
    for (reply in untimed) {
        val at = untimedKeptPlace(shown, reply)
        slots[at] += reply
    }
    val out = ArrayList<Message>(shown.size + untimed.size)
    shown.forEachIndexed { index, message -> out += slots[index]; out += message }
    out += slots[shown.size]
    return out
}

/**
 * Where a kept reply that recorded no time belongs among [shown]. A copy rebuilt from a saved row names that row, and Hermes' row ids grow with time, so it
 * stays where that row is; one whose turn the history no longer shows keeps the end, where it is judged against the newest turn (the rule for a copy with no
 * prompt row), so only a copy whose own turn is in the window moves.
 */
private fun untimedKeptPlace(shown: List<Message>, reply: Message): Int {
    val row = reply.id.removePrefix(UNCONFIRMED_HISTORY).takeIf { reply.id.startsWith(UNCONFIRMED_HISTORY) }
    val id = row?.toLongOrNull()?.takeIf { it > 0 }
    if (row == null) return shown.size
    shown.indexOfFirst { it.id == row }.takeIf { it >= 0 }?.let { return it }
    if (id != null) shown.indexOfFirst { (it.id.toLongOrNull() ?: 0L) > id }.takeIf { it >= 0 }?.let { return it }
    return shown.size
}

/** Every stop copy Hermes writes as an interrupted turn's text starts so (agent/turn_recovery.py, turn_api_error.py, turn_empty_response.py, turn_recovery_autorecover.py). */
private const val HERMES_STOP_COPY = "Operation interrupted"

/** A kept reply rebuilt from a saved row Hermes' history no longer returns; its id names that row (mergeChatProjection). */
private const val UNCONFIRMED_HISTORY = "unconfirmed-history:"

/** Hermes keeps a photo the owner sends in its own upload folder: ".../native-inputs/<hash>/upload_<id>.<image ending>". Only such a path is ever fetched for a thumbnail. */
private val ownUploadPath = Regex("""(?i)(?:^|[\\/])native-inputs[\\/][0-9a-f]{16,128}[\\/]upload_[A-Za-z0-9_-]{1,64}\.(?:png|jpe?g|webp|gif|heic|avif)$""")
private val localAbsolutePath = Regex("""^(?:[A-Za-z]:[\\/]|/(?![\\/]))""")
private val percentEscape = Regex("%[0-9A-Fa-f]{2}")
/**
 * A path under the chat's own folder, which Hermes joins to that folder. Not one that could leave it or name another computer: no leading separator or "~",
 * no ":" (file:, a drive), no "..", no percent escape (Hermes decodes a name it cannot find) and nothing in front that Hermes would strip.
 */
internal fun isChatFolderPath(path: String): Boolean {
    val first = path.firstOrNull() ?: return false
    if (path.length > 1024 || first in "\\/~" || first.isWhitespace() || Character.isSpaceChar(first)) return false
    return ':' !in path && path.none { it.isISOControl() } && !percentEscape.containsMatchIn(path) && path.split('/', '\\').none { part -> part.trim { it.isWhitespace() || Character.isSpaceChar(it) }.toString() == ".." }
}
internal fun isOwnUpload(path: String): Boolean {
    // A path on this Hermes computer only: a drive letter (no ":" after it) or one leading "/". Never a network path (\\host, //host, \\?\, file:), which would make Hermes reach out to a stranger's server.
    if (path.length > 1024 || !localAbsolutePath.containsMatchIn(path)) return false
    val afterDrive = if (path.startsWith("/")) path else path.substring(2)
    return ':' !in afterDrive && path.split('/', '\\').none { it == ".." } && ownUploadPath.containsMatchIn(path)
}
/** The most a thumbnail downloads; a bigger photo stays a file name. */
internal const val PHOTO_THUMBNAIL_BYTES = 6L * 1024 * 1024
private fun attachmentIsImage(attachment: JSONObject): Boolean = imageMimeType(attachment.string("mime")) ||
    attachment.string("name").substringAfterLast('.', "").lowercase() in setOf("png", "jpg", "jpeg", "webp", "gif", "heic", "avif")
/**
 * Each photo marker in a message with the typed attachment it stands for: the one with the same path, else the next image attachment that names no path.
 * A marker that is not an upload of Hermes stands for nothing, and so hides nothing.
 */
internal fun pairMediaWithAttachments(attachments: List<JSONObject>, media: List<AttachedMedia>): List<Pair<AttachedMedia, Int?>> {
    val taken = mutableSetOf<Int>()
    return media.map { shown ->
        if (!isOwnUpload(shown.path)) return@map shown to null
        val at = attachments.indices.firstOrNull { it !in taken && attachments[it].string("path") == shown.path }
            ?: attachments.indices.firstOrNull { it !in taken && attachments[it].string("path").isBlank() && attachmentIsImage(attachments[it]) }
        at?.let { taken += it }
        shown to at
    }
}

/** The header's second line: the chat's project, then what [chatHeaderSubtitle] says. Hermes status (thinking, typing, a call) takes the line over from the project. */
internal data class ChatHeaderLine(val project: String, val text: String)

internal fun chatHeaderLine(streaming: Boolean, hasReplyText: Boolean, inCall: Boolean, model: String, assistantChat: Boolean, project: String, liveLine: String = ""): ChatHeaderLine {
    val status = streaming || inCall
    val shown = if (status) "" else project.trim()
    // The project already names the chat's place, so the assistant tagline would only crowd it.
    return ChatHeaderLine(shown, if (shown.isNotBlank() && model.isBlank()) "" else chatHeaderSubtitle(streaming, hasReplyText, inCall, model, assistantChat, liveLine))
}

/** A small folder and the project's name, then the model: "[folder] Research · gpt-6-luna", one line that ellipsizes as a whole. */
@Composable private fun ChatHeaderSubtitle(line: ChatHeaderLine, modifier: Modifier = Modifier.fillMaxWidth()) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (line.project.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.FolderOpen, uiText("Project"), Modifier.size(12.dp), tint = muted)
            Text(line.project + if (line.text.isNotBlank()) "  ·  " + turnLineText(line.text) else "", Modifier.padding(start = 4.dp).testTag("chat-header-project"), style = MaterialTheme.typography.labelSmall, color = muted, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        else if (line.text.isNotBlank()) Text(turnLineText(line.text), Modifier.testTag("chat-header-subtitle"), style = MaterialTheme.typography.labelSmall, color = muted, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

/** [feedbackInsetPx] is the height of the notice the shell draws just above the composer (0 when none shows); the transcript makes room for it so it never covers the last row's buttons. */
@Composable fun ChatScreen(vm: BeaconViewModel, beacon: Boolean = false, onComposerHeight: (Int) -> Unit = {}, navigationBack: (() -> Unit)? = null, titleOverride: String? = null, feedbackInsetPx: Int = 0, beaconOpeningMarkVisible: Boolean = true) {
    val incognitoKeyboard by vm.incognitoKeyboard.collectAsStateWithLifecycle()
    val chat = vm.chat.collectAsStateWithLifecycle()
    val privateChat by remember(chat) { derivedStateOf { chat.value.privateChat } }
    IncognitoKeyboard(incognitoKeyboard || privateChat) {
        PrivatePageInMemory(vm, privateChat) {
            MessageMenuBackdrop { ChatScreenContent(vm, beacon, onComposerHeight, navigationBack, titleOverride, feedbackInsetPx, beaconOpeningMarkVisible) }
        }
    }
}

@Composable private fun ChatScreenContent(vm: BeaconViewModel, beacon: Boolean, onComposerHeight: (Int) -> Unit, navigationBack: (() -> Unit)?, titleOverride: String?, feedbackInsetPx: Int, beaconOpeningMarkVisible: Boolean) {
    val bot by vm.botMode.state.collectAsStateWithLifecycle()
    val observed = vm.chat.collectAsStateWithLifecycle()
    val sessionId by remember(observed) { derivedStateOf { observed.value.sessionId } }
    val profiles = vm.dataValue("navigation-profiles")?.rows("profiles").orEmpty()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val profile = vm.authenticatedScope()?.takeIf { sessionId.isNotBlank() && it.session == sessionId }?.profile ?: ui.profile
    val activeBot = bot.activeBot
    val assistantName = botChatName(activeBot?.profile, bot.sessionId, sessionId, namedProfiles(vm, profiles), activeBot?.title.orEmpty())
        ?: chatAgentName(profile, profiles, LocalAssistantName.current, preferences.assistantProfile)
    val wideDragDrop = currentWindowWidthDp() >= CHAT_MIN_WIDTH_DP
    CompositionLocalProvider(LocalAssistantName provides assistantName, LocalMessageTextScale provides messageTextScale(preferences.messageTextSize), LocalWideDragDrop provides wideDragDrop) { ChatScreenBody(vm, beacon, onComposerHeight, navigationBack, titleOverride, feedbackInsetPx, beaconOpeningMarkVisible) }
}

/** Which body the chat column is showing; the transcript's list state is hoisted, so it survives any swap. */
internal enum class ChatStage { Conversation, Call, CallChat, CallFailure }

private fun chatSceneOrder(stage: ChatStage): Int = when (stage) {
    ChatStage.Conversation -> 0
    ChatStage.Call -> 1
    ChatStage.CallChat -> 2
    ChatStage.CallFailure -> 3
}

internal fun chatSceneDirection(from: ChatStage, to: ChatStage): Int =
    if (chatSceneOrder(to) >= chatSceneOrder(from)) 1 else -1

/** The chat and call panes share this slot, so the single hoisted transcript is never mounted twice. */
internal fun chatSceneKey(stage: ChatStage, twoPane: Boolean): String = when {
    stage == ChatStage.Call && !twoPane -> "call"
    stage == ChatStage.CallFailure -> "call-failure"
    else -> "conversation"
}

/**
 * Everything the transcript folds. A stream token changes only live words, which are not here: the
 * saved turn is re-folded when one of these values changes, never because the live bubble moved.
 */
internal data class ChatTimelineInputs(
    val sessionId: String,
    val messages: List<Message>,
    val callMessages: List<CallTranscript>,
    val alerts: List<ChatAlert>,
    val queued: List<QueuedMessage>,
    val keptReplies: List<Pair<Message, String>>,
    val replacing: dev.hermes.android.BeaconViewModel.ReplacingTurn?,
)

internal fun chatTimelineInputs(state: ChatState, keptReplies: List<Pair<Message, String>>, replacing: dev.hermes.android.BeaconViewModel.ReplacingTurn?): ChatTimelineInputs =
    ChatTimelineInputs(state.sessionId, state.messages, state.callMessages, state.alerts, state.queued, keptReplies, replacing)

/** A row draws at its real height on the first frame: a warm prepared copy when current, else prepared on the spot. */
internal fun preparedForDisplay(prepared: PreparedMessage?, message: Message, body: String, title: String): PreparedMessage =
    prepared?.takeIf { it.message == message && it.body == body && it.title == title } ?: prepareMessage(message, body, title)

internal data class PreparedMessage(
    val message: Message, val body: String, val title: String, val parts: UserMessageParts,
    val pairedMedia: List<Pair<AttachedMedia, Int?>>, val history: HistoryAttachmentPresentation,
    val references: List<HistoryAttachmentReference>, val stopped: String?, val post: ChannelPost?,
    val displayText: String, val presentation: ChatPresentation, val outsideText: String, val table: Boolean, val plain: Boolean,
)

internal fun completedReplyIdAfter(messages: List<Message>, previousAssistantIds: Set<String>): String? {
    val newRows = messages.filter { it.role == "assistant" && it.transcriptKey !in previousAssistantIds }
    if (newRows.any { it.displayKind == "failed_turn" }) return null
    return newRows.lastOrNull { it.completion == null && it.displayKind.isBlank() && it.text.isNotBlank() }?.id
}

internal fun prepareMessage(message: Message, body: String, title: String): PreparedMessage {
    val parts = if (message.role == "user") splitAttachedMedia(body).let { UserMessageParts(it.text, (message.media + it.media).distinctBy { media -> media.path }) }
        else UserMessageParts(body, emptyList())
    val history = safeHistoryMessagePresentation(message.role, parts.text)
    val references = history.attachments.filterNot { reference ->
        reference.path.isNotBlank() && message.attachments.any { reference.path == it.string("ref_path").ifBlank { it.string("path") } }
    }
    val post = channelPost(message.displayKind, message.role, history.text)
    val displayText = post?.body ?: history.text
    val presentation = chatPresentation(message.role, displayText, if (title.isEmpty()) null else JSONObject().put("name", title), tools = message.tools)
    val own = isOwnMessage(message)
    val plain = isPlainChatText(displayText)
    if (!plain) prepareBubbles(listOf(displayText))
    return PreparedMessage(message, body, title, parts, pairMediaWithAttachments(message.attachments, parts.media), history,
        references, stoppedMessageMarker(message.role, message.text, message.interrupted), post, displayText, presentation,
        if (own) displayText else withFileNames(displayText, keepCode = true), !own && holdsTableText(displayText), plain)
}

@Composable private fun ChatSceneHandoffArrival(handoff: ChatSceneHandoff?, sessionId: String) {
    LaunchedEffect(handoff, sessionId) {
        val target = handoff ?: return@LaunchedEffect
        snapshotFlow { Triple(target.sessionId, target.move, target.toHeader) }.collect { (handoffSession, _, toHeader) ->
            if (!toHeader && handoffSession == sessionId) {
                // Let the newly selected header lay out once before the row hands its shared title and avatar over.
                withFrameNanos { }
                target.arrive(sessionId)
            }
        }
    }
}

@Composable private fun ChatHeaderSharedAvatar(
    handoff: ChatSceneHandoff?, sessionId: String, title: String, presence: BeaconPresence, activeHere: Boolean, assistantHere: Boolean, openingMarkVisible: Boolean,
) {
    val key = handoff?.headerKey(sessionId)
    // The app can open in any chat: until a History row hands its own avatar over, this one takes the opening's mark.
    val shared = if (handoff != null && key != null) Modifier.beaconShared(chatHistoryAvatarKey(key), visible = handoff.toHeader)
        // The header of the chat before the tapped one has no part in the move.
        else if (handoff?.awaiting() == true) Modifier
        else Modifier.beaconOpeningMark(openingMarkVisible)
    ChatHeaderAvatar(title, sessionId, presence, beacon = activeHere || assistantHere,
        modifier = if (handoff?.arriving(sessionId) == true) shared.alpha(0f) else shared)
}

@Composable private fun ChatHeaderSharedTitle(handoff: ChatSceneHandoff?, sessionId: String, title: String) {
    val key = handoff?.headerKey(sessionId)
    val shared = if (handoff != null && key != null) Modifier.beaconShared(chatHistoryTitleKey(key), visible = handoff.toHeader) else Modifier
    Text(if (handoff?.arriving(sessionId) == true) "" else plainTitle(title), shared.semantics { heading() }, style = MaterialTheme.typography.titleMedium.contentDirection(), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
}

@Composable private fun ChatScreenBody(vm: BeaconViewModel, beacon: Boolean, onComposerHeight: (Int) -> Unit, navigationBack: (() -> Unit)?, titleOverride: String?, feedbackInsetPx: Int, beaconOpeningMarkVisible: Boolean) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    LaunchedEffect(ui.origin, ui.owner, ui.profile) { vm.loadGlances() }
    // One record at a time: a write of any other leaves the messages alone.
    val crons = vm.dataValue("crons")
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val catalogKind by vm.catalog.collectAsStateWithLifecycle()
    val workingChats by vm.workingChats.collectAsStateWithLifecycle()
    val observed = vm.chat.collectAsStateWithLifecycle()
    val noPlan = remember { ChatPlan() }
    val chatState by remember(observed) { derivedStateOf(structuralEqualityPolicy()) {
        val state = observed.value
        val pending = vm.pendingTimelineCopy(state)
        state.copy(liveText = "", liveReasoning = "", plan = noPlan, queued = if (pending == null) state.queued else state.queued + pending)
    } }
    val hasLiveReply by remember(observed) { derivedStateOf { observed.value.liveText.isNotBlank() || observed.value.liveSealed.any { it.isNotBlank() } } }
    val hasLiveReasoning by remember(observed) { derivedStateOf { observed.value.liveReasoning.isNotBlank() } }
    val securePrompt by vm.securePrompt.collectAsStateWithLifecycle()
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected) {
        if (ui.connected) {
            vm.ensureLoaded("crons", "/api/crons")
            vm.ensureLoaded("task-capabilities", "/api/plugins/beacon/mobile/tasks/capabilities")
        }
    }
    // Not tied to `ui.connected`: a moment without Hermes must not take the sheet (and what was typed in it) away; a Continue then says it could not be sent.
    securePrompt?.takeIf { it.scope.session == chatState.sessionId && it.scope.copy(session = "") == vm.client?.scope }
        ?.let { NativeServerSecurePrompt(vm, it) }
    val composerDraft by vm.composer.collectAsStateWithLifecycle()
    // fixrev-menu part 5 (UX-REVIEW-FINAL-129 P1-3): a Try again / Edit on its way in this chat.
    val replacingTurn by vm.replacing.collectAsStateWithLifecycle()
    val inPlace = replacingTurn?.takeIf { it.scope.session == chatState.sessionId }
    // Saved call turns and alerts sit among the messages by the time they happened. The kept replies
    // are raw's only part of this fold; keeping them in their own remember means a snapshot that
    // replaces raw's identity (but not its rows) leaves the timeline key equal.
    // Parsed once per saved page, for every reader below.
    val messageRows = remember(chatState.raw) { chatState.raw.rows("messages") }
    val keptReplies = remember(chatState.raw, chatState.sessionId) {
        chatState.raw.rows("_unconfirmed_replies").mapIndexed { index, row ->
            Message.from(row, index, chatState.sessionId) to dev.hermes.android.keptTurnPrompt(row, messageRows).takeIf { row.string("_history_row_id").isBlank() }.orEmpty()
        }
    }
    val locale = uiLocale()
    val olderState by vm.olderTranscript.collectAsStateWithLifecycle()
    // Its rows were written in the language of their read: after a change of language they are read again.
    val older = olderState?.takeIf { it.locale == locale && it.scope == vm.authenticatedScope() && it.scope.session == chatState.sessionId &&
        it.joins(dev.hermes.android.data.historyWindowBoundary(chatState.raw), chatState.raw.string("stored_session_id")) }
    val olderCount = older?.size ?: 0
    val olderStatus = older?.let { it.loading || it.failed } == true
    val captionRevision = older?.captionRevision
    val olderOffset = olderCount + if (olderStatus) 1 else 0
    val insideCalls = older?.insideCalls.orEmpty()
    val timelineInputs = chatTimelineInputs(chatState, keptReplies, inPlace).let { inputs ->
        if (insideCalls.isEmpty()) inputs else inputs.copy(callMessages = remember(inputs.callMessages, insideCalls) {
            (inputs.callMessages + insideCalls).distinctBy { it.eventId }.sortedBy { it.at.takeIf { at -> at > 0L } ?: Long.MAX_VALUE }
        })
    }
    val messages = remember(timelineInputs, older, olderCount) {
        val native = replacingTranscript(dev.hermes.android.foldRepeatedFinal(visibleTranscriptMessages(timelineInputs.messages)), timelineInputs.replacing, timelineInputs.replacing?.standsIn(timelineInputs.queued) == true)
        val inputs = dev.hermes.android.chatTimelineMessages(native, timelineInputs.queued)
        val withKept = placeKeptReplies(inputs, timelineInputs.keptReplies)
        val calls = timelineInputs.callMessages.filterNot { event -> callTranscriptCallId(event.eventId)?.let { older?.index("call:$it") } != null }
        dev.hermes.android.voice.interleaveCallMessages(
            dev.hermes.android.voice.interleaveCallMessages(withKept, calls.map { Message("call:${it.eventId}", it.role, it.text, sessionId = timelineInputs.sessionId, recordedAt = it.at) }),
            timelineInputs.alerts.map { Message("alert:${it.noticeId}", "assistant", it.text, sessionId = timelineInputs.sessionId, recordedAt = it.createdAt) },
        )
    }
    val alertsByMessageId = remember(chatState.alerts) { chatState.alerts.associateBy { "alert:${it.noticeId}" } }
    val keptRows = remember(chatState.raw) { chatState.raw.rows("_unconfirmed_replies").associateBy { it.string("id") } }
    val callTranscriptGroups = remember(timelineInputs.callMessages) { groupCallTranscriptEvents(timelineInputs.callMessages) }
    val callIdByMessageId = remember(messages) {
        messages.mapNotNull { message ->
            message.id.takeIf { it.startsWith("call:") }?.removePrefix("call:")
                ?.let(::callTranscriptCallId)?.let { message.id to it }
        }.toMap()
    }
    val firstCallMessageIdByCallId = remember(callIdByMessageId) {
        callIdByMessageId.entries.map { (messageId, callId) -> callId to messageId }.distinctBy { it.first }.toMap()
    }
    val callGroupByFirstMessageId = remember(callTranscriptGroups, firstCallMessageIdByCallId) {
        callTranscriptGroups.mapNotNull { group -> firstCallMessageIdByCallId[group.callId]?.let { it to group } }.toMap()
    }
    // Branch keep_count counts Hermes rows, hidden steering rows included.
    val transcriptIndex = remember(chatState.messages) { chatState.messages.withIndex().associate { it.value.id to it.index } }
    // Row 185: a row's stored text is found by its own id, never by position, so one row never shows another's result.
    val historyRowsById = remember(chatState.raw) { messageRows.withIndex().associate { (at, row) -> messageRowId(row, at) to row } }
    // The saved messages of the turn the chat shows running (Stop's own signal): their tool calls that have no result read Running, not "No result recorded".
    val runningTurnIds = remember(chatState.messages, chatState.streamId, chatState.queued) { runningTurnMessageIds(chatState.messages, chatState.streamId.isNotBlank(), chatState.queued) }
    // The same object until the chat changes, so a redraw of this body does not reach the rows.
    val chat = remember(chatState, messages) { chatState.copy(messages = messages) }
    val newestFailedId = remember(messages) { newestFailedTurnId(messages) }
    // Item 169: a pick that died in "Preparing…" returns here as "Attach again" when its own chat opens.
    LaunchedEffect(chat.sessionId, chat.projectionReady) { if (chat.projectionReady) { vm.restorePreparingPicks(); vm.deliverShared(open = false) } }
    val chatScope = (vm.pcScope() ?: Scope(ui.origin, ui.owner, ui.profile)).session(chat.sessionId)
    val foldedToolResults = remember(chat.raw, chat.messages) { foldToolResults(messageRows, chat.messages) }
    val messageSources by key(chat.sessionId) {
        produceState<Map<String, List<SearchSource>>>(emptyMap(), chat.messages, foldedToolResults, runningTurnIds) {
            value = withContext(Dispatchers.Default) { searchSourcesByMessage(chat.messages, foldedToolResults.byCallId, runningTurnIds) }
        }
    }
    val translateText = uiTextLookup()
    val toolResultTitles = remember(chat.raw, locale, translateText) { toolResultTitles(messageRows, translateText) }
    val failureBodies = remember(messages) { messages.filter { it.displayKind == "failed_turn" }.associate { it.id to it.text } }
    val prepared by produceState<Map<String, PreparedMessage>>(emptyMap(), messages, toolResultTitles, failureBodies, locale) {
        val previous = value
        value = withContext(Dispatchers.Default) {
            buildMap {
                messages.forEachIndexed { index, message ->
                    if (index % 64 == 0) coroutineContext.ensureActive()
                    val body = failureBodies[message.id]?.let(translateText) ?: message.text
                    val title = toolResultTitles[message.id].orEmpty()
                    put(message.id, previous[message.id]?.takeIf { it.message == message && it.body == body && it.title == title }
                        ?: prepareMessage(message, body, title))
                }
            }
        }
    }
    val call by vm.app.calls.state.collectAsStateWithLifecycle()
    val failedHere = call.failedCallConversation(call.callId)?.let { it == vm.authenticatedScope() } == true
    LaunchedEffect(call.callId, call.failureReason) {
        if (call.failedCallConversation(call.callId)?.let { it != vm.authenticatedScope() } == true) vm.openFailedCallOnce(call.callId)
    }
    val handoff by vm.voiceHandoff.collectAsStateWithLifecycle()
    val pendingVoiceCall by vm.voiceCallRequest.collectAsStateWithLifecycle()
    if(handoff?.scope==vm.authenticatedScope()&&handoff?.targetCall?.isBlank()==true) AlertDialog(
        onDismissRequest=vm::cancelVoiceHandoff,
        title={Text(uiText("Switching voice…"))},
        text={Column(verticalArrangement=Arrangement.spacedBy(12.dp)) { GoldThread(true, Modifier.fillMaxWidth());Text(uiText("Reconnecting the call…")) }},
        confirmButton={TextButton(vm::cancelVoiceHandoff) { Text(uiText("Stop")) }})
    val side by vm.side.collectAsStateWithLifecycle()
    val commandReport by vm.commandReport.collectAsStateWithLifecycle()
    val globalPause by vm.globalPause.collectAsStateWithLifecycle()
    val settings = LocalBeaconSettings.current
    val ready = !beacon || vm.isBeaconConversation()
    val cachedComposerReady = beacon && vm.cachedBeaconDraftReady()
    // Keep the verified chat and its draft on screen while the live read runs or needs a retry.
    val keptBeaconChat = beacon && !ready && (cachedComposerReady ||
        ui.beaconOpening && ui.beaconError.isBlank() && vm.isBeaconConversation(whileOpening = true))
    val beaconOpeningShown = beaconOpeningSkeletonShown(beacon, ready, ui.beaconOpening, ui.beaconError) && !keptBeaconChat
    // The phone has no handle yet: the composer draws at the tap and the chat it becomes is looked up behind it.
    val beaconComposerOnly = beacon && !ready && ui.beaconComposer && ui.beaconError.isBlank() && !keptBeaconChat
    val proactiveScope = (vm.pcScope() ?: Scope(ui.origin, ui.owner, ui.profile)).copy(profile = preferences.assistantProfile, session = "")
    val proactiveKey = proactiveSettingsKey(proactiveScope)
    val configuredAssistant = ui.profile == preferences.assistantProfile
    val proactive = vm.dataValue(proactiveKey).takeIf { configuredAssistant }
    val proactiveLoaded = proactiveSettingsKnown(proactive)
    val proactiveEnabled = proactiveLoaded && proactive?.optBoolean("enabled") == true
    val pluginStatus = ui.bootstrap.optJSONObject("optional_features")?.optString("plugin").orEmpty()
    val missingPluginShown = beacon && (pluginStatus == "absent" || proactive?.optBoolean("_pluginUpdateRequired") == true)
    val proactiveContext = LocalContext.current.applicationContext
    val promptMemory by remember(proactiveContext) {
        proactiveContext.preferences.data.map { values ->
            val saved = values[dev.hermes.android.proactivePromptDismissedKey]?.let { runCatching { JSONObject(it) }.getOrNull() }
            saved?.string("state").orEmpty() to saved?.string("dismissed").orEmpty()
        }
    }.collectAsStateWithLifecycle(initialValue = null as Pair<String, String>?)
    val promptText = when {
        !proactiveLoaded || pluginStatus != "available" -> ""
        !proactiveEnabled -> assistantText("Let Beacon tell you what needs you")
        else -> ""
    }
    val promptSignature = when {
        !proactiveLoaded -> ""
        !proactiveEnabled -> "${proactiveScope.key}|off"
        else -> "${proactiveScope.key}|on"
    }
    val promptDismissed = promptMemory?.let { it.first == promptSignature && it.second == promptSignature } == true
    val showProactivePrompt = !call.active && beacon && ui.tab == "Beacon" && pluginStatus == "available" && promptMemory != null && promptText.isNotBlank() && !promptDismissed
    var proactiveTurningOn by remember(promptSignature) { mutableStateOf(false) }
    var proactiveFailure by remember(promptSignature) { mutableStateOf("") }
    val canonical = ready && chat.sessionId.isNotBlank()
    val permanentBotChat = ui.botModeEnabled && ui.tab == "More" && ui.morePage == "Bots"
    val activeHere = call.active && call.conversationScope == vm.authenticatedScope()
    // Item 434 (owner, 15 Dec 2026; Images #8/#9): the assistant's own chat, drawn in the plain tab (a restore, or a path that did
    // not route it to Beacon). Its header names it after the assistant with the Beacon mark, never with Hermes' auto title.
    val assistantHere = !beacon && !activeHere && opensAssistantChat(chat.sessionId, ui.assistantSessionId, ui.sessions, preferences.assistantProfile, ui.profile)
    val callHistoryClient = vm.client
    val callHistoryScope = vm.authenticatedScope()?.copy(session = "")
    val callGroupIds = remember(chatState.callMessages) { chatState.callMessages.mapNotNull { callTranscriptCallId(it.eventId) }.distinct() }
    val savedCallHistory = remember(callHistoryClient, callHistoryScope, chat.sessionId) {
        callHistoryScope?.let { scope -> vm.screens.exact(scope, CALL_HISTORY_KEY)?.value }
    }
    var callHistory by remember(callHistoryClient, callHistoryScope, chat.sessionId) { mutableStateOf(savedCallHistory) }
    val openRow = remember(ui.sessions, chat.sessionId, ui.profile) { openRowForChat(ui.sessions, chat.sessionId, ui.profile) }
    val historyCalls = remember(callHistory) { callHistory?.rows("calls").orEmpty().mapNotNull(CallHistoryEntry::from) }
    val callEntries = remember(historyCalls, chat.sessionId, openRow) {
        historyCalls.filter { callIsInChat(it.conversationId, chat.sessionId, openRow) }.associateBy { it.id }
    }
    // Missed and failed calls without a word: rows of the list only, so everything that reads the messages is as if they were not there.
    val silentCalls = remember(historyCalls, callTranscriptGroups, chat.sessionId, openRow, older, olderCount, captionRevision) {
        wordlessCalls(historyCalls, { callIsInChat(it, chat.sessionId, openRow) }, callTranscriptGroups.map { it.callId }, older)
            .associateBy { "call:${it.id}" }
    }
    val callsRead = chatTranscriptShown(chat) && (callGroupIds.isNotEmpty() || voiceCallsOffered(ui.bootstrap))
    var callbackRows by remember(callHistoryClient, callHistoryScope, chat.sessionId) {
        mutableStateOf(if (CallHistoryMemory.hasPage(callHistoryScope)) CallHistoryMemory.callbacks(callHistoryScope) else pendingCallbacks(savedCallHistory))
    }
    val currentCallbackRows = remember(callbackRows, chat.sessionId, openRow) {
        callbackRows.filter { callIsInChat(it.conversationId, chat.sessionId, openRow) }
    }
    LaunchedEffect(callHistoryClient, callHistoryScope, chat.sessionId, callGroupIds, call.endedAt, callsRead) {
        if (callHistoryClient == null || callHistoryScope == null || !callsRead) return@LaunchedEffect
        val kept = vm.screens.exact(callHistoryScope, CALL_HISTORY_KEY)?.value
        if (kept != null && CallHistoryMemory.readJustNow(callHistoryScope, call.endedAt) && savedPageServes(kept, chat.privateChat, callGroupIds)) {
            callHistory = kept
            return@LaunchedEffect
        }
        val response = try {
            val client = callHistoryClient.detached()
            try {
                client.get(CALL_HISTORY_PATH, mapOf("profile" to callHistoryScope.profile, "limit" to "50"))
            } finally { client.closeNative() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return@LaunchedEffect
        }
        if (vm.client !== callHistoryClient || vm.authenticatedScope()?.copy(session = "") != callHistoryScope || vm.chat.value.sessionId != chat.sessionId) return@LaunchedEffect
        val page = callHistoryPage(response)
        vm.keepScreen(callHistoryScope, CALL_HISTORY_KEY, page)
        CallHistoryMemory.remember(callHistoryScope, page.rows("calls").mapNotNull(CallHistoryEntry::from),
            page.string("next").ifBlank { null }, pendingCallbacks(page))
        callHistory = page
        callbackRows = pendingCallbacks(response)
    }
    val scope = rememberCoroutineScope()
    // A tap on Important or Not important opens the rule sheet for that alert; the choice is sent from there.
    var emailRule by rememberSaveable(chat.sessionId) { mutableStateOf<EmailRuleRequest?>(null) }
    EmailRuleSheetHost(
        emailRule,
        fetch = { request -> fetchEmailRuleSuggestion(vm.client ?: throw IllegalStateException("Reconnect first."), ui.profile, request) },
        send = { request, rule ->
            val client = vm.client ?: throw IllegalStateException("Reconnect first.")
            if (request.ruleId != null) {
                val text = rule ?: throw IllegalStateException("Missing rule")
                sendMatchedRule(client, ui.profile, request.ruleId, text)
                proactive?.let { vm.storeData(proactiveKey, proactiveRuleTextEdited(it, request.ruleId, text)) }
            } else sendEmailChoice(client, ui.profile, request, rule)
        },
        onChosen = { request -> if (request.ruleId == null) vm.alertChosen(chatScope, request.noticeId, request.verdict); emailRule = null },
        onDismiss = { _ -> emailRule = null },
    )
    LaunchedEffect(promptSignature, promptText, promptMemory) {
        if (pluginStatus == "available" && promptSignature.isNotBlank() && promptText.isBlank() && promptMemory?.let { it.first != promptSignature } == true)
            vm.rememberProactivePrompt(promptSignature, dismissed = false)
    }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, ui.tab, preferences.assistantProfile, pluginStatus) {
        if (beacon && ui.tab == "Beacon" && ui.connected && ui.profile == preferences.assistantProfile && pluginStatus == "available") {
            val source = vm.client ?: return@LaunchedEffect
            val profile = preferences.assistantProfile
            if (!proactiveSettingsKnown(vm.data.value[proactiveKey])) vm.storeData(proactiveKey, JSONObject().put("_loading", true))
            try {
                val response = readProactiveSettings(source, profile, proactiveKey)
                if (response != null && vm.client === source && vm.client?.scope?.origin == ui.origin && vm.client?.scope?.owner == ui.owner && vm.preferences.value.assistantProfile == profile)
                    vm.storeData(proactiveKey, response)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (vm.client === source && vm.client?.scope?.origin == ui.origin && vm.client?.scope?.owner == ui.owner && vm.preferences.value.assistantProfile == profile)
                    vm.storeData(proactiveKey, proactiveAfterFailure(vm.data.value[proactiveKey], error, "Hermes couldn't load this. Try again."))
            }
        }
    }
    var menu by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    var moreMenu by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    var muteMenu by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    var threadPosts by remember(chat.sessionId) { mutableStateOf(false) }
    // Row 110: a "Post here" preset hands the new thread to its schedule form once the chat is ready.
    var threadPreset by remember(chat.sessionId) { mutableStateOf<ThreadPostPreset?>(null) }
    val pendingThreadPreset by vm.threadPreset.collectAsStateWithLifecycle()
    LaunchedEffect(chat.sessionId, ready, pendingThreadPreset) {
        if (!ready || chat.sessionId.isBlank()) return@LaunchedEffect
        val preset = vm.consumeThreadPreset(chat.sessionId)
        if (preset != null) { threadPreset = preset; threadPosts = true }
    }
    var activitySheet by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    val backgroundStops = remember(vm) { BackgroundStopQueue(vm.viewModelScope) }
    val activityPanelReady = ready || keptBeaconChat
    val activityScope = vm.authenticatedScope()?.takeIf { it.session == chat.sessionId && it.session.isNotBlank() &&
        it.origin == ui.origin && it.owner == ui.owner && it.profile == ui.profile }
    var controlBusy by remember(activityScope) { mutableStateOf(false) }
    var controlFailure by remember(activityScope) { mutableStateOf(false) }
    var liveBackgroundActivity by remember(activityScope) { mutableStateOf<BackgroundActivitySummary?>(null) }
    val warmBackgroundActivity = remember(activityScope) { activityScope?.let(::cachedBackgroundActivity) }
    val savedBackgroundActivity = warmBackgroundActivity ?: activityScope?.let { viewed ->
        chat.backgroundActivity?.takeIf { it.scopeKey == viewed.key }
    }
    val liveActivity = liveBackgroundActivity
    val backgroundActivity = if (chat.confirmedDeleted) null else
        liveActivity?.takeIf { it.available || it.items.isNotEmpty() } ?: savedBackgroundActivity?.visible()?.let { cached ->
            if (liveActivity == null) cached else cached.copy(available = false, checking = liveActivity.checking)
        } ?: liveActivity
    val stopBackground: suspend (BackgroundActivityItem) -> String? = { item ->
        val source = vm.client
        val viewed = activityScope
        if (source == null || viewed == null || vm.client?.scope != viewed.copy(session = "")) backgroundStopFailureMessage(item) else {
            val outcome = stopBackgroundActivity(source, ui.profile, chat.sessionId, item, backgroundActivity ?: BackgroundActivitySummary())
            if (vm.client === source && vm.authenticatedScope() == viewed && vm.chat.value.sessionId == viewed.session) outcome.activity?.let { current ->
                liveBackgroundActivity = current
                cachedBackgroundActivity(viewed)?.let { vm.saveBackgroundActivity(viewed, it) }
            }
            outcome.failure.ifBlank { null }
        }
    }
    val helperTail: suspend (BackgroundActivityItem) -> JSONObject? = { item ->
        val source = vm.client; val viewed = activityScope; val current = backgroundActivity
        if (source == null || viewed == null || current == null || vm.authenticatedScope() != viewed) null
        else helperActivityRequest(source, ui.profile, current, item)
    }
    val helperSteer: suspend (BackgroundActivityItem, String) -> Boolean = { item, text ->
        val source = vm.client; val viewed = activityScope; val current = backgroundActivity
        if (source == null || viewed == null || current == null || vm.authenticatedScope() != viewed) false
        else helperActivityRequest(source, ui.profile, current, item, text)?.string("status") == "queued"
    }
    val openHelper: suspend (BackgroundActivityItem, String?) -> JSONObject? = { item, cursor ->
        val source = vm.client; val viewed = activityScope; val current = backgroundActivity
        if (source == null || viewed == null || current == null || vm.authenticatedScope() != viewed) null
        else helperTranscriptRequest(source, ui.profile, current, item, cursor)
    }
    val turnActivityUnavailable = backgroundActivity?.unavailableStatus()
    fun turnActivityAt(index: Int) = rowTurnActivity(backgroundActivity?.items.orEmpty(), messageRows, index)
    val activityRefresh = remember(ui.origin, ui.owner, ui.profile, chat.sessionId) { BackgroundActivityRefresher() }
    val openActivity: () -> Unit = { if (vm.workbench.room) vm.workbench.showJobs(all = false) else activitySheet = true }
    val activityShown = activitySheet || vm.workbench.room && vm.workbench.jobs != null
    LaunchedEffect(activityShown, activityRefresh) { if (activityShown) activityRefresh.request(reads = BackgroundReads(false, true)) }
    LaunchedEffect(chat.streamId) { requestBackgroundReattach(activityRefresh, chat.streamId) }
    LaunchedEffect(activityScope, activityRefresh) {
        vm.backgroundActivityChanges.collect { if (it == activityScope) activityRefresh.request(afterRead = true) }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(activityScope, lifecycle) {
        val viewed = activityScope ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            launch {
                vm.backgroundHelperEvents.collect { (scope, event) ->
                    if (scope == viewed && vm.authenticatedScope() == viewed) {
                        val previous = liveBackgroundActivity ?: cachedBackgroundActivity(viewed)?.activity ?: BackgroundActivitySummary(available = false)
                        liveBackgroundActivity = recordBackgroundHelperEvent(backgroundActivityMemory(viewed), viewed, previous, event) { activityRefresh.request(afterRead = true, reads = it) }
                    }
                }
            }
            launch {
                vm.backgroundProcessChanges.collect { if (it == viewed) activityRefresh.request(afterRead = true, reads = BackgroundReads(false, true)) }
            }
        }
    }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, chat.sessionId, chat.confirmedDeleted, lifecycle) {
        if (ui.connected && chat.sessionId.isNotBlank() && !chat.confirmedDeleted) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // The read decrypts the saved device identity, so it runs off the main thread.
            while (true) { withContext(Dispatchers.Default) { vm.refreshSecurePrompt() }; delay(1000) }
        }
    }
    val currentSavedActivity by rememberUpdatedState(savedBackgroundActivity)
    val unreachable by dev.hermes.android.data.HermesReach.origins.collectAsStateWithLifecycle()
    val activityReconnecting = !ui.connected && (ui.loading || ui.restoringSession || ui.origin in unreachable)
    LaunchedEffect(activityScope, ui.connected, activityReconnecting, ready, chat.confirmedDeleted, lifecycle) {
        val viewed = activityScope?.takeUnless { chat.confirmedDeleted } ?: return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (liveBackgroundActivity?.available != false)
                (cachedBackgroundActivity(viewed) ?: currentSavedActivity)?.let { liveBackgroundActivity = it.visible() }
            // The read below is the fresh one this screen (or a restored open sheet) needs; an earlier request is redundant.
            activityRefresh.drain()
            val backgroundPollClock = BackgroundActivityPollClock()
            pollBackgroundActivity(
                viewed.profile, viewed.session,
                client = { vm.client?.takeIf { vm.ui.value.connected && it.scope == viewed.copy(session = "") } },
                isCurrent = { vm.authenticatedScope() == viewed && vm.chat.value.sessionId == viewed.session && !vm.chat.value.confirmedDeleted },
                update = { result ->
                    liveBackgroundActivity = reconcileBackgroundActivity(liveBackgroundActivity ?: currentSavedActivity?.activity ?: BackgroundActivitySummary(), result)
                },
                pause = { retrySoon ->
                    backgroundPollClock.pause(retrySoon, {
                        val activity = liveBackgroundActivity
                        backgroundTimedReads(activity, vm.chat.value.streamId.isNotBlank(),
                            activitySheet || vm.workbench.room && vm.workbench.jobs != null || (activity?.processes ?: 0) > 0)
                    }, activityRefresh)
                },
                refresher = activityRefresh,
                expectedScope = viewed,
                restored = { currentSavedActivity },
                confirmed = { vm.saveBackgroundActivity(viewed, it) },
                reads = { requested -> backgroundPollClock.reads(requested) },
                reconnecting = { activityReconnecting },
            )
        }
    }
    var composerDetails by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    var projects by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    if (projects && !chat.confirmedDeleted) ChatProjectPicker(vm, chat.sessionId, onDismiss = { projects = false })
    // The chat menu offers Add to or Remove from its project at once, without a loading step.
    // Read again once a send from here has landed: before its first message Hermes has no row for a new chat, so the answer was
    // "no project". An accepted send sets a stream; one whose outcome was unknown is settled from history, so both count.
    var sentHere by remember(chat.sessionId) { mutableStateOf(false) }
    LaunchedEffect(chat.streamId, chat.uncertain) { if (chat.streamId.isNotBlank() || chat.uncertain.isNotBlank()) sentHere = true }
    val chatSaved = sentHere && messages.isNotEmpty()
    LaunchedEffect(chat.sessionId, ui.connected, chatSaved, chat.confirmedDeleted) {
        if (chat.sessionId.isNotBlank() && ui.connected && !chat.confirmedDeleted) vm.loadConversationProject(chat.sessionId, force = chatSaved, quiet = true)
    }
    var search by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf("") }
    var showSearch by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    // An open find bar restored to a fresh composition has no scene trail yet; this keeps Back closing it in that one case.
    val findSceneInitialOpen = remember { canonical && showSearch }
    val pendingFind by vm.pendingFind.collectAsStateWithLifecycle()
    // Row 107: a History search hit hands its query to this chat's Find bar, consumed once the chat is ready. It is read by History's rule until he edits it.
    var handedFind by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf("") }
    LaunchedEffect(chat.sessionId, ui.profile, ready, chat.projectionReady, pendingFind) {
        if (!ready || !chat.projectionReady || chat.sessionId.isBlank()) return@LaunchedEffect
        val handed = vm.consumePendingFind(chat.sessionId, ui.profile)
        if (handed != null) { search = handed; handedFind = handed.trim(); showSearch = true }
    }
    val searchFocusRequester = remember { FocusRequester() }
    val promptScope = vm.authenticatedScope()?.takeIf { it.copy(session = "") == vm.client?.scope }
    val questionId = chat.clarification?.let { it.string("clarify_id", it.string("id")) }.orEmpty()
    var lastQuestion by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf("") }
    val draftQuestion = questionId.ifBlank { lastQuestion.takeUnless { id -> chat.endedPrompts.any { it.first == id } }.orEmpty() }
    SideEffect { lastQuestion = draftQuestion }
    var questionAnswers by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId, draftQuestion,
        stateSaver = androidx.compose.runtime.saveable.mapSaver<Map<String, String>>(save = { it }, restore = { saved -> saved.mapValues { it.value as String } })) { mutableStateOf(emptyMap<String, String>()) }
    val findQuery = search.trim()
    val handedOver = findQuery == handedFind
    val uiWords = uiTextLookup()
    // Find keeps the whole transcript: matches are highlighted and stepped through, never filtered.
    val visibleBase = remember(messages, foldedToolResults, callIdByMessageId, firstCallMessageIdByCallId) {
        messages.withIndex().filter { (_, message) ->
            val callId = callIdByMessageId[message.id]
            (callId == null || firstCallMessageIdByCallId[callId] == message.id) && message.id !in foldedToolResults.foldedMessageIds
        }.let(::mergeToolOnlyRuns).map { it.index to it.value }
    }
    val fallbackByAnchor = remember(visibleBase, chatState.learningNotes) { dev.hermes.android.fallbackReplies(visibleBase, chatState.learningNotes) }
    val visibleMessages = remember(visibleBase, chatState.learningNotes, fallbackByAnchor, silentCalls) {
        fun settlesAFallback(note: dev.hermes.android.LearningNote): Boolean {
            val anchor = dev.hermes.android.learningAnchor(visibleBase, note.at)
            return dev.hermes.android.fallbackReply(note) != null && visibleBase.getOrNull(anchor)?.second?.id?.let { it in fallbackByAnchor } == true
        }
        // A card the owner put away stays saved but is never drawn again.
        val notes = chatState.learningNotes.filterNot { note -> dev.hermes.android.noteDecision(note) == "dismissed" || settlesAFallback(note) }
        withWordlessCalls(dev.hermes.android.interleaveLearningNotes(visibleBase, notes).map { IndexedValue(it.first, it.second) }, silentCalls.values)
    }
    val learnedByMessage = remember(visibleMessages) { dev.hermes.android.learnedByOutcomeMessage(visibleMessages.map { it.value }) }
    val scheduleJobs = remember(crons) { crons?.rows("jobs").orEmpty() }
    val scheduledPostJobs = remember(visibleMessages, scheduleJobs) {
        dev.hermes.android.newestScheduledPostJobs(visibleMessages.map { it.value }, scheduleJobs)
    }
    val newestCronPostId = remember(messages) {
        messages.lastOrNull { it.completion?.kind == "cron" }?.id.orEmpty()
    }
    var lastCronPostId by remember(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf<String?>(null) }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, chat.sessionId, ui.connected, newestCronPostId, lifecycle) {
        if (lastCronPostId == null) { lastCronPostId = newestCronPostId; return@LaunchedEffect }
        if (!ui.connected || newestCronPostId.isBlank() || newestCronPostId == lastCronPostId) return@LaunchedEffect
        val newest = newestCronPostId
        refreshSchedulesWhileResumed(lifecycle) { vm.load("crons", "/api/crons", quiet = true) }
        lastCronPostId = newest
    }
    // One entrance per live row for the life of this chat screen, even if the row scrolls away and back.
    val arrivalPlayed = remember(chat.sessionId) { mutableSetOf<String>() }
    // Ids of the rows that match, oldest first; a call card matches through any of its lines.
    // The whole chat is read for them, so off the main thread; with the words they answer, so the hits before them, their count and the step stay until then.
    val foundHits = key(ui.origin, ui.owner, ui.profile, chat.sessionId) {
        produceState<ChatFindResult?>(null, findQuery, visibleMessages, foldedToolResults, callIdByMessageId, callTranscriptGroups, older, captionRevision, handedOver, uiWords, prepared) {
            value = if (findQuery.isBlank()) null else withContext(Dispatchers.Default) {
                val searched = if (older == null) callTranscriptGroups else callTranscriptGroups.map { group ->
                    group.copy(lines = older.callLines(group.callId, group.lines))
                }
                buildChatFindResult(
                    visibleMessages, foldedToolResults.byCallId, callIdByMessageId, searched,
                    findQuery, handedOver, prepared, toolResultTitles, uiWords,
                )
            }
        }.value
    }
    val olderHits by produceState<ChatFindResult?>(null, older, olderCount, older?.cursor, captionRevision, findQuery, handedOver, uiWords) {
        value = if (older == null || findQuery.isBlank()) null else {
            val rows = older.searchSnapshot()
            withContext(Dispatchers.Default) {
                buildChatFindResult(rows.mapIndexed { index, row -> IndexedValue(index, row.message) },
                    buildMap { rows.distinctBy { it.tools }.forEach { putAll(it.tools) } },
                    rows.mapNotNull { row -> row.call?.let { row.message.id to it.callId } }.toMap(), rows.mapNotNull { it.call }, findQuery, handedOver,
                    rows.mapNotNull { row -> row.prepared?.let { row.message.id to it } }.toMap(), rows.associate { it.message.id to it.title }, uiWords)
            }
        }
    }
    val findAnswer = foundHits.takeIf { findQuery.isNotBlank() }
    val pastAnswer = olderHits?.takeIf { older != null && it.query == findAnswer?.query }
    val pastMatches = pastAnswer?.ids.orEmpty()
    val pastMatchIndex = remember(pastMatches) { pastMatches.withIndex().associate { it.value to it.index } }
    val findMatches = findAnswer?.ids.orEmpty()
    val findMatchSet = remember(findMatches) { findMatches.toSet() }
    val matchCount = findMatches.size + pastMatches.size
    // 0 is the newest match, as in Telegram; Up steps to older ones.
    var foundAt by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId, findAnswer?.query ?: findQuery) { mutableStateOf("" to 0) }
    val shownPosition = pastMatchIndex[foundAt.first]?.let { matchCount - 1 - it }
        ?: if (foundAt.first in findMatchSet) findPosition(findMatches, foundAt) else foundAt.second.coerceIn(0, (matchCount - 1).coerceAtLeast(0))
    val currentMatchId = if (shownPosition < findMatches.size) findMatches[findMatches.lastIndex - shownPosition]
        else pastMatches.getOrNull(matchCount - 1 - shownPosition)
    val dayStarts = remember(visibleMessages, locale) { messageDayStarts(visibleMessages.filter { it.value.displayKind != "learning" }.map { it.value.id to it.value.recordedAt }, locale = locale) }
    val firstDatedNewest = dayStarts.keys.firstOrNull()
    val sameJoinDay = older?.lastDay != null && older.lastDay == dayStarts[firstDatedNewest]
    val dayByTranscriptKey = remember(visibleMessages, dayStarts, callGroupByFirstMessageId) {
        dayLabelsForTranscript(visibleMessages, dayStarts) { message -> transcriptRowKey(message, callGroupByFirstMessageId) }
    }
    val liveShown = chat.streamId.isNotBlank() || hasLiveReply || hasLiveReasoning
    val liveBubble = hasLiveReply
    // The timeline gives direct sends a synthetic queue row to reuse the pending bubble.
    val pendingActions by vm.conversationPending.collectAsStateWithLifecycle()
    val commandScope = vm.authenticatedScope()?.key
    val commandRunning = "$commandScope|/api/commands/exec" in pendingActions
    val shortening = vm.shorteningHistory(pendingActions)
    val sendingShown = commandRunning || waitingForReply(chat)
    val stopWishes by vm.stopWishes.collectAsStateWithLifecycle()
    val showFallbackSendingBubble = chatSendInFlight(chat) && !sendReceived(chat)
    // ROW 523: a receipt of the turn whose reply is still the live row is drawn under that reply, the place it keeps once the reply is stored.
    val liveRowDrawn = liveShown || sendingShown || inPlace != null
    val receiptsUnderLive = remember(visibleMessages, liveRowDrawn) {
        if (!liveRowDrawn) emptyList() else visibleMessages.mapNotNull { (_, message) ->
            message.learning.singleOrNull()?.takeIf { it.kind == "approval-receipt" && dev.hermes.android.replyStillLive(visibleBase, it.at) }
        }
    }
    val drawnRows = remember(visibleMessages, receiptsUnderLive) {
        if (receiptsUnderLive.isEmpty()) visibleMessages
        else visibleMessages.filterNot { (_, message) -> message.learning.any { it in receiptsUnderLive } }
    }
    // Blue ticks: Beacon's reply follows the message in this chat, or its first answer words are on screen now. Read from the rows shown.
    val replyAnswering = liveBubble
    // Why the box holds its messages, also after a cold start (the status line lives only in memory): the line the turn before them ended on.
    // UX-REVIEW-FINAL-129 P2-9: a held message says why on its own row in the tray, so the transcript does not say it again.
    val rawTranscriptLine = if (shortening) "Summarizing earlier messages…" else
        chat.status.takeUnless { it.isNotBlank() && it == queuedHoldLine(chat.queued) && !heldForYou(it) }.orEmpty()
    // Hermes' printed self-improvement lines stay out of the plain status row when the Learned card already holds them.
    val learnedCardShown = remember(visibleMessages) { visibleMessages.any { (_, message) -> message.displayKind == "learning" && message.learning.any { dev.hermes.android.isLearnedCardNote(it) } } }
    val transcriptLine = dev.hermes.android.transcriptStatusLine(rawTranscriptLine, learnedCardShown)
    // While a bar stands it says the fault: no line in the chat says it again.
    val barStands = LocalOfflineBannerShown.current
    val answeredIds = remember(messages, replyAnswering) { answeredOwnMessageIds(messages, replyAnswering) }
    val modeReplies = remember(messages) { oneTurnReplies(messages) }
    // A send whose outcome is unknown and that has no copy among the messages the phone holds is shown by this bubble.
    val unconfirmedSend = ready && chat.uncertain.isNotBlank() && chat.status != "Sending" && chat.queued.none { it.id == chat.uncertain }
    // Row 330: a needs-you arrival, a watched reply past five seconds and a failed turn buzz; passive events never do.
    BeaconChatMomentHaptics(vm.chat, chat.sessionId)
    // A screen reader hears the newest reply once, when its own stream completes.
    var completedReplyId by remember(chat.sessionId) { mutableStateOf<String?>(null) }
    LaunchedEffect(observed, chat.sessionId) {
        var activeStream = ""
        var previousAssistantIds: Set<String> = emptySet()
        snapshotFlow { observed.value }.collect { state ->
            if (state.sessionId != chat.sessionId) return@collect
            if (state.streamId.isNotBlank()) {
                if (activeStream != state.streamId) {
                    activeStream = state.streamId
                    previousAssistantIds = state.messages.filter { it.role == "assistant" }.mapTo(mutableSetOf()) { it.transcriptKey }
                    completedReplyId = null
                }
            } else if (activeStream.isNotBlank()) {
                completedReplyId = completedReplyIdAfter(state.messages, previousAssistantIds)
                activeStream = ""
                previousAssistantIds = emptySet()
            }
        }
    }
    // The reply being written and the message being sent join the run before them, as their stored forms will.
    val groups = remember(visibleMessages, dayStarts, callGroupByFirstMessageId, alertsByMessageId, liveShown, liveBubble, sendingShown, showFallbackSendingBubble, inPlace != null) {
        bubbleGroups(
            visibleMessages.filter { it.value.displayKind != "learning" }.map { it.value } + listOfNotNull(
                Message(SENDING_MESSAGE_ID, "user", "sending").takeIf { showFallbackSendingBubble },
                Message(LIVE_REPLY_ID, "assistant", if (liveBubble) "live" else "").takeIf { liveShown || sendingShown || inPlace != null },
            ),
            dayStarts.keys, callGroupByFirstMessageId.keys + alertsByMessageId.keys + silentCalls.keys,
        )
    }
    // The newest line and the viewed mark of this chat, for the chat list's preview and unread dot.
    val openRowActivity = openRow?.let(::rowActivityMillis)
    // Read marks are kept under the id a chat is open with, so another row of its chain does not count for them.
    val markedRow = openRow?.takeIf { sessionRowId(it) == chat.sessionId }
    val openLastReadAt = sessionLastReadAtSeconds(markedRow) ?: sessionLastReadAtSeconds(chat.raw)
    val openRowMessageCount = openRow?.optInt("message_count") ?: 0
    val beaconUnavailableShown = beacon && !ready && !keptBeaconChat && !beaconComposerOnly
    val idleDustShown = idleEmptyChatSphereShown(
        beaconOpening = beaconOpeningShown,
        beaconUnavailable = beaconUnavailableShown,
        sessionBlank = chat.sessionId.isBlank(),
        beaconOff = chat.status in BeaconOffLines,
        transcriptShown = chatTranscriptShown(chat),
        hasMessages = chat.messages.isNotEmpty(),
        streaming = chat.streamId.isNotBlank(),
        sending = sendingShown,
        saved = chatLoadFailed(chat) || savedConversation(chatState.messages.size, chat.raw.optInt("message_count"), openRowMessageCount),
    )
    // An unread chat opens at its first new message with a "New messages" divider, read from the same glance the list uses.
    val glanceState by vm.glances.collectAsStateWithLifecycle()
    val glanceLoadedProfiles by vm.glanceLoadedProfiles.collectAsStateWithLifecycle()
    val glanceAccount = vm.glanceAccountKey()
    val glances = glanceState.takeIf { it.account == glanceAccount } ?: ChatGlances()
    val openGlance = glances.rows["${ui.profile}:${chat.sessionId}"]
    val openBaseline = glances.base[ui.profile] ?: Long.MAX_VALUE
    val transcriptRowKeys = remember(visibleMessages, callGroupByFirstMessageId) {
        visibleMessages.map { (_, message) -> transcriptRowKey(message, callGroupByFirstMessageId) }
    }
    val rowUnread = chatUnread(markedRow?.let(::rowActivityMillis) ?: 0L, openGlance, openBaseline, open = false, lastReadAtSeconds = openLastReadAt)
    // Sent in this visit before the missed messages came: from his own words on, nothing is missed.
    var sentBeforeRead by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    // Hermes can hold his row before it says yes: it carries his send's id then. One from before what he has seen is an older send.
    val ownSend = ownSendSubmissionId(chat)
    // A send tapped while this page had no chat is the chat its own create opened: the flag above follows that id, once.
    var sendBeforeChat by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf(false) }
    LaunchedEffect(chat.sessionId) {
        if (sendBeforeChat && chat.sessionId.isNotBlank()) { sendBeforeChat = false; if (ownSend.isNotBlank()) sentBeforeRead = true }
    }
    val ownRow = if (sentBeforeRead) ownSendRowIndex(visibleMessages, ownSend, chat.acknowledgedPrompt?.second,
        chatSeenThrough(openGlance, openBaseline, openLastReadAt)) else -1
    val unreadCandidate = remember(transcriptRowKeys, messages, callGroupByFirstMessageId, callIdByMessageId, openGlance, openBaseline, rowUnread, openLastReadAt, ownRow) {
        if (rowUnread) {
            val callEvents = messages.filter { it.id in callIdByMessageId }.groupBy { callIdByMessageId.getValue(it.id) }
            val rows = visibleMessages.mapIndexed { index, (_, message) ->
                val group = callGroupByFirstMessageId[message.id]
                RenderedUnreadRow(transcriptRowKeys[index], if (message.id in silentCalls || message.displayKind.startsWith("local_input")) emptyList() else group?.let { callEvents[it.callId] } ?: listOf(message))
            }
            firstUnreadRowKey(if (ownRow < 0) rows else rows.take(ownRow), unread = true, seenThrough = chatSeenThrough(openGlance, openBaseline, openLastReadAt))
        } else null
    }
    // The profile list is updated after the rows; wait for the collected rows to catch up so a freshly loaded glance is never read as empty.
    var unreadInputsReady by remember(chat.sessionId, ui.origin, ui.owner, ui.profile) { mutableStateOf(false) }
    LaunchedEffect(chat.sessionId, chatTranscriptShown(chat), glanceAccount, glanceState, glanceLoadedProfiles, ui.profile, openRowActivity) {
        unreadInputsReady = chat.sessionId.isNotBlank() && chatTranscriptShown(chat) && glanceAccount.isNotBlank() &&
            glanceState == vm.glances.value && glanceState.account == glanceAccount &&
            ui.profile in glanceLoadedProfiles && openRowActivity != null
    }
    var unreadAnchorKey by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) {
        mutableStateOf(if (unreadInputsReady) unreadCandidate.orEmpty() else "")
    }
    var unreadResolved by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(unreadInputsReady) }
    var unreadReached by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    // Opened at one of its messages: that is the place, not the unread mark, which stays unread until it is on screen.
    var openedAtMessage by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    val alertFocus by vm.alertFocus.collectAsStateWithLifecycle()
    // On its way to a found message: until it stands there, nothing is looked for as unread and nothing counts as seen. An alert may never come, so it holds nothing back.
    val headingToMessage = alertFocus?.let { it.first.session == chat.sessionId && !it.second.startsWith("alert:") } == true
    val unreadAnchorId = unreadAnchorKey.takeIf(String::isNotEmpty)
    val catchUpInput = remember(messages, unreadAnchorId, callGroupByFirstMessageId, catchUpEnabled(settings)) {
        if (catchUpEnabled(settings)) catchUpContext(messages, unreadAnchorId,
            key = { message -> transcriptRowKey(message, callGroupByFirstMessageId) }) else ""
    }
    LaunchedEffect(chat.sessionId, unreadInputsReady, ui.profile, unreadCandidate, headingToMessage, chat.status, chat.projectionReady) {
        if (!unreadResolved && unreadInputsReady && !headingToMessage) {
            if (rowUnread && (unreadCandidate == null || sentBeforeRead)) {
                // The phone holds only what he has read: the new messages come with Hermes' read and start this anew. Without it the chat stays unread.
                if (!vm.chatRead()) return@LaunchedEffect
                snapshotFlow { observed.value.messages }.first { it === vm.chat.value.messages }
                repeat(2) { withFrameNanos { } }
            }
            unreadAnchorKey = unreadCandidate.orEmpty()
            unreadResolved = true
        }
    }
    val replacements = remember(chat.raw, chat.sessionId, chat.projectionReady, chat.streamId, chat.uncertain, chat.queued,
        chat.approval, chat.clarification, call.active, ui.connected, inPlace) {
        if (ui.connected && !call.active && inPlace == null) savedTurnsForMessageMenu(chat) else emptyMap()
    }
    val menuClient = vm.client
    var editOpen by remember { mutableStateOf(false) }
    val canReplace by produceState(false, menuClient, replacements.isNotEmpty()) {
        value = false
        var asking = replacements.isNotEmpty() && menuClient != null
        while (asking) try { value = menuClient!!.nativeSessionAuthority(); asking = false } catch (error: kotlinx.coroutines.CancellationException) { throw error }
        catch (_: Exception) { delay(2_000); snapshotFlow { editOpen }.first { it } } // No answer: only an open Edit window asks again.
    }
    val newestMessage = remember(chatState.messages) { visibleTranscriptMessages(chatState.messages).lastOrNull { it.role == "user" || it.role == "assistant" && it.text.isNotBlank() } }
    val newestOffset = olderOffset + if (missingPluginShown) 1 else 0
    val messageIds = remember(drawnRows) { drawnRows.map { it.value.transcriptKey } }
    val newestIndex = remember(messageIds) { messageIds.withIndex().associate { it.value to it.index } }
    val anchorKeyByUid = remember(drawnRows) {
        drawnRows.map { it.value }.filter { it.messageUid.isNotBlank() }.groupBy(Message::messageUid)
            .mapValues { (_, rows) -> rows.singleOrNull()?.transcriptKey }
    }
    fun olderIndex(id: String): Int? = older?.index(id)?.plus(if (olderStatus) 1 else 0)
    fun atMessage(id: String): Int? = olderIndex(id) ?: drawnRows.indexOfFirst { it.value.id == id }.takeIf { it >= 0 }?.plus(newestOffset)
    val savedAnchorId = readingAnchorId(chat.anchorId, chat.anchorUid) { uid ->
        anchorKeyByUid[uid] ?: older?.uidIndex(uid)?.let { older.row(it)?.message?.transcriptKey }
    }
    val anchorKey = savedAnchorId.removePrefix("after:")
    val anchorRowIndex = newestIndex[anchorKey]?.plus(newestOffset) ?: olderIndex(anchorKey)
    val exactAnchor = anchorRowIndex?.let { if (isAfterRow(savedAnchorId)) it + 1 else it }
    val unreadAnchorIndex = unreadAnchorId?.let { key -> olderIndex(key)
        ?: drawnRows.indexOfFirst { transcriptRowKey(it.value, callGroupByFirstMessageId) == key }.takeIf { it >= 0 }?.plus(newestOffset) } ?: -1
    val list = key(ui.origin, ui.owner, ui.profile, chat.sessionId, chatTranscriptShown(chat)) {
        // Opened at a message it starts there: the unread mark would be on screen for a frame, and count as seen.
        val hit = alertFocus?.takeIf { it.first == chatScope }?.let { atMessage(it.second) }
        val start = when {
            hit != null -> hit to 0
            unreadAnchorIndex >= 0 -> unreadAnchorIndex to 0
            exactAnchor != null -> exactAnchor to chat.anchorOffset
            else -> initialConversationPosition(messageIds, savedAnchorId, chat.anchor, chat.anchorOffset).let { (at, offset) ->
                (if (savedAnchorId.isBlank() && chat.anchor == 0 && chat.anchorOffset == 0 && messageIds.isNotEmpty()) at + newestOffset else at) to offset
            }
        }
        rememberLazyListState(
            cacheWindow = transcriptCacheWindow(),
            initialFirstVisibleItemIndex = start.first,
            initialFirstVisibleItemScrollOffset = start.second,
        )
    }
    val reading = remember { ReadingLines() }
    /** He scrolls or sends: a found message that has not come is no longer wanted, and the chat stays where he is. */
    fun endMessageWish() { vm.alertFocus.value?.takeIf { it.first.session == chat.sessionId && !it.second.startsWith("alert:") }?.let { openedAtMessage = true; vm.consumeAlertFocus(it) } }
    val saveReadingPlace by rememberUpdatedState<(Int, Int, Int) -> Unit> { index, offset, letter ->
        val row = if (index < olderOffset) older?.row(index - if (olderStatus) 1 else 0)?.message else drawnRows.getOrNull(index - newestOffset)?.value
        val after = drawnRows.lastOrNull()?.value
        if (row == null && index < newestOffset) return@rememberUpdatedState
        // Older pages are gone when he comes back: the index counts in the newest window, and a place above it is that window's first row.
        vm.anchor((index - newestOffset).coerceAtLeast(0), offset, row?.transcriptKey ?: if (index >= newestOffset) placeId(messageIds, index - newestOffset) else "",
            letter, (row ?: after.takeIf { index >= newestOffset })?.messageUid.orEmpty())
    }
    fun savePlace(index: Int = list.firstVisibleItemIndex, offset: Int = list.firstVisibleItemScrollOffset, letter: Int = reading.letterAtTop(list)) = saveReadingPlace(index, offset, letter)
    DisposableEffect(list) {
        TranscriptScrollProbe.state = list
        onDispose { if (TranscriptScrollProbe.state === list) TranscriptScrollProbe.state = null }
    }
    val ownRows = remember(drawnRows, newestOffset) { ownMessageIndices(drawnRows, newestOffset) }
    var ownMessageRailOpen by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    val motionEnabled = rememberNativeMotionEnabled()
    val sphereMotionEnabled = motionEnabled && settings.optBoolean("animate_background", true)
    val presenceMorph = remember(ui.origin, ui.owner, ui.profile) { PresenceMorphState(activeHere) }
    LaunchedEffect(activeHere, sphereMotionEnabled) { presenceMorph.animateTo(activeHere, sphereMotionEnabled) }
    val sphereStreaming = chat.streamId.isNotBlank()
    val sphereWaitingForFirstToken = sphereStreaming && !hasLiveReply
    val sphereHasError = chat.status.contains("error", ignoreCase = true) || chat.status.contains("failed", ignoreCase = true)
    val rawSphereState = resolveSphereState(sphereHasError, sphereStreaming, sphereWaitingForFirstToken)
    var sphereState by remember(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(rawSphereState) }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, chat.sessionId, rawSphereState) {
        if (sphereState == dev.hermes.android.ui.sphere.SphereState.Thinking && rawSphereState == dev.hermes.android.ui.sphere.SphereState.Streaming) delay(1_500L)
        sphereState = rawSphereState
    }
    val sphereIntensity = animateFloatAsState(if (sphereStreaming) .7f else 0f, if (sphereMotionEnabled) tween(if (sphereStreaming) 1_000 else 2_000) else snap(), label = "chatSphereIntensity")
    val activeSphereTool = sphereStreaming && chat.liveTools.any { toolOutcomeOf(it, streaming = true) == ToolOutcome.Running }
    val sphereToolCallBurst = animateFloatAsState(if (activeSphereTool) 1f else 0f, if (sphereMotionEnabled) tween(if (activeSphereTool) BeaconMotion.Standard else 1_200) else snap(), label = "chatSphereToolBurst")
    var lastOpenRecord by remember { mutableStateOf<String?>(null) }
    val foldingRecord = lastOpenRecord.takeIf { !call.active && motionEnabled }
    val openRecord = call.callId.takeIf { activeHere && vm.closedCallId != it }
    val liveCallMessage = remember(openRecord, firstCallMessageIdByCallId) { openRecord?.let(firstCallMessageIdByCallId::get) }
    val laterPost = liveCallMessage != null && drawnRows.lastOrNull()?.value?.id != liveCallMessage
    SideEffect { lastOpenRecord = openRecord }
    var showCallHistory by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    var showCallHistorySheet by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    var callHistoryTargetSession by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf("") }
    var callHistoryTargetId by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf("") }
    val pendingCallHere = callHistoryScope?.let(CallHistoryMemory::pendingFor)
        ?.takeIf { callIsInChat(it.conversationId, chat.sessionId, openRow) }
    LaunchedEffect(chat.sessionId, chat.projectionReady, pendingCallHere) {
        val target = pendingCallHere ?: return@LaunchedEffect
        if (!chat.projectionReady) return@LaunchedEffect
        CallHistoryMemory.consume(target)
        callHistoryTargetSession = chat.sessionId
        callHistoryTargetId = target.callId
    }
    BackHandler(showCallHistorySheet) { showCallHistorySheet = false }
    LaunchedEffect(call.active) { if (!call.active) showCallHistory = false }
    LaunchedEffect(ready) { if (!ready) { menu = false; moreMenu = false; muteMenu = false; showSearch = false; search = "" } }
    // The message box, from 0 (small) to 1 (large). In a call it is small, so the call keeps the screen.
    val expandedChat by vm.composerExpanded.collectAsStateWithLifecycle()
    val promptExpanded = (ready || cachedComposerReady) && !activeHere && expandedChat == vm.composerScopeKey()
    val promptGrowth = animateFloatAsState(if (promptExpanded) 1f else 0f, if (motionEnabled) BeaconMotion.standard<Float>() else snap(), label = "composer-size")
    var follow by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId, chatTranscriptShown(chat)) { mutableStateOf(unreadAnchorId == null && followsTail(true, settings.optBoolean("auto_scroll_follow", true), chat.anchorId.isNotBlank() || chat.anchor != 0 || chat.anchorOffset != 0)) }
    var anchorRestored by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId, chatTranscriptShown(chat)) { mutableStateOf(chatTranscriptShown(chat)) }
    // The reply whose end he asked for, by its stream. An id and not a flag made anew for each reply: the effects below live longer than one reply.
    var jumpedStream by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf<String?>(null) }
    // The list finds a row that is gone by its number. The reply being written goes when it is saved, and where older rows leave with it, its number is another one.
    val aboveLive = remember(list) { arrayOf(emptyList<String>()) }
    SideEffect {
        val before = aboveLive[0]
        aboveLive[0] = if (liveShown || sendingShown || inPlace != null) messageIds else emptyList()
        if (before.isEmpty() || aboveLive[0].isNotEmpty() || follow || list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == list.firstVisibleItemIndex }?.key != "live") return@SideEffect
        val at = messageIds.indexOf(before.last())
        if (at >= 0 && at != before.lastIndex) list.requestScrollToItem((list.firstVisibleItemIndex + at - before.lastIndex).coerceAtLeast(0), list.firstVisibleItemScrollOffset)
    }
    var ownerScrolling by remember(list) { mutableStateOf(false) }
    val loadOlder by rememberUpdatedState {
        if (search.isBlank() && ready && list.firstVisibleItemIndex <= OLDER_ROWS_AHEAD &&
            ((older?.cursor ?: chat.raw.string("_history_next_cursor")).isNotBlank() ||
                chat.raw.optBoolean("voice_transcripts_truncated") && older?.captionBefore != 0L)) vm.readOlderTranscript(translateText, locale)
    }
    val ownerScroll = remember(list) { object : NestedScrollConnection {
        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
            // A call still to be found is let go as his hand moves, not as the chat stops: a tap made meanwhile keeps its call.
            if (source == NestedScrollSource.UserInput && (consumed.y != 0f || available.y != 0f)) { ownerScrolling = true; callHistoryTargetSession = ""; callHistoryTargetId = "" }
            if ((source == NestedScrollSource.UserInput || ownerScrolling) && (consumed.y > 0f || available.y > 0f)) loadOlder()
            return Offset.Zero
        }
    } }
    // Opening an unread chat lands on its divider; the marker stays for this open after the glance is marked seen.
    LaunchedEffect(list, unreadAnchorId, chat.sessionId, unreadInputsReady, search, alertFocus, unreadAnchorIndex) {
        if (unreadAnchorId == null) return@LaunchedEffect
        if (unreadReached || openedAtMessage || alertFocus?.first?.session == chat.sessionId || !unreadInputsReady || search.isNotBlank()) return@LaunchedEffect
        val index = unreadAnchorIndex.takeIf { it >= 0 } ?: return@LaunchedEffect
        follow = false
        anchorRestored = true
        withFrameNanos { }
        snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > index }
        list.scrollToItem(index)
        // His place from here on, or an older one would pull the chat away from the mark. With all of it in view there is none to keep.
        if (list.canScrollForward) savePlace(index, 0, -1) else vm.anchor(0, 0, "")
    }
    // The viewed mark is written once the first unread row's top is on screen (or at once when the chat was already read).
    // Under the chat list nothing is looked at: only what was on screen before counts, also when its row's time moves later.
    val covered = ui.showSessions && !LocalPersistentNavigation.current
    val listCovers by rememberUpdatedState(covered)
    var shownNewest by remember(chat.sessionId, ui.origin, ui.owner, ui.profile) { mutableStateOf<Message?>(null) }
    LaunchedEffect(list, chat.sessionId, unreadInputsReady, unreadResolved, unreadAnchorId, newestMessage?.id, newestMessage?.recordedAt, openRowActivity, chat.raw.opt("_history_metadata_stamp"), covered, headingToMessage) {
        if (!unreadInputsReady || !unreadResolved || headingToMessage) return@LaunchedEffect
        if (covered && !alreadyShown(newestMessage, shownNewest, chatState.messages)) { vm.noteChatViewed(chat.sessionId, newestMessage, onScreen = false); return@LaunchedEffect }
        // The effect above has just found the mark: this starts anew with it, after the list was sent there. Counted before, the list would not go.
        if (unreadAnchorKey != unreadAnchorId.orEmpty()) return@LaunchedEffect
        if (unreadAnchorId != null && !unreadReached) {
            snapshotFlow {
                val layout = list.layoutInfo
                // The list goes on behind the message box: what stands there was not looked at.
                val bottom = layout.viewportEndOffset - layout.afterContentPadding
                // Sent to a found message, the list shows its old rows until it is laid out there; those were not looked at.
                layout.visibleItemsInfo.any { it.index == list.firstVisibleItemIndex } &&
                    (layout.visibleItemsInfo.any { it.key == unreadAnchorId && it.offset in layout.viewportStartOffset..bottom } ||
                        // Opened below the mark, or scrolling there himself, he never comes past it, nor past one that is gone: the end of the chat does.
                        (openedAtMessage || ownerScrolling) && layout.visibleItemsInfo.lastOrNull()?.let { it.index == layout.totalItemsCount - 1 && it.offset <= bottom } == true)
            }.first { it }
            unreadReached = true
        }
        if (unreadAnchorId == null || unreadReached) {
            shownNewest = newestMessage
            vm.noteChatViewed(chat.sessionId, newestMessage)
        }
    }
    var microphoneOff by remember { mutableStateOf(false) }
    val microphone = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val waitedFor = vm.microphoneAnswered(allowed)
        if (!allowed) microphoneOff = true else if (!waitedFor) vm.notice("Open the chat again to call.")
    }
    val asksMicrophone by vm.asksMicrophone.collectAsStateWithLifecycle()
    LaunchedEffect(asksMicrophone) { if (asksMicrophone && vm.takeMicrophoneQuestion()) microphone.launch(Manifest.permission.RECORD_AUDIO) }
    if (microphoneOff) {
        val settingsContext = LocalContext.current
        AlertDialog(onDismissRequest = { microphoneOff = false }, modifier = Modifier.testTag("microphone-off"),
            title = { Text(uiText("Microphone is off")) },
            text = { Text(assistantText("Allow the microphone in Android settings to call Beacon.")) },
            confirmButton = { TextButton({ microphoneOff = false; if (!openAppInfo(settingsContext)) vm.notice("Open Beacon’s app settings in Android") }) { Text(uiText("Open settings")) } },
            dismissButton = { TextButton({ microphoneOff = false }) { Text(uiText("Not now")) } })
    }
    // The Beacon tab's call goes the side button's way (callBeacon): a Beacon chat Hermes' plugin no longer holds gives way to the current one (backlog 57).
    val callTab = ui.tab
    val callSessionId = chat.sessionId
    val callThisChat: () -> Unit = remember(vm, callTab, callSessionId) {
        { if (vm.signedOutNudge()) Unit else if (callTab == "Beacon") vm.callBeacon() else vm.client?.let { vm.requestCall(it, callSessionId) } ?: vm.notice("Reconnect to Hermes") }
    }
    // A missed or failed call's row offers Call back on the call button's terms.
    val callBack = callThisChat.takeIf { callShortcutReady(canonical, ready && (!call.active || activeHere), activeHere,
        chat.raw.optBoolean("read_only") || chat.raw.optBoolean("is_read_only"), chat.streamId.isNotBlank(), voiceCallsOffered(ui.bootstrap), heldBySend = vm.heldBySend()) }
    // On the Beacon tab the view model prepares the call first, then hands it over as pendingVoiceCall. The mark waits 200 ms, so a call that starts at once
    // flashes nothing; a screen made new on the way shows it at once, and when the call is up the leaving composer keeps the look it had.
    val callAsked by vm.callAsked.collectAsStateWithLifecycle()
    val beaconCallOpening by vm.beaconCallOpening.collectAsStateWithLifecycle()
    val callOnItsWay = callAsked == callSessionId || callTab == "Beacon" && (beaconCallOpening || pendingVoiceCall != null)
    val calling by produceState(callOnItsWay && android.os.SystemClock.elapsedRealtime() - vm.callTappedAt >= 200, callOnItsWay, activeHere) {
        if (!activeHere) { if (callOnItsWay && !value) delay(200); value = callOnItsWay }
    }
    LaunchedEffect(pendingVoiceCall,ui.tab,ui.morePage,permanentBotChat,chat.sessionId) {
        val pending=pendingVoiceCall?:return@LaunchedEffect
        if(ui.tab !in setOf("Chat","Beacon") && !permanentBotChat) return@LaunchedEffect
        vm.consumeVoiceCallRequest(pending)
        val active=vm.client
        if(active==null||active.scope!=pending.scope||chat.sessionId!=pending.conversationId) vm.notice("The chat changed. Start the call again.")
        else vm.requestCall(active,pending.conversationId,handedOver=true)
    }
    // What he sends ends the way to a found message or to the new ones: he stays with his own words.
    // Taken anew with every drawing: [follow] is another value once the chat's saved messages stand, and the one from before moves nothing.
    val ownSendLeft by rememberUpdatedState {
        endMessageWish()
        if (!unreadResolved) { sentBeforeRead = true; openedAtMessage = true }
        // F3: his own Send brings him to it — the page goes to its end and follows from there, once per tap (finding decides its own place).
        if (search.isBlank() && !follow) { follow = true; jumpedStream = observed.value.streamId }
        // Typed while this page had no chat, these words belong to the chat its create opens.
        sendBeforeChat = chat.sessionId.isBlank()
    }
    LaunchedEffect(chat.sessionId, ui.origin, ui.owner, ui.profile) { vm.ownSends.collect { ownSendLeft() } }
    LaunchedEffect(list, search, chat.sessionId, laterPost) { snapshotFlow { Triple(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset, list.isScrollInProgress) to ownerScrolling }.collect { (position, byOwner) ->
        // Save the owner's place once the scroll stops; an anchor per scrolled frame recomposed the whole transcript.
        val stopped = !position.third
        // He reads further up while the new messages are still to come: they do not pull him to their mark. Back at the end, they do.
        if (byOwner && !unreadResolved && search.isBlank()) openedAtMessage = sentBeforeRead || list.canScrollForward
        if (stopped && byOwner && search.isBlank()) {
            endMessageWish()
            follow = !laterPost && !list.canScrollForward
            if (follow) jumpedStream = observed.value.streamId
            val current = vm.chat.value
            if (follow) { if (current.anchor > 0 || current.anchorOffset > 0 || current.anchorId.isNotBlank()) vm.anchor(0, 0, "") }
            else savePlace(position.first, position.second)
        }
        if (stopped) ownerScrolling = false
    } }
    LaunchedEffect(list, callHistoryTargetSession, callHistoryTargetId, chat.sessionId, chat.projectionReady, chat.callMessages, chat.messages, chat.raw, newestOffset) {
        // The chat may stand before it is read: the call is looked for once its rows are known.
        if (callHistoryTargetId.isBlank() || callHistoryTargetSession != chat.sessionId || !chat.projectionReady || chat.raw.string("session_id") != chat.sessionId) return@LaunchedEffect
        val event = vm.firstCallTranscript(callHistoryTargetId) ?: chat.callMessages.firstOrNull {
            it.eventId.startsWith("$callHistoryTargetId:user:") || it.eventId.startsWith("$callHistoryTargetId:assistant:")
        }
        if (event == null) {
            callHistoryTargetSession = ""
            callHistoryTargetId = ""
            return@LaunchedEffect
        }
        val rowId = "call:$callHistoryTargetId".takeIf { older?.index(it) != null } ?: firstCallMessageIdByCallId[callHistoryTargetId]
            ?: chat.callMessages.firstOrNull { it.eventId == event.eventId }?.let { "call:" + it.eventId }
            ?: listOf(event.messageId, event.eventId).firstOrNull { id -> id.isNotBlank() && messages.any { it.id == id } }
            ?: return@LaunchedEffect
        val index = atMessage(rowId)
        if (index != null) {
            showSearch = false
            search = ""
            follow = false
            withFrameNanos { }
            snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > index }
            // The place he left is let go first, or it would pull the chat back; the new one is saved once it is reached.
            vm.anchor(0, 0, "")
            // Stopped by his touch, the jump is over too, and he stays there.
            try { list.animateScrollToItem(index) } catch (_: CancellationException) { ensureActive() }
            if (list.canScrollForward) savePlace()
            callHistoryTargetSession = ""
            callHistoryTargetId = ""
        }
    }
    var earlierMessage by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf("") }
    val promptFocus by vm.promptFocus.collectAsStateWithLifecycle()
    val statusAfterPrompts = !chatLoadFailed(chat) && transcriptStatusShown(transcriptLine, chat.streamId.isNotBlank(), ui.connected) &&
        !failureShownUnder(visibleMessages.lastOrNull { it.value.id !in silentCalls }?.value, transcriptLine) &&
        !(dev.hermes.android.lostChoiceShown(chat) && dev.hermes.android.isRestartLine(transcriptLine))
    // Row 42: the one line the transcript may hold under the waiting cards, decided once. The way to a card counts the rows
    // under it instead of laying the end out, so the decision is kept here and not written a second time where it is counted.
    val lineAfterPrompts: String? = when {
        shortening && ui.connected -> "transcript-status"
        sendingShown -> null
        unconfirmedSend -> "unconfirmed-send"
        chat.historySettlementFailed -> "history-settlement"
        statusAfterPrompts && chat.confirmedDeleted && !chat.privateChat -> "deleted"
        statusAfterPrompts && !(barStands && dev.hermes.android.lostReplyLine(transcriptLine)) -> "transcript-status"
        else -> null
    }
    LaunchedEffect(list, promptFocus, promptScope, chat.projectionReady, chat.approval, chat.clarification) {
        val target = promptFocus ?: return@LaunchedEffect
        if (target.first != promptScope || !chat.projectionReady) return@LaunchedEffect
        val prompt = if (target.second == "approval") chat.approval else chat.clarification
        if (prompt?.string("${target.second}_id", prompt.string("id")) == target.third && !ownerScrolling) {
            showSearch = false
            search = ""
            follow = false
            withFrameNanos { }
            val trailing = (if (lineAfterPrompts != null) 1 else 0) +
                (if (target.second == "approval" && chat.clarification != null) 1 else 0) + (if (chat.connection != null) 1 else 0)
            val key = "${target.second}:${target.third}"
            snapshotFlow {
                val layout = list.layoutInfo
                layout.totalItemsCount to layout.visibleItemsInfo.firstOrNull { it.key == key }?.index
            }.collect { (count, exact) ->
                if (exact != null) {
                    list.scrollToItem(exact)
                    vm.consumePromptFocus(target)
                } else if (count > trailing) list.scrollToItem(count - trailing - 1)
            }
        }
        vm.consumePromptFocus(target)
    }
    LaunchedEffect(list, alertFocus, chat.sessionId, chat.projectionReady, chat.status, drawnRows, older, olderCount, olderStatus, covered) {
        val target = alertFocus ?: return@LaunchedEffect
        if (target.first != chatScope || !chat.projectionReady || listCovers) return@LaunchedEffect
        val index = atMessage(target.second)
        if (index == null) {
            // Until the alert is in the chat the scroll waits; the view model drops it once the newest read does not find it.
            if (target.second.startsWith("alert:") || visibleMessages.isEmpty()) return@LaunchedEffect
            // Hermes' read may still bring it: the phone may hold only the newest rows. The chat stands as it is until that has ended, and rows that it brings start this anew.
            // After a read that failed the chat's own line speaks; the message is still wanted, and nothing here counts as seen.
            if (!vm.chatRead()) return@LaunchedEffect
            snapshotFlow { observed.value.messages }.first { it === vm.chat.value.messages }
            repeat(2) { withFrameNanos { } }
            if (!listCovers) earlierMessage = target.second
            vm.consumeAlertFocus(target)
            return@LaunchedEffect
        }
        showSearch = false
        search = ""
        follow = false
        withFrameNanos { }
        snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > index }
        // Without a pause from here: this effect ends with its target, and from then on the chat is held at its place, which is this message.
        openedAtMessage = true
        anchorRestored = true
        savePlace(index, 0, -1)
        vm.consumeAlertFocus(target)
        list.requestScrollToItem(index)
    }
    if (earlierMessage.isNotBlank() && !covered) EarlierMessagesSheet(vm, earlierMessage) { earlierMessage = "" }
    // Messages arriving in the chat on screen rise a little; another chat starts afresh and turns in as a page (below).
    val conversationEntry = key(chat.sessionId) { Modifier.contentEntry(chatTranscriptShown(chat), motionEnabled) }
    val conversationContent: @Composable (Modifier, Boolean, Boolean) -> Unit = { modifier, sharePresence, wide ->
        val emptyBall: @Composable (Modifier) -> Unit = { size ->
            val fade = wide && sphereMotionEnabled && rememberMotionTier().loops()
            val leaving by remember(presenceMorph) { derivedStateOf { presenceMorph.progress.value < 1f } }
            // Reserve the same space once the call owns the dust, without keeping a second particle clock.
            if (!sharePresence && (!fade || !leaving)) Spacer(size)
            else {
                val presenceModifier = if (sharePresence) Modifier.beaconShared(BeaconPresenceKey) else Modifier
                val words = if (sharePresence) Modifier else Modifier.clearAndSetSemantics {}
                val opacity = if (fade) Modifier.graphicsLayer { alpha = 1f - presenceMorph.progress.value } else Modifier
                Box(presenceModifier.then(size).clipToBounds().testTag("chat-sphere-empty").then(words).then(opacity)) {
                    ChatSphere(Modifier.fillMaxSize(), sphereState, sphereIntensity, sphereToolCallBurst, sphereMotionEnabled, presenceMorph)
                    HelperOrbit(rememberHelpersAtWork(vm, ui.origin, ui.owner, ui.chatProfile.ifBlank { ui.profile }), Modifier.fillMaxSize())
                }
            }
        }
        val transcripts = rememberSaveableStateHolder()
        val shownScope = vm.authenticatedScope()?.takeIf { it.session == chat.sessionId }
        val transcriptKey = remember(shownScope, chatScope) { (shownScope ?: chatScope).key }
        // Android limits what a screen may save, so only the last ten chats keep what was opened in them.
        val keptChats = rememberSaveable { arrayListOf<String>() }
        // A private chat's page keeps nothing once it is left, half-typed words of an Edit included.
        var privatePage by rememberSaveable { mutableStateOf("") }
        LaunchedEffect(transcriptKey, chat.privateChat) {
            if (privatePage.isNotBlank() && privatePage != transcriptKey) transcripts.removeState(privatePage)
            privatePage = if (chat.privateChat) transcriptKey else ""
            keptChats.remove(transcriptKey); if (!chat.privateChat) keptChats.add(transcriptKey)
            while (keptChats.size > 10) transcripts.removeState(keptChats.removeAt(0))
        }
        // Keyed by the account and by being signed in: a chat of another account, or from before a sign-out, leaves no picture. A new chat
        // has no id until its first message is sent, and getting one is not a move.
        val conversationTurn = key(ui.origin, ui.owner, vm.client == null) {
            Modifier.beaconPageTurn(chat.sessionId, keep = chat.sessionId.isNotBlank() && ui.owner.isNotBlank() && !chat.privateChat, covered = LocalHomeCovers.current)
        }
        // After the turn, which still asks whether the chat before was seen.
        LocalChatSceneHandoff.current?.let { handoff -> SideEffect { handoff.shown = if (beaconOpeningShown) null else chat.sessionId } }
        // Nothing that adds a layer may follow the turn on this element, and no movable content may carry one from inside it to outside: see beaconPageTurn.
        Box(modifier.clipToBounds().chatBeaconBackground().then(conversationTurn), propagateMinConstraints = true) { Column(conversationEntry) {
            LaunchedEffect(ui.origin, ui.owner, ui.profile, chat.sessionId, chat.messages.isNotEmpty(), search, ready) {
                if (!ready) return@LaunchedEffect
                // While finding, the current match decides the position (below); closing find returns to the saved place.
                if (search.isNotBlank()) return@LaunchedEffect
                if ((!anchorRestored || !follow) && chat.messages.isNotEmpty()) {
                    // Await this panel's layout, not the last session's retained item count.
                    withFrameNanos { }
                    snapshotFlow { list.layoutInfo.totalItemsCount }.first { it >= drawnRows.size }
                    if ((unreadAnchorId == null || unreadReached || openedAtMessage) && (chat.anchor > 0 || chat.anchorOffset > 0 || chat.anchorId.isNotBlank())) {
                        follow = false
                        val index = exactAnchor ?: anchoredIndex(messageIds, savedAnchorId, chat.anchor) ?: 0
                        // Apply the saved position during the attached list's next measurement.
                        list.requestScrollToItem(index, reading.offsetOf(list, index, chat.anchorLetter, chat.anchorOffset))
                    }
                    anchorRestored = true
                }
            }
            // Re-arm on the empty-to-content transition only: a chat that composes empty has no collector until its first
            // row or word arrives, while keying on the text or counts restarted the follow animation on every token.
            val transcriptHasContent = chat.messages.isNotEmpty() || hasLiveReply || chat.queued.isNotEmpty()
            // list is a key: a chat switch swaps the list state, and an effect that kept the old one could never follow the new chat.
            val callRowIndex = remember(liveCallMessage, drawnRows, newestOffset) { liveCallMessage?.let(::atMessage) }
            LaunchedEffect(list, anchorRestored, follow, search, transcriptHasContent, callRowIndex) {
                if (anchorRestored && follow && search.isBlank() && transcriptHasContent) {
                    if (chat.anchor > 0 || chat.anchorOffset > 0 || chat.anchorId.isNotBlank()) vm.anchor(0, 0, "")
                    // Markdown, media and fold layouts can grow after the first measurement.
                    // Keep following their measured tail, rather than only the incoming text/count.
                    // One animation at a time; while it runs, only the newest tail request is kept. Starting a new animation on
                    // every token cancelled the last one and snapped the list, which was the bump (owner, 25 Nov). A measured tail
                    // moves by the small distance to its bottom, so the status row stays visible without a long jump.
                    val requests = MutableSharedFlow<TranscriptFollowMove>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)
                    // Subscribe before the first measurement. A shared flow drops requests without a collector.
                    // Queue scrolls on Android's main handler so a layout notification cannot reenter measurement.
                    launch(Dispatchers.Main, start = CoroutineStart.UNDISPATCHED) {
                        requests.collect { request ->
                            if (ownerScrolling || !follow) return@collect
                            when (request) {
                                is TranscriptFollowMove.ToItem -> list.scrollToItem(request.index)
                                is TranscriptFollowMove.By -> if (callRowIndex != null) list.scrollBy(request.px) else list.animateScrollBy(request.px, tween(BeaconMotion.Quick))
                                TranscriptFollowMove.Stop -> Unit
                            }
                        }
                    }
                    snapshotFlow {
                        val layout = list.layoutInfo
                        // Rows shown, not raw messages: folded tool results and merged tool rounds take no row of their own.
                        // A large box leaves the list no room: a move read then would stop the following for good.
                        if (promptGrowth.value == 0f && (list.canScrollForward || callRowIndex != null && list.canScrollBackward) && layout.totalItemsCount >= drawnRows.size) {
                            val target = callRowIndex ?: (layout.totalItemsCount - 1).coerceAtLeast(0)
                            val tail = layout.visibleItemsInfo.firstOrNull { it.index == target }
                            val live = layout.visibleItemsInfo.firstOrNull { it.key == "live" }
                            val state = observed.value
                            transcriptFollowMove(
                                alignCall = callRowIndex != null && list.canScrollBackward,
                                streaming = callRowIndex == null && state.streamId.isNotBlank() && (state.liveText.isNotBlank() || state.liveSealed.any { it.isNotBlank() }),
                                bypass = jumpedStream == state.streamId,
                                viewportTop = layout.viewportStartOffset + layout.beforeContentPadding,
                                visibleBottom = layout.viewportEndOffset - layout.afterContentPadding,
                                targetIndex = target,
                                tail = tail?.let { TranscriptRowBox(it.offset, it.size) },
                                live = live?.let { TranscriptRowBox(it.offset, it.size, it.index == target) },
                            )
                        } else null
                    }.collect { move ->
                        // A clamped scroll must not request the same measurement forever; the conflation keeps only the latest move.
                        if (move != null && !ownerScrolling && follow && search.isBlank()) { if (move == TranscriptFollowMove.Stop) follow = false else requests.tryEmit(move) }
                    }
                }
            }
            // list is a key here too: a saved reading position is restored on this chat's own list, not the last chat's.
            LaunchedEffect(list, follow, search, savedAnchorId, chat.anchor, chat.anchorOffset, chat.anchorLetter, unreadAnchorId, unreadReached, openedAtMessage, messageIds, exactAnchor) {
                if (!follow && search.isBlank() && (unreadAnchorId == null || unreadReached || openedAtMessage) && holdsPlace(messageIds, savedAnchorId, chat.anchorLetter >= 0 && chat.streamId.isNotBlank())) {
                    val index = exactAnchor ?: anchoredIndex(messageIds, savedAnchorId, chat.anchor) ?: return@LaunchedEffect
                    var settled: Any? = null
                    var laidOut: Any? = null
                    snapshotFlow { list.layoutInfo.visibleItemsInfo.map { it.index to it.size } }.collect {
                        val place = vm.chat.value
                        // The place moved with the chat's width: this effect starts anew with it.
                        if (place.anchorId != chat.anchorId || place.anchorUid != chat.anchorUid || place.anchorOffset != chat.anchorOffset) return@collect
                        // Reattachment measures Markdown/media asynchronously; restore again when their height settles.
                        if (ownerScrolling || follow) return@collect
                        // A reply growing below the place he reads is no reason to look for his line again.
                        val now = Triple(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset, list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }?.size)
                        // The reply being written grows with every word: once his line stands there, it is found, until a fold lays the words out anew. Before they are drawn, no line does.
                        if (now == settled || settled != null && isAfterRow(chat.anchorId) && reading.laidOut == laidOut) return@collect
                        // At another width, after a fold too, the same letter stands elsewhere.
                        val offset = reading.offsetOf(list, index, chat.anchorLetter, chat.anchorOffset)
                        if (list.firstVisibleItemIndex != index || list.firstVisibleItemScrollOffset != offset) list.requestScrollToItem(index, offset)
                        else if (chat.anchorLetter < 0 || reading.letterAtTop(list) >= 0) { settled = now; laidOut = reading.laidOut }
                    }
                }
            }
            // Each step brings the current match into view; the transcript itself stays whole.
            LaunchedEffect(currentMatchId, findAnswer?.query, list, ready, newestOffset) {
                val id = currentMatchId?.takeIf { ready } ?: return@LaunchedEffect
                foundAt = id to shownPosition
                val target = atMessage(id) ?: return@LaunchedEffect
                withFrameNanos { }
                snapshotFlow { list.layoutInfo.totalItemsCount }.first { it > target }
                // A reply can be longer than the screen: once its row is drawn, the line with the words is known too.
                val words = SearchQuery(findAnswer?.query.orEmpty(), handedOver)
                repeat(2) {
                    val offset = reading.offsetOfFound(list, target) { words.ranges(SearchText(it)).firstOrNull()?.first }
                    if (motionEnabled) list.animateScrollToItem(target, offset) else list.scrollToItem(target, offset)
                    withFrameNanos { }
                }
            }
            val findBarShown = canonical && showSearch
            val findBackShown = findBarShown && (LocalPersistentNavigation.current || !ui.showSessions)
            val closeFind: () -> Unit = {
                val keepFound = handedFind.isNotBlank() && currentMatchId != null
                showSearch = false
                search = ""
                handedFind = ""
                if (keepFound) {
                    openedAtMessage = true
                    follow = false
                    savePlace()
                }
            }
            // Back in the list he has left the search hit: opened from there again, the chat stands without its Find bar.
            LaunchedEffect(covered) { if (covered && handedFind.isNotBlank()) closeFind() }
            BackHandler(findSceneInitialOpen && findBackShown) { closeFind() }
            BeaconSceneSwitch(
                targetState = findBarShown,
                modifier = Modifier.fillMaxWidth(),
                label = "chat-find-bar",
                direction = { _, shown -> if (shown) 1 else -1 },
                back = if (findBackShown) closeFind else null,
            ) { shown ->
                if (shown) {
                    // The switch composes the field a frame after Find opens: focus is asked for here, once the field (and its requester) is there.
                    LaunchedEffect(chat.sessionId) { if (search.isBlank()) searchFocusRequester.requestFocus() }
                    FindBar(search, { search = it; handedFind = "" }, onClose = closeFind, focusRequester = searchFocusRequester)
                } else Spacer(Modifier.fillMaxWidth().height(0.dp))
            }
            // While the conversation opens (answering a call does this too) the chat shows its skeleton, with the composer below in place.
            if (beaconOpeningShown) ChatSkeleton(Modifier.weight(1f).fillMaxWidth())
            else if (beacon && !ready && !keptBeaconChat && !beaconComposerOnly) Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
                // Not opening, so it is either unavailable (with its error) or waiting for a retry. Signed out, the bar above says why and has the button.
                EmptyState(assistantText(if (ui.beaconError.isBlank() && !ui.signInLapsed) "Opening Beacon…" else "Can't open Beacon"), if (ui.signInLapsed) "" else uiText(ui.beaconError), action = if (ui.signInLapsed) "" else uiText("Retry"), onAction = { vm.openBeacon() })
            } else if (idleDustShown && (chat.sessionId.isBlank() || chat.status in BeaconOffLines)) BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                // Leave room for the new-chat heading when the keyboard shrinks the conversation. A card with its reason and Retry takes that room first,
                // or the keyboard cuts the card to its title (the phone run's ROOT-A3, 25 Dec).
                val cardWords = ui.newChatError.isNotBlank() || chat.status in BeaconOffLines
                val sphereRoom = if (chat.sessionId.isBlank()) maxHeight * (if (cardWords) .3f else .6f) else maxHeight
                val sphereSize = minOf(280.dp, maxWidth * .9f, sphereRoom)
                FittedStarterPage(
                    maxHeight,
                    header = {
                        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            emptyBall(Modifier.size(sphereSize))
                            // A chat the owner opened where Hermes refused Beacon (and the phone could not turn it on) stays that chat: the same card, its button opening it again.
                            FirstChatCard(vm, ui, existingChatLine = if (chat.sessionId.isNotBlank()) chat.status else "")
                        }
                    },
                    starters = {
                        if (!call.active && chat.messages.isEmpty() && chat.streamId.isBlank() && !chatSendInFlight(chat) && chat.status !in BeaconOffLines &&
                            !chat.raw.optBoolean("read_only") && !chat.raw.optBoolean("is_read_only")) {
                            ChatStarterChips(vm, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), openSessionId = chat.sessionId, privateChat = chat.privateChat)
                        }
                    },
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                )
            }
            else if (!chatTranscriptShown(chat)) ChatSkeleton(Modifier.weight(1f).fillMaxWidth())
            else Column(Modifier.weight(1f).fillMaxWidth()) {
                if (showProactivePrompt) Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)) {
                    BeaconWelcomeCard(
                        body = promptText,
                        busy = proactiveTurningOn,
                        sources = proactive?.let(::watchedSources).orEmpty(),
                        failure = proactiveFailure,
                        // The same Settings route writes the watch, in place.
                        onTurnOn = {
                            if (!proactiveTurningOn) {
                                proactiveTurningOn = true
                                proactiveFailure = ""
                                scope.launch {
                                    try {
                                        val profile = preferences.assistantProfile
                                        val source = vm.client ?: throw IllegalStateException("Connect to Hermes to turn the watch on.")
                                        vm.storeData(proactiveKey, saveProactiveSettings(source, profile, proactiveSwitchBody(true, vm.data.value[proactiveKey], preferences)).also { proactiveSaves(proactiveKey).answered++ })
                                    } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; proactiveFailure = proactiveErrorMessage(e, appErrorText(e)) }
                                    finally { proactiveTurningOn = false }
                                }
                            }
                        },
                        onDismiss = { scope.launch { vm.rememberProactivePrompt(promptSignature, dismissed = true) } },
                    )
                }
                BoxWithConstraints(Modifier.weight(1f).fillMaxWidth().testTag("transcript-layer")) {
                    // About 80% of the width, never wider than 560 dp on a large screen.
                    val bubbleMax = (maxWidth * 0.8f).coerceAtMost(560.dp)
                    // A reply holding a table may take the whole row, inside the list's 12 dp edges (D20).
                    // Capped, so on an unfolded phone or a tablet a table reply stays a bubble; its prose keeps ReadableWidth (RichContent).
                    val transcriptMax = tableBubbleMax(maxWidth, bubbleMax)
                    LocalReadingLines.current?.let { it.bubbleMax = bubbleMax; it.tableMax = transcriptMax }
                    // The empty chat's sphere shrinks with the room above the keyboard, so its words stay in view.
                    val viewportHeight = maxHeight
                    // While the scroll-to-latest button shows, the list ends above it, so it never covers the last bubble's time.
                    // While finding, the page follows nothing: the end is always one tap away.
                    val latestShown = ready && (!follow || search.isNotBlank()) && (list.canScrollForward || laterPost && list.canScrollBackward)
                    // Row 42: the keys the waiting cards at the end of this list are drawn with, read once, so the button can tell when one lies off the screen.
                    val approvalKey = chat.approval?.let { "approval:" + it.string("approval_id", it.string("id")) }
                    val clarifyKey = chat.clarification?.let { "clarify:$questionId" }
                    val connectionKey = chat.connection?.let { "connection:" + it.string("op_id") }
                    val promptKeys = remember(approvalKey, clarifyKey, connectionKey) { listOfNotNull(approvalKey, clarifyKey, connectionKey) }
                    val waiting = promptKeys.isNotEmpty()
                    val needsYou by remember(list, promptKeys) { derivedStateOf {
                        val visible = list.layoutInfo.visibleItemsInfo
                        visible.isNotEmpty() && waitingCardBelow(promptKeys) { key -> visible.any { it.key == key } }
                    } }
                    val latestControl = latestShown || ownMessageRailOpen
                    val panelFocus = LocalFocusManager.current
                    // The rows that paint a day themselves, and how far that label reaches below their top: an UnreadDivider pushes it down.
                    val ownDayLabel = floatingDayOwnLabelBottom()
                    val ownDayLabelUnderDivider = floatingDayOwnLabelBottom(withDivider = true)
                    val ownDayRows = remember(visibleMessages, dayStarts, callGroupByFirstMessageId, ownDayLabel, ownDayLabelUnderDivider, unreadInputsReady, unreadAnchorId) {
                        visibleMessages.filter { it.value.id in dayStarts }.associate { message ->
                            val key = transcriptRowKey(message.value, callGroupByFirstMessageId)
                            key to if (unreadInputsReady && key == unreadAnchorId) ownDayLabelUnderDivider else ownDayLabel
                        }
                    }
                    val floatingDayBand = floatingDayZone()
                    // Null while a day's own label stands where the floating one would: text never stands over text.
                    val floatingDay by remember(list, dayByTranscriptKey, ownDayRows, floatingDayBand, older, olderStatus, sameJoinDay) { derivedStateOf {
                        if (!list.isScrollInProgress || !list.canScrollForward) null
                        else {
                            val layout = list.layoutInfo
                            floatingDayLabel(layout.visibleItemsInfo.asSequence().map { item ->
                                val key = item.key as? String
                                val oldIndex = item.index - if (olderStatus) 1 else 0
                                val old = older?.row(oldIndex)
                                val label = if (old != null) old.label else key?.let { dayByTranscriptKey[it] }
                                val ownLabel = if (old != null) if (older.dayStart(oldIndex, old) != null) ownDayLabel else 0
                                    else if (sameJoinDay && key == firstDatedNewest) 0 else key?.let { ownDayRows[it] } ?: 0
                                FloatingDayRow(label.orEmpty(), item.offset - layout.viewportStartOffset, ownLabel)
                            }.asIterable(), floatingDayBand)
                        }
                    } }
                    val shownBottom by animateDpAsState(if (latestControl) 72.dp else 12.dp, if (motionEnabled) tween(BeaconMotion.Standard) else snap(), label = "transcript-bottom")
                    // A notice sits over the bottom of this layer, where the last row's buttons are (the approval card's): the list ends above it, and following the tail keeps the row in view.
                    // The notice making room is a move of the last row, and the approval card is the last row: it glides instead of jumping, and the card takes no tap while it does (PromptSettle).
                    val feedbackInset by animateDpAsState(with(LocalDensity.current) { feedbackInsetPx.toDp() }, if (motionEnabled) tween(BeaconMotion.Standard) else snap(), label = "transcript-feedback-inset")
                    val transcriptBottom = shownBottom + feedbackInset
                    // The room under the button is the button's own: with nothing running and the last row whole on the screen (the keyboard went, a card was
                    // answered) he is at the end, as after a scroll that reached it. Else the button stood with nothing under it and what came next stayed below,
                    // or, with all of the chat in view, the keyboard's return left him at its top.
                    if (!follow && !laterPost && anchorRestored && (latestShown || ready && settings.optBoolean("auto_scroll_follow", true)) && chat.streamId.isBlank() && unreadResolved && search.isBlank()) {
                        val lastRowRoom = with(LocalDensity.current) { (12.dp + feedbackInset).roundToPx() }
                        LaunchedEffect(list, lastRowRoom) {
                            snapshotFlow { !list.isScrollInProgress && !ownerScrolling && list.layoutInfo.run {
                                visibleItemsInfo.lastOrNull()?.let { it.index == totalItemsCount - 1 && it.offset + it.size <= viewportEndOffset - lastRowRoom } == true
                            } }.collectLatest { whole ->
                                // A step he opens stands whole for its first frames too, and he reads it from its top: only what stays so counts.
                                if (whole) { delay(400); follow = true; jumpedStream = observed.value.streamId }
                            }
                        }
                    }
                    val completedGoal by remember(observed) {
                        derivedStateOf(structuralEqualityPolicy()) {
                            val plan = observed.value.plan
                            plan.goal?.takeIf { plan.completionRow.isNotBlank() }?.let { plan.completionRow to it }
                        }
                    }
                    // A list of its own per chat, so the leaving chat's picture keeps its rows; the holder keeps what was opened in them for the way back.
                    key(transcriptKey) { transcripts.SaveableStateProvider(transcriptKey) {
                    val openedLiveTools = rememberSaveable(saver = openedLiveToolsSaver) { linkedSetOf<String>() }
                    CompositionLocalProvider(LocalOpenedLiveTools provides openedLiveTools) {
                    // The Edit window stands above the list, so it stays when its row scrolls away. Without a target (no connection, a reply runs) it keeps the last one.
                    var editedTurn by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf<SavedTurnForMenu?>(null) }
                    editedTurn?.takeIf { edited -> chat.messages.any { it.id == edited.userMessageId } }?.let { edited -> vm.authenticatedScope()?.let { scope ->
                        val target = replacements[edited.userMessageId]?.takeIf { canReplace }
                        SideEffect { editedTurn = (target ?: edited).copy(text = "") } // The words are saved by the window itself.
                        DisposableEffect(Unit) { editOpen = true; onDispose { editOpen = false } }
                        ReplaceSavedTurnDialog(vm, scope.session(chat.sessionId), target ?: edited, ready = target != null, replying = chat.streamId.isNotBlank()) { editedTurn = null }
                    } }
                    LazyColumn(Modifier.fillMaxSize().nestedScroll(ownerScroll).wakesCallPrewarm().holdsReadingLines().testTag("conversation-transcript"), state = list, userScrollEnabled = LocalConversationScrollEnabled.current,
                        verticalArrangement = if (visibleMessages.isEmpty() && !sendingShown) Arrangement.Top else Arrangement.Bottom,
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 12.dp, bottom = transcriptBottom)) {
                    if (olderStatus && older != null) item("older-history-status", contentType = "history-status") {
                        Box(Modifier.fillMaxWidth().testTag("older-history-status"), contentAlignment = Alignment.Center) {
                            if (older.loading) GoldThread(true, Modifier.width(40.dp))
                            else TextButton(onClick = { vm.readOlderTranscript(translateText, locale, retry = true) }) { Text(uiText("Retry")) }
                        }
                    }
                    if (older != null) {
                    val first = older.firstNumber
                    items(olderCount, key = { older.rowAt(first + it)!!.message.transcriptKey }, contentType = { older.rowAt(first + it)?.let { row -> if (row.call != null) "call" else row.message.role } }) { index ->
                        val row = older.rowAt(first + index) ?: return@items
                        val message = row.message
                        CompositionLocalProvider(LocalReadingRow provides message.transcriptKey) {
                            Column(Modifier.fillMaxWidth()) {
                                if (unreadInputsReady && message.transcriptKey == unreadAnchorId) UnreadDivider()
                                older.dayStart(index, row)?.let { DateChip(uiText(it)) }
                                val call = row.call
                                val hit = when { search.isBlank() || message.id !in pastMatchIndex -> FindHit.None; message.id == currentMatchId -> FindHit.Current; else -> FindHit.Match }
                                if (call != null) {
                                    val entry = callEntries[call.callId]
                                    val lines = remember(call, older, captionRevision) { older.callLines(call.callId, call.lines) }
                                    CallTranscriptRow(call.callId, lines, entry?.durationSeconds ?: older.callDuration(call.callId), entry?.provider, state = entry?.state,
                                        onCallBack = callBack, modifier = Modifier.fillMaxWidth().padding(top = 10.dp), searchExpanded = hit != FindHit.None,
                                        startedAt = entry?.startedAt ?: message.recordedAt, toolTimes = entry?.toolTimes.orEmpty(), find = pastAnswer?.marks.orEmpty())
                                } else if (message.displayKind == "learning") LearningLine(message, vm, chatScope, bubbleMax)
                                else if (message.automatic) AutomaticTurnLine(message)
                                else if (message.completion != null) CompletionCard(message, vm, chatScope,
                                    if (message.completion.kind == "cron") Dp.Infinity else bubbleMax,
                                    dev.hermes.android.scheduledJobForFailure(message.completion, scheduleJobs))
                                else MessageRow(vm, message, -1, row.history, row.group, bubbleMax, tableMax = transcriptMax,
                                    toolResultsByCallId = row.tools, resultTitle = row.title, preparedMessage = row.prepared, answered = row.answered, readOnly = true,
                                    findHit = hit, find = pastAnswer?.marks.orEmpty())
                            }
                        }
                    }
                    }
                    if (missingPluginShown) item("missing-beacon-plugin", contentType = "missing-plugin") {
                        MissingBeaconPluginState(Modifier.testTag("beacon-plugin-missing"), compact = true)
                    }
                    if (!(beacon && call.active) && chat.messages.isEmpty() && chat.streamId.isBlank() && !sendingShown) item("empty-state", contentType = "empty") {
                        // A saved chat whose rows are all hidden is not a new one: it gets no first-run welcome.
                        // The words before the dot of the line every language already has; a failed deleted-chat check has its own row with Retry below.
                        if (chatLoadFailed(chat)) { if (!chat.historySettlementFailed) Box(Modifier.testTag("chat-load-failed")) {
                            EmptyState(uiText("Couldn't load this chat · retry").substringBefore(" · "), "", icon = null, action = uiText("Retry"), onAction = vm::retryChat, centered = true)
                        } }
                        else if (!idleDustShown) EmptyState(uiText("Nothing to show here yet"), "", Icons.Rounded.ChatBubbleOutline, centered = true)
                        else FittedStarterPage(viewportHeight - 12.dp - transcriptBottom, header = { Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                            emptyBall(Modifier.heightIn(max = (viewportHeight - 210.dp).coerceIn(64.dp, 280.dp)).widthIn(max = 280.dp).fillMaxWidth(.9f).aspectRatio(1f))
                            EmptyState(LocalAssistantName.current, if (beacon && configuredAssistant) uiText("Text and calls share this chat.") else "", icon = null, centered = true)
                        } }, starters = {
                            if (!chat.raw.optBoolean("read_only") && !chat.raw.optBoolean("is_read_only")) ChatStarterChips(vm, Modifier.padding(horizontal = 20.dp, vertical = 8.dp), openSessionId = chat.sessionId, privateChat = chat.privateChat)
                        })
                    }
                    items(drawnRows, key = { (_, message) -> transcriptRowKey(message, callGroupByFirstMessageId) },
                        contentType = { (_, message) -> if (callGroupByFirstMessageId.containsKey(message.id) || message.id in silentCalls) "call" else if (alertsByMessageId.containsKey(message.id)) "alert" else message.role }) { (index, message) ->
                        val rowKey = transcriptRowKey(message, callGroupByFirstMessageId)
                        // A live row enters once; history, a cache and a reopen are already settled, and scrolling replays nothing.
                        val liveArrival = remember(rowKey) { motionEnabled && (chat.streamId.isNotBlank() || liveShown) && message.recordedAt >= System.currentTimeMillis() - 1_500L && message.learning.none { it.kind == "approval-receipt" } && arrivalPlayed.add(rowKey) }
                        CompositionLocalProvider(LocalReadingRow provides rowKey) { Column(Modifier.fillMaxWidth().then(if (liveArrival) Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null) else Modifier).arrivalMoment(liveArrival)) {
                        if (unreadInputsReady && rowKey == unreadAnchorId) UnreadDivider()
                        if (!sameJoinDay || message.id != firstDatedNewest) dayStarts[message.id]?.let { DateChip(uiText(it)) }
                        val group = callGroupByFirstMessageId[message.id]
                        val callId = group?.callId ?: silentCalls[message.id]?.id
                        val alert = alertsByMessageId[message.id]
                        val goalCompletion = completedGoal?.takeIf { message.role == "assistant" && message.id == it.first }?.second
                        val findHit = when { search.isBlank() || message.id !in findMatchSet -> FindHit.None; message.id == currentMatchId -> FindHit.Current; else -> FindHit.Match }
                        val local = chat.queued.firstOrNull { "queued:${it.id}" == message.id }
                        if (message.automatic) {
                            AutomaticTurnLine(message)
                        } else if (message.displayKind == "learning") {
                            LearningLine(message, vm, chatScope, bubbleMax, live = liveArrival)
                        } else if (message.completion != null) {
                            // #351: a scheduled post is a channel post, the full width of the list; a helper's or process' result stays a bubble's width.
                            CompletionCard(message, vm, chatScope, if (message.completion.kind == "cron") Dp.Infinity else bubbleMax,
                                scheduledPostJobs[message.id] ?: dev.hermes.android.scheduledJobForFailure(message.completion, scheduleJobs), findHit = findHit)
                        } else if (message.learning.any { it.kind == "plugin" }) {
                            Box(Modifier.bubbleWidth(bubbleMax)) { ChatNoteView(message.learning.first { it.kind == "plugin" }, bubbleMax) }
                        } else if (local != null && message.displayKind in setOf("local_input", "local_input_unresolved")) {
                            QueuedMessageRow(vm, local, message.text, bubbleMax, answered = message.id in answeredIds, reactionAt = chat.reactionAt, reactionMessageId = chat.reactionMessageId, uncertain = chat.uncertain)
                        } else if (message.displayKind == "unconfirmed_reply") {
                            // The tool steps said around these words stay with them, in the order said, as finished steps.
                            val keptRow = keptRows[message.id]
                            Column(Modifier.fillMaxWidth().padding(top = 10.dp).testTag("unconfirmed-reply:${message.id}"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                keptRow?.rows("live_tools_before")?.takeIf { it.isNotEmpty() }?.let { Box(Modifier.bubbleWidth(bubbleMax)) { MessageActivity(it) } }
                                ChatBubble(own = false, groups[message.id] ?: BubbleGroup(startsRun = true, joinedTop = false, tail = true), if (holdsTableText(message.text)) transcriptMax else bubbleMax, at = message.recordedAt) {
                                    // A kept reply is an ordinary reply: it shows the time its turn was said, like the saved bubble it stands in for.
                                    LastLineMeta({ BubbleMetaRow(message.recordedAt, message.id, null) }) { BubbleText(message.text.ifBlank { message.reasoning }, vm, null, interactive = false) }
                                }
                                keptRow?.rows("live_tools")?.takeIf { it.isNotEmpty() }?.let { Box(Modifier.bubbleWidth(bubbleMax)) { MessageActivity(it) } }
                            }
                        } else if (callId != null) {
                            val entry = silentCalls[message.id] ?: callEntries[callId]
                            val baseLines = group?.lines.orEmpty()
                            val lines = remember(group, older, captionRevision) { older?.callLines(callId, baseLines) ?: baseLines }
                            CallTranscriptRow(callId, lines, entry?.durationSeconds ?: older?.callDuration(callId), entry?.provider,
                                liveOpen = if (activeHere && callId == call.callId) openRecord == callId else null,
                                onLiveToggle = { vm.closedCallId = if (openRecord == callId) callId else null },
                                folding = foldingRecord == callId,
                                assistantName = LocalAssistantName.current, state = entry?.state, onCallBack = callBack, modifier = Modifier.fillMaxWidth().padding(top = 10.dp).findOutline(findHit, RoundedCornerShape(BeaconCorners.Card)), searchExpanded = findHit != FindHit.None,
                                find = if (findHit == FindHit.None) emptyMap() else findAnswer?.marks.orEmpty(),
                                startedAt = entry?.startedAt ?: baseLines.firstOrNull()?.at ?: 0L, toolTimes = entry?.toolTimes.orEmpty())
                        } else if (alert != null) {
                            AlertRow(alert, groups[message.id] ?: BubbleGroup(startsRun = true, joinedTop = false, tail = true), bubbleMax, vm, chatScope,
                                // 483: whether the alert is still open is decided on Hermes' clock, at the one place that shows its buttons.
                                canChoose = pluginStatus == "available" && ui.connected && vm.client != null,
                                onChoose = { emailRule = EmailRuleRequest(alert.noticeId, it) }, why = alertWhyRequest(alert, proactive), onWhy = { emailRule = it })
                        } else if (message.displayKind == "failed_turn" && dev.hermes.android.failedTurnReason(message).isNotBlank()) Column(Modifier.fillMaxWidth()) {
                            MessageRow(vm, message, transcriptIndex[message.id] ?: index, historyRowsById[message.id], groups[message.id] ?: BubbleGroup(startsRun = true, joinedTop = false, tail = true), bubbleMax, tableMax = transcriptMax, toolResultsByCallId = foldedToolResults.byCallId, sources = messageSources[message.id].orEmpty(), toolsRunning = message.id in runningTurnIds, resultTitle = toolResultTitles[message.id].orEmpty(), replacement = replacements[message.id]?.takeIf { canReplace }, answered = message.id in answeredIds, onToolExpanded = { expanded -> follow = followAfterToolToggle(follow, expanded) }, find = if (findHit == FindHit.None) emptyMap() else findAnswer?.marks.orEmpty(), findHit = findHit, goalCompletion = goalCompletion, reactionAt = chat.reactionAt, reactionMessageId = chat.reactionMessageId, readOnly = chat.raw.optBoolean("read_only") || chat.raw.optBoolean("is_read_only"), reasoningSeconds = chat.reasoningSeconds(message.id), preparedMessage = prepared[message.id], fallback = fallbackByAnchor[message.id], turnActivity = turnActivityAt(transcriptIndex[message.id] ?: index), onOpenActivity = openActivity, turnActivityUnavailable = turnActivityUnavailable, completedReply = message.id == completedReplyId, learned = learnedByMessage[message.id].orEmpty(), mode = if (message.id in runningTurnIds) "" else modeReplies[message.id].orEmpty())
                            val failureSurface = runCatching { JSONObject(message.failure) }.getOrNull()
                            val failureFix = failureSurface?.let { surface -> turnLineFix(json("error_surface" to surface), message.text) }
                            val sendAgain = failureFix == dev.hermes.android.data.TurnFix.SendAgain && message.id == newestFailedId
                            val waitingForHermes = sendAgain && failedTurnWaitingForHermes(ui.connected, failedTurnIsLast(messages, message.id))
                            val sendAgainReady = sendAgain && ui.connected &&
                                failedTurnFixVisible(message.id, newestFailedId, dev.hermes.android.data.TurnFix.SendAgain, replacements[message.id], canReplace)
                            val fix = if (waitingForHermes) dev.hermes.android.data.TurnFix.SendAgain else
                                failureFix?.takeIf { failedTurnFixVisible(message.id, newestFailedId, it, replacements[message.id], canReplace) }
                            val glyph = dev.hermes.android.data.failureGlyph(failureFix, failureSurface, message.text)
                            val glyphIcon = when (glyph) {
                                dev.hermes.android.data.FailureGlyph.Power -> Icons.Rounded.PowerSettingsNew
                                dev.hermes.android.data.FailureGlyph.Connection -> Icons.Rounded.CloudOff
                                dev.hermes.android.data.FailureGlyph.Limit -> Icons.Rounded.Schedule
                                dev.hermes.android.data.FailureGlyph.Other -> Icons.Rounded.ErrorOutline
                            }
                            val glyphTint = if (glyph == dev.hermes.android.data.FailureGlyph.Power && sendAgainReady)
                                MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                            val resetAt = dev.hermes.android.data.turnLineResetsAt(failureSurface)
                            val sendAtPhoneMs = dev.hermes.android.data.sendAtOnPhoneClock(resetAt, dev.hermes.android.data.ServerClock.offsetMillis(ui.origin))
                            val sendAtQueued = fix == dev.hermes.android.data.TurnFix.SendAt && resetAt > 0L && replacements[message.id]?.let { saved ->
                                chatState.queued.any { it.inBox() && dev.hermes.android.data.sendAtSameReset(it.sendAtMs, sendAtPhoneMs) && it.text == saved.text }
                            } == true
                            Surface(Modifier.padding(start = 16.dp, top = 4.dp).bubbleWidth(bubbleMax).testTag("failure-card:${message.id}"),
                                shape = RoundedCornerShape(BeaconCorners.Field), color = MaterialTheme.colorScheme.surfaceVariant,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error)) {
                                Row(Modifier.testTag("failure-edge:${message.id}").padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Icon(glyphIcon, null, Modifier.size(18.dp).testTag("failure-glyph:${message.id}"), tint = glyphTint)
                                    Column {
                                        Text(turnLineText(dev.hermes.android.failedTurnReason(message)), Modifier.testTag("failure-reason:${message.id}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        if (fix == dev.hermes.android.data.TurnFix.SendAt) {
                                            if (resetAt > 0L && !sendAtQueued) {
                                                val clock = rememberB6Clock()
                                                SendAtAction(
                                                    label = uiText("Send at {0}").replace("{0}", clock(resetAt)),
                                                    onClick = {
                                                        replacements[message.id]?.let { saved ->
                                                            vm.authenticatedScope()?.let { scope -> vm.queueSendAt(scope, saved.text, resetAt) }
                                                        }
                                                    },
                                                )
                                            }
                                        } else if (fix != null) {
                                            val target = replacements[message.id]
                                            val waiting = fix == dev.hermes.android.data.TurnFix.SendAgain && !sendAgainReady
                                    TextButton(
                                        enabled = !waiting,
                                        onClick = {
                                            when (fix) {
                                                dev.hermes.android.data.TurnFix.TryAgain, dev.hermes.android.data.TurnFix.SendAgain ->
                                                    target?.let { saved ->
                                                        vm.authenticatedScope()?.let { scope -> vm.replaceSavedTurn(scope, saved.userRowId, saved.tailRowId, saved.text, editing = false) }
                                                    }
                                                dev.hermes.android.data.TurnFix.SendAt -> Unit
                                                dev.hermes.android.data.TurnFix.ChangeModel -> openModelPicker(vm)
                                                dev.hermes.android.data.TurnFix.ModelSettings -> vm.more(PROVIDERS_PAGE)
                                                dev.hermes.android.data.TurnFix.NewChat -> vm.newChat()
                                            }
                                        },
                                        modifier = Modifier.testTag("failure-fix:${message.id}"),
                                    ) { Text(uiText(if (waiting) fix.waitingLabel else fix.label)) }
                                        }
                                        val modelRetry = replacements[message.id]?.takeIf { target ->
                                            (fix == dev.hermes.android.data.TurnFix.TryAgain || fix == dev.hermes.android.data.TurnFix.ChangeModel) &&
                                                failedTurnFixVisible(message.id, newestFailedId, dev.hermes.android.data.TurnFix.TryAgain, target, canReplace)
                                        }
                                        if (modelRetry != null) TextButton(
                                            onClick = {
                                                vm.authenticatedScope()?.let { scope ->
                                                    vm.retryWithAnotherModel(scope, modelRetry.userRowId, modelRetry.tailRowId, modelRetry.text)
                                                }
                                            },
                                            modifier = Modifier.testTag("failure-model-retry:${message.id}"),
                                        ) { Text(uiText("Try again with another model")) }
                                    }
                                }
                            }
                        } else {
                            MessageRow(vm, message, transcriptIndex[message.id] ?: index, historyRowsById[message.id], groups[message.id] ?: BubbleGroup(startsRun = true, joinedTop = false, tail = true), bubbleMax, tableMax = transcriptMax, toolResultsByCallId = foldedToolResults.byCallId, sources = messageSources[message.id].orEmpty(), toolsRunning = message.id in runningTurnIds, resultTitle = toolResultTitles[message.id].orEmpty(), replacement = replacements[message.id]?.takeIf { canReplace }, onEdit = { editedTurn = it }, answered = message.id in answeredIds, onToolExpanded = { expanded -> follow = followAfterToolToggle(follow, expanded) }, find = if (findHit == FindHit.None) emptyMap() else findAnswer?.marks.orEmpty(), findHit = findHit, goalCompletion = goalCompletion, reactionAt = chat.reactionAt, reactionMessageId = chat.reactionMessageId, readOnly = chat.raw.optBoolean("read_only") || chat.raw.optBoolean("is_read_only"), reasoningSeconds = chat.reasoningSeconds(message.id), preparedMessage = prepared[message.id], fallback = fallbackByAnchor[message.id], turnActivity = turnActivityAt(transcriptIndex[message.id] ?: index), onOpenActivity = openActivity, turnActivityUnavailable = turnActivityUnavailable, completedReply = message.id == completedReplyId, learned = learnedByMessage[message.id].orEmpty(), mode = if (message.id in runningTurnIds) "" else modeReplies[message.id].orEmpty())
                            MessageReactionsRow(message.id, message.reactions, vm, own = isOwnMessage(message), transcriptKey = message.transcriptKey)
                            val pictures = remember(message, foldedToolResults) { picturesHermesSaw(message, foldedToolResults.byCallId) }
                            // A picture belongs to the chat whose messages are drawn: a switch binds the new scope before the new chat is read.
                            if (pictures.isNotEmpty()) PicturesHermesSaw(vm, vm.authenticatedScope()?.session(message.sessionId.ifBlank { chat.sessionId }), message.id, remember(pictures, chat.messages) { picturesNotYetInTurn(pictures, chat.messages, message.id) })
                        }
                        } }
                    }
                    // fixrev-menu part 5: while a Try again / Edit is on its way the Working line stands where the reply was.
                    if (showFallbackSendingBubble) item("sending", contentType = "sending") { SendingMessage(vm, vm.pendingSendText(), vm.pendingSendTime(), groups[SENDING_MESSAGE_ID] ?: BubbleGroup(startsRun = true, joinedTop = false, tail = true), bubbleMax) }
                    if (liveShown || sendingShown || inPlace != null) item("live", contentType = "live") {
                        // The live words are their own small state: a token redraws this item and
                        // nothing else in the transcript.
                        val liveText by remember(observed) { derivedStateOf { withoutHalfSession(withoutLoopMarker(observed.value.liveText, streaming = observed.value.status != "Finishing")) } }
                        val liveReasoning by remember(observed) { derivedStateOf { observed.value.liveReasoning } }
                        val thoughtSeconds by remember(observed) { derivedStateOf { observed.value.thoughtSeconds() } }
                        val liveStatus by remember(observed) { derivedStateOf { liveStatusLine(observed.value) } }
                        val liveGroup = groups[LIVE_REPLY_ID] ?: BubbleGroup(startsRun = true, joinedTop = false, tail = true)
                        Column(Modifier.fillMaxWidth().padding(top = if (liveGroup.startsRun) 10.dp else 3.dp).testTag("live-reply"), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            val showThought = settings.optBoolean("show_thinking", true)
                            val status = if (liveShown) liveStatus else if (stopWishes.isNotEmpty() && vm.stopWished()) "Stopping…" else "Thinking"
                            val thinking = thinkingReplyStatus(status)
                            val reasoning = liveReasoning.takeIf { showThought && !thinking }.orEmpty()
                            val thought = remember(liveReasoning, showThought, thinking) { replyThought(liveReasoning, showThought && thinking) }
                            val liveIndex = chat.liveSealed.size
                            val hasWords = liveText.isNotBlank()
                            val lastWord = liveIndex - if (hasWords) 0 else 1
                            val toolsAfter = remember(chat.liveTools, lastWord) { toolsByWord(chat.liveTools, lastWord) }
                            val tailAt = if (lastWord in toolsAfter) -1 else lastWord
                            val steerTaken = if (liveShown) joinedSteer(chat.queued, chat.messages, replying = true) else null
                            val livePlace = chat.liveOrdinal.takeIf { it > 0 } ?: -liveIndex - 1
                            var steerPlace by remember(chat.streamId, steerTaken?.id) { mutableIntStateOf(0) }
                            if (steerTaken != null && steerPlace == 0 && hasWords) SideEffect { steerPlace = livePlace }
                            val thoughtRow: @Composable () -> Unit = {
                                if (reasoning.isNotBlank()) Box(Modifier.bubbleWidth(bubbleMax)) { ReasoningDisclosure(reasoning, LIVE_REPLY_ID, vm, vm.authenticatedScope()?.session(chat.sessionId), thoughtSeconds) }
                            }
                            for (index in -1..lastWord) {
                                val sealed = index in 0 until liveIndex
                                // Hermes opens the words after a tool with blank lines.
                                val words = if (index < 0) "" else (if (sealed) withoutLoopMarker(chat.liveSealed[index]) else liveText).trimStart('\n', '\r')
                                val place = if (sealed) chat.liveSealedAt.getOrNull(index)?.takeIf { it > 0 } ?: -index - 1 else livePlace
                                if (words.isNotBlank()) key(place) {
                                    // Above its words, as in the saved reply, so nothing trades places when the reply ends.
                                    if (!sealed) thoughtRow()
                                    val steer = steerTaken?.takeIf { steerPlace == place || steerPlace == 0 && !sealed }
                                    val group = liveGroup.copy(startsRun = index == 0 && liveGroup.startsRun, joinedTop = index > 0 || liveGroup.joinedTop,
                                        tail = liveGroup.tail && index == tailAt)
                                    val modifier = if (sealed) Modifier.testTag("live-sealed:$index") else Modifier
                                    ChatBubble(false, group, if (holdsTableText(words)) transcriptMax else bubbleMax, modifier.momentGlow(steer?.id)) {
                                        LastLineMeta({ BubbleMetaRow(0L, LIVE_REPLY_ID, null, reserve = true) }) {
                                            steer?.let { SteerQuote(it) }
                                            CompositionLocalProvider(LocalFileTags provides FileTags.Names, LocalReadingRow provides "live") { BubbleText(words, vm, vm.authenticatedScope(), interactive = false) }
                                        }
                                    }
                                }
                                val tools = toolsAfter[index].orEmpty()
                                if (index == lastWord && !hasWords) thoughtRow()
                                if (tools.isNotEmpty()) key("activity", tools.first().toolKey(index)) {
                                    Box(Modifier.bubbleWidth(bubbleMax)) { MessageActivity(tools, streaming = true, onToolExpanded = { expanded -> follow = followAfterToolToggle(follow, expanded) }, vm = vm, scope = vm.authenticatedScope()?.session(chat.sessionId)) }
                                }
                            }
                            if (steerTaken != null && steerPlace == 0 && !hasWords) SteerQuote(steerTaken)
                            // A message sent while another turn runs waits behind it, so that turn never takes its mode.
                            val sending = if (sendingShown) vm.pendingSendText().takeIf { chat.streamId.isBlank() }.orEmpty() else null
                            runningTurnMode(chat.messages, sending)?.let { Text(uiText(it), Modifier.testTag("turn-mode"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary) }
                            // Once the bar is gone, an unchecked reply says so here, with Retry.
                            // While the bar stands, nobody is thinking about a message that has not reached Hermes.
                            if (!(barStands && (dev.hermes.android.lostReplyLine(status) || status == "Thinking" && !liveShown && !sendReceived(chat)))) Row(verticalAlignment = Alignment.CenterVertically) {
                                ChatReplyStatus(status, thought, motionEnabled, Modifier.bubbleWidth(bubbleMax).weight(1f, fill = false))
                                if (status == dev.hermes.android.REPLY_UNCHECKED) TextButton(onClick = { vm.selectSession(chat.sessionId, reopen = true, byBeacon = false) }, modifier = Modifier.testTag("reply-check-retry")) { Text(uiText("Retry")) }
                            }
                            // Keep the original spacing on a reply with no activity.
                            if (toolsAfter.isEmpty() && (hasWords || reasoning.isBlank())) Box(Modifier.bubbleWidth(bubbleMax))
                            // The turn's own background work sits on the bubbles' width, as the same rows do once they are stored.
                            Box(Modifier.bubbleWidth(bubbleMax)) {
                                TurnBackgroundStatus(turnActivityItems(backgroundActivity?.items.orEmpty(), chat.raw.string("_display_admission_id")), onOpenFile = { vm.openFile(it) }, onOpenProcess = openActivity, unavailable = turnActivityUnavailable)
                            }
                        }
                    }
                    // ROW 523: the receipt of a turn still streaming keeps the one place it has once the reply is stored: under it.
                    receiptsUnderLive.forEach { note -> item(transcriptRowKey(dev.hermes.android.learningRow(note), callGroupByFirstMessageId), contentType = "learning") {
                        LearningLine(dev.hermes.android.learningRow(note), vm, chatScope, bubbleMax)
                    } }
                    chat.approval?.let { p -> item(approvalKey!!, contentType = "approval") { ApprovalPromptCard(vm, p, promptScope, motionEnabled) } }
                    chat.clarification?.let { p -> item(clarifyKey!!, contentType = "clarify") { Box(Modifier.padding(top = 10.dp)) { Clarification(vm, p, promptScope, questionAnswers) { id, value -> questionAnswers = questionAnswers + (id to value) } } } }
                    // 164: Hermes waits on its connect/install card; without this the turn sits until the 600 s deadline.
                    chat.connection?.let { p -> item(connectionKey!!, contentType = "connection") { Box(Modifier.padding(top = 10.dp)) { ConnectionRequestCard(vm, p, promptScope) } } }
                    // Row 42: the line decided above, drawn here, and nothing is drawn after it: the rows under the waiting cards are that same fact.
                    lineAfterPrompts?.let { line -> item(line) { when (line) {
                        "unconfirmed-send" -> UnconfirmedSendRow(vm, vm.pendingSendText(), groups[SENDING_MESSAGE_ID] ?: BubbleGroup(startsRun = true, joinedTop = false, tail = true), bubbleMax, chat.uncertain)
                        // Offline, the top banner already says the chat is saved; the transcript does not repeat it.
                        "history-settlement" -> Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(turnLineText(transcriptLine), Modifier.weight(1f).testTag("transcript-status"))
                            TextButton(onClick = vm::retryHistorySettlement, modifier = Modifier.testTag("retry-history-settlement")) { Text(uiText("Retry")) }
                        }
                        "deleted" -> DeletedChatLine(vm, transcriptLine)
                        else -> Text(turnLineText(transcriptLine), Modifier.padding(top = 10.dp).testTag("transcript-status"), style = if (lostReplyLine(transcriptLine)) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } } }
                    }
                    } } }
                    floatingDay?.let { FloatingDatePill(it, Modifier.align(Alignment.TopCenter).padding(top = 8.dp)) }
                    fun jumpToOwnMessage(older: Boolean) {
                        val target = ownMessageTarget(ownRows, list.firstVisibleItemIndex, older) ?: return
                        follow = false
                        vm.anchor(0, 0, "")
                        scope.launch {
                            if (motionEnabled) list.animateScrollToItem(target) else list.scrollToItem(target)
                            // Saved only there: a place saved before would end the scroll with a jump.
                            if (list.canScrollForward && vm.chat.value.sessionId == chat.sessionId) savePlace()
                        }
                    }
                    if (latestControl) ChatLatestButton(
                        streaming = chat.streamId.isNotBlank() && hasLiveReply,
                        liveText = { withoutLoopMarker(observed.value.liveText, streaming = observed.value.status != "Finishing") },
                        liveSealed = { observed.value.liveSealed.map { withoutLoopMarker(it) } },
                        // Row 42: the count stands only while the whole reply, its sealed parts too, lies below the screen.
                        liveBelow = { list.layoutInfo.visibleItemsInfo.none { it.key == "live" } },
                        waiting = waiting,
                        needsYou = needsYou,
                        motion = motionEnabled,
                        bottom = 16.dp + feedbackInset,
                        onClick = {
                            ownMessageRailOpen = false
                            val toCard = needsYou
                            // The card is answered by its buttons: the keyboard makes room for them.
                            if (toCard) panelFocus.clearFocus()
                            // Row 42: the waiting cards are the transcript's last items, so the first one's index needs no layout.
                            val card = waitingCardIndex(list.layoutInfo.totalItemsCount, promptKeys.size, lineAfterPrompts != null)
                            jumpedStream = observed.value.streamId
                            openedAtMessage = sentBeforeRead || unreadAnchorId != null
                            follow = !toCard
                            // The follower aligns tall calls only outside Find.
                            if (!toCard && callRowIndex != null && search.isBlank()) return@ChatLatestButton
                            // The place he left is let go first, or it would pull the chat back; a card taller than the screen saves its own once reached.
                            if (toCard) vm.anchor(0, 0, "")
                            scope.launch {
                                val target = if (toCard) card else (list.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)
                                if (motionEnabled) list.animateScrollToItem(target) else list.scrollToItem(target)
                                if (!toCard && callRowIndex == target && list.canScrollForward) {
                                    // The last item can be a whole call taller than the viewport.
                                    val layout = list.layoutInfo
                                    val tail = layout.visibleItemsInfo.lastOrNull { it.index == target }
                                    if (tail != null) list.scrollBy((tail.offset + tail.size + layout.afterContentPadding - layout.viewportEndOffset).coerceAtLeast(0).toFloat())
                                }
                                // Row 42: the whole card on the screen means the end was reached, so following goes on; a taller one is read from its first line and its place is kept.
                                if (toCard) { follow = !laterPost && !list.canScrollForward; if (!follow) savePlace() }
                            }
                        },
                        onLongClick = { ownMessageRailOpen = true },
                    )
                    if (ownMessageRailOpen) OwnMessageRail(bottom = 72.dp + feedbackInset,
                        onOlder = { jumpToOwnMessage(older = true) }, onNewer = { jumpToOwnMessage(older = false) },
                        onClose = { ownMessageRailOpen = false })
                }
            }
        } }
    }
    val handOff = remember { HandOffState() }
    val homeCovers = LocalHomeCovers.current
    fun handleShortcut(event: android.view.KeyEvent): Boolean {
        val shortcut = keyboardShortcut(event)
        // Home still covers this page, or another chat is on its way to it: a key now is not meant for the chat before it.
        if (shortcut != KeyboardShortcut.NewChat && homeCovers()) return false
        if (catalogKind.isNotBlank() && shortcut != null && shortcut != KeyboardShortcut.Dismiss) return true
        return when (shortcut) {
            KeyboardShortcut.NewChat -> {
                vm.openNewChat()
                true
            }
            KeyboardShortcut.FindChat -> {
                if (!canonical) false else {
                    showSearch = true
                    if (activeHere) showCallHistory = true
                    runCatching { searchFocusRequester.requestFocus() }
                    true
                }
            }
            KeyboardShortcut.Dismiss -> {
                val target = topmostDismissTarget(catalogOpen = catalogKind.isNotBlank(), searchOpen = showSearch)
                when (target) {
                    DismissTarget.ModelSheet -> vm.closeCatalog()
                    DismissTarget.Search -> {
                        showSearch = false
                        search = ""
                    }
                    null -> Unit
                }
                target != null
            }
            // 59: Ctrl+Shift+C asks for this chat's call on the call button's terms. The drawer owns the chat list Ctrl+[ and Ctrl+] walk.
            KeyboardShortcut.Call -> {
                val readOnlyHere = chat.raw.optBoolean("read_only") || chat.raw.optBoolean("is_read_only")
                if (callShortcutReady(canonical, ready && (!call.active || activeHere), activeHere, readOnlyHere,
                        chat.streamId.isNotBlank(), voiceCallsOffered(ui.bootstrap), heldBySend = vm.heldBySend())) { callThisChat(); true } else false
            }
            KeyboardShortcut.PreviousChat, KeyboardShortcut.NextChat -> false
            null -> false
        }
    }
    val windowShortcuts = LocalWindowShortcuts.current
    val latestShortcut = rememberUpdatedState<(android.view.KeyEvent) -> Boolean> { event -> handleShortcut(event) }
    val shortcutOwner = remember { Any() }
    val modalEscapeOwner = remember { Any() }
    val drawerOwnsShortcuts = ui.showSessions && !LocalPersistentNavigation.current
    val inlineModalOpen = catalogKind.isNotBlank()
    DisposableEffect(windowShortcuts, drawerOwnsShortcuts, inlineModalOpen) {
        if (windowShortcuts != null && !drawerOwnsShortcuts) {
            windowShortcuts.register(shortcutOwner, 20) { event -> latestShortcut.value(event) }
            if (inlineModalOpen) windowShortcuts.register(modalEscapeOwner, 40) { event ->
                keyboardShortcut(event) == KeyboardShortcut.Dismiss && latestShortcut.value(event)
            }
        }
        onDispose {
            windowShortcuts?.unregister(shortcutOwner)
            windowShortcuts?.unregister(modalEscapeOwner)
        }
    }
    val learnedDustHost = LocalLearnedDustFlight.current ?: LearnedDustFlightBus.host
    val persistentNavigation = LocalPersistentNavigation.current
    // Row 371: with motion off nothing glides here, so the title stands from the first frame.
    val chatSceneHandoff = LocalChatSceneHandoff.current.takeIf { rememberMotionTier().moments() }
    ChatSceneHandoffArrival(chatSceneHandoff, chat.sessionId)
    SideEffect { learnedDustHost.showDrawer = ui.showSessions || persistentNavigation }
    val chatBefore = remember { arrayOf("") }
    val chatTurnedAt = remember(chat.sessionId) { (if (chatBefore[0].isBlank()) 0L else android.os.SystemClock.elapsedRealtime()).also { chatBefore[0] = chat.sessionId } }
    CompositionLocalProvider(LocalHandOff provides handOff, LocalChatTurnedAt provides chatTurnedAt) {
    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { learnedDustHost.origin = it.boundsInRoot().topLeft }) {
    // The chat menu may use the screen's height, so every action shows on a phone; a short window still scrolls.
    val chatWidth = maxWidth
    val callTwoPane = chatWidth >= CALL_TWO_PANE_WIDTH_DP.dp
    val sceneMoves = rememberMotionTier().moments()
    var callEntryOver by remember { mutableStateOf(true) }
    val chatStage = when {
        activeHere && showCallHistory && callEntryOver && !callTwoPane -> ChatStage.CallChat
        activeHere -> ChatStage.Call
        failedHere -> ChatStage.CallFailure
        else -> ChatStage.Conversation
    }
    // A call that fills the page, or its failure, stands there without the transcript that else says whose page this is.
    if (chatStage == ChatStage.CallFailure || chatStage == ChatStage.Call && !callTwoPane) LocalChatSceneHandoff.current?.let { SideEffect { it.shown = chat.sessionId } }
    LaunchedEffect(call.error, call.failureReason, chatStage) {
        // The call panel has its own line; don't consume the off-panel notice while it's there.
        if (chatStage != ChatStage.Call && call.failureReason.isBlank() && vm.app.calls.lineIsNew(call.error)) vm.notice(call.error)
    }
    val idleSphereShown = chatStage == ChatStage.Conversation && idleDustShown
    val chatOpeningShown = chat.sessionId.isNotBlank() && chat.status !in BeaconOffLines && !chatTranscriptShown(chat)
    IdleChatRefreshRate(
        androidx.activity.compose.LocalActivity.current,
        shouldCapIdleEmptyChat(idleSphereShown, call.active,
            liveShown || sendingShown || inPlace != null || (beacon && !ready) || chatOpeningShown),
    )
    val liveCallTranscript = callTwoPane || showCallHistory
    val actionMenuHeight = (maxHeight - 16.dp).coerceAtLeast(48.dp)
    // Landscape with the keyboard open: the field gets the room the strip and header padding would take.
    val windowHeight = maxHeight
    val shortWindow = windowHeight < 420.dp
    // Sideways with the keyboard up there is room for a line of text and little else; the gap keeps the switch from flickering.
    val wasTight = remember { booleanArrayOf(false) }
    val tight = (windowHeight < if (wasTight[0]) 240.dp else 220.dp).also { wasTight[0] = it }
    // A wide, short window (the sideways fold) keeps the transcript at half height with compact status controls.
    val compactStatusStack = windowHeight >= 600.dp && windowHeight < 820.dp && chatWidth >= 600.dp
    val finding = canonical && showSearch
    // Row 50: long-press the header menu button for the quick switcher; row 49: a gold dot when another chat is unread.
    var quickSwitcherOpen by rememberSaveable(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf(false) }
    val headerAssistantName = LocalAssistantName.current
    val headerUnreadDot = remember(glances, ui.sessions, ui.profile, chat.sessionId, ui.assistantSessionId, preferences.assistantProfile) {
        anyOtherChatUnread(ui.sessions, glances, ui.profile, chat.sessionId, preferences.assistantProfile, ui.assistantSessionId)
    }
    val translate = uiTextLookup()
    val quickSwitchEntries = remember(ui.sessions, ui.profile, preferences.assistantProfile, chat.sessionId, ui.assistantSessionId, headerAssistantName, translate) {
        quickSwitcherEntries(historyRows(ui.sessions, HistoryView.All, HistoryOrder.Recent, ui.profile, assistantProfile = preferences.assistantProfile, assistantSessionId = ui.assistantSessionId),
            ui.profile, chat.sessionId, ui.assistantSessionId, headerAssistantName, translate = translate)
    }
    val compactActivity = compactBackgroundActivity(backgroundActivity, activityPanelReady, shortWindow, compactStatusStack, finding, activeHere)
    Column(Modifier.fillMaxSize()) {
        // The unweighted composer and Find measure before the stage. Leave the controls their last 48 dp.
        val shortCallChat = chatStage == ChatStage.CallChat && shortWindow
        val reserveCallDock = if (shortCallChat) Modifier.heightIn(max = (windowHeight - 48.dp).coerceAtLeast(0.dp)) else Modifier
        val keyboardUp = WindowInsets.isImeVisible
        val fontScale = LocalDensity.current.fontScale
        if (shortCallChat && keyboardUp && call.toolApprovals.isNotEmpty()) {
            val focus = LocalFocusManager.current
            val keyboard = LocalSoftwareKeyboardController.current
            LaunchedEffect(Unit) { focus.clearFocus(); keyboard?.hide() }
        }
        if (!shortCallChat && !(tight && (activeHere && keyboardUp || fontScale > 1.3f)))
            // Tagged before the padding, so the node's top bound is the pill's own top edge (the status-bar check reads it).
            GlassPanel(Modifier.fillMaxWidth().testTag("chat-header").padding(horizontal = 12.dp, vertical = if (shortWindow || compactStatusStack) 0.dp else 8.dp), GlassMaterial.Regular, RoundedCornerShape(BeaconCorners.Panel)) {
                Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (navigationBack != null) IconButton(onClick = navigationBack, modifier = Modifier.testTag("bot-chat-back")) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText("Back to bots")) }
                    else Box {
                        val quickSwitcherLabel = uiText("Quick switcher")
                        val unreadChatsLabel = uiText("Unread chats")
                        val openNavMenu = LocalOpenNavigationMenu.current
                        val navClick: () -> Unit = { (openNavMenu ?: { vm.toggleSessions(!ui.showSessions) })() }
                        Box(Modifier.testTag("navigation-toggle")
                            .combinedClickable(
                                onClick = navClick,
                                onLongClick = { quickSwitcherOpen = true },
                                onLongClickLabel = quickSwitcherLabel,
                                role = Role.Button,
                            )
                            .padding(12.dp)) {
                            NavigationIcon()
                        }
                        if (headerUnreadDot) Box(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 4.dp).size(8.dp)
                            .background(MaterialTheme.colorScheme.primary, CircleShape)
                            .testTag("unread-menu-dot")
                            .semantics { contentDescription = unreadChatsLabel })
                        if (quickSwitcherOpen) QuickSwitcher(quickSwitchEntries,
                            onSelect = { entry ->
                                quickSwitcherOpen = false
                                if (entry.isBeacon) { vm.tab("Beacon") }
                                else {
                                    val row = ui.sessions.firstOrNull { sessionRowId(it) == entry.id && historyProfileKey(it.string("profile", ui.profile)) == historyProfileKey(entry.profile) }
                                    if (row != null) vm.openConversation(row)
                                }
                            },
                            onDismiss = { quickSwitcherOpen = false })
                    }
                    val headerTitle = titleOverride ?: if (beacon || activeHere || assistantHere) LocalAssistantName.current else chatTitleText(chat.title)
                    // The Beacon chat has its own header: the assistant's living mark and the card's status line. Other chats keep the generic one.
                    val headerProfile = vm.authenticatedScope()?.takeIf { it.session == chat.sessionId }?.profile ?: ui.profile
                    // Hermes' inventory names a chat by its newest id, which a shortened chat has after it was opened.
                    val historyPresence = historyChatPresence(workingChats[headerProfile], openRow?.let(::sessionRowId) ?: chat.sessionId, openRow?.string("active_stream_id").orEmpty())
                    // A streamed frame redraws the header only when this changes.
                    val presence by remember(observed, activeHere, ui.connected, historyPresence) { derivedStateOf { chatHeaderPresence(observed.value, activeHere, ui.connected, historyPresence) } }
                    val focus = LocalFocusManager.current
                    val inCallChat = chatStage == ChatStage.CallChat
                    val headerTag = Modifier.testTag("chat-header-title")
                    val returnToCall = if (inCallChat) headerTag.clickable(onClickLabel = uiText("Return to call"), role = Role.Button) {
                        focus.clearFocus()
                        showCallHistory = false
                    } else Modifier
                    Row(Modifier.weight(1f).then(returnToCall), verticalAlignment = Alignment.CenterVertically) {
                    Box(if (inCallChat) Modifier.clearAndSetSemantics {} else Modifier) {
                        if (beacon) BeaconPresenceMark(headerTitle, presence, size = 48.dp,
                            modifier = Modifier.beaconOpeningMark(beaconOpeningMarkVisible).onGloballyPositioned { learnedDustHost.headerBounds = it.boundsInRoot() })
                        else ChatHeaderSharedAvatar(chatSceneHandoff, chat.sessionId, headerTitle, presence, activeHere, assistantHere, beaconOpeningMarkVisible)
                    }
                    val titleAction = if (inCallChat) Modifier else headerTag.clickable(enabled = ready, onClickLabel = uiText("Chat actions")) { menu = true }
                    Column(Modifier.weight(1f).padding(start = 10.dp).heightIn(min = 48.dp).then(titleAction).padding(vertical = 4.dp), verticalArrangement = Arrangement.Center) {
                        ChatHeaderSharedTitle(chatSceneHandoff, chat.sessionId, headerTitle)
                        if (chat.privateChat) Row(Modifier.padding(top = 2.dp).testTag("private-chat-marker"), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Lock, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(4.dp))
                            Text(uiText("Private"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
                        }
                        // Read from the cached project answer, so the project shows with the chat; nothing shows for a chat in no project.
                        val headerProject = if (chat.confirmedDeleted) null else chatProjectOf(vm.dataValue("project-of:${chat.sessionId}"), chat.sessionId)
                        // In the Beacon chat a running turn or a call is the status line; otherwise the project or tagline.
                        // The model is not named here: the composer's model chip already shows it.
                        val headerLine = chatHeaderLine((chat.streamId.isNotBlank() || sendReceived(chat)) && !beacon && !activeHere, hasLiveReply, activeHere && !beacon, "", beacon || activeHere, headerProject?.string("name").orEmpty(),
                            liveLine = headerLiveLine(liveStatusLine(chat)))
                        val beaconStatusShown = beacon && presence != BeaconPresence.Idle
                        if (compactActivity == null) {
                            if (beaconStatusShown) BeaconStatusText(beaconStatus(presence, ""), presence, MaterialTheme.typography.labelSmall, Modifier.testTag("beacon-header-status"))
                            else if (headerLine.project.isNotBlank() || headerLine.text.isNotBlank()) ChatHeaderSubtitle(headerLine)
                        } else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (beaconStatusShown) BeaconStatusText(beaconStatus(presence, ""), presence, MaterialTheme.typography.labelSmall, Modifier.weight(1f, fill = false).testTag("beacon-header-status"))
                            else if (headerLine.project.isNotBlank() || headerLine.text.isNotBlank()) ChatHeaderSubtitle(headerLine, Modifier.weight(1f, fill = false))
                            CompactBackgroundActivity(compactActivity, openActivity)
                        }
                    }
                    }
                    // Closing find from here also clears it, so no highlight outlives the find bar.
                    IconButton(onClick = { showSearch = !showSearch; if (!showSearch) search = ""; if (activeHere && showSearch) showCallHistory = true }, enabled = canonical) { Icon(Icons.Rounded.Search, uiText("Search in chat")) }
                    Box {
                        IconButton(onClick = { menu = true }, enabled = ready) { Icon(Icons.Rounded.MoreVert, uiText("Chat actions")) }
                        val assistantName = LocalAssistantName.current
                        val context = LocalContext.current
                        val shareTitle = uiText("Share chat")
                        val shareYou = uiText("You")
                        val noShareApp = uiText("No app can share this chat")
                        val endCall = uiText("End this call to continue")
                        // One chat action as a menu row; Delete is red, as it is in History.
                        val actionItem: @Composable (String) -> Unit = { title ->
                            val label = conversationActionLabel(title, openChatPinned(ui.sessions, chat, ui.profile), chat.raw.optBoolean("archived")).replaceFirstChar { it.uppercase() }
                            val blocked = activeHere && title in setOf("Delete conversation", "Undo last turn", "Compress context", "Shorten history")
                            val ink = if (title in destructiveConversationActions) MaterialTheme.colorScheme.error else Color.Unspecified
                            DropdownMenuItem({ Column { Text(conversationMenuTitle(uiText(label))); if (blocked) Text(endCall, style = MaterialTheme.typography.labelSmall) } }, onClick = { menu = false; moreMenu = false; chatAction(vm, title) }, enabled = nativeConversationAction(title) && (canonical && !chat.confirmedDeleted || title == "New conversation") && !blocked, leadingIcon = { Icon(chatActionIcon(label), null) },
                                colors = MenuDefaults.itemColors(textColor = ink, leadingIconColor = ink), modifier = Modifier.testTag("conversation-action:$title"))
                        }
                        GlassDropdownMenu(menu && ready, { menu = false }, modifier = Modifier.heightIn(max = actionMenuHeight).width(MENU_WIDTH).testTag("conversation-actions-menu")) {
                            if (beacon) { DropdownMenuItem({ Text(uiText("Call history")) }, { menu = false; showCallHistorySheet = true }, leadingIcon = { Icon(Icons.Rounded.History, null) }, modifier = Modifier.testTag("call-history-open")); HorizontalDivider() }
                            // Groups are split by dividers, without headings; Delete sits apart at the very end, in red.
                            val menuGroups = conversationMenuGroups(conversationActionGroups.values.toList(), dropNewConversation = permanentBotChat)
                            menuGroups.daily.forEachIndexed { index, titles ->
                                if (index > 0) HorizontalDivider()
                                // Nothing to branch from before the first message.
                                titles.forEach { if (it != "Branch" || chat.messages.isNotEmpty()) actionItem(it) }
                            }
                            HorizontalDivider()
                            // The row stays while the menu is open, also when the waiting message goes out.
                            val waiting = remember { chat.queued.any { it.inBox() } || chat.uncertain.isNotBlank() }
                            if (waiting) DropdownMenuItem({ Text(uiText("Message queue")) }, {
                                menu = false; follow = true
                                scope.launch { list.scrollToItem((list.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)) }
                            }, enabled = !activeHere, leadingIcon = { Icon(busyIntentIcon(BusyIntent.Queue), null) })
                            if (quotedFieldValue(composerDraft).text.startsWith("/")) DropdownMenuItem({ Text(uiText(if (chat.streamId.isNotBlank()) "Queue as text" else "Send as text")) }, { menu = false; vm.setComposerExpanded(false); if (chat.streamId.isNotBlank()) vm.queue() else vm.send() }, enabled = sendAsTextEnabled(canonical, activeHere, chat.uncertain.isNotBlank(), vm.onRetainedPage()),
                                leadingIcon = { Icon(busyIntentIcon(if (chat.streamId.isNotBlank()) BusyIntent.Queue else null), null) })
                            if (canonical && !chat.confirmedDeleted) ConversationProjectItem(vm, chat.sessionId, onAdd = { projects = true }, onDone = { menu = false }, enabled = !activeHere && chat.streamId.isBlank())
                            if (canonical && chat.messages.isNotEmpty()) DropdownMenuItem({ Text(uiText("Share chat")) }, { menu = false
                                runCatching { context.startActivity(Intent.createChooser(formattedShareIntent(conversationShareText(conversationShareMessages(chat.messages, uiWords), assistantName, shareYou, chat.messages.map { it.sender })), shareTitle)) }
                                    .onFailure { vm.notice(shareFailureText(it, noShareApp)) } }, leadingIcon = { Icon(Icons.Rounded.Share, null) })
                            if (canonical && isThreadSource(chat.raw.string("source"))) DropdownMenuItem({ Text(uiText("Scheduled posts")) }, { menu = false; threadPosts = true }, leadingIcon = { Icon(Icons.Rounded.Schedule, null) })
                            if (canonical && !chat.confirmedDeleted) {
                                val chatIsUnread = markedRow?.let { sessionUnread(it, glances, ui.profile, open = false) }
                                    ?: chatUnread(rowActivityMillis(chat.raw), glances.rows["${ui.profile}:${chat.sessionId}"],
                                        glances.base[ui.profile] ?: Long.MAX_VALUE, open = false, lastReadAtSeconds = sessionLastReadAtSeconds(chat.raw))
                                DropdownMenuItem({ Text(uiText(if (chatIsUnread) "Mark read" else "Mark unread")) }, {
                                    menu = false; vm.setChatUnread(ui.profile, chat.sessionId, unread = !chatIsUnread)
                                }, leadingIcon = { Icon(if (chatIsUnread) Icons.Rounded.MarkEmailRead else Icons.Rounded.MarkEmailUnread, null) },
                                    modifier = Modifier.testTag("conversation-mark-unread"))
                            }
                            if (canonical && !chat.confirmedDeleted && chat.sessionId.isNotBlank()) ConversationMuteItem(vm, chat.sessionId) { menu = false; muteMenu = true }
                            // The developer-facing actions live one step away from the daily ones.
                            if (canonical) DropdownMenuItem({ Text(uiText("More")) }, { menu = false; moreMenu = true }, leadingIcon = { Icon(Icons.Rounded.MoreHoriz, null) }, trailingIcon = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null) }, modifier = Modifier.testTag("conversation-more"))
                            DropdownMenuItem({ Text(uiText("Chat preferences")) }, { menu = false; vm.more("Settings") }, leadingIcon = { Icon(Icons.Rounded.Tune, null) })
                            if (menuGroups.destructive.isNotEmpty()) { HorizontalDivider(); menuGroups.destructive.forEach { actionItem(it) } }
                        }
                        GlassDropdownMenu(muteMenu && ready, { muteMenu = false }, modifier = Modifier.testTag("conversation-mute-menu")) { ConversationMuteChoices(vm, chat.sessionId) { muteMenu = false } }
                        GlassDropdownMenu(moreMenu && ready, { moreMenu = false }, modifier = Modifier.heightIn(max = actionMenuHeight).testTag("conversation-more-menu")) {
                            conversationMoreActions.forEach { actionItem(it) }
                            // A developer aid: debug builds only.
                            if (BuildConfig.DEBUG) {
                                val idCopiedLabel = uiText("Conversation ID copied")
                                DropdownMenuItem({ Text(uiText("Copy conversation ID")) }, { moreMenu = false
                                    writeClipboardText(context, "Conversation ID", chat.sessionId, alwaysSensitive = true); if (copyNoticeNeeded()) vm.notice(idCopiedLabel) }, leadingIcon = { Icon(Icons.Rounded.ContentCopy, null) })
                            }
                        }
                    }
                }
            }
        // One scene state at a time: chat, call, View chat or a failed call. The transcript list stays hoisted above.
        // The outgoing call keeps its last live state so a hang-up never turns it into an idle call.
        var lastActiveCall by remember { mutableStateOf<CallState?>(null) }
        var lastFailedCall by remember { mutableStateOf<CallState?>(null) }
        SideEffect {
            if (activeHere) lastActiveCall = call
            if (failedHere) lastFailedCall = call
        }
        // A View-chat tap made during a real move waits for the move to end before swapping the transcript in place.
        LaunchedEffect(chatStage, sceneMoves) {
            if (!activeHere || !sceneMoves) { callEntryOver = true; return@LaunchedEffect }
            if (chatStage == ChatStage.CallChat) { callEntryOver = true; return@LaunchedEffect }
            if (chatStage == ChatStage.Call) {
                callEntryOver = false
                delay(BeaconMotion.Emphasis.toLong())
                callEntryOver = true
            } else callEntryOver = true
        }
        val shownCall = if (activeHere) call else lastActiveCall ?: call
        val speakerMenu = if (activeHere) key(call.callId) { rememberSaveable { mutableStateOf(false) } } else null
        val watchPhone = if (activeHere) rememberWatchPhone(call) else ({})
        val shownFailure = if (failedHere) call else lastFailedCall ?: call
        val stageContent: @Composable (ChatStage, Modifier) -> Unit = { showing, area ->
            CompositionLocalProvider(LocalConversationScrollEnabled provides (showing == chatStage), LocalSpeakerMenu provides speakerMenu.takeIf { showing == chatStage }) {
                when (showing) {
                    ChatStage.Call, ChatStage.CallChat -> {
                        BeaconCallStage(vm, shownCall, watchPhone, sceneMoves, showing == ChatStage.CallChat, shortWindow, { if (activeHere) showCallHistory = it }, area, presenceMorph, { pane, shared -> conversationContent(pane, shared, !shared) }) {
                            if (!callTwoPane) showCallHistory = true
                            // At the chat's end the call's newest words already stand there, unless something came after them: he stays with them.
                            else if (!follow && (list.canScrollForward || laterPost)) {
                                callHistoryTargetSession = chat.sessionId
                                callHistoryTargetId = shownCall.callId
                            }
                        }
                    }
                    ChatStage.CallFailure -> CallFailurePanel(
                        shownFailure,
                        onSignIn = { vm.closeCallFailure(shownFailure.callId); vm.connect(vm.ui.value.origin) },
                        onVoiceSettings = { vm.closeCallFailure(shownFailure.callId); vm.more(voiceKeySetupPage()) },
                        onRetry = { vm.retryCall(shownFailure.callId) },
                        onClose = { vm.closeCallFailure(shownFailure.callId) },
                        modifier = area,
                        onOpen = { vm.openEndedCall(shownFailure) },
                    )
                    ChatStage.Conversation -> Column(area.clipToBounds()) {
                        if (!beacon && call.conversationScope == vm.authenticatedScope() && call.transcriptLabel().isNotBlank()) Text(call.transcriptLabel(), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.labelSmall)
                        if (currentCallbackRows.isNotEmpty()) CallingBackRows(
                            currentCallbackRows, callHistoryClient,
                            onRemoved = { id ->
                                callbackRows = callbackRows.filterNot { it.jobId == id }
                                CallHistoryMemory.removeCallback(callHistoryScope, id)
                            },
                            onUnconfirmed = { id ->
                                callbackRows = callbackRows.map { if (it.jobId == id) it.copy(cancelUnconfirmed = true) else it }
                                CallHistoryMemory.markCallbackUnconfirmed(callHistoryScope, id)
                            },
                            onKeepConnected = { vm.setKeepConnectedEnabled(true) },
                            modifier = Modifier.widthIn(max = ChatReadingColumnWidth).fillMaxWidth().align(Alignment.CenterHorizontally).padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        conversationContent(Modifier.weight(1f).widthIn(max = ChatReadingColumnWidth).fillMaxWidth().align(Alignment.CenterHorizontally), true, callTwoPane)
                    }
                }
            }
        }
        val hasWork = activityPanelReady && (backgroundActivity?.let { it.active || it.items.isNotEmpty() } == true || backgroundStops.pending != null || backgroundStops.failure.isNotBlank())
        val runningHere = if (!activityShown || !hasWork) null else RunningHere(activityScope, backgroundActivity?.items.orEmpty().mapTo(HashSet()) { it.id }) {
            // Nothing to show here means nothing above the jobs, not a line that says so.
            ChatActivityBody(backgroundActivity, backgroundStops, stopBackground, helperTail, helperSteer, openHelper, sayNothing = false)
        }
        // Around the message box as well, so it and its bars stand under the chat and not under what is open beside it.
        ChatWorkbenchHost(
            vm, vm.authenticatedScope(), observed, list, reading, wide = chatWidth >= WorkbenchTwoPaneWidthDp.dp, here = chatStage == ChatStage.Conversation,
            modifier = Modifier.weight(1f).fillMaxWidth(), backCloses = !ui.showSessions || persistentNavigation, runningHere = runningHere,
            moved = { if (!follow && search.isBlank()) savePlace() },
            follows = { follow && !ownerScrolling && search.isBlank() }, readFromItsStart = { promptGrowth.value == 0f && observed.value.streamId.let { it.isNotBlank() && it != jumpedStream } }, stopFollowing = { follow = false },
        ) {
        BeaconSceneSwitch(
            targetState = chatStage,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            label = "chat-stage",
            contentKey = { chatSceneKey(it, callTwoPane) },
            direction = ::chatSceneDirection,
            back = if (chatStage == ChatStage.CallChat) ({ showCallHistory = false }) else null,
        ) { showing -> stageContent(showing, Modifier.fillMaxSize()) }
        // Finding is reading: the composer steps aside so matches get the room, and comes back when find closes.
        // During a call the conversation panel can be searched too, so its steps show there as well.
        // Keep the composer outside BeaconSceneSwitch: a nested scene visibility scope would ignore the model chip's catalog visibility.
        if (ready && finding) Box(reserveCallDock.fillMaxWidth().onSizeChanged { onComposerHeight(it.height) }.clearOfCallCards(), contentAlignment = Alignment.Center) {
            FindNavigator((pastAnswer?.takeIf { it.ids.isNotEmpty() } ?: findAnswer)?.barWord(findQuery).orEmpty(), shownPosition, matchCount,
                onOlder = { if (matchCount > 0) foundAt = "" to shownPosition + 1 },
                onNewer = { foundAt = "" to shownPosition - 1 })
        }
        if ((ready || beaconOpeningShown || keptBeaconChat || beaconComposerOnly) && !finding) {
            val composer: @Composable () -> Unit = {
                val plan by remember(observed) { derivedStateOf(structuralEqualityPolicy()) { observed.value.plan } }
                val opening = !ready && !cachedComposerReady
                var smallHeight by remember { mutableIntStateOf(0) }
                Column(Modifier.fillMaxWidth().testTag("composer-area")
                    // Only the change between small and large moves; while typing the box has its own height in the same frame.
                    .layout { measurable, constraints ->
                        val large = promptGrowth.value
                        val moving = large != if (promptExpanded) 1f else 0f
                        // Growing, the content is stretched to the height in between; shrinking, it is already small and stays at the bottom.
                        val stretched = if (moving && promptExpanded) smallHeight + ((constraints.maxHeight - smallHeight) * large).toInt() else null
                        val placeable = measurable.measure(if (stretched == null) constraints else constraints.copy(minHeight = stretched, maxHeight = stretched))
                        val height = if (moving && !promptExpanded) placeable.height + ((constraints.maxHeight - placeable.height) * large).toInt() else placeable.height
                        layout(placeable.width, height) { placeable.place(0, height - placeable.height) }
                    }
                    .then(if (promptExpanded) Modifier.fillMaxHeight() else Modifier)
                    // Large, it reports nothing: the shell's notices keep their place above the small box's height.
                    .onSizeChanged { if (!promptExpanded) { smallHeight = it.height; onComposerHeight(it.height) } }) {
                    if (!promptExpanded && !tight) {
                        if (ready) ChatNoticeDock(vm.chatNotices, vm.authenticatedScope(),
                            Modifier.widthIn(max = ChatReadingColumnWidth).fillMaxWidth().heightIn(max = if (shortWindow) 64.dp else 148.dp)
                                .align(Alignment.CenterHorizontally).padding(horizontal = 12.dp))
                        val readOnly = chat.raw.optBoolean("read_only") || chat.raw.optBoolean("is_read_only")
                        if (ready && globalPause?.opt("engaged") == true) {
                            GlobalPauseBar(globalPause?.optString("reason").orEmpty(), resumeEnabled = ui.connected && !readOnly) {
                                vm.runSlashCommand("pause", "off")
                            }
                        }
                        if (ready) BackgroundModesBlock(plan, controlBusy, controlFailure, windowHeight = windowHeight, compact = compactStatusStack) { action ->
                            val viewed = activityScope
                            if (viewed == null || controlBusy) controlFailure = true else {
                                controlBusy = true
                                controlFailure = false
                                vm.controlGoal(viewed, action) { ok ->
                                    controlBusy = false
                                    controlFailure = !ok
                                }
                            }
                        }
                        AnimatedBackgroundActivityStrip(
                            backgroundActivity?.takeIf { !shortWindow && !compactStatusStack && activityPanelReady && !activeHere }?.let { activity ->
                                if (activitySheet) activity.copy(items = activity.items.map { it.copy(elapsedSeconds = null, startedAtSeconds = null) }) else activity
                            }, motionEnabled,
                            Modifier.widthIn(max = ChatReadingColumnWidth).fillMaxWidth().align(Alignment.CenterHorizontally),
                            onClick = openActivity,
                        )
                    }
                    // Leaving for a call, it keeps the look it had a moment before: the call state is read again only after it is gone.
                    Box(Modifier.fillMaxWidth().then(if (promptExpanded) Modifier.weight(1f) else Modifier).clearOfCallCards(), contentAlignment = Alignment.Center) {
                        Composer(vm, activeHere, call.active, ready && (!call.active || activeHere), callThisChat, composerDetails,
                            { composerDetails = it }, calling = calling, opening = opening,
                            drawerOwnsShortcuts = drawerOwnsShortcuts, catalogOpen = catalogKind.isNotBlank(), catchUpInput = catchUpInput,
                            promptExpanded = promptExpanded, tight = tight || shortCallChat) {
                            if (ready) {
                                val scope = vm.authenticatedScope()
                                val goalEditor by vm.goalEditor.collectAsStateWithLifecycle()
                                val editor = goalEditor.takeIf { it.scope == scope }
                                key(scope) {
                                    SessionPlanBlock(plan,
                                        controlsEnabled = ui.connected && scope != null && !chat.raw.optBoolean("read_only") &&
                                            !chat.raw.optBoolean("is_read_only"),
                                        busy = editor?.busy == true, notice = editor?.notice.orEmpty(),
                                        onControl = { verb -> scope?.let { vm.controlGoal(it, verb) } },
                                        onEdit = { title -> scope?.let { vm.editGoal(it, title) } },
                                        showCompletion = !plan.completionDismissed && plan.completionRow.isBlank())
                                }
                            }
                        }
                    }
                }
            }
            // One shape with motion on or off (UX-REVIEW2-129 P0-1): motion turns off while the picker covers Beacon, and a second shape
            // here disposed the composer and its picker result launchers with it. With motion off it shows and hides at once.
            AnimatedVisibility(
                visible = !activeHere || liveCallTranscript, modifier = reserveCallDock,
                enter = if (motionEnabled) fadeIn(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing)) + expandVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) else EnterTransition.None,
                exit = if (motionEnabled) fadeOut(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing)) + shrinkVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) else ExitTransition.None,
                label = "composer",
            ) {
                // ExitTransition.None still ends a frame after the call stage appears; with motion off the composer leaves in that same frame.
                if (motionEnabled || !activeHere || liveCallTranscript) composer()
            }
        }
        }
    }
    if (!activityShown && (backgroundStops.pending != null || backgroundStops.failure.isNotBlank())) Box(Modifier.align(Alignment.BottomCenter).padding(horizontal = 16.dp, vertical = 80.dp)) {
        if (backgroundStops.pending != null) BackgroundStopUndo(backgroundStops) else BackgroundStopError(backgroundStops)
    }
    // queue-design: messages leaving the box (or a steer typed in) fly over everything to their place in the chat.
    HandOffOverlay(handOff, Modifier.matchParentSize(), drawn = remember(messages) { messages.mapNotNullTo(HashSet()) { m -> m.id.removePrefix("queued:").takeIf { m.id.startsWith("queued:") } } })
    LearnedDustFlightLayer(learnedDustHost, modifier = Modifier.fillMaxSize())
    }
    }
    side?.takeIf { ready && it.scope == vm.authenticatedScope() }?.let { question -> AlertDialog(onDismissRequest = vm::closeSideQuestion, title = { Text(uiText("Side question")) }, text = { Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { Text(question.question, style = MaterialTheme.typography.titleMedium); Text(question.status, color = MaterialTheme.colorScheme.onSurfaceVariant); Markdown(if (question.status in setOf("Complete", "Stopped")) question.text else withoutHalfSession(question.text), vm, question.scope.session(question.sessionId), interactive = false) } }, confirmButton = { TextButton(onClick = vm::closeSideQuestion) { Text(uiText("Close")) } }, dismissButton = { TextButton(onClick = vm::resumeSideQuestion) { Text(uiText("Reconnect")) } }) }
    // A command's long report, in the side question's own dialog: scrollable, Markdown drawn as in the chat, closed only by the person.
    commandReport?.takeIf { ready }?.let { report -> AlertDialog(onDismissRequest = vm::closeCommandReport, title = { Text(report.title) }, text = { Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()).testTag("command-report")) { Markdown(report.text, vm, interactive = false) } }, confirmButton = { TextButton(onClick = vm::closeCommandReport, modifier = Modifier.testTag("command-report-close")) { Text(uiText("Close")) } }) }
    if (canonical) {
        if (LocalGlassEnabled.current) GlassModelPickerSheet(vm, vm::closeCatalog) else NativeCatalog(vm)
    }
    if (activitySheet && activityPanelReady) ChatActivitySheet(backgroundActivity, stopBackground, backgroundStops, helperTail, helperSteer, openHelper) { activitySheet = false }
    if (threadPosts && chat.sessionId.isNotBlank()) ThreadSchedulesSheet(vm, chat.sessionId, chat.title, preset = threadPreset) { threadPosts = false; threadPreset = null }
    if (showCallHistorySheet && beacon) CallHistorySheet(vm, onOpenCall = { conversationId, callId ->
        showCallHistorySheet = false
        showSearch = false
        search = ""
        follow = false
        val belongsHere = callIsInChat(conversationId, chat.sessionId, openRow)
        callHistoryTargetSession = if (belongsHere) chat.sessionId else conversationId
        callHistoryTargetId = callId
        if (!belongsHere) vm.selectSession(conversationId)
    }, onDismiss = { showCallHistorySheet = false }, openRow = openRow)
}

internal fun acceptsInitialConversationEdit(
    inputScope: Scope?,
    currentScope: Scope?,
    ownerScope: Scope?,
    newChatOpening: Boolean,
    sameClient: Boolean,
    callActive: Boolean,
): Boolean = sameClient && newChatOpening && !callActive && inputScope?.session.isNullOrBlank() &&
    ownerScope != null && currentScope?.copy(session = "") == ownerScope

/** The chat fields the composer reads. Streaming changes only the live text, so collecting this snapshot keeps the text field, menus and attachments out
 *  of every token's recomposition. */
internal data class ComposerChat(
    val sessionId: String = "", val raw: JSONObject = JSONObject(), val queued: List<QueuedMessage> = emptyList(),
    val status: String = "", val streamId: String = "", val uncertain: String = "", val projectionReady: Boolean = true,
    val sessionReasoningEffort: String = "", val lostChoice: Boolean = false, val sendInFlight: Boolean = false, val hasReplies: Boolean = false,
    /** queue-design: Hermes is asking a question (its card is up), so a message typed now waits in the queue. */
    val question: Boolean = false,
    /** fixrev-queue2: the messages the chat draws as the phone's own copy ([localCopies]); only these take a flight from the tray. */
    val ownCopies: Set<String> = emptySet(),
    val hasMessages: Boolean = false,
    val privateChat: Boolean = false,
    val queueHeld: Boolean = false,
    val hasCard: Boolean = false,
    val newestIsReply: Boolean = false,
)
/** The composer reads the same one meaning: only a stream it shows is a running reply. */
internal fun ComposerChat.replyRunning(): Boolean = streamId.isNotBlank()
internal fun composerChat(state: ChatState) = ComposerChat(state.sessionId, state.raw, state.queued, state.status, state.streamId, state.uncertain,
    state.projectionReady, state.sessionReasoningEffort, lostChoiceShown(state), chatSendInFlight(state), state.messages.any { it.role == "assistant" }, state.clarification != null,
    localCopies(state.messages, state.queued).mapTo(HashSet()) { it.id }, hasMessages = state.reading || chatLoadFailed(state) || state.hasConversation(), privateChat = state.privateChat, queueHeld = state.queueHeld,
    hasCard = state.approval != null || state.clarification != null || state.waitingApprovals.isNotEmpty() || state.waitingClarifications.isNotEmpty() || state.connection != null,
    newestIsReply = newestMessageIsReply(state.messages))

/** The composer's context share: Hermes' own used and window figures, never a sum of the token totals. */
internal data class ComposerContextUsage(val percent: Int, val used: Long, val window: Long)

/** What the tiny ring may claim: null when Hermes did not count this chat, or did not send both figures. */
internal fun composerContextUsage(figures: SessionUsageFigures, hasReplies: Boolean): ComposerContextUsage? {
    if (sessionUsageUnreported(figures, hasReplies)) return null
    val used = figures.used ?: return null
    val window = figures.window?.takeIf { it > 0 } ?: return null
    return ComposerContextUsage(figures.percent ?: return null, used, window)
}

internal const val ComposerExpandMinChars = 120
internal const val ComposerExpandMinLines = 4

/** An empty guess for a composer with no client yet. */
private val NoPromptSuggestion = kotlinx.coroutines.flow.MutableStateFlow<dev.hermes.android.data.NativePromptSuggestion?>(null)

/** A long prompt earns the expand corner; the ordinary one-line drafts keep the plain field. */
internal fun composerPromptNeedsExpand(text: String): Boolean = text.length >= ComposerExpandMinChars || text.lines().size >= ComposerExpandMinLines

private val queueCommand = Regex("^/queue(?=\\s|$)", RegexOption.IGNORE_CASE)

/** The composer's outer shell: the glass skin replaces its solid pane; every other skin keeps the exact Surface. */
@Composable private fun ComposerShell(modifier: Modifier, border: BorderStroke, content: @Composable () -> Unit) {
    if (LocalGlassEnabled.current) {
        // The material draws its own visible rim, so only the focused 2 dp ring is passed on top of it.
        GlassPanel(modifier, GlassMaterial.Regular, RoundedCornerShape(BeaconCorners.Panel), border.takeIf { it.width.value > 1f }) { content() }
    } else {
        Surface(modifier, shape = RoundedCornerShape(BeaconCorners.Panel), color = MaterialTheme.colorScheme.surfaceContainerHigh, border = border) { content() }
    }
}

/** [opening]: Beacon's conversation is still opening, so the composer holds its place but is idle and shows nothing of the chat that was open before. */
@SuppressLint("StateFlowValueCalledInComposition", "FlowOperatorInvokedInComposition") // collected flow observes later changes; Compose 1.11 lint mistakes List.map for Flow.map
@Composable private fun Composer(vm: BeaconViewModel, callActive: Boolean, anyCallActive: Boolean, callAvailable: Boolean, onCall: () -> Unit, details: Boolean, onDetails: (Boolean) -> Unit, calling: Boolean = false, opening: Boolean = false, drawerOwnsShortcuts: Boolean = false, catalogOpen: Boolean = false, catchUpInput: String = "", promptExpanded: Boolean = false, tight: Boolean = false, goalDock: @Composable () -> Unit = {}) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val liveChat by remember(vm) { vm.chat.map(::composerChat).distinctUntilChanged() }.collectAsStateWithLifecycle(remember(vm) { composerChat(vm.chat.value) })
    val chat = if (opening) ComposerChat() else liveChat
    val liveDraft by vm.composer.collectAsStateWithLifecycle()
    val inputClient = vm.client
    val promptSuggestion by (inputClient?.promptSuggestion ?: NoPromptSuggestion).collectAsStateWithLifecycle()
    val heldBySend = chat.sendInFlight && vm.heldBySend()
    val draft = if (opening) TextFieldValue() else vm.visibleComposer(liveDraft)
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val busyOverride by vm.busySendOverride.collectAsStateWithLifecycle()
    val busyAction = busyOverride ?: preferences.busySendAction
    val settings = LocalBeaconSettings.current
    val readOnly = chat.raw.optBoolean("read_only") || chat.raw.optBoolean("is_read_only")
    val canonical = chat.sessionId.isNotBlank()
    val editable = !opening && ((chat.projectionReady || ui.newChatOpening) && (canonical || vm.canComposeInitialChat()) || vm.newChatComing())
    // A chat that stays on screen only because it cannot open now (Beacon off for the profile, or access refused) has no send: its own line says why.
    val retainedPage = !opening && vm.onRetainedPage()
    // A new chat with no conversation behind it opens one by itself; a missed start (a setup that ended another way, the app away at that moment) is asked for again here.
    val wantsChat = !opening && initialChatNeedsOpening(ui, chat.sessionId)
    LaunchedEffect(wantsChat, ui.connected) { if (wantsChat) vm.openInitialChat() }
    // A timed message's moment can come while this page stands open, and nothing here recomposes then: the label below asks the clock when it
    // passes, so the word, the tap and the drain agree. One wake at the earliest moment still pending, and nothing running when no row waits. A
    // sleeping phone's timers stand still, so a return to the page looks at the clock again.
    var nowMs by remember { mutableStateOf(System.currentTimeMillis()) }
    val sendAtDue = nextSendAtMoment(chat.queued, nowMs)
    val pageLifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(sendAtDue, pageLifecycle) {
        if (sendAtDue != null) pageLifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (System.currentTimeMillis() < sendAtDue) delay(sendAtDue - System.currentTimeMillis())
            nowMs = System.currentTimeMillis()
        }
    }
    val composerScope = rememberCoroutineScope()
    val liveFiles by vm.attachments.collectAsStateWithLifecycle()
    // As its words, a send's files are out of the box from the tap (the bubble has them).
    val files = if (opening) emptyList<JSONObject>() else vm.visibleComposerAttachments(liveFiles)
    val slashSession = vm.slashCatalogSession()
    val slashCatalog = vm.dataValue("slash:catalog")?.takeIf { it.string("session_id").let { id -> id.isEmpty() || id == slashSession } }
    val catalogAnswersChat = slashCatalog != null && !slashCatalog.optBoolean("_stale") &&
        recordError(slashCatalog).isBlank() && (slashCatalog.opt("shared") == false || slashCatalog.string("session_id", slashSession) == slashSession)
    val defaultsRecord = vm.dataValue("profile-defaults")
    val pickerModels = vm.dataValue("picker:models")
    val livePreparing by vm.attachmentPreparation.collectAsStateWithLifecycle()
    val preparing = if (opening) emptyList<JSONObject>() else livePreparing
    val context = LocalContext.current
    val inputScope = vm.authenticatedScope()
    val voiceRetryScope = inputScope ?: (inputClient?.scope ?: Scope(ui.origin, ui.owner, ui.profile)).let { owner ->
        remember(owner, chat.sessionId) { owner.session(chat.sessionId) }
    }
    val composerLimit by vm.composerLimit.collectAsStateWithLifecycle()
    val voiceRetries by vm.voiceNoteRetries.collectAsStateWithLifecycle()
    val voiceRetry = voiceRetries[voiceRetryScope.key]
    val voiceBusy by vm.voiceNoteBusy.collectAsStateWithLifecycle()
    val voiceTranscribing = voiceRetryScope.key in voiceBusy
    val haptics = rememberBeaconHaptics()
    val dictationFactory = LocalDictationFactory.current
    val dictationState = remember(inputScope) { ComposerDictationState() }
    var dictationEngine by remember(inputScope) { mutableStateOf<DictationEngine?>(null) }
    var dictating by remember(inputScope) { mutableStateOf(false) }
    var voiceRecording by remember(inputScope) { mutableStateOf(VoiceNoteRecording()) }
    val voiceController = remember(inputScope) { VoiceNoteController(context, composerScope, { voiceRecording = it }) }
    val voicePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted -> if (!granted) vm.notice("Allow microphone access to record a voice note.") }
    val endVoiceNote: (Boolean, (VoiceNoteClip, List<Float>) -> Unit) -> Unit = { interrupted, take ->
        val (recording, samples) = voiceRecording.run { active to samples }
        val (release, clip) = voiceController.finish()
        if (release == VoiceNoteRelease.Send && clip != null) {
            take(clip, voiceWaveformBars(samples, VOICE_NOTE_WAVEFORM_BARS))
        } else if (interrupted && recording && release == VoiceNoteRelease.TooShort) vm.notice("Recording stopped")
    }
    val finishVoiceNote: (Boolean) -> Unit = { interrupted -> endVoiceNote(interrupted) { clip, waveform -> vm.sendVoiceNote(clip, waveform, voiceRetryScope, interrupted) } }
    var embeddedPhotos by rememberSaveable(inputScope?.key) { mutableStateOf(false) }
    val destination by vm.composerDestination.collectAsStateWithLifecycle()
    val homeFolder by vm.composerDefaultFolder.collectAsStateWithLifecycle()
    val destinationScope = inputScope ?: inputClient?.scope ?: vm.restoredScope()
    val shownDestination = destination.takeIf {
        it.scope == destinationScope || it.working && it.switchingProfile && destinationScope?.let { scope -> it.scope?.sameAccount(scope) } == true
    } ?: ComposerDestination()
    val showDestination = !opening && !readOnly && !retainedPage && !chat.hasMessages && (vm.hasComposerDestination() || shownDestination.working)
    // The switch opens a page of the Chat tab: over the assistant's chat, or in Bot Mode, it could not turn the page he sees.
    val showPrivateToggle = ui.tab == "Chat" && !ui.botModeEnabled && !opening && !readOnly && !retainedPage && editable && !chat.hasMessages
    // Beside a call the two rows stand, so an empty chat's words do not move; they only ask for anything when no call is on.
    LaunchedEffect(showPrivateToggle, callActive, destinationScope, ui.connected) { if (showPrivateToggle && !callActive && ui.connected) vm.readyPrivateChat() }
    LaunchedEffect(showDestination, callActive, destinationScope) {
        if (showDestination && !callActive && destinationScope != null) vm.restoreComposerDestination(destinationScope)
    }
    var destinationOpen by remember(destinationScope) { mutableStateOf(false) }
    val profiles = vm.dataValue("navigation-profiles")
    val projects = vm.dataValue("native-projects")
    val projectRead = vm.dataValue("project-of:${chat.sessionId}")
    val destinationProject = chatProjectOf(projectRead, chat.sessionId)
    val chosenProject = destinationProject?.string("id").orEmpty()
    val chosenProjectName = destinationProject?.string("name").orEmpty()
    val goalEditor by vm.goalEditor.collectAsStateWithLifecycle()
    val goalScope = inputScope?.takeIf { goalEditor.scope == it && goalEditor.armed }
    val goalArmed = goalScope != null
    val mobileCommands = rememberOfferedCommands(slashCatalog, chat.privateChat)
    val catalogRows = remember(slashCatalog) { slashCatalog?.rows("commands").orEmpty() }
    // A read that failed leaves no list, but the phone knows Hermes' built-in names: a command typed then still goes, and the list is asked again below.
    val commandNames = remember(mobileCommands, slashCatalog, chat.privateChat) {
        mobileCommands.map { it.string("name") }.ifEmpty { if (recordError(slashCatalog).isNotBlank()) knownSlashCommandNames(chat.privateChat) else emptyList() }
    }
    val visibleDraft = quotedFieldValue(draft)
    val visibleText = visibleDraft.text
    val hasQuote = visibleText.length != draft.text.length
    val composerTooLong = !opening && composerLimit == draft.text
    val typedName = nativeSlashName(visibleText, commandNames) ?: visibleText.takeIf { it.startsWith('/') }
        ?.drop(1)?.takeWhile { !it.isWhitespace() }?.takeIf { phoneCommandAction(it, catalogRows) != null }
    val localAction = if (!goalArmed && !callActive) typedName?.let { phoneCommandAction(it, catalogRows) } else null
    val commandName = typedName?.let { name -> mobileCommands.firstOrNull { it.string("name").equals(name, true) }?.string("canonical").orEmpty().ifBlank { name } }
    val commandArgument = if (commandName != null) nativeSlashArgument(visibleText) else ""
    // A command Hermes only builds a message for (/plan check these …) reads as the message it is: no command list under it and no "Run command".
    val buildsMessage = commandBuildsMessage(commandName.orEmpty(), mobileCommands, commandArgument)
    val explicitQueue = commandName == "queue" || queueCommand.containsMatchIn(visibleText)
    val finishDictation: () -> Unit = {
        val engine = dictationEngine
        dictationEngine = null
        dictating = false
        if (engine != null) vm.endDictation = null
        engine?.cancel()
        dictationState.end()
    }
    val stopDictation: () -> Unit = { dictationState.stopped = true; dictationEngine?.stop() }
    val submit: () -> Unit = submit@{
        if (preparing.isNotEmpty()) { vm.notice("Finish or remove attachments before sending"); return@submit }
        if (dictationState.active) finishDictation()
        if (callActive) {
            if (draft.text.isBlank()) return@submit
            val current = vm.app.calls.state.value
            haptics.send()
            if (current.active && current.conversationScope == inputScope && vm.app.calls.sendText(current.callId, draft.text)) { vm.setComposerExpanded(false); vm.composer(TextFieldValue()) }
            else vm.notice("Couldn't send")
            return@submit
        }
        // Signed out, Send only points at the bar. A call takes his words itself.
        if (vm.signedOutNudge()) return@submit
        if (localAction == null && shownDestination.working && (goalScope != null || visibleText.startsWith("/"))) return@submit
        // Named before the send, which can move to another chat (/new): the box that was sent from is the one that goes small.
        val sentFrom = vm.composerScopeKey()
        haptics.send()
        if (goalScope != null) vm.submitGoalEdit(goalScope)
        else if (explicitQueue) {
            val payload = nativeSlashArgument(visibleText)
            if (payload.isBlank()) return@submit vm.notice("Type a message after /queue")
            vm.queue(quotedDraftAfterEdit(draft, TextFieldValue(payload, TextRange(payload.length))).text)
        }
        // F5: a name the phone knows goes first, even while the list is missing or failed (commandNames falls back to Hermes' built-ins there).
        else if (commandName != null && typedName != null) vm.runClassifiedSlashCommand(commandName, commandArgument, buildsMessage, typedName)
        // A private chat neither offers nor starts a command that keeps what was said: the refusal says so, whichever list the name came from.
        else if (chat.privateChat && keepsWhatWasSaid(visibleText, catalogRows)) return@submit vm.notice("Not in a private chat.")
        // A command the phone leaves out, typed by hand: said here, never sent to the model as a message.
        else if (phoneHiddenCommand(visibleText, catalogRows)) return@submit vm.notice(chatCommandHiddenNotice(visibleText))
        else if (visibleText.startsWith("/") && (!catalogAnswersChat || "slash:catalog" in vm.refreshing.value)) {
            if (!catalogAnswersChat) vm.loadSlashCatalog(force = true)
            return@submit vm.notice("Wait for commands to load or retry the command list.")
        }
        else vm.send()
        vm.setComposerExpanded(false, sentFrom)
    }
    var attachMenuScope by remember(inputClient) { mutableStateOf<Scope?>(null) }
    var dismissedSlash by remember(inputScope) { mutableStateOf<String?>(null) }
    // Row 446: the box's words as the + panel opened; what is typed after them filters it.
    var attachMenuText by remember(inputClient) { mutableStateOf("") }
    // Row 446: the command whose chip the box keeps once it is no longer being typed into, so a pick and an opened chat both show it.
    var chipHeld by remember { mutableStateOf<String?>(null) }
    // Row 446: this box still holds the words it was opened with; a key typed into it hands the box to the person, and only a pick makes a chip then.
    var boxFresh by remember { mutableStateOf(true) }
    // Row 446: the marks belong to the words in the box, not to the id behind it: another chat's draft re-opens the box, this page's own create does not.
    var boxScope by remember { mutableStateOf(inputScope) }
    if (boxReopened(boxScope, inputScope)) { boxFresh = true; chipHeld = null }
    boxScope = inputScope
    val changeDraft: (TextFieldValue) -> Unit = { value ->
        // Row 446: a chip lasts while its own name leads the box.
        boxFresh = false
        if (chipHeld != null && quotedFieldValue(value).text.substringBefore(' ') != chipHeld) chipHeld = null
        if (value.text != draft.text) {
            if (attachMenuScope != null && plusPanelQuery(mobileCommands, attachMenuText, quotedFieldValue(value).text) == null) attachMenuScope = null
            destinationOpen = false
            dismissedSlash = null
        }
        val currentScope = vm.authenticatedScope()
        val callActive = vm.app.calls.state.value.let { it.active && it.conversationScope == inputScope }
        val initialCreation = acceptsInitialConversationEdit(inputScope, currentScope, inputClient?.scope, ui.newChatOpening || vm.newChatComing(), inputClient === vm.client, callActive)
        if (acceptsComposerEdit(inputClient, vm.client, inputScope, currentScope) || initialCreation) vm.composer(value, fromEditor = true)
    }
    // The words the text field holds: as drawn, or his last edit. Once Send has taken them, or all but what he typed since, the keyboard goes on
    // with them until the box without them is drawn ([1]): repeated they are no edit of his, and only what he adds to them is.
    val fieldWords = remember { arrayOf("", "") }
    SideEffect { fieldWords[0] = draft.text; fieldWords[1] = "" }
    val typeDraft: (TextFieldValue) -> Unit = { value ->
        val base = vm.composerBase()
        if (base.length < fieldWords[0].length && fieldWords[0].endsWith(base)) { fieldWords[1] += fieldWords[0].removeSuffix(base); fieldWords[0] = base }
        val (next, left) = typedAfterSend(fieldWords[1], value)
        if (if (next.text == base) fieldWords[1].isEmpty() else next.text != fieldWords[0]) { changeDraft(next); fieldWords[0] = vm.composerBase() }
        fieldWords[1] = left
    }
    // Keep the picker launch's chat and sign-in across activity recreation.
    var attachmentRequest by rememberSaveable { mutableStateOf<String?>(null) }
    // Root msg_fad9d60e6432 (option C): an app opened offline has no client yet; its saved chat still takes files, which go once Hermes is back.
    fun composerAttachmentRequest(): Pair<BeaconClient?, Scope?>? =
        if (editable && !readOnly && !callActive) vm.client.let { client ->
            (client?.scope ?: vm.restoredScope())?.let { owner -> vm.authenticatedScope()?.takeIf { it.copy(session = "") == owner }?.let { client to it } }
        } else null
    suspend fun uploadUris(uris: List<Uri>, request: Pair<BeaconClient?, Scope?>) {
        for (uri in uris.distinct()) {
            // A pick made with no client goes on when Hermes comes back mid-pick: its chat's scope, owner included, decides.
            if (request.second == null || request.first != null && vm.client !== request.first || vm.authenticatedScope() != request.second) {
                vm.notice("The chat changed. Attach it again.")
                return
            }
            vm.upload(uri).join()
        }
    }
    val finishAttachmentSelection: (List<Uri>) -> Unit = { uris ->
        val request = attachmentRequest
        attachmentRequest = null
        if (uris.isNotEmpty()) {
            vm.viewModelScope.launch {
                for (uri in uris.distinct()) {
                    // Each picked file stages on its own; its chip is usable as soon as its own read finishes.
                    vm.uploadPickedAttachment(uri, request) ?: break
                }
            }
        }
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> finishAttachmentSelection(uris) }
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris -> finishAttachmentSelection(uris) }
    fun photoRoom() = roomForPictures(files + livePreparing)
    // Android's picker of several refuses a number below two; the box says the line about one too many.
    fun pickLimit() = photoRoom().coerceAtLeast(2)
    fun pickPhotos() = photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly, maxItems = pickLimit()))
    // Row 259: one contact from Android's own picker, written into the box so he sees exactly what Hermes will get.
    var contactChat by rememberSaveable { mutableStateOf<String?>(null) }
    val contactPicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val asked = contactChat
        contactChat = null
        val uri = result.data?.data?.takeIf { result.resultCode == android.app.Activity.RESULT_OK } ?: return@rememberLauncherForActivityResult
        composerScope.launch {
            val picked = withContext(Dispatchers.IO) { dev.hermes.android.phone.readPickedContact(context.contentResolver, uri) }
            if (picked == null) vm.notice("Couldn't read that contact")
            else if (asked == null || vm.authenticatedScope()?.key != asked) vm.notice("The chat changed. Attach it again.")
            else vm.dictated(picked.line())
        }
    }
    // Keep clipboard carriers alive until upload finishes so Android does not revoke the pasted URI grant early.
    var clipboardLease by remember(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf<androidx.compose.foundation.content.TransferableContent?>(null) }
    var clipboardClipLease by remember(ui.origin, ui.owner, ui.profile, chat.sessionId) { mutableStateOf<ClipData?>(null) }
    val pasteClipboardImage: () -> Boolean = {
        val clip = runCatching { (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip }.getOrNull()
        val images = clip?.let { clipboard ->
            val descriptionImageMime = clipboard.description?.let { description ->
                (0 until description.mimeTypeCount).map { description.getMimeType(it) }.firstOrNull(::imageMimeType)
            }
            (0 until clipboard.itemCount).mapNotNull { index ->
                val uri = clipboard.getItemAt(index).uri ?: return@mapNotNull null
                val mime = runCatching { context.contentResolver.getType(uri) }.getOrNull()
                uri.takeIf { mime?.let(::imageMimeType) == true || descriptionImageMime != null }
            }
        }.orEmpty()
        if (images.isEmpty()) false else {
            val request = composerAttachmentRequest()
            if (request == null) vm.notice("The chat changed. Attach it again.") else {
                clipboardClipLease = clip
                vm.viewModelScope.launch {
                    try { uploadUris(images, request) }
                    finally { if (clipboardClipLease === clip) clipboardClipLease = null }
                }
            }
            true
        }
    }
    val camera = chatCameraAction(vm, ui, chat) { photoRoom() > 0 }
    val attachActions = listOf(
        AttachAction("Files", Icons.Rounded.AttachFile, "files", true) {
            attachmentRequest = vm.attachmentPickerRequest()
            filePicker.launch(arrayOf("*/*"))
        },
        camera,
        AttachAction("Contact", Icons.Rounded.ContactPage, "contact", true) {
            contactChat = vm.authenticatedScope()?.key
            runCatching { contactPicker.launch(dev.hermes.android.phone.pickPhoneNumberIntent()) }
                .onFailure { contactChat = null; vm.notice("No contacts app is available") }
        },
    )
    var dictationRequest by remember { mutableStateOf<Pair<BeaconClient, Scope?>?>(null) }
    val dictation = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r -> val request = dictationRequest; dictationRequest = null; val text = r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull(); if (r.resultCode == android.app.Activity.RESULT_OK && text != null) { if (request != null && vm.client === request.first && vm.authenticatedScope() == request.second) vm.dictated(text) else vm.notice("The chat changed. Dictate again.") } }
    fun launchOneShotDictation() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        if (intent.resolveActivity(context.packageManager) != null) vm.client?.let { dictationRequest = it to vm.authenticatedScope(); dictation.launch(intent) }
        else vm.notice("Turn on voice typing in Android to dictate.")
    }
    fun startLiveDictation() {
        if (dictationState.active) return
        // The words a send is taking are not his draft any more. The words go to this chat's box whichever connection is open.
        var box = ""
        fun writeAfter(start: TextFieldValue) {
            box = vm.composerBase()
            dictationState.begin(quotedFieldValue(start), start) { value ->
                if (vm.authenticatedScope() == inputScope) { vm.composer(value, fromEditor = true); box = vm.composerBase() }
            }
        }
        writeAfter(vm.visibleComposer(vm.composer.value))
        var instance: DictationEngine? = null
        val created = dictationFactory.create(context) { event ->
            if (instance == null || dictationEngine !== instance) return@create
            // The words that stood in the box left it before he said any: the dictation goes on in the empty box.
            if (box.isNotEmpty() && dictationState.spoken.isEmpty() && vm.composerBase().isEmpty()) writeAfter(TextFieldValue())
            // He typed or deleted words himself: the box is his, so the dictation ends.
            if (vm.composerBase() != box) finishDictation() else when (event) {
                is DictationEvent.Heard -> dictationState.heard(event.text)
                is DictationEvent.Done -> { dictationState.heard(event.text); finishDictation() }
                is DictationEvent.Failed -> {
                    val line = if (dictationState.stopped) null else dictationStopLine(event.code, dictationState.spoken.isNotEmpty())
                    finishDictation()
                    line?.let(vm::notice)
                }
                is DictationEvent.Level -> Unit
            }
        }
        instance = created
        dictationEngine = created
        vm.endDictation = finishDictation
        val started = created.start()
        if (dictationEngine !== created) return
        if (started) dictating = true else {
            finishDictation()
            launchOneShotDictation()
        }
    }
    val dictationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) startLiveDictation() else launchOneShotDictation()
    }
    DisposableEffect(inputScope, opening, callActive, readOnly) {
        if (opening || callActive || readOnly) { finishDictation(); finishVoiceNote(true) }
        onDispose {
            finishVoiceNote(true)
            // Turning or unfolding the phone rebuilds the window, and the microphone goes with it.
            if (dictating && context.findActivity()?.isChangingConfigurations == true) vm.notice("The microphone stopped.")
            finishDictation()
        }
    }
    val attachMenu = attachMenuScope != null && attachMenuScope == inputScope
    val inputFocus = remember { FocusRequester() }
    val noticeRead by vm.noticeRead.collectAsStateWithLifecycle()
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    LaunchedEffect(noticeRead) {
        if (noticeRead) {
            vm.noticeReadHandled()
            vm.setComposerExpanded(false)
            focusManager.clearFocus()
            keyboard?.hide()
        }
    }
    // A size corner asks for focus once the new box is laid out: asked only at the tap, the focus did not stay.
    var refocus by remember { mutableIntStateOf(0) }
    LaunchedEffect(refocus) { if (refocus > 0) { withFrameNanos { }; inputFocus.requestFocus() } }
    LaunchedEffect(goalArmed) { if (goalArmed) inputFocus.requestFocus() }
    var inputFocused by remember { mutableStateOf(false) }
    // Row 446: the chip is read from the draft (a command's first word, then a space), so it is there again after another chat or a restart.
    val chipCommand = composerChipCommand(commandName, visibleText, chipHeld, inputFocused && !boxFresh)?.takeIf { !goalArmed && !callActive }
    // Row 446: a chip that stands while the box is left alone stays when the finger comes back to it, and another chat's box shows its own chip
    // even when that command is the one the last chat held.
    LaunchedEffect(chipCommand, boxScope) { chipHeld = chipCommand }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, slashSession, chat.raw.string("project_id"), chat.raw.string("cwd")) { vm.loadSlashCatalog(force = true, quiet = true) }
    // A provider-only row can still have a runtime pin. A confirmed empty read permits the profile fallback.
    val effort = chat.raw.string("reasoning_effort", chat.raw.string("reasoning"))
    val reasoning = if (chat.sessionId.isNotBlank()) vm.savedReasoning(vm.dataValue("picker:reasoning"), includeLevelOnly = true) else null
    // A model that manages reasoning itself has no level to show; the same answer that names its options names that.
    val automaticReasoning = reasoning?.let { it.optBoolean("known") && it.optJSONArray("options")?.length() == 0 } == true
    // A failed read leaves no valid level to claim; the model sheet keeps its existing error and Retry.
    val reasoningFailed = reasoning?.let { recordError(it).isNotBlank() } == true
    // Row 480: a failed read of the choices marks only the record on screen, while a failed model switch is saved with the chat. A private chat saves
    // no screen answer, so its live failure is the only sign; either means the level on screen is not this model's.
    val savedReasoningFailed = chat.privateChat && reasoningFailed ||
        chat.sessionId.isNotBlank() && vm.savedReasoning(null)?.let { recordError(it).isNotBlank() } == true
    // Hermes does not know this model's levels: keep the model, but do not claim or rewrite a level.
    val reasoningUnknown = reasoning?.let { it.has("known") && !it.optBoolean("known") && recordError(it).isBlank() } == true
    val baseHideReasoning = automaticReasoning || savedReasoningFailed || reasoningUnknown
    val sessionEffort = if (baseHideReasoning) "" else chat.sessionReasoningEffort.ifBlank { reasoning?.string("value").orEmpty() }
    val modelPickError by vm.modelPickError.collectAsStateWithLifecycle()
    val reasoningPickError by vm.reasoningPickError.collectAsStateWithLifecycle()
    val pickError = modelPickError.ifBlank { reasoningPickError }
    LaunchedEffect(vm, vm.client, vm.reasoningSelection, ui.connected, chat.sessionId, chat.projectionReady, chat.raw.string("model"), chat.raw.string("model_provider")) {
        if (ui.connected && chat.sessionId.isNotBlank() && chat.projectionReady) vm.refreshChatEffort()
    }
    val followsProfile = chat.raw.string("model").isBlank() || effort.isBlank() && sessionEffort.isBlank()
    val defaultScope = vm.client?.scope ?: vm.restoredScope()
    val defaults = remember(defaultsRecord, followsProfile, ui.profile, defaultScope) {
        defaultsRecord?.takeIf { followsProfile && it.string("profile") == ui.profile && it.string("scope_key") == defaultScope?.key && recordError(it).isBlank() }
    }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, chat.sessionId, chat.projectionReady, ui.connected, followsProfile) {
        if (followsProfile && ui.connected && !vm.chat.value.confirmedDeleted && (chat.sessionId.isBlank() || chat.projectionReady)) vm.load("profile-defaults", "/api/profile/defaults", if (chat.sessionId.isBlank()) emptyMap() else mapOf("session_id" to chat.sessionId))
    }
    val draftChip: (@Composable () -> Unit)? = if (goalScope != null) {
        { DraftChip(uiText("Goal"), uiText("Clear goal draft"), "goal-draft", !goalEditor.busy) { vm.clearGoalEditor(goalScope) } }
    } else if (chipCommand != null) {
        { DraftChip(chipCommand, uiText("Remove {0}").replace("{0}", chipCommand), "command-draft", !vm.heldBySend()) {
            changeDraft(quotedDraftAfterEdit(draft, withoutCommand(visibleDraft, chipCommand)))
        } }
    } else null
    BoxWithConstraints(Modifier.widthIn(max = ChatReadingColumnWidth).fillMaxWidth()) {
    val slimComposer = maxWidth < 380.dp && LocalDensity.current.fontScale > 1f
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = if (slimComposer) 2.dp else 12.dp, vertical = if (tight) 2.dp else 8.dp)) {
        val compactModel = maxWidth < 480.dp
        // The tray keeps each row's pill and × next to its message when both panes fit.
        val wideTray = maxWidth >= 600.dp
        val availableHeight = maxHeight
        val showCommands = !goalArmed && visibleText.startsWith("/") && !(buildsMessage && visibleText.any(Char::isWhitespace))
        val canPickCommand = editable && !callActive && !readOnly && !retainedPage
        // Row 446: a space after a command's name means it is chosen; a typed one stays plain text, so the list closes on the words, not on a chip.
        val commandChosen = commandName != null && visibleText.contains(' ')
        val showSlashPanel = showCommands && dismissedSlash != visibleText && !commandChosen && canPickCommand
        val showDestinationPanel = showDestination && destinationOpen && !callActive
        val showPickerPanel = !showDestinationPanel && canPickCommand && (attachMenu || showSlashPanel)
        // Quiet: the panel itself shows a failed read with its Retry. F5: a list read while Hermes refused the connection is asked again when the panel opens or Hermes answers again — no timer, and no read for
        // someone who never opens it. Keyed on these two alone, so a refusal that repeats does not ask in a loop.
        LaunchedEffect(showPickerPanel, ui.connected) {
            if ((showPickerPanel || ui.connected) && recordError(slashCatalog).isNotBlank()) vm.loadSlashCatalog(force = true, quiet = true)
        }
        val composerOverlayOpen = showPickerPanel || showDestinationPanel
        val plusTyped = if (attachMenu) plusPanelQuery(mobileCommands, attachMenuText, visibleText).orEmpty() else ""
        val commandQuery = when {
            !showPickerPanel -> ""
            !attachMenu -> visibleText.substringBefore(' ')
            plusTyped.isEmpty() -> ""
            else -> "/$plusTyped"
        }
        // A list being narrowed by typing takes the arrow keys, Tab and Enter.
        val picking = showSlashPanel || plusTyped.isNotEmpty()
        val commandMatches = remember(showPickerPanel, mobileCommands, commandQuery) {
            if (showPickerPanel) composerCommandMatches(mobileCommands, commandQuery) else emptyList()
        }
        var activeCommand by remember(inputScope, visibleText, attachMenu) { mutableIntStateOf(0) }
        val activeIndex = activeCommand.coerceAtMost(commandMatches.lastIndex)
        fun dismissCommands() {
            attachMenuScope = null
            dismissedSlash = visibleText
        }
        val dismissComposerOverlayNow = rememberUpdatedState<() -> Unit> {
            if (showDestinationPanel) destinationOpen = false else dismissCommands()
        }
        val windowShortcuts = LocalWindowShortcuts.current
        val composerOwnsEscape = composerOverlayOpen && !drawerOwnsShortcuts && !catalogOpen
        val pickerShortcutOwner = remember { Any() }
        val pickerShortcut = remember { composerPickerShortcut { dismissComposerOverlayNow.value() } }
        DisposableEffect(windowShortcuts, composerOwnsEscape) {
            if (windowShortcuts != null && composerOwnsEscape) windowShortcuts.register(pickerShortcutOwner, 50, pickerShortcut)
            onDispose { windowShortcuts?.unregister(pickerShortcutOwner) }
        }
        // [kept] are the box's words a pick made off the box keeps as the command's own: from + (those the panel opened over) or the Commands page.
        fun stageCommand(name: String, kept: String? = attachMenuText.takeIf { attachMenu }) {
            val fromPlus = kept != null
            val words = kept ?: visibleText
            val args = if (chipCommand != null) words.removePrefix("$chipCommand ") else if (fromPlus) words else words.substringAfter(' ', "")
            if (name.equals("goal", ignoreCase = true)) {
                val scope = vm.authenticatedScope() ?: return
                if (scope != inputScope || vm.client !== inputClient) return
                val title = if (args == "--" || args.startsWith("-- ")) args.removePrefix("--").trimStart() else args
                val goal = if (fromPlus && args == visibleText) visibleDraft else TextFieldValue(title, TextRange(title.length))
                vm.armGoal(scope, goal)
            } else {
                val command = "/$name"
                val text = "$command $args"
                // The pick's own chip forms at once, even with the box focused for its words.
                chipHeld = command
                changeDraft(quotedDraftAfterEdit(draft, TextFieldValue(text, TextRange(text.length))))
            }
            dismissCommands()
            inputFocus.requestFocus()
        }
        // Row 446: a pick on the Commands page is staged like a pick from + (chip, or an armed goal), over the words already in the box.
        val picked = vm.pickedCommand
        if (picked != null && inputScope != null && (canPickCommand || readOnly || callActive)) LaunchedEffect(picked) {
            vm.pickedCommand = null
            // A chat that takes no commands drops the pick, so it never lands in another chat's box later. With a chip, stageCommand takes the old command off.
            if (canPickCommand) stageCommand(picked, if (chipCommand != null) visibleText else wordsKeptForPick(mobileCommands, visibleText, picked))
        }
        fun openDestination() {
            dismissCommands()
            destinationOpen = true
            vm.loadComposerDestinations()
        }
        // An open drawer is answered first; this large box is under it.
        // Read outside the conditions: inside `a && (b || …)` Compose made the message box anew as `a` turned true, and the keyboard closed.
        val listBeside = LocalPersistentNavigation.current
        BackHandler(enabled = promptExpanded && (!ui.showSessions || listBeside)) { vm.setComposerExpanded(false) }
        BackHandler(enabled = composerOverlayOpen && (!ui.showSessions || listBeside)) { dismissComposerOverlayNow.value() }
        // The Remove the view model offers to undo (one clock with its file hold, REVIEW-5LANES-129 MUST 5), for this chat only; a row whose
        // Remove is still being saved is already out of the box.
        val undo by vm.queueUndoOffer.collectAsStateWithLifecycle()
        val turnLook by vm.turnLook.collectAsStateWithLifecycle()
        val offered = undo?.takeIf { it.scope.session == chat.sessionId }
        val removing = offered?.takeUnless { it.removed }?.item?.id
        // fixrev-menu part 5: a Try again / Edit's words stand in the transcript until they go, never in the box.
        val replacing by vm.replacing.collectAsStateWithLifecycle()
        val standIn = replacing?.takeIf { it.scope.session == chat.sessionId }?.carrierId
        val saving = vm.savingQueueRow()?.takeUnless { row -> chat.queued.any { it.id == row.id } }
        val queueBox = remember(chat.queued, saving, removing, standIn) {
            (queueBoxItems(chat.queued) + listOfNotNull(saving)).filterNot { it.id == removing || it.id == standIn }
        }
        val streaming = chat.replyRunning()
        // Row 494: Stop also ends a message whose file is on its way. It comes after a double tap's time, so a second tap on Send never lands on it.
        val sendingFiles = vm.sendingFiles()
        val stopWishes by vm.stopWishes.collectAsStateWithLifecycle()
        val stopWished = stopWishes.isNotEmpty() && vm.stopWished()
        val doubleTapMillis = LocalViewConfiguration.current.doubleTapTimeoutMillis
        val stoppable by produceState(false, sendingFiles) { value = sendingFiles && run { delay(doubleTapMillis); true } }
        val canExpandPrompt = promptExpanded || composerPromptNeedsExpand(visibleText) && editable && !readOnly && !callActive && !heldBySend
        val voiceAction = !goalArmed && composerUsesVoice(visibleText, files.size, preparing.size)
        // An offline message can still be sent to the outbox. Show a reason only when Send would be refused.
        val sendRefusal = if (opening) null else vm.sendRefusal()
        val sendReady = !opening && sendRefusal == null
        val visibleRefusal = sendRefusal?.takeIf { !ui.signInLapsed && it != ui.newChatError && (draft.text.isNotBlank() || files.isNotEmpty()) }
        val pillPadding = if (tight) 0.dp else 3.dp
        // Tight, a longer draft scrolls in its one line: the rest of the window is for the call's buttons.
        val oneLine = with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() } + 32.dp
        val actionMinHeight = 48.dp
        // A send still on its way (or in doubt) holds the turn: a tap now waits in the box behind it (steer-129), so it reads Queue (Root msg_a9622bf3c1e8).
        val inFlight = chat.uncertain.isNotBlank()
        val awaitingStream = inFlight && chat.status == "Sending" && !streaming
        val commandQueues = streaming && (buildsMessage && !commandRefusedWhileBusy(commandName.orEmpty(), commandArgument) || resumesGoal(commandName, commandArgument))
        val intent = busyIntent(slash = showCommands, hasFiles = files.isNotEmpty(), busyAction = busyAction, explicitQueue = explicitQueue || commandQueues, question = chat.question || inFlight)
        // queue-design: the box grows from the composer's edge and folds back into it; its last rows stay drawn while it folds.
        val motion = rememberNativeMotionEnabled()
        val layoutDirection = LocalLayoutDirection.current
        // A row that leaves the box for the chat stays in the tray, sending, with its running line (a still line with motion off), until its flight starts (HandOffGhost).
        val handOff = LocalHandOff.current
        val boxIds = remember(queueBox) { queueBox.mapTo(HashSet()) { it.id } }
        val shownBefore = remember { ArrayList<String>() }
        val leaving = if (handOff != null && shownBefore.isNotEmpty()) departingRows(shownBefore, boxIds, chat.ownCopies) else emptyList()
        // A held copy waits for its ghost only while the chat draws the phone's own copy: once Hermes' saved row takes its place, that row is the message.
        val departing = if (handOff == null || chat.queued.isEmpty()) emptyList() else chat.queued.filter { it.id !in boxIds && (it.id in leaving || it.id in handOff.holding && it.id in chat.ownCopies) }
        val trayRows = if (departing.isEmpty() && saving == null) queueBox else (queueBox + departing).sortedBy { it.createdAt }
        SideEffect {
            leaving.forEach { handOff?.hold(it) }
            handOff?.holding?.keys?.filter { id -> id in boxIds || id !in chat.ownCopies }?.forEach { handOff.release(it) }
            shownBefore.clear(); queueBox.mapTo(shownBefore) { it.id }  // P0-1: a row departs once, then is held only through handOff.holding
        }
        // Nothing flies for a row whose bubble never shows (scrolled away): its hold ends by itself.
        val departingIds = if (departing.isEmpty()) emptySet() else departing.mapTo(HashSet()) { it.id }
        LaunchedEffect(departingIds) { if (departingIds.isNotEmpty()) { kotlinx.coroutines.delay(HOLD_MAX_MS + 800); departingIds.forEach { handOff?.release(it) } } }
        // A removed message can come back for a few seconds (Undo), where the tray was.
        val removeQueued: (QueuedMessage) -> Unit = { item -> vm.removeQueued(item.id) }
        val hasTray = trayRows.isNotEmpty() || chat.queueHeld
        val suggestion = promptSuggestion
        val shownSuggestion = if (suggestion == null || visibleText.isNotEmpty()) null else shownPromptSuggestion(
            suggestion = suggestion, scope = inputScope, storedSessionId = chat.sessionId,
            runtimeSessionId = chat.raw.string("runtime_session_id"), draftText = visibleText,
            hasQuote = hasQuote, hasFiles = files.isNotEmpty() || preparing.isNotEmpty(),
            hasCommandChip = chipCommand != null, goalArmed = goalArmed, readOnly = readOnly, editable = editable,
            callActive = anyCallActive, dictating = dictating || dictationState.active,
            offline = !ui.connected, signedOut = ui.signInLapsed || !ui.authenticated,
            replyRunning = streaming || standIn != null, sendInFlight = inFlight || chat.sendInFlight || awaitingStream || heldBySend,
            // An answered message keeps its copy until its receipt is matched; it waits for nothing.
            hasWaitingRow = hasTray || chat.lostChoice || chat.queued.any { it.state != "settled" || it.outcome != "completed" },
            hasCard = chat.hasCard, newestRowIsReply = chat.newestIsReply,
        )
        val suggestionKey = remember(suggestion) { suggestion?.let(::promptSuggestionKey) }
        val suggestionFrame = rememberPromptSuggestionFrame(suggestionKey, shownSuggestion, typed = visibleText.isNotEmpty())
        val suggestionOffer = promptSuggestionOffer(shownSuggestion, suggestionFrame?.fits ?: true)
        val suggestionGuards = remember(suggestionKey) { PromptSuggestionSendGuard() }
        val suggestionMaxHeight = if (promptExpanded) null else if (tight && callActive) with(LocalDensity.current) { MaterialTheme.typography.bodyLarge.lineHeight.toDp() } else 128.dp
        val suggestionDraftMatches = visibleText.isNotEmpty() && visibleText == suggestion?.text
        val openBox: () -> Unit = { inputFocus.requestFocus(); keyboard?.show() }
        val putInSuggestion: () -> Unit = putIn@{
            val text = shownSuggestion ?: return@putIn
            changeDraft(TextFieldValue(text, TextRange(text.length)))
            openBox()
        }
        val sendSuggestion: () -> Unit = send@{
            val text = shownSuggestion ?: return@send
            val key = suggestionKey ?: return@send
            changeDraft(TextFieldValue(text, TextRange(text.length)))
            if (vm.composer.value.text != text) return@send
            if (!suggestionGuards.take(key)) return@send
            submit()
        }
        val dismissSuggestion: () -> Unit = { vm.endPromptSuggestion() }
        val boxShown = remember { MutableTransitionState(hasTray) }.apply { targetState = hasTray }
        // The folding tray draws its last rows as they were, a leaving one still leaving (never again as waiting, with its ×).
        val boxRows = remember { arrayOf<Pair<List<QueuedMessage>, Set<String>>>(trayRows to departingIds) }.also { kept ->
            if (trayRows.isNotEmpty()) kept[0] = trayRows to departingIds
            // One that has since left for the chat folds as leaving, so QueueStack draws it only while it waits for its flight.
            else kept[0].first.filter { row -> row.id !in kept[0].second && chat.queued.any { it.id == row.id && !it.inBox() } }.takeIf { it.isNotEmpty() }
                ?.let { gone -> kept[0] = kept[0].first to (kept[0].second + gone.map { it.id }) }
        }
        Column(Modifier.fillMaxWidth().then(if (promptExpanded) Modifier.fillMaxHeight() else Modifier), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!promptExpanded && !tight) {
                ChatFileChanges(vm, chat.sessionId)
                ChatCatchMeUp(vm, chat.sessionId, canAsk = chat.sessionId.isNotBlank() && chat.streamId.isBlank(), input = catchUpInput, enabled = catchUpEnabled(settings))
            }
            if (!tight && (showPickerPanel || showDestinationPanel || chat.lostChoice || hasTray || boxShown.currentState || !boxShown.isIdle || offered != null)) {
                val typography = MaterialTheme.typography
                val fieldPadding = OutlinedTextFieldDefaults.contentPadding()
                val draftRoom = with(LocalDensity.current) {
                    val actionLabels = typography.labelMedium.lineHeight.toDp() * 2 + typography.labelSmall.lineHeight.toDp()
                    val destinationHeight = if (showDestination) 48.dp else 0.dp
                    typography.bodyLarge.lineHeight.toDp() * 3 + fieldPadding.calculateTopPadding() + destinationHeight +
                        fieldPadding.calculateBottomPadding() + pillPadding * 2 + maxOf(actionMinHeight, actionLabels)
                }
                // The panels use their measured height and scroll if they would crowd out the draft.
                val panelsRoom = (availableHeight - minOf(draftRoom, availableHeight * .75f) - 8.dp).coerceAtLeast(0.dp)
                Column(Modifier.fillMaxWidth().heightIn(max = panelsRoom).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (showDestinationPanel) {
                        ComposerDestinationPanel(vm, ui.profile, homeFolder?.takeIf { it.owner == destinationScope?.copy(session = "") }?.projectId.orEmpty(),
                            chosenProject, profiles, projects, panelsRoom.coerceAtMost(288.dp)) { destinationOpen = false }
                    }
                    if (showPickerPanel) {
                        ComposerCommands(
                            plus = attachMenu && plusTyped.isEmpty(), query = commandQuery, commands = commandMatches, selectedIndex = activeIndex,
                            height = panelsRoom.coerceIn(48.dp, 288.dp),
                            enabled = editable && !callActive && !readOnly && !retainedPage && !heldBySend,
                            // F5: a list that could not be read leaves the Retry row on its own; the door's opening asks again, not this panel.
                            emptyLabel = if (recordError(slashCatalog).isNotBlank()) "" else if (slashCatalog == null) "Loading commands…" else "No matching commands",
                            retry = if (recordError(slashCatalog).isNotBlank()) ({ vm.loadSlashCatalog(force = true); Unit }) else null,
                            select = { stageCommand(it) },
                        ) {
                            Column {
                                DropdownMenuItem({ Text(uiText("Photos")) }, {
                                    dismissCommands()
                                    attachmentRequest = vm.attachmentPickerRequest()
                                    if (embeddedPhotoPickerOnDevice(context)) embeddedPhotos = true
                                    else pickPhotos()
                                }, leadingIcon = { Icon(Icons.Rounded.PhotoLibrary, null) }, modifier = Modifier.testTag("attach-photos"))
                                attachActions.forEach { action ->
                                    DropdownMenuItem({ Text(uiText(action.label)) }, { dismissCommands(); action.open() }, enabled = action.enabled,
                                        leadingIcon = { Icon(action.icon, null) }, modifier = Modifier.testTag("attach-${action.tag}"))
                                }
                                if (showDestination) DropdownMenuItem({ Text(joinDots(uiText("Profile"), uiText("Project"))) }, ::openDestination,
                                    enabled = !shownDestination.working, modifier = Modifier.testTag("attach-destination"))
                            }
                        }
                    }
                    // Hermes waits for the owner's Send after it restarts during a reply.
                    if (chat.lostChoice) Column(Modifier.fillMaxWidth().padding(start = 14.dp).testTag("lost-reply-choice")) {
                        Text(uiText(LOST_REPLY_STATUS), Modifier.padding(top = 6.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(uiText("Your waiting message hasn't been sent."), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            TextButton(onClick = { vm.sendAfterLostReply() }, modifier = Modifier.heightIn(min = 48.dp).testTag("lost-reply-send")) { Text(uiText("Send it")) }
                        }
                    }
                    AnimatedVisibility(boxShown,
                        enter = if (motion) expandVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = Alignment.Bottom) + fadeIn(tween(BeaconMotion.Standard)) else EnterTransition.None,
                        exit = if (motion) shrinkVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Bottom) + fadeOut(tween(BeaconMotion.Quick)) else ExitTransition.None,
                        // As `departing` above: once Hermes' saved row replaces a leaving row's own copy, the folding tray drops it in that frame, not after its hold ends.
                        label = "queue-box") { QueueStack(vm, boxRows[0].first.filter { it.id !in boxRows[0].second || it.id in leaving || it.id in chat.ownCopies }, replying = streaming, maySteer = vm.maySteerQueued(), departing = boxRows[0].second, head = queueHead(chat.queued)?.id, looking = turnLook?.second, onRemove = removeQueued, justLeft = leaving.toSet(), wide = wideTray, connected = ui.connected, paused = chat.queueHeld && !streaming) }
                    offered?.let { removal -> QueueUndo(onUndo = { vm.restoreQueued(removal.item.id) }) }
                }
            }
            Column(Modifier.then(if (promptExpanded) Modifier.fillMaxHeight() else Modifier)) {
            if (!promptExpanded && !tight) {
                if (showPrivateToggle) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(BeaconCorners.Field)).toggleable(
                    chat.privateChat,
                    // Off beside a call: the row stays for the chat's words, and a tap there would leave the call for a new chat.
                    enabled = !callActive, role = Role.Switch,
                ) { on ->
                    if (!vm.canSwitchPrivate(inputScope, chat.privateChat)) return@toggleable
                    haptics.toggled(on)
                    val staysIn = vm.sentInPrivate()
                    if (on) vm.newPrivateChat() else vm.leavePrivateChat()
                    endVoiceNote(true) { clip, waveform -> vm.boxVoiceNote(clip, waveform, staysIn) }
                }.testTag("private-chat-toggle").padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Lock, null, Modifier.size(16.dp), tint = if (chat.privateChat) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text(uiText("Private chat"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (chat.privateChat) Text(uiText("Hermes won't remember this chat."), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = chat.privateChat, onCheckedChange = null, enabled = !callActive)
                }
                if (showDestination) ComposerDestinationTab(remember(profiles, ui.profile, preferences.assistantName, preferences.assistantProfile) {
                    distinctProfileTitle(ui.profile, profiles?.rows("profiles").orEmpty(), preferences.assistantName, preferences.assistantProfile)
                },
                    // Until Hermes has said it, the profile stands alone: "No project" would be a guess.
                    chosenProjectName.ifBlank { if (projectRead?.has("project") == true) uiText("No project") else "" }, shownDestination, showDestinationPanel,
                    enabled = !callActive,
                    onClick = { if (showDestinationPanel) destinationOpen = false else openDestination() })
                goalDock()
            }
            // Relay-style composer surface: one pill with a hairline border.
            val dropModifier = if (LocalWideDragDrop.current && editable && !callActive && !readOnly && !retainedPage && !heldBySend) {
                Modifier.composerDropTarget(
                    enabled = true,
                    onFiles = { uris ->
                        val request = composerAttachmentRequest()
                        if (request == null) vm.notice("The chat changed. Attach it again.") else uploadUris(uris, request)
                    },
                    onText = { text ->
                        if (!heldBySend) changeDraft(quotedDraftAfterEdit(draft, insertDroppedText(quotedFieldValue(draft), text)))
                    },
                )
            } else Modifier
            ComposerShell(Modifier.fillMaxWidth().then(dropModifier).then(if (promptExpanded) Modifier.weight(1f) else Modifier), BorderStroke(if (inputFocused) 2.dp else 1.dp, if (inputFocused) (if (streaming && !voiceAction) busyIntentTone(intent) else MaterialTheme.colorScheme.primary) else MaterialTheme.colorScheme.outlineVariant)) {
                Column(Modifier.then(if (promptExpanded) Modifier.fillMaxHeight() else Modifier).padding(horizontal = 6.dp, vertical = pillPadding)) {
                    if (!tight && !opening && !readOnly && !retainedPage && isMessengerSource(chat.raw.string("source"))) {
                        val messenger = uiText(historySourceLabel(chat.raw.string("source")))
                        Text(uiText("Answers can also go to {0}.").replace("{0}", messenger), Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("composer-messenger-disclosure"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (!tight && visibleRefusal != null) Text(uiText(visibleRefusal), Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("composer-send-refusal"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (!tight && pickError.isNotBlank()) ComposerModelError(pickError, onOpenProviders = { vm.more(PROVIDERS_PAGE) })
                    if (!tight && voiceRecording.active) VoiceNoteRecordingStrip(voiceRecording, Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp))
                    if (!tight && voiceRetry != null && !voiceTranscribing) VoiceNoteRetryStrip(
                        retry = voiceRetry,
                        onRetry = { vm.retryVoiceNote(voiceRetry) },
                        onDiscard = { vm.discardVoiceNoteRetry(voiceRetry.scope) },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                    if (!tight && voiceTranscribing) Text(uiText("Transcribing…"), Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).testTag("voice-transcribing-label"),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val stopButton: @Composable () -> Unit = {
                        OutlinedIconButton(onClick = { vm.cancel() }, enabled = !stopWished, shape = CircleShape, border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = if (stopWished) .38f else 1f)), modifier = Modifier.minimumInteractiveComponentSize().size(composerActionSize).testTag("message-stop")) { Icon(Icons.Rounded.Stop, uiText(if (stopWished) "Stopping…" else "Stop"), Modifier.size(composerActionIconSize), tint = MaterialTheme.colorScheme.error.copy(alpha = if (stopWished) .38f else 1f)) }
                    }
                    // A held send keeps the call button visible but cannot start a call.
                    val callEnabled = callAvailable && canonical && !callActive && !readOnly && chat.streamId.isBlank() && !inFlight && voiceCallsOffered(ui.bootstrap)
                    val trailing = if (voiceAction && (streaming || stoppable)) 0 else if (voiceAction && awaitingStream) 3 else if (voiceAction && suggestionOffer == PromptSuggestionOffer.Pair && suggestionFrame?.ready == true) 4 else if (voiceAction) 1 else 2
                    // While the Call button shows, this conversation's call is kept ready: a tap connects at once. One for both its places, so moving never lets it go.
                    val callPress = dev.hermes.android.voice.rememberCallEntryPrewarm(vm.client, chat.sessionId, callEnabled && (trailing == 1 || trailing == 4))
                    val callButton: @Composable (Boolean, () -> Unit) -> Unit = { plain, press ->
                        val connecting = uiText("Connecting")
                        val gold = MaterialTheme.colorScheme.primary
                        FilledIconButton(onClick = press, shape = CircleShape, modifier = Modifier.minimumInteractiveComponentSize().size(composerActionSize).testTag("chat-call-beacon")
                            .semantics { if (calling) stateDescription = connecting }, enabled = callEnabled, interactionSource = callPress,
                            colors = if (plain) IconButtonDefaults.iconButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant) else IconButtonDefaults.filledIconButtonColors(containerColor = gold, contentColor = MaterialTheme.colorScheme.onPrimary)) {
                            val name = assistantText("Call Beacon in this chat")
                            if (calling) BeaconWorkingCore(18.dp, Modifier.semantics { contentDescription = name }, LocalContentColor.current)
                            else Icon(Icons.Rounded.GraphicEq, name, Modifier.size(composerActionIconSize))
                        }
                    }
                    // queue-design: Stop, Call and Send share the slot; changing between them crossfades (scale + blur), never a hard swap.
                    val trailingAction: @Composable () -> Unit = {
                        AnimatedContent(trailing, transitionSpec = { glyphSwap(motion) }, contentAlignment = Alignment.Center, label = "composer-trailing") { slotShown -> Box(Modifier.glyphBlur(this, motion), contentAlignment = Alignment.Center) { when (slotShown) {
                        3 -> Box(Modifier.size(composerActionSize), contentAlignment = Alignment.Center) { BeaconWorkingCore(18.dp) }
                        0 -> {
                            // The trailing slot morphs to Stop, so the bar never widens during a turn.
                            stopButton()
                        }
                        1 -> callButton(false, onCall)
                        4 -> GlowingSendSuggestion(shownSuggestion.orEmpty(), suggestionFrame, this@AnimatedContent.transition.currentState == EnterExitState.Visible, sendSuggestion, { if (callEnabled) onCall() else sendSuggestion() })
                        else -> {
                            val sendLabel = when {
                                callActive || goalArmed -> "Send"
                                explicitQueue || commandQueues -> "Queue"
                                showCommands || streaming && commandName != null -> "Run command"
                                inFlight || streaming && (busyAction == "queue" || files.isNotEmpty() || chat.question) ||
                                    !streaming && !chat.queueHeld && chat.queued.any { it.goesBeforeANewOne(nowMs) } -> "Queue"
                                streaming -> "Steer"
                                else -> "Send"
                            }
                            // queue-design: the glyph and tone morph with the send intent.
                            val sendIntent = when (sendLabel) { "Steer" -> BusyIntent.Steer; "Queue" -> BusyIntent.Queue; else -> null }
                            val sendTone by animateColorAsState(busyIntentTone(sendIntent), if (motion) tween(BeaconMotion.Standard) else snap(), label = "send-tone")
                            BackgroundRunMenu(onSend = submit, onBackground = { vm.setComposerExpanded(false); vm.runInBackground() },
                                enabled = !vm.askingBeside() && streaming && chat.streamId.isNotBlank() && editable && !heldBySend && !readOnly && !callActive && !goalArmed && files.isEmpty() && preparing.isEmpty() && draft.text.isNotBlank() && !draft.text.startsWith('/') && !chat.privateChat,
                                sendEnabled = ui.signInLapsed || composerSendEnabled(editable, preparing.isNotEmpty(), readOnly, retainedPage) &&
                                    (localAction != null || !vm.askingBeside(draft.text) && (callActive || sendReady) && (!callActive || draft.text.isNotBlank()) && (callActive || !goalArmed || !goalEditor.busy && draft.text.isNotBlank()) && (callActive || !(shownDestination.working && (goalArmed || visibleText.startsWith("/"))))),
                                containerColor = sendTone, contentColor = if (sendIntent == BusyIntent.Queue) MaterialTheme.colorScheme.onTertiary else MaterialTheme.colorScheme.onPrimary) {
                                val label = uiText(sendLabel)
                                AnimatedContent(sendIntent, transitionSpec = { glyphSwap(motion) }, label = "send-glyph") { shown ->
                                    Icon(busyIntentIcon(shown), label, Modifier.size(composerActionIconSize).glyphBlur(this, motion))
                                }
                            }
                        }
                        } } }
                    }
                    // Telegram's bot-menu button: while the composer is empty it starts the command list. It sits in the field's end slot,
                    // so the hint and the words both start at the box's edge.
                    val commandsVisible = visibleText.isEmpty() && !chat.sendInFlight && files.isEmpty() && preparing.isEmpty()
                    // It fades in and leaves at once: a slot held for a fade-out would first lay pasted lines out 48 dp short.
                    val commandsAlpha by animateFloatAsState(if (commandsVisible) 1f else 0f, if (commandsVisible && motion) tween(BeaconMotion.Quick) else snap(), label = "composer-commands")
                    val openCommands: () -> Unit = { attachMenuScope = null; dismissedSlash = null; changeDraft(quotedDraftAfterEdit(draft, TextFieldValue("/", TextRange(1)))); inputFocus.requestFocus() }
                    val commandsSlash: @Composable () -> Unit = {
                        val commandsLabel = uiText("Commands")
                        IconButton(onClick = openCommands, enabled = editable && !callActive && !readOnly, modifier = Modifier.size(48.dp).graphicsLayer { alpha = commandsAlpha }.testTag("composer-commands").semantics { contentDescription = commandsLabel }) {
                            Text("/", Modifier.clearAndSetSemantics {}, style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold), color = MaterialTheme.colorScheme.primary)
                        }
                    }
                    val commands: @Composable () -> Unit = {
                        val frame = suggestionFrame
                        if (frame == null || shownSuggestion == null) commandsSlash()
                        else PromptSuggestionPair(frame, suggestionOffer, putInSuggestion, openBox, openCommands) {
                            callButton(true) { if (promptSuggestionTapSettles(frame.readyAtMs, android.os.SystemClock.elapsedRealtime())) openCommands() else onCall() }
                        }
                    }
                    val expandCorner: @Composable () -> Unit = {
                        // Large, the corner is drawn at the top of the field; this keeps the words clear of it, and an emptied box's "/" is under it.
                        if (promptExpanded && commandsVisible) Column(Modifier.fillMaxHeight()) { Spacer(Modifier.height(52.dp)); Box(Modifier.offset(x = (-4).dp)) { commands() } }
                        else if (promptExpanded) Spacer(Modifier.size(48.dp))
                        else IconButton(onClick = { vm.setComposerExpanded(true); refocus++ }, modifier = Modifier.size(48.dp).testTag("composer-expand")) {
                            Icon(Icons.Rounded.OpenInFull, uiText("Expand prompt"))
                        }
                    }
                    // Tight, the button row is not drawn: what must not vanish with it moves to the field's end.
                    val tightEnd: @Composable () -> Unit = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val warning = if (composerTooLong) "This message is too long. Shorten it." else visibleRefusal ?: pickError.ifBlank { null }
                            if (warning != null) IconButton(onClick = { vm.notice(warning) }, modifier = Modifier.testTag("composer-tight-warning")) { Icon(Icons.Rounded.ErrorOutline, uiText(warning), tint = MaterialTheme.colorScheme.error) }
                            if (hasQuote) Icon(Icons.Rounded.FormatQuote, uiText("Quote in reply"), Modifier.testTag("composer-tight-quote"))
                            if (files.isNotEmpty() || preparing.isNotEmpty()) IconButton(onClick = { onDetails(true) }, modifier = Modifier.testTag("composer-tight-files")) { Icon(Icons.Rounded.AttachFile, uiText("Attachment")) }
                            draftChip?.invoke()
                            if (dictating) IconButton(onClick = stopDictation) { Icon(Icons.Rounded.MicOff, uiText("Stop")) }
                            NativeApprovalMenu(vm, enabled = canonical && !callActive && !readOnly)
                            if ((streaming || stoppable) && !voiceAction) stopButton()
                            if (shownSuggestion != null) commands()
                            else if (suggestionDraftMatches) Spacer(Modifier.width(96.dp))
                            trailingAction()
                            if (canExpandPrompt) expandCorner()
                        }
                    }
                    // Column measures the action row before the attachments, caption and editor.
                    Column(Modifier.weight(1f, fill = promptExpanded)) {
                        if (!tight && (files.isNotEmpty() || preparing.isNotEmpty())) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).testTag("composer-attachments"), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            files.forEach { file -> PendingAttachmentChip(file, vm.authenticatedScope(), onClick = { onDetails(true) }, onRemove = { vm.removeAttachment(liveFiles.indexOf(file)) }) }
                            preparing.forEach { file ->
                                // Item 171: a full phone says so, and its chip opens the phone's own storage settings.
                                val storage = file.string("error") == PHONE_STORAGE_FULL_ERROR && !file.optBoolean("camera")
                                AssistChip(onClick = { if (storage) runCatching { context.startActivity(Intent(android.provider.Settings.ACTION_INTERNAL_STORAGE_SETTINGS)) } else onDetails(true) },
                                    label = { val base = attachmentPreparationLabel(file.string("name"), file.string("status"), attachmentPreparationError(file), uiText("Upload failed. Remove and attach again."), uiText("Preparing…")); Text(if (storage) joinDots(base, uiText("Free up space")) else base, maxLines = 2) },
                                    leadingIcon = { if (file.string("status") != "error") BeaconWorkingCore(18.dp) else Icon(Icons.Rounded.ErrorOutline, uiText("Upload failed")) },
                                    trailingIcon = { IconButton(onClick = { vm.dismissAttachmentPreparation(file.string("id")) }, Modifier.size(48.dp).testTag("attachment-remove:${file.string("id")}")) { Icon(Icons.Rounded.Close, uiText("Remove") + " " + file.string("name")) } },
                                    colors = plainChipColors(iconColor = MaterialTheme.colorScheme.onSurfaceVariant),
                                    modifier = Modifier.heightIn(min = 48.dp).widthIn(max = 280.dp).testTag("attachment-preparing:${file.string("id")}"))
                            }
                        }
                        // queue-design: what Send will do, and one tap flips Steer and Queue (the Settings choice).
                        AnimatedVisibility(!tight && !goalArmed && (streaming || inFlight) && !voiceAction && !heldBySend, enter = if (motion) expandVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = Alignment.Bottom) + expandHorizontally(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = Alignment.Start) else EnterTransition.None,
                            exit = if (motion) shrinkVertically(tween(BeaconMotion.Quick), shrinkTowards = Alignment.Bottom) + shrinkHorizontally(tween(BeaconMotion.Quick), shrinkTowards = Alignment.Start) else ExitTransition.None, label = "intent-chip") { BusyIntentChip(intent, busyIntentFlips(showCommands || commandName != null, files.isNotEmpty(), explicitQueue, chat.question || inFlight), { vm.setBusySendAction(it) }, Modifier.padding(horizontal = 8.dp, vertical = 2.dp)) }
                        // In flight the transcript shows the message; the draft stays held (not shown twice) until Hermes accepts it.
                        // Edits are ignored rather than the field made read-only: read-only ends the input session and drops the keyboard.
                        val imagePasteReceiver = ReceiveContentListener { content ->
                            val request = composerAttachmentRequest()
                            if (request == null || !content.hasMediaType(MediaType.Image)) content else {
                                val images = mutableListOf<Uri>()
                                val remaining = content.consume { item ->
                                    val uri = item.uri
                                    val mime = uri?.let { runCatching { context.contentResolver.getType(it).orEmpty() }.getOrDefault("") }.orEmpty()
                                    if (uri != null && imageMimeType(mime)) { images += uri; true } else false
                                }
                                if (images.isEmpty()) remaining ?: content else {
                                    clipboardLease = content
                                    vm.viewModelScope.launch {
                                        try { uploadUris(images, request) }
                                        finally { if (clipboardLease === content) clipboardLease = null }
                                    }
                                    remaining
                                }
                            }
                        }
                        if (!tight && !heldBySend) ReplyQuoteBarForDraft(draft, vm::composer)
                        Row(Modifier.fillMaxWidth().then(if (promptExpanded) Modifier.weight(1f) else Modifier), verticalAlignment = if (promptExpanded) Alignment.Top else Alignment.CenterVertically) {
                            val handOff = LocalHandOff.current
                            Box(Modifier.weight(1f).then(if (promptExpanded) Modifier.fillMaxHeight() else Modifier).promptSuggestionSwipe(suggestionFrame != null, dismissSuggestion).contentReceiver(imagePasteReceiver).onGloballyPositioned { handOff?.field = it.boundsInRoot() }) {
ComposerTextField(withoutCommand(visibleDraft, chipCommand), { value -> typeDraft(quotedDraftAfterEdit(draft, withCommand(value, chipCommand))) }, placeholder = {
                                        val frame = suggestionFrame
                                        if (frame != null && shownSuggestion != null) PromptSuggestionWords(
                                            text = shownSuggestion, state = frame,
                                            spoken = uiText("Suggested: {0}").replace("{0}", shownSuggestion),
                                            dismissLabel = uiText("Dismiss suggestion"),
                                            maxTextHeight = suggestionMaxHeight,
                                            onDismiss = dismissSuggestion,
                                            onFit = { fit -> if (frame.fits != fit) frame.fits = fit },
                                        )
                                        else Text(if (readOnly) uiText("Branch this chat to reply") else if (callActive) assistantText("Message Beacon") else if (goalArmed) uiText("Describe your goal") else if (chipCommand != null) commandHint(mobileCommands, chipCommand) else if (awaitingStream) uiText(busyComposerPlaceholder(files.isNotEmpty(), "queue")) else if (streaming) uiText(busyComposerPlaceholder(files.isNotEmpty(), if (chat.question) "queue" else busyAction)) else assistantText("Message Beacon"), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                                    }, modifier = Modifier.fillMaxWidth().then(if (promptExpanded) Modifier.fillMaxHeight() else Modifier.heightIn(min = 48.dp, max = if (tight && callActive) oneLine else 160.dp)).testTag("message-input").focusRequester(inputFocus).onFocusChanged { inputFocused = it.isFocused }.onPreviewKeyEvent { event ->
                                    val key = event.nativeKeyEvent
                                    if (showPickerPanel && key.action == android.view.KeyEvent.ACTION_DOWN) {
                                        when (key.keyCode) {
                                            android.view.KeyEvent.KEYCODE_BACK -> { dismissCommands(); return@onPreviewKeyEvent true }
                                            android.view.KeyEvent.KEYCODE_DPAD_DOWN, android.view.KeyEvent.KEYCODE_DPAD_UP -> if (picking && activeIndex >= 0) {
                                                val step = if (key.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN) 1 else -1
                                                activeCommand = (activeIndex + step).coerceIn(commandMatches.indices)
                                                return@onPreviewKeyEvent true
                                            }
                                            android.view.KeyEvent.KEYCODE_TAB, android.view.KeyEvent.KEYCODE_ENTER -> if (picking && activeIndex >= 0 && !heldBySend && !key.isCtrlPressed && !key.isShiftPressed && !key.isAltPressed) {
                                                if (key.repeatCount == 0) commandMatches.getOrNull(activeIndex)?.let { stageCommand(it.string("name").removePrefix("/")) }
                                                return@onPreviewKeyEvent true
                                            }
                                        }
                                    }
                                    if (shownSuggestion != null && key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0 &&
                                        !showPickerPanel && !showDestinationPanel && draft.composition == null && liveDraft.composition == null &&
                                        !key.isCtrlPressed && !key.isShiftPressed && !key.isAltPressed && !key.isMetaPressed) {
                                        val towardEnd = if (sideOf(shownSuggestion, layoutDirection) == LayoutDirection.Rtl) android.view.KeyEvent.KEYCODE_DPAD_LEFT else android.view.KeyEvent.KEYCODE_DPAD_RIGHT
                                        if (key.keyCode == android.view.KeyEvent.KEYCODE_ESCAPE) { dismissSuggestion(); return@onPreviewKeyEvent true }
                                        if (key.keyCode == android.view.KeyEvent.KEYCODE_TAB || key.keyCode == towardEnd) {
                                            putInSuggestion()
                                            return@onPreviewKeyEvent true
                                        }
                                    }
                                    if (key.action == android.view.KeyEvent.ACTION_DOWN && key.keyCode == android.view.KeyEvent.KEYCODE_DEL && chipCommand != null && visibleText == "$chipCommand " && !heldBySend) {
                                        changeDraft(quotedDraftAfterEdit(draft, withoutCommand(visibleDraft, chipCommand)))
                                        return@onPreviewKeyEvent true
                                    }
                                    val pastedImage = key.action == android.view.KeyEvent.ACTION_DOWN && key.repeatCount == 0 && key.keyCode == android.view.KeyEvent.KEYCODE_V && key.isCtrlPressed && pasteClipboardImage()
                                    if (pastedImage) true else {
                                        val sendKey = settings.string("send_key", "enter")
                                        val matched = when (sendKey) { "ctrl_enter", "ctrl+enter" -> key.isCtrlPressed && !key.isShiftPressed; "shift+enter" -> key.isShiftPressed && !key.isCtrlPressed; else -> !key.isShiftPressed && !key.isCtrlPressed && !key.isAltPressed }
                                        if (key.action == android.view.KeyEvent.ACTION_DOWN && key.keyCode == android.view.KeyEvent.KEYCODE_ENTER && key.repeatCount == 0 && matched && !readOnly && !retainedPage) { if (editable) submit(); true } else false
                                    }
                                }, trailingIcon = when {
                                    tight -> tightEnd
                                    canExpandPrompt && suggestionDraftMatches -> ({ Box(Modifier.width(96.dp), contentAlignment = Alignment.CenterEnd) { expandCorner() } })
                                    canExpandPrompt -> expandCorner
                                    commandsVisible -> commands
                                    suggestionDraftMatches -> ({ Spacer(Modifier.width(96.dp)) })
                                    else -> null
                                }, enabled = editable && !readOnly, guessStands = shownSuggestion != null)
                                if (promptExpanded) IconButton(onClick = { vm.setComposerExpanded(false); if (inputFocused) refocus++ }, modifier = Modifier.align(Alignment.TopEnd).padding(4.dp).size(48.dp).testTag("composer-collapse")) {
                                    Icon(Icons.Rounded.FullscreenExit, uiText("Collapse prompt"))
                                }
                            }
                        }
                        if (!tight && composerTooLong) Text(uiText("This message is too long. Shorten it."), Modifier.fillMaxWidth().padding(horizontal = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }.testTag("composer-too-long"),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                    // A compact composer cannot fit the Goal chip, the fixed controls and a readable model chip in one row.
                    if (!tight && compactModel && draftChip != null) Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 2.dp)) { draftChip() }
                    if (!tight) Row(Modifier.fillMaxWidth().heightIn(min = actionMinHeight), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = {
                            destinationOpen = false
                            if (attachMenu) dismissCommands()
                            // Signed out no file can be picked: the tap points at the bar, as Send does.
                            else if (vm.signedOutNudge()) Unit
                            else if (canonical) { attachMenuText = visibleText; attachMenuScope = inputScope }
                            else composerScope.launch {
                                vm.initialChatOpening()?.join()
                                val owner = vm.authenticatedScope()?.copy(session = "")
                                if (vm.client === inputClient && owner != null && owner == inputClient?.scope) {
                                    attachMenuText = quotedFieldValue(vm.composer.value).text
                                    attachMenuScope = vm.authenticatedScope()
                                }
                            }
                        }, enabled = composerAttachEnabled(canonical, editable, callActive, readOnly, retainedPage), modifier = Modifier.testTag("composer-attach")) {
                            Icon(Icons.Rounded.Add, uiText("Attach a file"))
                        }
                        // Attach stays at the left; run controls sit together at the right edge.
                        if (!compactModel) draftChip?.invoke()
                        // The right-hand group gets what remains after Attach, any Goal chip and the trailing controls.
                        // The context ring shares that space with approvals and the model chip, so it shows only when the chip can
                        // keep its measured floor beside them.
                        BoxWithConstraints(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                            val profileEffort = defaults?.takeIf { chat.sessionId.isBlank() || reasoning?.opt("value") == "" }?.string("reasoning_effort").orEmpty()
                            val effortLabel = if (baseHideReasoning) "" else chatReasoningLabel(sessionEffort, effort, profileEffort)
                            val shownEffortText = if (effortLabel.isBlank()) "" else uiText(reasoningLevelLabel(effortLabel))
                            // 233: read once here, for the chip, its name and the room it asks for.
                            val chipProvider = chat.raw.string("model_provider")
                            val chipModel = chatModelLabel(chat.raw.string("model"), defaults?.string("model").orEmpty())
                            val modelLabel = remember(pickerModels, chipModel) { chatModelTitle(chipModel, pickerModels?.rows("groups").orEmpty()) }
                            val planSpent = remember(pickerModels, chipProvider, chipModel) { composerPlanSpent(pickerModels, chipProvider, chipModel) }
                            // 522: until Hermes answers for this chat, the kept model list names the level's choices, as the model page reads them.
                            val (keptReasoning, effectiveProvider) = remember(pickerModels, chipProvider, chipModel) {
                                val group = pickerProviderGroup(pickerModels, chipProvider, chipModel)
                                val route = if (chipProvider.isBlank()) group?.string("provider_id").orEmpty()
                                    else pickerGroupNamed(pickerModels?.rows("groups").orEmpty(), chipProvider).ifBlank { chipProvider }
                                modelReasoningInventory(group, chipModel) to route
                            }
                            val effortFacts = remember(reasoning, keptReasoning) { composerReasoningFacts(reasoning, keptReasoning) }
                            val chipFloor = rememberComposerModelChipFloor(modelLabel, planSpent?.let { "$it%" } ?: shownEffortText, compactModel,
                                if (shownEffortText.isBlank()) 0.dp else ComposerNeedle)
                            // The chip floor covers a 48dp name; this adds 64dp more for the name before the cap takes hold. A wide row has the
                            // room to show the name whole (row 481), so there the cap is the room the row leaves for the chip.
                            val chipMax = if (wideTray) maxWidth else chipFloor + ComposerNameExtra
                            // The ring yields last: beside it the chip needs only its name and the needle, after the arrow and the level's word (ComposerModelMenu).
                            val ringFloor = rememberComposerModelChipFloor(modelLabel, "", compactModel,
                                if (shownEffortText.isBlank()) 0.dp else ComposerNeedleAlone, arrow = false)
                            val showRing = maxWidth >= 48.dp + 48.dp + ringFloor
                            // Large text widens the ring's share: past this room the ring stays alone, and its label still says the share.
                            val ringMax = maxWidth - 48.dp - ringFloor
                            val keyboardOpen = WindowInsets.isImeVisible
                            Row(Modifier.fillMaxWidth()) {
                                ComposerModelSlot(
                                    keyboardOpen = keyboardOpen,
                                    chipMax = chipMax,
                                    secondary = {
                                        if (showRing) ComposerContextIndicator(vm, chat, ui.profile, ui.connected, ringMax)
                                        NativeApprovalMenu(vm, enabled = canonical && !callActive && !readOnly)
                                    },
                                    chip = { chip ->
                                        val modelDeferred by vm.modelDeferred.collectAsStateWithLifecycle()
                                        val reasoningDeferred by vm.reasoningDeferred.collectAsStateWithLifecycle()
                                        val pickerNote = if (defaults == null && followsProfile && !opening && modelLabel.isBlank() && effortLabel.isBlank())
                                            recordError(defaultsRecord?.takeIf { it.string("profile") == ui.profile && it.string("scope_key") == vm.client?.scope?.key && it.string("session_id") == chat.sessionId })
                                        else ""
                                        ComposerModelMenu(vm, inputScope, modelLabel, chat.raw.string("model_provider"), effortLabel, effortFacts,
                                            enabled = canonical && !callActive && !readOnly, compact = compactModel,
                                            unknown = reasoningUnknown, loadFailed = reasoningFailed, error = pickError,
                                            note = pickerNote, deferred = modelDeferred || reasoningDeferred,
                                            ownModel = chat.raw.string("model").isNotBlank(), planSpent = planSpent,
                                            modifier = chip, sessionId = chat.sessionId, modelId = chipModel, effectiveProvider = effectiveProvider)
                                    },
                                )
                            }
                        }
                        AskOnSideButton(
                            enabled = streaming && chat.streamId.isNotBlank() && editable && !heldBySend && !readOnly && !callActive &&
                                !goalArmed && files.isEmpty() && preparing.isEmpty() && draft.text.isNotBlank(),
                            asking = vm.askingBeside(),
                            onClick = { vm.setComposerExpanded(false); vm.askOnSide() },
                        )
                        VoiceNoteMicButton(
                            enabled = editable && !callActive && !readOnly && !retainedPage && !voiceTranscribing && vm.authenticatedScope() != null,
                            recording = voiceRecording.active,
                            transcribing = voiceTranscribing,
                            dictating = dictating,
                            onClick = {
                                when {
                                    dictating -> stopDictation()
                                    androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED -> startLiveDictation()
                                    else -> dictationPermission.launch(Manifest.permission.RECORD_AUDIO)
                                }
                            },
                            onHoldStart = {
                                if (voiceRetry != null || voiceTranscribing) false
                                else if (androidx.core.content.ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                    voicePermission.launch(Manifest.permission.RECORD_AUDIO)
                                    false
                                } else voiceController.start().also { if (!it) vm.notice("Couldn't record a voice note.") }
                            },
                            onHoldDrag = { dx, dy -> voiceController.drag(dx, dy) },
                            onHoldEnd = { finishVoiceNote(false) },
                            onHoldCancel = { finishVoiceNote(true) },
                            modifier = Modifier.testTag("composer-dictate"),
                        )
                        trailingAction()
                    }
                }
            }
            }
        }
    }
    }
    if (embeddedPhotos) EmbeddedRecentPhotosPickerIfAvailable(
        room = pickLimit(),
        onPicked = { uris -> embeddedPhotos = false; finishAttachmentSelection(uris) },
        onComplete = { embeddedPhotos = false; attachmentRequest = null },
        onError = { embeddedPhotos = false; pickPhotos() },
        onDismiss = { embeddedPhotos = false; attachmentRequest = null },
        actions = attachActions.map { action -> AttachAction(action.label, action.icon, action.tag, action.enabled) { embeddedPhotos = false; action.open() } },
    )
    if (details) ModalBottomSheet(onDismissRequest = { onDetails(false) }) {
        DialogEscapeHandler(onDismiss = { onDetails(false) })
        Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(uiText("Message details"), style = MaterialTheme.typography.titleLarge)
            if (readOnly) Text(uiText("This chat is read-only. Branch it to continue."))
            if (chat.status.isNotBlank()) Text(turnLineText(chat.status), color = MaterialTheme.colorScheme.onSurfaceVariant)

            preparing.forEach { file ->
                Text(attachmentPreparationLabel(file.string("name"), file.string("status"), attachmentPreparationError(file), uiText("Upload failed. Remove and attach again."), uiText("Preparing…")))
                if (file.optBoolean("camera"))
                    TextButton(onClick = { vm.retryCameraAttachment(file.string("id")) }, Modifier.testTag("attachment-retry:${file.string("id")}")) { Text(uiText("Retry")) }
            }
            if (files.isEmpty() && preparing.isEmpty()) Text(uiText("No attachments"), color = MaterialTheme.colorScheme.onSurfaceVariant)
            files.forEach { file -> Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Text(file.string("name", file.string("filename", uiText("Attachment"))), Modifier.weight(1f)); IconButton(onClick = { vm.removeAttachment(liveFiles.indexOf(file)) }) { Icon(Icons.Rounded.Close, uiText("Remove attachment")) } } }
        }
    }
}

@Composable private fun DraftChip(label: String, clear: String, tag: String, enabled: Boolean, onClear: () -> Unit) {
    InputChip(selected = true, onClick = onClear, enabled = enabled,
        label = { Text(label, maxLines = 1) },
        trailingIcon = { Icon(Icons.Rounded.Close, clear, Modifier.size(15.dp)) },
        modifier = Modifier.testTag(tag))
}

/** A chip's box says what the command does, in the words its list row used. */
@Composable private fun commandHint(commands: List<JSONObject>, command: String): String {
    val row = commands.firstOrNull { command.equals("/" + it.string("name").removePrefix("/"), ignoreCase = true) } ?: return ""
    return commandDescriptionText(row.string("name").removePrefix("/"), row.string("description"))
}

/**
 * qafix-a row 5 (Root, 1 Dec): a chat this phone created that has had no turn holds zero stored totals, so opening it reads none (one read when a new chat opens).
 * Any other chat, or this one once it has a turn, reads its stored totals as before (ff1d3ed3).
 */
internal fun contextRingReadsStoredTotals(createdHere: Boolean, messages: List<Message>): Boolean = !createdHere || messages.isNotEmpty()

/** The chat's context window as a tiny ring and its share, immediately leading the approval shield; the whole 48 dp target opens the Usage page. */
@Composable private fun ComposerContextIndicator(vm: BeaconViewModel, chat: ComposerChat, profile: String, connected: Boolean, maxWidth: Dp) {
    val session = chat.sessionId
    val key = "native-usage:$profile:$session"
    // Hermes' own cached record: read once the chat is on screen and again when its reply settles, never per frame or per token.
    LaunchedEffect(key, connected) {
        if (session.isNotBlank() && connected && vm.ringReadsStoredTotals(session)) vm.load(key, "/api/session/usage", mapOf("session_id" to session), quiet = true)
    }
    var streaming by remember(key) { mutableStateOf("") }
    LaunchedEffect(key, chat.streamId, connected) {
        if (chat.streamId.isNotBlank()) streaming = chat.streamId
        else if (streaming.isNotBlank()) {
            // A Hermes without session authority counts only the runtime that ran the turn: the read names it, so it never resumes the chat (A2).
            val runtime = streaming
            streaming = ""
            if (session.isNotBlank() && connected) vm.load(key, "/api/session/usage", mapOf("session_id" to session, dev.hermes.android.data.USAGE_RUNTIME_KEY to runtime), quiet = true)
        }
    }
    if (session.isBlank()) return
    val usage = vm.dataValue(key)
    // Its place is held while Hermes' figures are coming, so the chip never shows a word it then has to give up (row 489 on a narrow phone).
    // A failed read and an answer without figures are records too, and an unconnected phone asks for nothing: none of them holds it.
    // Only until figures were first seen: a model pick, Undo and Compress remove them and nothing reads again before the next reply.
    val seen = remember(key) { booleanArrayOf(false) }
    if (usage == null) { if (!seen[0] && connected && chat.hasReplies) Spacer(Modifier.size(48.dp)); return }
    seen[0] = true
    val share = composerContextUsage(remember(usage) { sessionUsageFigures(usage) }, chat.hasReplies) ?: return
    val locale = uiLocale()
    val percent = formatContextPercent(share.percent, locale)
    val description = uiText("Context {0} used, {1} of {2} tokens")
        .replace("{0}", percent).replace("{1}", formatTokenCount(share.used, locale)).replace("{2}", formatTokenCount(share.window, locale))
    // At any text size the share shows beside the ring when its line is whole; a composer too narrow for it keeps the ring alone (its label still says the share).
    var fits by remember(percent, LocalDensity.current.fontScale, maxWidth) { mutableStateOf(true) }
    val showPercent = share.percent >= 10 && fits
    // Each chat's ring opens at its own figure; a new figure in the same chat moves the arc in place (at once with motion off).
    val sweep = remember(session) { Animatable(share.percent / 100f) }
    val motion = rememberNativeMotionEnabled()
    LaunchedEffect(sweep, share.percent, motion) { if (motion) sweep.animateTo(share.percent / 100f, tween(300)) else sweep.snapTo(share.percent / 100f) }
    Row(Modifier.widthIn(max = maxWidth).heightIn(min = 48.dp).widthIn(min = 48.dp).clip(RoundedCornerShape(BeaconCorners.Field))
        .clickable(role = Role.Button) { vm.more("Session usage") }
        .semantics(mergeDescendants = true) { contentDescription = description }
        .padding(horizontal = 4.dp).testTag("composer-context"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        val usedColor = ProgressIndicatorDefaults.linearColor
        val trackColor = ProgressIndicatorDefaults.linearTrackColor
        Canvas(Modifier.size(15.dp).clearAndSetSemantics { this[SemanticsProperties.TestTag] = "composer-context-ring" }) {
            val stroke = 2.dp.toPx()
            val inset = stroke / 2
            val side = size.minDimension - stroke
            drawArc(trackColor, -90f, 360f, false, topLeft = Offset(inset, inset), size = Size(side, side), style = Stroke(stroke))
            if (sweep.value > 0f) drawArc(usedColor, -90f, 360f * sweep.value, false, topLeft = Offset(inset, inset), size = Size(side, side),
                style = Stroke(stroke, cap = StrokeCap.Round))
        }
        if (showPercent) Text(percent, Modifier.clearAndSetSemantics { this[SemanticsProperties.TestTag] = "composer-context-percent" }, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1,
            onTextLayout = { fits = it.getLineEnd(0, visibleEnd = true) == percent.length })
    }
}


/** Ids the reply being written and the message being sent take among the bubble groups. */
private const val LIVE_REPLY_ID = "live-reply"
private const val SENDING_MESSAGE_ID = "sending-message"

/** A bubble: the owner's on the right in the accent tint, the assistant's on the left on a surface. */
@Composable private fun ChatBubble(own: Boolean, group: BubbleGroup, bubbleMax: Dp, modifier: Modifier = Modifier, findHit: FindHit = FindHit.None, at: Long = 0L, heading: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val sender = group.sender.ifBlank { if (own) uiText("You") else assistantText("Beacon") }
    val locale = uiLocale()
    val spoken = listOfNotNull(sender, messageTimeLabel(at, java.util.TimeZone.getDefault(), locale, is24Hour = phoneIs24Hour())).joinToString(", ")
    // Read outside the `?:` below: inside it Compose made the bubble's content anew as a found hit came or went.
    val edge = if (own) null else assistantBubbleBorder(MaterialTheme.colorScheme.background.luminance() < .5f, MaterialTheme.colorScheme.outlineVariant)
    Surface(
        modifier.bubbleWidth(bubbleMax).semantics { isTraversalGroup = true },
        shape = bubbleShape(own, group.joinedTop, group.tail),
        color = if (own) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
        border = findBorder(findHit, if (own) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary) ?: edge,
    ) { Box(propagateMinConstraints = true) {
        // Read the heading first without merging its links, words or controls into it.
        Box(Modifier.matchParentSize().then(heading).semantics { contentDescription = spoken; traversalIndex = -1f })
        MessageTextTypography { Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 7.dp, bottom = 5.dp)) {
            // The heading already says the name to TalkBack.
            if (group.sender.isNotBlank() && group.startsRun) Text(sender, Modifier.clearAndSetSemantics { this[SemanticsProperties.TestTag] = "message-sender" }, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            // The theme's selection colours are the accent, dark on dark on the owner's bubble.
            val selection = if (own) MaterialTheme.colorScheme.onPrimaryContainer.let { TextSelectionColors(it, it.copy(alpha = .4f)) } else LocalTextSelectionColors.current
            CompositionLocalProvider(LocalTextSelectionColors provides selection) { content() }
        } }
    } }
}

/** A message as the chat draws it, to read only, for [EarlierMessagesSheet]. */
@Composable internal fun EarlierBubble(vm: BeaconViewModel, message: Message, current: Boolean) {
    val completion = message.completion
    if (completion?.failure != null) {
        val job = dev.hermes.android.scheduledJobForFailure(completion, vm.dataValue("crons")?.rows("jobs").orEmpty())
        CompletionCard(message, vm, null, maxWidth = 320.dp, scheduledJob = job, findHit = if (current) FindHit.Current else FindHit.None)
        return
    }
    val own = isOwnMessage(message)
    val post = channelPost(message.displayKind, message.role, message.text)
    val text = (post?.body ?: message.text).ifBlank { message.media.joinToString("\n") { it.name } }
    val origin = vm.authenticatedScope()?.session(message.sessionId)
    ChatBubble(own, BubbleGroup(startsRun = true, joinedTop = false, tail = true, sender = post?.job ?: message.sender), 320.dp,
        findHit = if (current) FindHit.Current else FindHit.None, at = message.recordedAt) {
        if (own) OwnMessageText(text, vm, origin, message.id) else BubbleText(text, vm, origin, documentKey = message.id, interactive = false)
    }
}

/** The assistant bubble's edge: a full 1 dp outline in a dark theme, where its surface is almost the background; a hairline in a light one. */
internal fun assistantBubbleBorder(dark: Boolean, outline: Color): BorderStroke = if (dark) BorderStroke(1.dp, outline) else BorderStroke(.5.dp, outline.copy(alpha = .6f))

/** Where a row stands in an open find: not a match, a match, or the match the find bar is on. */
internal enum class FindHit { None, Match, Current }

/** A match is ringed; the current one more strongly. Colour is not the only cue: the find bar also counts "2 of 5". */
@Composable internal fun findBorder(hit: FindHit, ink: Color = MaterialTheme.colorScheme.primary): BorderStroke? = when (hit) {
    FindHit.None -> null
    FindHit.Match -> BorderStroke(1.dp, ink.copy(alpha = .5f))
    FindHit.Current -> BorderStroke(2.dp, ink)
}

@Composable private fun Modifier.findOutline(hit: FindHit, shape: androidx.compose.ui.graphics.Shape): Modifier = findBorder(hit)?.let { border(it, shape) } ?: this

@Composable internal fun findHighlighted(text: String, ranges: List<IntRange>): androidx.compose.ui.text.AnnotatedString {
    if (ranges.isEmpty()) return remember(text) { androidx.compose.ui.text.AnnotatedString(text) }
    val mark = androidx.compose.ui.text.SpanStyle(background = MaterialTheme.colorScheme.tertiaryContainer, color = MaterialTheme.colorScheme.onTertiaryContainer)
    return remember(text, ranges, mark) {
        androidx.compose.ui.text.buildAnnotatedString {
            append(text)
            ranges.forEach { addStyle(mark, it.first, it.last + 1) }
        }
    }
}

/** Plain words stay plain Text, so a short bubble shrinks to them; anything richer keeps the Markdown renderer. */
@Composable private fun BubbleText(text: String, vm: BeaconViewModel, origin: Scope?, snapshots: Map<String, String> = emptyMap(), documentKey: String = "", interactive: Boolean = true, find: Map<String, List<IntRange>> = emptyMap(), selectable: Boolean = false, plain: Boolean? = null, finishedReply: Boolean = false, replyLinks: List<MessageLink> = emptyList(), replyDate: java.time.LocalDate? = null, announce: Boolean = false) {
    // The plain words drawn last stand until what they grew into is parsed: without them the bubble would be empty for a frame.
    val drawn = remember { arrayOf("") }
    val until = drawn[0].takeIf { text.startsWith(it) }.orEmpty()
    // "Select text" in the message menu turns selection on for this one bubble; otherwise Beacon's menu is the only one a long press opens.
    if (plain ?: isPlainChatText(text)) {
        drawn[0] = text
        if (finishedReply) {
            val context = LocalContext.current
            val linkFailed = uiText("This link could not be opened")
            FinishedPlainText(text, find[text].orEmpty(), selectable, links = replyLinks, announce = announce, onOpen = { link -> if (!startMessageLink(context, link.target)) vm.notice(linkFailed) })
        } else if (selectable) SelectableText(findHighlighted(text, find[text].orEmpty()))
        else BubbleWords(findHighlighted(text, find[text].orEmpty()))
    } else if (selectable) Markdown(text, vm, origin, snapshots, documentKey, interactive, finishedReply, replyDate, until, announce = announce)
    else CompositionLocalProvider(androidx.compose.ui.platform.LocalTextToolbar provides OneMenuToolbar) { Markdown(text, vm, origin, snapshots, documentKey, interactive, finishedReply, replyDate, until, announce = announce) }
}

@Composable private fun OwnMessageText(text: String, vm: BeaconViewModel, origin: Scope?, key: String, snapshots: Map<String, String> = emptyMap(), find: Map<String, List<IntRange>> = emptyMap(), selectable: Boolean = false, plain: Boolean? = null) {
    val quote = replyQuoteParts(text)
    if (quote != null) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SentQuoteBlock(quote.excerpt)
            if (quote.body.isNotBlank()) OwnMessageText(quote.body, vm, origin, key, snapshots, find, selectable, plain = null)
        }
        return
    }
    if (LocalBeaconSettings.current.optBoolean("render_user_markdown", false)) {
        // Item 431 (owner, 14 Dec): the accent reads as gold on this bronze bubble; its own words' ink, underlined, is the only
        // link colour that holds 4.5:1 on it in the light and dark glass schemes and in every palette skin.
        CompositionLocalProvider(LocalFileTags provides FileTags.Typed, LocalMessageKey provides key, LocalMarkdownLinkInk provides MaterialTheme.colorScheme.onPrimaryContainer) {
            BubbleText(text, vm, origin, snapshots, key, find = find, selectable = selectable, plain = plain)
        }
    } else if (selectable) SelectableText(findHighlighted(text, find[text].orEmpty()))
    else BubbleWords(findHighlighted(text, find[text].orEmpty()))
}

@Composable private fun SelectableText(text: androidx.compose.ui.text.AnnotatedString) {
    SelectionContainer { BubbleWords(text) }
}

/** Find in conversation, at the top: the field and Close. Where the match stands and the steps sit at the bottom, in [FindNavigator]. */
@Composable private fun FindBar(query: String, onQuery: (String) -> Unit, onClose: () -> Unit, focusRequester: FocusRequester) {
    SearchWordsField(
        query, onQuery,
        placeholder = uiText("Find in chat"),
        leadingIcon = { Icon(Icons.Rounded.Search, null) },
        trailingIcon = { IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, uiText("Close search")) } },
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).focusRequester(focusRequester).testTag("find-in-conversation"),
    )
}

/** A search field for History and for Find: words put in from outside (a recent search, a handed query) stand with the cursor behind them. */
@Composable private fun SearchWordsField(query: String, onQuery: (String) -> Unit, placeholder: String, leadingIcon: @Composable () -> Unit, trailingIcon: (@Composable () -> Unit)?, modifier: Modifier) {
    var edit by remember { mutableStateOf(TextFieldValue(query, TextRange(query.length))) }
    val field = edit.takeIf { it.text == query } ?: TextFieldValue(query, TextRange(query.length))
    SideEffect { if (edit != field) edit = field }
    OutlinedTextField(
        field, { value ->
            edit = value
            if (value.text != query) onQuery(value.text)
        },
        placeholder = { Text(placeholder) },
        singleLine = true,
        shape = RoundedCornerShape(BeaconCorners.Panel),
        leadingIcon = leadingIcon,
        trailingIcon = trailingIcon,
        modifier = modifier,
    )
}

/** Find's bottom bar, where the composer was: "2 of 5" (1 is the newest), Up for an older match, Down for a newer one. */
@Composable private fun FindNavigator(query: String, position: Int, count: Int, onOlder: () -> Unit, onNewer: () -> Unit) {
    val status = when {
        query.isBlank() -> ""
        count == 0 -> uiText("No matches")
        else -> uiText("{0} of {1}").replace("{0}", "${position + 1}").replace("{1}", "$count")
    }
    Surface(Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).testTag("find-navigator"), shape = RoundedCornerShape(BeaconCorners.Panel), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Row(Modifier.heightIn(min = 56.dp).padding(start = 20.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(status, Modifier.weight(1f).testTag("search-count").semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                color = if (count == 0) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface, maxLines = 1)
            IconButton(onClick = onOlder, enabled = count > 0 && position < count - 1, modifier = Modifier.testTag("find-older")) { Icon(Icons.Rounded.KeyboardArrowUp, uiText("Previous match")) }
            IconButton(onClick = onNewer, enabled = count > 0 && position > 0, modifier = Modifier.testTag("find-newer")) { Icon(Icons.Rounded.KeyboardArrowDown, uiText("Next match")) }
        }
    }
}

/** An email alert as Beacon's own message: its source over the words, then Important / Not important until the owner chooses. [canChoose] is false while sending, offline or once the alert has expired. */
@Composable private fun AlertRow(alert: ChatAlert, group: BubbleGroup, bubbleMax: Dp, vm: BeaconViewModel, scope: Scope, canChoose: Boolean, onChoose: (String) -> Unit, why: EmailRuleRequest?, onWhy: (EmailRuleRequest) -> Unit) {
    val id = "alert:${alert.noticeId}"
    Column(Modifier.fillMaxWidth().padding(top = if (group.startsRun) 10.dp else 3.dp).testTag("message-row:$id"), horizontalAlignment = Alignment.Start) {
        ChatBubble(own = false, group, bubbleMax, Modifier.testTag("alert-message:${alert.noticeId}"), at = alert.createdAt) {
            Row(Modifier.padding(bottom = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Icon(Icons.Rounded.Notifications, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                Text(alert.source.ifBlank { uiText("Important update") }, Modifier.testTag("alert-label:${alert.noticeId}"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            BubbleText(alert.text, vm, scope, interactive = false)
            if (alert.verdict.isNotBlank()) Text(
                uiText(if (alert.verdict == "important") "Important" else "Not important"),
                Modifier.padding(top = 4.dp).testTag("alert-verdict:${alert.noticeId}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            ) else if (alert.expiresAt > ServerClock.nowSeconds(scope.origin)) Row(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = { onChoose("important") }, enabled = canChoose, modifier = Modifier.testTag("alert-important:${alert.noticeId}")) { Text(uiText("Important")) }
                TextButton(onClick = { onChoose("not_important") }, enabled = canChoose, modifier = Modifier.testTag("alert-not-important:${alert.noticeId}")) { Text(uiText("Not important")) }
            }
            AlertWhyButton(why, onWhy)
            BubbleMeta(alert.createdAt, id, null)
        }
    }
}

/** Failed rows use this same menu wherever the queue lays them out. */
@Composable
internal fun FailedMessageActions(vm: BeaconViewModel, item: QueuedMessage, content: @Composable (Modifier, Modifier) -> Unit) {
    PhoneMessageActions(vm, item.id, item.text, item, asWide = false, content = content)
}

@Composable
private fun PhoneMessageActions(
    vm: BeaconViewModel,
    id: String,
    text: String,
    item: QueuedMessage? = null,
    unconfirmedId: String? = null,
    asWide: Boolean = true,
    content: @Composable (Modifier, Modifier) -> Unit,
) {
    val context = LocalContext.current
    val label = assistantText("Beacon message")
    val words = text.ifBlank { item?.attachments.orEmpty().mapNotNull { it.string("name").takeIf(String::isNotBlank) }.joinToString("\n") }
    val attachment = uiText("Attachment")
    var selecting by remember(id) { mutableStateOf(false) }
    val scope = vm.authenticatedScope()
    fun stillFailed(): Boolean = scope != null && vm.authenticatedScope() == scope &&
        vm.chat.value.queued.any { it.id == id && (it.notSent() || it.fileNotSent()) }

    val copy = uiText("Copy")
    val select = uiText("Select text")
    val retry = uiText("Retry")
    val delete = uiText("Delete")
    val remove = uiText("Remove")
    val resend = uiText("Resend")
    val stop = uiText("Stop")
    val pendingStatus = if (unconfirmedId == null) null else vm.chat.collectAsStateWithLifecycle().value.status
    val resendSafe = if (unconfirmedId == null) false else {
        val id = unconfirmedId
        val currentUi by vm.ui.collectAsStateWithLifecycle()
        val safe by produceState(false, id, vm.client, pendingStatus, currentUi.connected) {
            val active = vm.client
            value = if (active == null || !vm.canResendPendingSend(id)) false else try {
                active.nativeSessionAuthority() && vm.canResendPendingSend(id)
            } catch (error: kotlinx.coroutines.CancellationException) { throw error }
            catch (_: Exception) { false }
        }
        safe
    }
    val actions = buildList {
        if (words.isNotBlank()) {
            add(MessageAction(copy, Icons.Rounded.ContentCopy, "message-copy:$id", confirmCopy = { copyMessage(context, vm, label, words) }))
            add(MessageAction(select, Icons.Rounded.SelectAll, "message-select:$id") { selecting = true })
        }
        if (item != null && (item.notSent() || item.fileNotSent())) {
            add(MessageAction(retry, Icons.Rounded.Refresh, "message-retry:$id") { if (stillFailed()) vm.retryQueued(id) })
            add(MessageAction(delete, Icons.Rounded.DeleteOutline, "message-delete:$id") { if (stillFailed()) vm.removeQueued(id) })
        }
        if ((item == null || item.id == vm.chat.value.uncertain) && vm.sendingFiles() && !vm.stopWished()) add(MessageAction(stop, Icons.Rounded.Stop, "message-stop-send") { vm.cancel() })
        if (unconfirmedId != null && pendingStatus != "Sending") {
            add(MessageAction(remove, Icons.Rounded.DeleteOutline, "message-remove:$id") {
                if (vm.chat.value.uncertain == unconfirmedId) vm.removePendingSend()
            })
            if (resendSafe && vm.canResendPendingSend(unconfirmedId)) add(MessageAction(resend, Icons.Rounded.Refresh, "message-resend:$id") {
                vm.resendPendingSend(unconfirmedId)
            })
        }
    }
    MessageActionAnchor(id, own = true, actions, preview = { modifier ->
        ChatBubble(true, BubbleGroup(startsRun = true, joinedTop = false, tail = true), 420.dp, modifier) {
            MessagePreviewText(words.ifBlank { attachment })
        }
    }, scope = scope, asWide = asWide, content = content)
    if (selecting) MessageTextSelection(id, words) { selecting = false }
}

/** An outgoing bubble that stays visible while the phone matches it to Hermes' saved row. */
@Composable private fun QueuedMessageRow(vm: BeaconViewModel, message: QueuedMessage, text: String, bubbleMax: Dp, answered: Boolean = false, reactionAt: Long = 0L, reactionMessageId: String = "", uncertain: String = "") {
    Row(Modifier.fillMaxWidth().padding(top = 10.dp).testTag("queued-message:${message.id}"), horizontalArrangement = Arrangement.End) {
        // queue-design: a message that just left the box (or a steer typed straight in) arrives by its ghost's flight.
        Box(Modifier.handOffTarget(message)) {
            PhoneMessageActions(vm, message.id, text, message, unconfirmedId = uncertain.takeIf { it == message.id }) { modifier, heading ->
                ChatBubble(true, BubbleGroup(startsRun = true, joinedTop = false, tail = true), bubbleMax, modifier.testTag("queued-bubble:${message.id}"), at = message.sentAt, heading = heading) {
                    LastLineMeta({ BubbleMetaRow(message.sentAt, message.id, localSendTick(message, answered), steer = isSteerMessage(message), mote = reactionAt > 0L && message.id == reactionMessageId) }) {
                        if (text.isNotBlank()) OwnMessageText(text, vm, vm.authenticatedScope(), message.id)
                        OutgoingUploadCards(message.attachments, vm.authenticatedScope()?.key.orEmpty(), vm.authenticatedScope())
                    }
                }
            }
        }
    }
}

/** Row 295: the line of a chat Hermes deleted. While its box holds something, one tap takes that to a new chat; nothing is sent. */
@Composable private fun DeletedChatLine(vm: BeaconViewModel, line: String) {
    val words by vm.composer.collectAsStateWithLifecycle()
    val files by vm.attachments.collectAsStateWithLifecycle()
    Row(Modifier.padding(top = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(turnLineText(line), Modifier.weight(1f).testTag("transcript-status"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (words.text.isNotBlank() || files.isNotEmpty())
            TextButton(onClick = { vm.newChat() }, modifier = Modifier.heightIn(min = 48.dp).testTag("move-to-new-chat")) { Text(uiText("Move to a new chat")) }
    }
}

@Composable private fun UnconfirmedSendRow(vm: BeaconViewModel, text: String, group: BubbleGroup, bubbleMax: Dp, uncertain: String) {
    Row(Modifier.fillMaxWidth().padding(top = if (group.startsRun) 10.dp else 3.dp).testTag("unconfirmed-send"), horizontalArrangement = Arrangement.End) {
        PhoneMessageActions(vm, SENDING_MESSAGE_ID, text, unconfirmedId = uncertain) { modifier, heading ->
            ChatBubble(true, group, bubbleMax, modifier.testTag("unconfirmed-bubble"), at = vm.pendingSendTime(), heading = heading) {
                LastLineMeta({ BubbleMetaRow(vm.pendingSendTime(), SENDING_MESSAGE_ID, SendTick.Pending) }) {
                    OwnMessageText(text.ifBlank { uiText("Attachment") }, vm, vm.authenticatedScope(), SENDING_MESSAGE_ID)
                    OutgoingUploadCards(vm.pendingSendAttachments(), vm.authenticatedScope()?.key.orEmpty(), vm.authenticatedScope())
                }
            }
        }
    }
}

internal fun branchRowIds(rows: List<JSONObject>): org.json.JSONArray = org.json.JSONArray(rows.map {
    it.string("row_id", it.string("_row_id")).toLongOrNull()?.takeIf { id -> id > 0 } ?: JSONObject.NULL
})
internal fun branchMessageRequest(message: Message, index: Int, rows: List<JSONObject>): JSONObject {
    val result = json("keep_count" to index + 1)
    val row = rows.getOrNull(index)
    if (row != null && Message.from(row, index, message.sessionId).let { it.id == message.id && it.role == message.role }) {
        row.string("row_id", row.string("_row_id")).toLongOrNull()?.takeIf { it > 0 }?.let {
            result.put("through_message_id", it).put("selected_role", row.string("role"))
        }
    }
    return result
}

internal data class SavedTurnForMenu(val userRowId: Long, val tailRowId: Long, val userMessageId: String, val text: String, val afterCount: Int, val replyRowId: Long = 0L, val failedLastTurn: Boolean = false) : java.io.Serializable

/** Item 212: the newest failed line that draws a fix, so only that line offers one; older failures are history. */
internal fun newestFailedTurnId(messages: List<Message>): String? =
    messages.lastOrNull { it.displayKind == "failed_turn" && dev.hermes.android.failedTurnReason(it).isNotBlank() }?.id

/** Row 346 Must 2: a waiting Send again is only for a disconnected chat whose failed line is still its last bubble. */
internal fun failedTurnWaitingForHermes(connected: Boolean, failedIsLast: Boolean): Boolean = !connected && failedIsLast

/** Row 346 Must 2: no chat bubble follows [messageId]; a failed turn's own tool rows sit before its line. */
internal fun failedTurnIsLast(messages: List<Message>, messageId: String): Boolean {
    val at = messages.indexOfLast { it.id == messageId }
    if (at < 0) return false
    return messages.drop(at + 1).none { message ->
        message.displayKind != "hidden" && !isSteeringText(message.text) &&
            (message.role == "user" || message.text.isNotBlank() || message.media.isNotEmpty())
    }
}

/** Row 11: bring the item with [key] to the top once the reset filters have laid out. */
private suspend fun LazyListState.scrollToItemKey(key: Any) {
    repeat(24) {
        withFrameNanos { }
        val layout = layoutInfo
        val hit = layout.visibleItemsInfo.firstOrNull { it.key == key }
        if (hit != null) { animateScrollToItem(hit.index); return }
        val next = (layout.visibleItemsInfo.lastOrNull()?.index ?: -1) + 1
        if (next >= layout.totalItemsCount) return
        scrollToItem(next)
    }
}

/** Item 212: whether a fix may be drawn on [messageId]; a retry needs a target Hermes can rewind. */
internal fun failedTurnFixVisible(messageId: String, newestFailedId: String?, fix: dev.hermes.android.data.TurnFix, target: SavedTurnForMenu?, authority: Boolean): Boolean =
    messageId == newestFailedId && when (fix) {
        dev.hermes.android.data.TurnFix.TryAgain, dev.hermes.android.data.TurnFix.SendAgain, dev.hermes.android.data.TurnFix.SendAt -> target != null && target.failedLastTurn && savedTurnCanRetry(target, authority)
        else -> true
    }

/** Session authority rewinds the named row; a legacy undo only takes the newest turn (the failed line is the last row then). */
internal fun savedTurnCanRetry(target: SavedTurnForMenu, authority: Boolean): Boolean =
    authority || target.replyRowId > 0 && target.replyRowId == target.tailRowId

/**
 * Item 313 (owner, 14 Dec 2026): every live message the owner sent can be edited in this chat. Each entry is keyed by its
 * own message id (and the last turn's reply by that id, for Try again). A row Hermes summarised away, or one carrying files
 * or a voice note, has no in-place Edit: its words would go back without what it carried, and Branch from here covers it.
 */
internal fun savedTurnsForMessageMenu(chat: ChatState): Map<String, SavedTurnForMenu> {
    if (!chat.projectionReady || chat.streamId.isNotBlank() || chat.uncertain.isNotBlank() ||
        chat.approval != null || chat.clarification != null || chat.raw.optBoolean("read_only") ||
        chat.raw.optBoolean("is_read_only") || chat.queued.any { it.state !in setOf("sent", "settled") }) return emptyMap()
    val allRows = chat.raw.rows("messages")
    val liveIndices = allRows.indices.filter { isLiveTurnHistoryRow(allRows[it]) }
    val rows = liveIndices.map(allRows::get)
    fun rowId(row: JSONObject?) = row?.string("row_id", row.string("_row_id"))?.toLongOrNull()?.takeIf { it > 0 }
    val tailId = rowId(rows.lastOrNull()) ?: return emptyMap()
    // The projection built every row's Message off the main thread: reuse them instead of rebuilding one per later row for every user row.
    val mapped = chat.messages.takeIf { it.size == allRows.size }
    fun messageAt(at: Int): Message = mapped?.get(liveIndices[at]) ?: Message.from(rows[at], liveIndices[at], chat.sessionId)
    // One backward pass counts the visible user/assistant bubbles after each row (not scaffolding, tool rows, or an assistant
    // row that only calls tools: that draws steps, not a message).
    val bubbles = BooleanArray(rows.size) { at ->
        val row = rows[at]
        if (row.string("role") !in setOf("user", "assistant")) false
        else {
            val message = messageAt(at)
            message.displayKind != "hidden" && !message.automatic && !isSteeringText(message.text) &&
                (row.string("role") == "user" || message.text.isNotBlank() || message.media.isNotEmpty())
        }
    }
    val suffix = IntArray(rows.size + 1)
    for (at in rows.indices.reversed()) suffix[at] = suffix[at + 1] + if (bubbles[at]) 1 else 0
    val failedIndex = rows.indices.lastOrNull { at ->
        val row = rows[at]
        row.string("role") == "assistant" && row.string("display_kind") == "failed_turn" &&
            dev.hermes.android.failedTurnReason(messageAt(at)).isNotBlank()
    } ?: -1
    val retryUser = if (failedIndex > 0) rows.subList(0, failedIndex).indexOfLast { it.string("role") == "user" } else -1
    val newestUser = rows.indexOfLast { it.string("role") == "user" && completionResult(it) == null }
    val found = LinkedHashMap<String, SavedTurnForMenu>()
    rows.forEachIndexed { index, user ->
        if (user.string("role") != "user" || user.string("display_kind").isNotBlank() || completionResult(user) != null ||
            historyRowContent(user) !is String || user.rows("attachments").isNotEmpty()) return@forEachIndexed
        val userRowId = rowId(user) ?: return@forEachIndexed
        val prompt = messageAt(index)
        if (prompt.automatic) return@forEachIndexed
        val (text, media) = splitAttachedMedia(prompt.text)
        if (text.isBlank() || media.isNotEmpty() || prompt.media.isNotEmpty() || prompt.voice) return@forEachIndexed
        val afterCount = suffix[index + 1]
        // Try again takes back everything after his question, so its target is his turn's reply with nothing behind it: a note or a scheduled post there would go too.
        val newestReply = if (index == newestUser) rows.withIndex().drop(index + 1).takeWhile { it.value.string("role") != "user" }.lastOrNull { (at, row) ->
            suffix[at + 1] == 0 && row.string("role") == "assistant" && row.string("display_kind") in setOf("", "failed_turn") && messageAt(at).text.isNotBlank()
        }?.let { messageAt(it.index).id } ?: "" else ""
        // Rewinding from a failed line drops everything after its prompt, so only the last turn's failed line, with no bubble after
        // it, may be retried. Tool rows of that same turn sit before the line (Hermes writes it when a tool ran first).
        val failedReply = if (index == retryUser && retryUser == newestUser && failedIndex > index && suffix[failedIndex + 1] == 0)
            messageAt(failedIndex).id else ""
        val reply = failedReply.ifBlank { newestReply }
        val replyRowId = if (failedReply.isNotBlank()) rowId(rows[failedIndex]) ?: 0L else 0L
        val entry = SavedTurnForMenu(userRowId, tailId, prompt.id, text, afterCount, replyRowId, failedLastTurn = failedReply.isNotBlank())
        found[prompt.id] = entry
        if (reply.isNotBlank()) found[reply] = entry
    }
    return found
}

@Composable private fun MessageRow(vm: BeaconViewModel, message: Message, index: Int, historyRow: JSONObject? = null, group: BubbleGroup, bubbleMax: Dp, tableMax: Dp = bubbleMax, toolResultsByCallId: Map<String, FoldedToolResult> = emptyMap(), sources: List<SearchSource> = emptyList(), toolsRunning: Boolean = false, resultTitle: String = "", replacement: SavedTurnForMenu? = null, onEdit: (SavedTurnForMenu) -> Unit = {}, answered: Boolean = false, onToolExpanded: (Boolean) -> Unit = {}, find: Map<String, List<IntRange>> = emptyMap(), findHit: FindHit = FindHit.None, goalCompletion: JSONObject? = null, reactionAt: Long = 0L, reactionMessageId: String = "", readOnly: Boolean = false, reasoningSeconds: Int? = null, preparedMessage: PreparedMessage?, fallback: FallbackReply? = null, turnActivity: List<BackgroundActivityItem> = emptyList(), onOpenActivity: (() -> Unit)? = null, turnActivityUnavailable: String? = null, completedReply: Boolean = false, learned: List<dev.hermes.android.LearningNote> = emptyList(), mode: String = "") {
    val context = LocalContext.current
    val origin = vm.authenticatedScope()?.session(message.sessionId.ifBlank { vm.chat.value.sessionId })
    val settings = LocalBeaconSettings.current
    val assistantMessageLabel = assistantText("Beacon message")
    // Hermes' notice in plain words; its warning about steps that may have run stays.
    val bodyText = if (message.displayKind == "failed_turn") uiText(turnNotice(message.text) ?: message.text) else message.text
    val ready = remember(message, bodyText, resultTitle, preparedMessage) { preparedForDisplay(preparedMessage, message, bodyText, resultTitle) }
    val parts = ready.parts
    val pairedMedia = ready.pairedMedia
    val history = ready.history
    val referenceChips = ready.references
    val stopped = ready.stopped
    val post = ready.post
    val displayText = ready.displayText
    val presentation = ready.presentation
    val reading = key(origin, message.id) {
        remember(vm, origin, message.id) { vm.readingReply(origin, message.id) }.collectAsStateWithLifecycle(false).value
    }
    var selecting by remember(origin, message.id) { mutableStateOf(false) }
    var showTimeline by remember(origin, message.id, message.failure) { mutableStateOf(false) }
    val own = isOwnMessage(message)
    // Row 185: a tool result whose call is not among the loaded rows is drawn as the same card, and never offers its cut text as whole.
    val cutToolRow = historyRow?.takeIf { it.optBoolean("content_truncated") && it.string("role") in toolResultRoles }
    val voiceNote = remember(message) { message.attachments.firstNotNullOfOrNull { it.optJSONObject("voice_note") } }
    val finishedReply = !own && message.role == "assistant" && !toolsRunning && !message.interrupted && stopped == null && fallback == null &&
        message.displayKind !in setOf("failed_turn", "unconfirmed_reply")
    // Row 260: a link resolves against the day this reply was written, so an old "Fri 3 pm" is that Friday.
    val replyDate = remember(message.recordedAt) { replyLinksToday(message.recordedAt) }
    val replyLinks = rememberReplyMessageLinks(displayText, finishedReply && ready.plain != false, replyDate)
    val hasContent = displayText.isNotBlank() || history.attachments.isNotEmpty() || parts.media.isNotEmpty() || voiceNote != null
    val metaTick = if (own) historySendTick(answered) else null
    val inlineMeta = displayText.isNotBlank() && isPlainInlineMessage(displayText) &&
        (!finishedReply || (if (ready.plain != false) replyLinks.isEmpty() else messageLinks(displayText).isEmpty())) && fallback == null && stopped == null &&
        !(own && isSteerMessage(message)) && !(own && reactionAt > 0L && message.id == reactionMessageId) &&
        message.attachments.isEmpty() && pairedMedia.isEmpty() && referenceChips.isEmpty() && parts.media.isEmpty() &&
        message.mediaSnapshots.isEmpty() && post == null && (message.recordedAt > 0L || metaTick != null) &&
        (!own || !settings.optBoolean("render_user_markdown", false))
    val outsideText = ready.outsideText
    // A reply's words outside its bubble name a chat by its title; found when they are asked for.
    val named: (String) -> String = { text -> if (own) text else withSessionNames(text) { SessionBook.look(it, origin?.profile ?: vm.ui.value.profile) } }
    val copySource: (String) -> Unit = { copyMessage(context, vm, assistantMessageLabel, it) }
    val copy = uiText("Copy")
    val select = uiText("Select text")
    val edit = uiText("Edit message")
    val share = uiText("Share")
    val read = uiText(if (reading) "Stop read aloud" else "Read aloud")
    val retry = uiText("Try again")
    val retryModel = uiText("Try again with another model")
    val quote = uiText("Quote in reply")
    val branch = uiText("Branch from here")
    val plain = uiText("Copy as plain text")
    val attachment = uiText("Attachment")
    val sourceOpenFailed = uiText("This link could not be opened")

    fun branchFromMessage() {
        val state = vm.chat.value
        if (origin == null || vm.authenticatedScope() != origin || state.sessionId != message.sessionId) {
            vm.notice("The chat changed. Try again.")
            return
        }
        val rows = state.raw.rows("messages")
        val row = rows.getOrNull(index)
        if (row == null || isArchivedHistoryRow(row) || Message.from(row, index, message.sessionId).let { it.id != message.id || it.role != message.role }) {
            vm.notice("The chat changed. Try again.")
            return
        }
        vm.sessionAction("/api/session/branch", branchMessageRequest(message, index, rows)) { result ->
            branchSessionId(result).takeIf(String::isNotBlank)?.let { id ->
                vm.selectSession(id, titleHint = branchTitle(result))
                vm.refreshSessions()
            }
        }
    }

    // 508: the reactions are their own line at the top of the menu; none where Hermes has no saved row to react to.
    val reactTo = if (origin == null) 0L else dev.hermes.android.data.reactionRowId(historyRow)
    // Hermes refuses a reaction in a read-only chat, so none is offered there.
    val reactions = if (origin == null || reactTo <= 0L || selecting || readOnly) null else MessageReactionLine(message.id,
        chosen = { liveReactions(vm, message.transcriptKey, message.reactions).firstOrNull { it.author == "user" }?.emoji },
        react = { emoji -> vm.reactToMessage(origin, message.id, reactTo, emoji, message.reactions) })
    val actions = buildList {
        if (outsideText.isNotBlank()) add(MessageAction(copy, Icons.Rounded.ContentCopy, "message-copy:${message.id}",
            confirmCopy = { copyMessage(context, vm, assistantMessageLabel, named(outsideText), formatted = !own) }))
        if (replacement != null && origin != null && message.sender.isBlank()) {
            if (own) add(MessageAction(edit, Icons.Rounded.Edit, "message-edit:${message.id}") { onEdit(replacement) })
            else {
                add(MessageAction(retry, Icons.Rounded.Refresh, "message-try-again:${message.id}") {
                    vm.replaceSavedTurn(origin, replacement.userRowId, replacement.tailRowId, replacement.text, editing = false)
                })
                add(MessageAction(retryModel, Icons.Rounded.Tune, "message-model-retry:${message.id}") {
                    vm.retryWithAnotherModel(origin, replacement.userRowId, replacement.tailRowId, replacement.text)
                })
            }
        }
        if (outsideText.isNotBlank()) {
            add(MessageAction(select, Icons.Rounded.SelectAll, "message-select:${message.id}") { selecting = true })
            add(MessageAction(share, Icons.Rounded.Share, "message-share:${message.id}") {
                runCatching { context.startActivity(Intent.createChooser(formattedShareIntent(named(outsideText)), share)) }
                    .onFailure { vm.notice(shareFailureText(it, "No app is available to share this message")) }
            })
            if (!own) add(MessageAction(read, if (reading) Icons.Rounded.Stop else Icons.AutoMirrored.Rounded.VolumeUp,
                "message-read-aloud:${message.id}", keepOpen = true) {
                    if (origin == vm.authenticatedScope()) {
                        if (reading) vm.stopReadAloud() else vm.readAloud(withSessionNames(withFileNames(presentation.text), inCode = true), message.id)
                    }
                })
        }
        if (message.displayKind == "failed_turn" && message.failure.isNotBlank()) add(MessageAction(uiText("What happened?"), Icons.Rounded.Info, "message-what-happened:" + message.id) { showTimeline = true })
    }
    val quoteSource = outsideText.takeIf(String::isNotBlank)?.let { if (own) presentation.text else withFileNames(presentation.text, keepCode = true) }
    val moreActions = buildList {
        if (quoteSource != null) add(MessageAction(quote, Icons.Rounded.FormatQuote, "message-quote:${message.id}") {
            vm.quoteInReply(named(quoteSource))
        })
        if (origin != null && index >= 0 && historyRow?.let(::isArchivedHistoryRow) == false) {
            add(MessageAction(branch, Icons.AutoMirrored.Rounded.CallSplit, "message-branch:${message.id}") { branchFromMessage() })
        }
        if (!own && outsideText.isNotBlank()) add(MessageAction(plain, Icons.Rounded.Code, "copy-source-action",
            confirmCopy = { copyMessage(context, vm, assistantMessageLabel, named(outsideText)) }))
    }
    // UX-REVIEW-FINAL-129 P1-1: the lifted copy is the bubble itself, its width, words and time/tick row (keyed apart so its tags never repeat the bubble's).
    val preview: @Composable (Modifier) -> Unit = { modifier ->
        ChatBubble(own, group, if (ready.table) tableMax else bubbleMax, modifier, at = message.recordedAt) {
            // A bubble whose time finishes its last line is copied the same way, so the copy is as tall as it too.
            LastLineMeta({ BubbleMetaRow(message.recordedAt, "preview:${message.id}", metaTick, steer = own && isSteerMessage(message), fallback = fallback) }) {
                if (displayText.isBlank()) MessagePreviewText(attachment)
                else MessagePreviewText(remember(displayText) { named(displayText) }, formatted = !own || settings.optBoolean("render_user_markdown", false), typed = own)
            }
        }
    }
    if (showTimeline) {
        // Collected only while the sheet is open: a row that followed the chat would draw again for every streamed word.
        val live by vm.chat.collectAsStateWithLifecycle()
        val clock = rememberB6Clock()
        val steps = failedTurnTimeline(live.messages, message, turnLineText(dev.hermes.android.failedTurnReason(message)), uiTextLookup(), clock)
        FailureTimelineSheet(steps, dev.hermes.android.data.failureShareText(steps), onShare = { text ->
            runCatching { context.startActivity(Intent.createChooser(formattedShareIntent(text), share)) }
                .onFailure { vm.notice(shareFailureText(it, "No app is available to share this message")) }
        }, onDismiss = { showTimeline = false })
    }
    @Composable fun MessageContent(bubbleMax: Dp, tableMax: Dp) {
        Column(
            Modifier.fillMaxWidth().padding(top = if (group.startsRun) 10.dp else 3.dp)
                .quoteSwipe(enabled = quoteSource != null && !selecting && cutToolRow == null) { quoteSource?.let { vm.quoteInReply(named(it)) } }
                .testTag("message-row:${message.id}"),
            horizontalAlignment = if (own) Alignment.End else Alignment.Start,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            val reasoning = message.reasoning.takeIf { settings.optBoolean("show_thinking", true) }.orEmpty()
            if (reasoning.isNotBlank()) Box(Modifier.bubbleWidth(bubbleMax)) { ReasoningDisclosure(reasoning, message.id, vm, origin, reasoningSeconds) }
            if (cutToolRow != null) {
                // The command line cannot be shown: the call it belongs to is not loaded. The card reads the whole row it draws.
                Box(Modifier.bubbleWidth(bubbleMax).findOutline(findHit, RoundedCornerShape(BeaconCorners.Bubble))) {
                    ToolCard(json("name" to cutToolRow.string("tool_name"), "tool_call_id" to cutToolRow.string("tool_call_id")),
                        messageTime = message.recordedAt,
                        foldedResult = FoldedToolResult(message.id, message.text, cutToolRow.optBoolean("is_error"), cutToolRow),
                        onCopyResult = copySource, scope = origin, fullResultText = fullResultReader(vm, origin), loadFullResult = fullResultLoader(vm, origin))
                }
            } else if (presentation.activity) {
                MessageActionAnchor(message.id, own, if (selecting) emptyList() else actions, preview, scope = origin,
                    moreActions = if (selecting) emptyList() else moreActions, reactions = reactions) { modifier, heading ->
                    Box(modifier.bubbleWidth(bubbleMax).findOutline(findHit, RoundedCornerShape(BeaconCorners.Bubble)).testTag("message-bubble:${message.id}")) {
                        Disclosure(presentation.summary, displayText, toggle = heading.messageMenuHold())
                    }
                }
                if (selecting) MessageTextSelection(message.id, remember(outsideText) { named(outsideText) }) { selecting = false }
            } else if (hasContent) {
                MessageActionAnchor(message.id, own, if (selecting) emptyList() else actions, preview, scope = origin,
                    moreActions = if (selecting) emptyList() else moreActions, reactions = reactions) { modifier, heading ->
                    ChatBubble(own, group, if (ready.table) tableMax else bubbleMax, modifier = modifier.testTag("message-bubble:${message.id}"), findHit = findHit, at = message.recordedAt, heading = heading) { LastLineMeta({ BubbleMetaRow(message.recordedAt, message.id, metaTick, steer = own && isSteerMessage(message), mote = own && reactionAt > 0L && message.id == reactionMessageId, fallback = fallback, stopped = stopped != null) }) {
                        // Row 312: a one-turn mode's reply is headed by the mode's name.
                        if (mode.isNotEmpty()) Text(uiText(mode), Modifier.padding(bottom = 2.dp).testTag("mode-heading:${message.id}"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                        // A scheduled result filed in this thread reads as a post, headed by the job that made it.
                        if (post != null) Row(Modifier.padding(bottom = 2.dp).testTag("channel-post:${message.id}"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(Icons.Rounded.Schedule, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                            Text(post.job.ifBlank { uiText("Scheduled post") }, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        }
                        // Row 506: a voice message from a messenger has no recording here, so it wears the mark alone, on anyone's bubble.
                        val recorded = voiceNote.takeIf { own }
                        val clips = parts.media.filter { it.voice }
                        val owner = origin?.takeIf { it.session.isNotBlank() }
                        // The path is saved: an unfold builds the screen again.
                        var playing by rememberSaveable(message.id, origin?.key) { mutableStateOf<String?>(null) }
                        // The mark and its words take the bubble's own colour: the accent is dark on dark on the owner's bubble.
                        val ink = LocalContentColor.current
                        (if (recorded != null) listOf(clips.firstOrNull()) else clips).forEach { spoken -> Row((if (recorded != null) Modifier.fillMaxWidth() else Modifier).padding(bottom = 4.dp).testTag("voice-note-bubble"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // The phone's own recording has its waveform; a messenger's saved one opens from its mic, in the viewer a file card opens.
                            if (recorded == null && spoken != null && owner != null && isMessengerCacheFile(spoken.path)) IconButton(onClick = { playing = spoken.path }) {
                                Icon(Icons.Rounded.Mic, uiText("Voice note, open"), Modifier.size(20.dp), tint = ink)
                            } else Icon(Icons.Rounded.Mic, uiText("Voice note"), Modifier.size(16.dp), tint = ink)
                            if (recorded != null) {
                                VoiceNoteBubbleWaveform(recorded, Modifier.weight(1f).height(22.dp), ink)
                                val seconds = (recorded.optLong("duration_ms", 0L) / 1000L).toInt()
                                if (seconds > 0) Text("%d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60), style = MaterialTheme.typography.labelSmall.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr), color = ink)
                            } else if (spoken?.unheard == true) Text(uiText("No transcript"), style = MaterialTheme.typography.labelSmall, color = ink)
                        } }
                        playing?.let { path ->
                            val name = path.substringAfterLast('/').substringAfterLast('\\')
                            if (owner != null) AttachmentViewer(vm, owner, NativeReference.LocalMedia(path, owner.session, null, "/api/file/raw"), name, receivedFileMime(name)) { playing = null }
                        }
                        if (displayText.isNotBlank()) {
                            if (inlineMeta) BubbleWords(findHighlighted(displayText, find[displayText].orEmpty()), Modifier.testTag("inline-message-text:${message.id}")
                                .then(if (completedReply) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier))
                            else if (message.role == "user") OwnMessageText(displayText, vm, origin, message.id, message.mediaSnapshots, find, selecting, ready.plain)
                            // Files come from replies; a MEDIA: tag the owner typed stays text.
                            else CompositionLocalProvider(LocalFileTags provides FileTags.Cards, LocalMessageKey provides message.id) { BubbleText(displayText, vm, origin, message.mediaSnapshots, message.id, find = find, selectable = selecting, plain = ready.plain, finishedReply = finishedReply, replyLinks = replyLinks, replyDate = replyDate, announce = completedReply) }
                        }
                        HistoryAttachmentChips(referenceChips, vm, origin)
                        pairedMedia.filterNot { it.first.voice }.forEach { (media, at) ->
                            val named = if (media.name in PlaceholderWords) uiText(media.name) else media.name
                            AttachedMediaView(vm, origin, media, at?.let { message.attachments[it].string("name") }.orEmpty().ifBlank { named }.ifBlank { media.path.substringAfterLast('/').substringAfterLast('\\') },
                                thumb = at?.let { message.attachments[it].string("thumb_base64") }.orEmpty(), size = at?.let { sentFileSize(message.attachments[it]) })
                        }
                        if (selecting && !inlineMeta) TextButton(onClick = { selecting = false }, modifier = Modifier.testTag("select-text-done:${message.id}"), colors = ButtonDefaults.textButtonColors(contentColor = if (own) ink else MaterialTheme.colorScheme.primary)) { Text(uiText("Done")) }
                        if (finishedReply && sources.isNotEmpty() && !selecting) SearchSourceChips(sources) { url ->
                            val safe = safeSearchUrl(url)
                            if (safe == null) vm.notice(sourceOpenFailed)
                            else runCatching { openInBeaconTab(context, Uri.parse(safe)) }.onFailure { vm.notice(sourceOpenFailed) }
                        }
                    } }
                }
                if (selecting && inlineMeta) MessageTextSelection(message.id, remember(outsideText) { named(outsideText) }) { selecting = false }
                if (own && message.sentAsGoal) Row(Modifier.padding(horizontal = 3.dp).testTag("sent-as-goal:${message.id}"),
                    horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Flag, null, Modifier.size(14.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(uiText("Sent as goal"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (message.role == "assistant" && message.tools.isEmpty() && !selecting) ChatReplyActions(message.id, actions, Modifier.bubbleWidth(bubbleMax))
                if (!own && goalCompletion != null) GoalCompletionLine(goalCompletion)
            }
            if (!hasContent && stopped != null) BubbleMeta(message.recordedAt, message.id, null, stopped = true)
            if (message.role == "assistant" && stopped != null) StoppedReplyContinue(vm, message.id, origin?.key.orEmpty(), Modifier.bubbleWidth(bubbleMax))
            if (message.tools.isNotEmpty()) Box(Modifier.bubbleWidth(bubbleMax).then(if (hasContent) Modifier else Modifier.findOutline(findHit, RoundedCornerShape(BeaconCorners.Bubble)))) { MessageActivity(message.tools, messageTime = message.recordedAt, running = toolsRunning, toolResultsByCallId = toolResultsByCallId, onToolExpanded = onToolExpanded, onCopyResult = copySource, vm = vm, scope = origin) }
            if (message.role == "assistant" && message.tools.isNotEmpty() && turnActivity.isNotEmpty()) Box(Modifier.bubbleWidth(bubbleMax)) { TurnBackgroundStatus(turnActivity, onOpenFile = { vm.openFile(it) }, onOpenProcess = onOpenActivity, unavailable = turnActivityUnavailable) }
            if (message.role == "assistant" && message.tools.isNotEmpty() && !toolsRunning) Box(Modifier.bubbleWidth(bubbleMax)) {
                val (done, answers) = remember(message.tools, toolResultsByCallId) {
                    val done = completedOutcomeTools(message.tools, toolResultsByCallId)
                    done to done.map { tool -> toolResultsByCallId[toolCallResultId(tool)]?.content ?: tool.recordedValue("result", "output")?.detailText().orEmpty() }
                }
                ReplyOutcomeChips(done, vm = vm, learned = learned, answers = answers)
            }
            message.attachments.filterIndexed { at, attachment -> pairedMedia.none { it.second == at } && attachment.optJSONObject("voice_note") == null }.forEach { attachment -> Box(Modifier.bubbleWidth(bubbleMax)) { SecureAttachment(vm, attachment, origin, message.mediaSnapshots) } }
        }
    }
    MessageContent(bubbleMax, tableMax)
}

@Composable
private fun ReplaceSavedTurnDialog(vm: BeaconViewModel, scope: Scope, target: SavedTurnForMenu, ready: Boolean, replying: Boolean, onDismiss: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    var words by rememberSaveable(target.userRowId, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue(target.text, TextRange(target.text.length))) }
    var working by remember(target.userRowId) { mutableStateOf(false) }
    var failure by remember(target.userRowId) { mutableStateOf("") }
    val operation = rememberCoroutineScope()
    val replaced = pluralTextLookup()
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(uiText("Edit message")) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = words,
                    onValueChange = { words = it },
                    enabled = !working,
                    maxLines = 6,
                    modifier = Modifier.fillMaxWidth().testTag("message-replacement-text"),
                    textStyle = MaterialTheme.typography.bodyLarge.contentDirection(),
                )
                Text(if (target.afterCount > 1) replaced("Replaces {n} messages after it", target.afterCount) else uiText("This will replace the reply."))
                if (working) GoldThread(true, Modifier.fillMaxWidth())
                val line = if (!ui.connected) "Reconnect before changing this chat." else if (replying) "This chat is busy with a reply. Try again when it finishes." else failure
                if (line.isNotBlank()) Text(uiText(line), color = MaterialTheme.colorScheme.error)
            }
        },
        // UX-REVIEW-FINAL-129 P1-3: Replace is the filled, primary choice; Cancel stays plain.
        confirmButton = {
            Button(
                onClick = {
                    working = true
                    failure = ""
                    // fixrev-menu part 5: the sheet closes once the words are saved; the chat shows the rest in place. A refusal before that stays here.
                    val job = vm.replaceSavedTurn(scope, target.userRowId, target.tailRowId, words.text, started = onDismiss)
                    operation.launch {
                        try { if (!job.await()) failure = vm.ui.value.notice.ifBlank { vm.ui.value.error } }
                        finally { working = false }
                    }
                },
                enabled = ready && !working && words.text.isNotBlank() && words.text.length <= 50_000,
                modifier = Modifier.testTag("message-replacement-confirm"),
            ) { Text(uiText("Replace")) }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text(uiText("Cancel")) } },
    )
}

internal fun <T : Any> attachedPreview(loaded: PreparedContent<out T?>?, ownerKey: String, vararg identity: Any?): T? = loaded?.forContext(ownerKey, identity.toList())

private const val SENT_PHOTO_EDGE = 720
/** [MediaCache] tells pictures apart by the bytes they came from too; a sent photo has only one version. */
private val SentPhotoSource = ByteArray(0)

/** A photo the user sent, as a thumbnail; a file, or a photo that cannot be read, as its name. Never the path on the computer. */
@Composable internal fun AttachedMediaView(vm: BeaconViewModel, origin: Scope?, media: AttachedMedia, name: String, thumb: String = "", size: Long? = null) {
    // Fetched only from where Hermes saves what was sent: this owner's photo uploads and its messenger cache. Any other path in a message is just a file name.
    val reference = remember(media.path, origin?.key, origin?.session) {
        origin?.takeIf { it.session.isNotBlank() && (isOwnUpload(media.path) || isMessengerCacheFile(media.path)) }?.let { NativeReference.LocalMedia(media.path, it.session, null, "/api/file/raw") }
    }
    // Item 306: a sent picture or file opens the chat's own viewer, with Save, Share and Open in another app.
    var viewing by rememberSaveable(media.path, origin?.key) { mutableStateOf(false) }
    val ownerKey = origin?.key.orEmpty()
    // A picture counts only for the account/session, reference and thumbnail it was made for, so a replaced attachment never shows the old one.
    // Kept drawn, so a row that comes back stands at its height in the first frame. A photo that was sent never changes, so its name or its own words are enough.
    val drawn = remember(ownerKey, reference, thumb) { MediaKey(ownerKey, thumb.ifBlank { reference ?: "" }, SENT_PHOTO_EDGE) }
    fun prepared(picture: Bitmap?) = PreparedContent(ownerKey, listOf(reference, thumb), picture)
    val loaded by produceState(remember(drawn) { MediaCache.picture(drawn, SentPhotoSource)?.let(::prepared) }, drawn) {
        // Item 306 review: a file marker (PDF, zip) is not a thumbnail; its reference is only for the viewer.
        if (!media.image) return@produceState
        value = MediaCache.picture(drawn, SentPhotoSource)?.let(::prepared)
        if (value != null) return@produceState
        // The picked photo, kept small with the message on this phone, needs no download.
        val picked = if (thumb.isNotBlank()) withContext(Dispatchers.Default) { decodeBase64Bitmap(thumb, SENT_PHOTO_EDGE) } else null
        val picture = picked ?: reference?.let { ref -> try {
            val key = MediaKey(ownerKey, ref)
            val cached = MediaCache.payloads.get(key)
            val payload = cached ?: vm.client?.takeIf { it.scope == origin?.copy(session = "") }?.detached()?.let { client ->
                try { NativeMediaBytes(client.bytes(ref.endpoint, ref.query(), limit = PHOTO_THUMBNAIL_BYTES)) } finally { client.closeNative() }
            }
            payload?.let { file -> withContext(Dispatchers.Default) { decodeBoundedBitmap(file.bytes, SENT_PHOTO_EDGE) }?.also { if (cached == null) MediaCache.payloads.put(key, file, file.bytes.size.toLong()) } }
        } catch (e: Throwable) { if (e is CancellationException) throw e; null } }
        if (picture != null) MediaCache.putPicture(drawn, SentPhotoSource, picture)
        value = prepared(picture)
    }
    val shown = attachedPreview(loaded, ownerKey, reference, thumb)
    val imageLabel = uiText("Image")
    val dragSource = if (LocalWideDragDrop.current) Modifier.chatDragSource(enabled = true) { shown?.let { bitmapDragExport(it, name, imageLabel) } }
    else Modifier.messageMenuHold()
    if (shown != null) Image(shown.asImageBitmap(), name, Modifier.fillMaxWidth().heightIn(max = 260.dp).padding(vertical = 2.dp).clip(RoundedCornerShape(BeaconCorners.Field)).clickable(enabled = reference != null) { viewing = true }.testTag("attached-image").then(dragSource), contentScale = ContentScale.Fit)
    else if (media.image && loaded == null) MediaPlaceholder(PlaceholderShape(DefaultImageAspect, 260))
    else SentFileCard(name.ifBlank { uiText("Attachment") }, size, Modifier.testTag("attached-file"), onClick = { viewing = true }.takeIf { reference != null })
    if (viewing && origin != null && reference != null) AttachmentViewer(vm, origin, reference, name.ifBlank { media.name }.ifBlank { uiText("Attachment") }, receivedFileMime(name.ifBlank { media.path })) { viewing = false }
}

@Composable internal fun localAttachmentPreview(file: JSONObject, chat: Scope?, edge: Int, maxChars: Int = 24 * 1024 * 1024): Bitmap? {
    if (!imageMimeType(file.string("mime"))) return null
    val owner = chat?.key.orEmpty()
    val identity = listOf(file.string("id"), file.string("scope_key"), file.string("mime"), file.string("staged_base64"), file.string("thumb_base64"))
    val loaded by produceState<PreparedContent<Bitmap?>?>(null, owner, identity) {
        value = PreparedContent(owner, identity, withContext(Dispatchers.IO) { decodeChatAttachmentBitmap(file, chat, edge, maxChars) })
    }
    return loaded?.forContext(owner, identity)
}

internal fun decodeChatAttachmentBitmap(file: JSONObject, chat: Scope?, edge: Int, maxChars: Int = 24 * 1024 * 1024): Bitmap? {
    if (!imageMimeType(file.string("mime"))) return null
    val encoded = file.string("staged_base64").ifBlank { file.string("thumb_base64") }
    if (encoded.isNotBlank()) return decodeBase64Bitmap(encoded, edge, maxChars)
    val kept = chat?.let { ChatAttachmentStore.file(file, it) } ?: return null
    if (kept.length() > maxChars / 4 * 3L) return null
    return decodeBoundedBitmap(edge) { BitmapFactory.decodeFile(kept.path, it) }
}

private fun decodeBase64Bitmap(encoded: String, maxEdge: Int, maxChars: Int = 24 * 1024 * 1024): Bitmap? {
    if (encoded.isBlank() || encoded.length > maxChars) return null
    val bytes = runCatching { android.util.Base64.decode(encoded, android.util.Base64.DEFAULT) }.getOrNull() ?: return null
    return decodeBoundedBitmap(bytes, maxEdge)
}

internal fun decodeBoundedBitmap(bytes: ByteArray, maxEdge: Int): Bitmap? =
    decodeBoundedBitmap(maxEdge) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, it) }

private inline fun decodeBoundedBitmap(maxEdge: Int, decode: (BitmapFactory.Options) -> Bitmap?): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    decode(bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / sample > maxEdge || bounds.outHeight / sample > maxEdge) sample *= 2
    return decode(BitmapFactory.Options().apply { inSampleSize = sample })
}

@Composable private fun HistoryAttachmentChips(attachments: List<HistoryAttachmentReference>, vm: BeaconViewModel, origin: Scope?) {
    if (attachments.isEmpty()) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        attachments.forEach { attachment ->
            // Item 306: a history chip opens the same viewer as a sent or received attachment.
            var viewing by rememberSaveable(attachment.path, origin?.key) { mutableStateOf(false) }
            val reference = remember(attachment.path, origin?.key) {
                // A path on this Hermes computer only, whole or under the chat's folder: never a network path (\\host, //host, file:), which would make Hermes reach out.
                origin?.takeIf { it.session.isNotBlank() && (localAbsolutePath.containsMatchIn(attachment.path) || isChatFolderPath(attachment.path)) }
                    ?.let { NativeReference.LocalMedia(attachment.path, it.session, null, "/api/file/raw") }
            }
            val mime = receivedFileMime(attachment.name)
            // A video sent from another phone or from Hermes Desktop plays here, in the player the sending phone shows.
            if (reference != null && origin != null && (mime.startsWith("video/") || mediaKindOf(attachment.path) == MediaKind.Video))
                NativeReferencePreview(vm, reference, attachment.name, origin, mime = mime)
            else SentFileCard(attachment.name, null, Modifier.testTag("history-attachment-${attachment.kind}"), onClick = { viewing = true }.takeIf { reference != null })
            if (viewing && reference != null && origin != null) AttachmentViewer(vm, origin, reference, attachment.name, receivedFileMime(attachment.name)) { viewing = false }
        }
    }
}

@Composable private fun PendingAttachmentChip(file: JSONObject, chat: Scope?, onClick: () -> Unit, onRemove: () -> Unit) {
    val name = file.string("name", file.string("filename", uiText("Attachment")))
    val image = imageMimeType(file.string("mime"))
    val thumbnail = localAttachmentPreview(file, chat, 96, maxChars = 16 * 1024 * 1024)
    Surface(
        Modifier.widthIn(max = 240.dp).heightIn(min = 48.dp).clickable(onClick = onClick).testTag("pending-attachment-chip"),
        shape = RoundedCornerShape(999.dp),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Row(Modifier.padding(start = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(28.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                if (thumbnail != null) Image(thumbnail.asImageBitmap(), null, Modifier.fillMaxSize().testTag("pending-attachment-thumbnail"), contentScale = ContentScale.Crop)
                else Icon(if (image) Icons.Rounded.Image else Icons.Rounded.AttachFile, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            FileName(name, Modifier.weight(1f, fill = false).padding(horizontal = 7.dp), MaterialTheme.typography.labelSmall)
            IconButton(onClick = onRemove, modifier = Modifier.size(48.dp)) { Icon(Icons.Rounded.Close, uiText("Remove") + " " + name, Modifier.size(18.dp)) }
        }
    }
}

@Composable fun Disclosure(title: String, content: String, actions: @Composable () -> Unit = {}, renderContent: (@Composable () -> Unit)? = null, tag: String = title, toggle: Modifier = Modifier) {
    var expanded by rememberSaveable(title, content.take(50)) { mutableStateOf(false) }
    val toggleDescription = uiText(if (expanded) "Hide {0}" else "Show {0}").replace("{0}", uiText(title))
    Column {
        TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp).then(toggle).semantics { contentDescription = toggleDescription }.testTag("disclosure:$tag")) {
            Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null)
            Spacer(Modifier.width(8.dp)); Text(uiText(title), Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Start)
        }
        if (expanded) {
            if (renderContent == null) SelectionContainer { Text(content, Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.bodyLarge.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            else renderContent()
            actions()
        }
    }
}

// Message surfaces, per-tool cards, composer pill and activity strip/sheet adapt Hermes Relay's
// MessageBubble, ToolProgressCard, ChatInputBar and GatewayBackgroundProcesses (MIT, see licenses/Hermes-Relay-MIT.txt).
// Only presentation is adapted; Beacon's own ChatState and callbacks supply every value.

// A native call or a thought can move from the live item to a history row; its disclosure belongs to the call or the thought, not that item.
internal val LocalOpenedLiveTools = compositionLocalOf<MutableSet<String>?> { null }
/** What stands open or half typed on a private chat's page (Find, an answer, an Edit) outlives a fold in the app's own memory. Android's saved copy of the screen never gets it. */
@Composable private fun PrivatePageInMemory(vm: BeaconViewModel, private: Boolean, content: @Composable () -> Unit) {
    val memory = remember(private) { if (private) SaveableStateRegistry(vm.privatePage?.takeIf { it.first == vm.chat.value.sessionId }?.second) { true } else null }
    CompositionLocalProvider(LocalSaveableStateRegistry provides (memory ?: LocalSaveableStateRegistry.current), content = content)
    // Below the content: Compose clears from the end, so everything in it is still there to be kept. A private chat that was left keeps nothing.
    DisposableEffect(memory) { onDispose { vm.privatePage = memory?.takeIf { vm.chat.value.privateChat }?.let { vm.chat.value.sessionId to it.performSave() } } }
}

internal val openedLiveToolsSaver = listSaver<LinkedHashSet<String>, String>(
    save = { it.toList() }, restore = { it.toCollection(linkedSetOf()) },
)

/** The steps of one message. [streaming] is the live block. [running] marks the stored calls of the turn running now (runningTurnMessageIds): a call with no result reads Running while the stored layout stays. */
@SuppressLint("FlowOperatorInvokedInComposition") // Compose 1.11 lint mistakes this List.map call for Flow.map
@Composable internal fun MessageActivity(tools: List<JSONObject>, status: String = "", streaming: Boolean = false, messageTime: Long = 0L, toolResultsByCallId: Map<String, FoldedToolResult> = emptyMap(), onToolExpanded: (Boolean) -> Unit = {}, onCopyResult: (String) -> Unit = {}, vm: BeaconViewModel? = null, scope: Scope? = null, running: Boolean = false) {
    if (tools.isEmpty() && status.isBlank()) return
    // An email Hermes drafted is a card of its own, not one more step folded into the activity (an older app shows the step).
    val drafts = if (vm != null && scope != null) tools.mapNotNull { tool -> emailDraftOf(tool, toolResultsByCallId[toolCallResultId(tool)])?.let { tool to it } } else emptyList()
    val steps = if (drafts.isEmpty()) tools else tools - drafts.map { it.first }.toSet()
    val live = streaming && steps.isNotEmpty()
    val grouped = steps.size >= 3 && !streaming
    val motionEnabled = rememberNativeMotionEnabled()
    val openedLiveTools = LocalOpenedLiveTools.current
    val unasked = vm?.turnUnasked?.collectAsStateWithLifecycle()?.value == true
    var showSteps by rememberSaveable(steps.firstOrNull()?.toolKey(0)) {
        mutableStateOf((live || grouped) && openedLiveTools != null && steps.any { toolCallResultId(it) in openedLiveTools })
    }
    Column(Modifier.fillMaxWidth().testTag("message-activity"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (status.isNotBlank()) Text(status, Modifier.testTag("message-activity-status"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (live || grouped) {
            ToolStepsHeader(steps, live, showSteps, motionEnabled) {
                showSteps = !showSteps
                if (!showSteps) openedLiveTools?.removeAll(steps.map(::toolCallResultId).toSet())
                onToolExpanded(showSteps)
            }
            ToolDetailVisibility(showSteps, motionEnabled) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    steps.forEachIndexed { index, tool ->
                        key(tool.toolKey(index)) { ToolCard(tool, streaming || running, messageTime, onToolExpanded, toolResultsByCallId[toolCallResultId(tool)], onCopyResult, scope, vm?.let { fullResultReader(it, scope) }, vm?.let { fullResultLoader(it, scope) }, unasked) }
                    }
                }
            }
        } else {
            steps.forEachIndexed { index, tool -> key(tool.toolKey(index)) { ToolCard(tool, streaming || running, messageTime, onToolExpanded, toolResultsByCallId[toolCallResultId(tool)], onCopyResult, scope, vm?.let { fullResultReader(it, scope) }, vm?.let { fullResultLoader(it, scope) }, unasked) } }
        }
        drafts.forEach { (_, draft) -> key(draft.id) { EmailDraftInChat(draft, vm!!, scope!!, onCopyResult) } }
    }
}

@Composable private fun ToolDetailVisibility(
    expanded: Boolean,
    motionEnabled: Boolean = rememberNativeMotionEnabled(),
    content: @Composable () -> Unit,
) {
    // One shape with motion on or off, so an open card keeps what was opened in it while another app covers Beacon.
    AnimatedVisibility(
        visible = expanded,
        enter = if (motionEnabled) expandVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) +
            fadeIn(tween(BeaconMotion.Quick, easing = FastOutSlowInEasing)) else EnterTransition.None,
        exit = if (motionEnabled) shrinkVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) +
            fadeOut(tween(BeaconMotion.Quick, easing = FastOutSlowInEasing)) else ExitTransition.None,
    ) { content() }
}

@Composable private fun ToolStepsHeader(tools: List<JSONObject>, live: Boolean, expanded: Boolean, motionEnabled: Boolean, onClick: () -> Unit) {
    val andMore = uiText("and {0} more")
    val translate = uiTextLookup()
    val summary = if (!live) toolStepsSummary(tools, uiText("1 step"), uiText("{0} steps"), andMore, translate)
    else tools.lastOrNull()?.let { toolCardName(it, andMore, translate) }.orEmpty()
    val count = uiText(if (tools.size == 1) "1 step" else "{0} steps").replace("{0}", "${tools.size}")
    val stateText = uiText(if (expanded) "Expanded" else "Collapsed")
    val chevronRotation by animateFloatAsState(if (expanded) 180f else 0f, animationSpec = if (motionEnabled) tween(BeaconMotion.Standard) else snap(), label = "tool-steps-chevron")
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(BeaconCorners.Bubble),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .clickable(onClickLabel = uiText(if (expanded) "Hide steps" else "Show steps"), onClick = onClick)
                .testTag("tool-steps").semantics {
                    contentDescription = if (live) "$summary, $count" else summary
                    stateDescription = stateText
                }.padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // The last three tool glyphs that did work, stacked: the header says what the turn is doing, not one wrench for every family.
            Row {
                toolHeaderTools(tools).forEachIndexed { index, tool ->
                    Box(Modifier.offset(x = if (index == 0) 0.dp else (-6).dp).size(20.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHigh).testTag("tool-steps-glyph"), contentAlignment = Alignment.Center) {
                        Icon(HermesGlyphs.toolGlyph(tool.rawToolName()), null, Modifier.size(13.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
            if (live && motionEnabled) {
                AnimatedContent(
                    targetState = summary,
                    transitionSpec = { (slideInVertically { it / 3 } + fadeIn()) togetherWith (slideOutVertically { -it / 3 } + fadeOut()) },
                    label = "live-tool-step",
                    modifier = Modifier.weight(1f),
                ) { label -> Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
            } else Text(summary, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (live) Text(count, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            Icon(Icons.Rounded.ExpandMore, null, Modifier.size(16.dp).graphicsLayer { rotationZ = chevronRotation }, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (live) GoldThread(remember(tools) { tools.any { toolOutcomeOf(it, true).let { state -> state == ToolOutcome.Running || state == ToolOutcome.Preparing } } },
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp))
        }
    }
}

private fun JSONObject.ownToolName(): String = string("name", optJSONObject("function")?.string("name") ?: "")
internal fun JSONObject.rawToolName(): String = rawToolName(ranCalls())
private fun JSONObject.rawToolName(calls: RanCalls): String = calls.named.firstOrNull()?.string("name") ?: ownToolName().ifBlank { "tool" }
/** Hermes runs deferred tools through its `tool_call` meta-tool, which carries one call or a batch of `calls`: the calls it actually ran. */
private data class RanCalls(val named: List<JSONObject>, val count: Int) {
    fun singleOrNull(): JSONObject? = named.singleOrNull()?.takeIf { count == 1 }
}
private val noRanCalls = RanCalls(emptyList(), 0)

private fun JSONObject.ranCalls(): RanCalls {
    val args = (if (ownToolName() == "tool_call") jsonObjectOf(ownArguments()) else null) ?: return noRanCalls
    val raw = args.opt("calls")
    val envelope = if (raw is String) jsonObjectOf(raw) ?: runCatching { JSONArray(raw) }.getOrNull() else raw
    val calls = when (envelope) {
        is JSONObject -> listOf(envelope)
        is JSONArray -> List(envelope.length()) { envelope.optJSONObject(it) }.filterNotNull()
        else -> if (raw == null || raw == JSONObject.NULL) listOf(args) else emptyList()
    }
    return RanCalls(calls.filter { it.string("name").matches(toolNamePattern) }, (envelope as? JSONArray)?.length() ?: calls.size)
}
/**
 * One lookup of a tool's plain name, shown through uiText wherever a tool is named: the card, the steps row, the status line, the
 * approval card and the call. A tool of a server or a plugin keeps its own readable id; Hermes' own ids read
 * badly ("Cronjob manage", "Tool describe") and are named here.
 */
internal val toolApprovalDetailNames = linkedMapOf(
    "beacon_call_user" to "Call you", "beacon_email_notice" to "Email alert", "beacon_event_notice" to "Event alert",
    "beacon_create_proactive_request" to "Set up a watch", "execute_code" to "Run code", "web_extract" to "Read web page",
    "browser_navigate" to "Open web page", "session_search" to "Search past chats", "delegate_task" to "Hand off a task",
    "clarify" to "Ask you", "vision_analyze" to "Look at image", "image_generate" to "Create image", "text_to_speech" to "Speak",
    "todo_list" to "To-do list", "todo" to "To-do list", "patch" to "Edit file",
    "beacon_email_draft" to "Email draft", "beacon_email_draft_send" to "Prepare the email", "beacon_email_draft_result" to "Confirm it was sent",
    // Hermes' core tools, as a person reads them in a chat: a verb first where it does something.
    "write_file" to "Write a file", "read_file" to "Read file", "search_files" to "Search files", "terminal" to "Run command",
    "memory" to "Memory", "cronjob_manage" to "Manage schedules", "cronjob" to "Manage schedules",
    "skill_manage" to "Skills", "skills_list" to "Skills", "skill_view" to "Skills", "process_manage" to "Process", "computer_use" to "This computer",
    "web_search" to "Web search", "search_web" to "Web search", "google_search" to "Web search", "brave_search" to "Web search",
    "send_email" to "Send email", "send_message" to "Send message", "send_gmail_message" to "Send email",
    "browser_exec" to "Use the browser", "browser_cdp" to "Use the browser", "browser_dialog" to "Use the browser", "browser_vault" to "Fill from the vault",
    "tool_search" to "Find a tool", "tool_describe" to "Describe a tool",
)
internal val toolPlainNames = toolApprovalDetailNames + mapOf(
    "manage_connections" to "Manage connections", "agent_phone" to "Agent phone", "video_analyze" to "Read video", "video_generate" to "Create video",
    "setup_beat" to "Set up", "manage_catalog" to "Manage catalog", "gui_tour" to "Take a tour", "annotate_preview" to "Mark up preview",
    "kanban_attach" to "Attach", "kanban_attach_url" to "Attach link", "kanban_attachments" to "View attachments",
    "kanban_block" to "Block task", "kanban_comment" to "Add comment", "kanban_complete" to "Complete task",
    "kanban_create" to "New task", "kanban_heartbeat" to "Keep task active", "kanban_link" to "Link tasks",
    "kanban_list" to "View tasks", "kanban_request_changes" to "Request changes", "kanban_request_review" to "Request review",
    "kanban_schedule" to "Schedule task", "kanban_show" to "View task", "kanban_unblock" to "Unblock",
)
private val toolPlainNameSet = toolPlainNames.values.toSet()

/** The name a tool card and the steps row show: the plain name when there is one (passed through [translate]), else its readable id. */
internal fun toolCardName(tool: JSONObject, andMore: String = "and {0} more", translate: (String) -> String = { it }): String =
    toolCardName(tool, tool.ranCalls(), andMore, translate)

private fun toolCardName(tool: JSONObject, calls: RanCalls, andMore: String, translate: ((String) -> String)?): String {
    val rawName = tool.rawToolName(calls)
    val friendly = translate?.let { lookup -> toolPlainNames[rawName]?.let(lookup) }
    val name = friendly ?: run {
        val server = listOf("server", "server_name", "mcp_server", "tool_server").firstNotNullOfOrNull { key -> tool.string(key).takeIf(String::isNotBlank) }.orEmpty()
        readableToolName(rawName, server)
    }
    return name + toolCallCountSuffix(calls, andMore)
}

internal val toolCountAtEnd = Regex(" and ([1-9][0-9]*) more$")

private fun toolCallCountSuffix(calls: RanCalls, andMore: String): String =
    if (calls.count > 1) " " + andMore.replace("{0}", "${calls.count - 1}") else ""
/** The line under a running tool: its plain name alone, else "Using" and its readable id; both read as one line in any language. */
internal fun toolStatusLine(tool: JSONObject): String {
    val calls = tool.ranCalls()
    val plain = toolPlainNames[tool.rawToolName(calls)]
    return if (plain != null) plain + toolCallCountSuffix(calls, "and {0} more")
    else "Using " + toolCardName(tool, calls, "and {0} more", null)
}
/** Hermes' own lookup steps say nothing about the work; a step summary names the tools that did it. */
private val toolBridgeNames = setOf("tool_search", "tool_describe")
internal val toolLookupNames = toolBridgeNames + setOf("skills_list", "skill_view")
/** The last three steps that did work; if the turn only looked tools up, keep its bridge steps visible. */
internal fun toolHeaderTools(tools: List<JSONObject>): List<JSONObject> =
    tools.filterNot { it.rawToolName() in toolBridgeNames }.ifEmpty { tools }.takeLast(3)
internal fun toolStepsSummary(tools: List<JSONObject>, one: String = "1 step", many: String = "{0} steps", andMore: String = "and {0} more", translate: (String) -> String = { it }): String {
    val names = tools.mapNotNull { tool ->
        val calls = tool.ranCalls()
        if (tool.rawToolName(calls) in toolLookupNames) null else toolCardName(tool, calls, andMore, translate)
    }.distinct()
    val shown = names.take(3).joinToString(", ")
    val count = (if (tools.size == 1) one else many).replace("{0}", "${tools.size}")
    return if (shown.isBlank()) count else joinDots(count, shown + if (names.size > 3) "…" else "")
}
/** Calls use the phone's own provider key; Hermes only needs the Beacon plugin. A missing phone key opens Voice & calls. */
internal fun voiceCallsOffered(bootstrap: JSONObject): Boolean = bootstrap.optJSONObject("optional_features")?.optString("plugin") == "available"
/** MCP ids carry a server and sometimes an eight-character discovery hash. */
private val toolHashSuffix = Regex("(?i)(?:_|-)[0-9a-f]{8}$")
private val toolServices = listOf(
    "google_workspace" to "Google Workspace",
    "google_drive" to "Google Drive",
    "google_calendar" to "Google Calendar",
)
private val genericToolGateways = setOf("toolgateway", "toolgatewaymeeting", "toolgatewaycall")

private fun readableToolName(raw: String, declaredServer: String = ""): String {
    val parts = raw.split("__", limit = 3)
    var server = declaredServer
    var name = raw
    if (parts.size == 3 && parts[0] == "mcp" && parts[1].isNotBlank()) {
        if (server.isBlank()) server = parts[1]
        name = parts[2]
    }
    name = name.replace(toolHashSuffix, "").removePrefix("mcp__").replace("__", "_")
    val normalizedServer = server.lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]"), "")
    val service = toolServices.firstOrNull { (prefix, _) -> name.startsWith("${prefix}_") || normalizedServer == prefix.replace("_", "") }
    if (service != null) name = name.removePrefix("${service.first}_")
    val serverLabel = when {
        service != null -> service.second
        normalizedServer.isBlank() || normalizedServer in genericToolGateways -> ""
        else -> displayToolWords(server)
    }
    val label = displayToolWords(name).ifBlank { "Tool" }
    return if (serverLabel.isNotBlank() && !label.contains(serverLabel, ignoreCase = true)) joinDots(label, serverLabel) else label
}

private fun displayToolWords(value: String): String {
    val words = value.replace(Regex("([a-z])([A-Z])"), "$1_$2")
        .split(Regex("[^A-Za-z0-9]+"))
        .filter(String::isNotBlank)
    return words.mapIndexed { index, word ->
            when (word.lowercase(Locale.ROOT)) {
                "gmai", "gmail" -> "Gmail"
                "t" -> if (index > 0 && words[index - 1].lowercase(Locale.ROOT) in setOf("gmail", "gmai")) "thread" else "T"
                else -> word.lowercase(Locale.ROOT).let { if (index == 0) it.replaceFirstChar(Char::titlecase) else it }
            }
        }
        .joinToString(" ")
}

private fun JSONObject.toolKey(index: Int, name: String? = null): String = toolIdentity(this).ifBlank { "${name ?: rawToolName()}:$index" }
/** Native completion carries `result` (possibly empty) and `is_error`; a present key is a recorded fact even when empty. */
private fun JSONObject.recordedValue(vararg keys: String): Any? = keys.firstNotNullOfOrNull { key -> if (has(key) && !isNull(key)) opt(key) else null }
private fun Any.detailText(): String = when (this) { is JSONObject -> toString(2); is org.json.JSONArray -> toString(2); else -> toString() }
/** What the tool was asked, out of Hermes' `tool_call` when it ran through that; a batch keeps its whole list. */
internal fun JSONObject.argumentsValue(): Any? = (ranCalls().singleOrNull() ?: this).ownArguments()
private fun JSONObject.ownArguments(): Any? = (opt("args") ?: opt("arguments") ?: optJSONObject("function")?.opt("arguments"))?.takeIf { it != JSONObject.NULL && it.toString().isNotBlank() }
/** The native `duration_s`, only when it is a real non-negative number. */
private fun JSONObject.durationSeconds(): Double? = (opt("duration_s") as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0 }

/** `preview` is partial output from a still-running call, so it is never terminal evidence. */
private fun toolOutcomeOf(tool: JSONObject, streaming: Boolean, foldedResult: FoldedToolResult? = null,
    cut: Boolean = foldedResult?.historyRow?.optBoolean("content_truncated") == true, rawName: String = tool.rawToolName()): ToolOutcome {
    val result = tool.recordedValue("result", "output")
    val resultText = foldedResult?.content ?: result?.detailText()
    val explicit = result != null || (tool.has("is_error") && !tool.isNull("is_error")) || foldedResult != null
    return toolOutcome(rawName, tool.string("status"), tool.optBoolean("is_error") || foldedResult?.isError == true, resultText, explicit, streaming,
        // Row 185: a bounded preview can still say the call was stopped, though the marker line was cut off.
        cut = cut)
}

internal fun completedOutcomeTools(tools: List<JSONObject>, results: Map<String, FoldedToolResult>): List<JSONObject> =
    tools.filter { toolOutcomeOf(it, false, results[toolCallResultId(it)]) == ToolOutcome.Completed }

private val terminalTools = setOf("terminal", "bash", "shell", "execute_command", "run_command", "run_shell_command")
private val webSearchTools = setOf("web_search", "search_web", "google_search", "brave_search")

/** A JSON object given as an object or as its text; null for anything else. */
internal fun jsonObjectOf(value: Any?): JSONObject? = when (value) {
    is JSONObject -> value
    is String -> value.trim().takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
    else -> null
}

/** "persist_on_release" or "maxResults" as words: "Persist on release", "Max results". */
internal fun toolFieldLabel(key: String): String =
    key.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace('_', ' ').replace('-', ' ').trim().lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }

/** An object's fields as label/value rows, leaving out what says nothing (null, blank, false, empty lists and objects). */
internal fun toolFields(fields: JSONObject): List<Pair<String, String>> = fields.keys().asSequence().mapNotNull { key ->
    when (val value = fields.opt(key)) {
        null, JSONObject.NULL, false -> null
        is String -> value.takeIf(String::isNotBlank)
        is JSONObject -> value.takeIf { it.length() > 0 }?.toString()
        is org.json.JSONArray -> value.takeIf { it.length() > 0 }?.let { items -> (0 until items.length()).map { items.opt(it) }.joinToString(", ") { if (it is String) it else it.toString() } }
        else -> value.toString()
    }?.let { toolFieldLabel(key) to it }
}.toList()

/** What a tool card shows when opened: a terminal's command and exit code, a web search's query and hits, else JSON as rows. */
internal data class ToolDetails(
    val command: String? = null, val exitCode: Int? = null, val output: String? = null, val error: String? = null,
    val query: String? = null, val resultCount: Int? = null, val hits: List<Pair<String, String>> = emptyList(),
    val arguments: List<Pair<String, String>>? = null, val result: List<Pair<String, String>>? = null,
)

internal fun toolDetails(rawName: String, arguments: Any?, result: String?): ToolDetails {
    val args = jsonObjectOf(arguments)
    val parsed = jsonObjectOf(result)
    val name = rawName.lowercase(Locale.ROOT)
    if (name in terminalTools) {
        val command = args?.let { it.string("command", it.string("cmd")) }?.takeIf(String::isNotBlank)
            ?: (arguments as? String)?.takeIf { args == null && it.isNotBlank() }
        if (command != null) {
            val exit = parsed?.let { r -> listOf("exit_code", "returncode", "exit_status").firstNotNullOfOrNull { key -> (r.opt(key) as? Number)?.toInt() } }
            val output = if (parsed != null) listOf("output", "stdout").firstNotNullOfOrNull { key -> parsed.string(key).takeIf(String::isNotBlank) } else result?.takeIf(String::isNotBlank)
            val error = parsed?.let { r -> listOf("error", "stderr").firstNotNullOfOrNull { key -> r.string(key).takeIf { it.isNotBlank() && it != "null" } } }
            return ToolDetails(command = command, exitCode = exit, output = output, error = error)
        }
    }
    if (name in webSearchTools) {
        val query = args?.let { it.string("query", it.string("q")) }?.takeIf(String::isNotBlank)
        if (query != null) {
            val list = parsed?.let { r -> listOf(r.optJSONArray("results"), r.optJSONObject("data")?.optJSONArray("web"), r.optJSONArray("web"), r.optJSONArray("items"), r.optJSONArray("organic")).firstOrNull { it != null } }
            val hits = list?.let { items -> (0 until items.length()).mapNotNull { items.optJSONObject(it) }.mapNotNull { hit ->
                val title = hit.string("title").ifBlank { hit.string("name") }
                val url = hit.string("url", hit.string("link"))
                if (title.isBlank() && url.isBlank()) null else title.ifBlank { url } to url
            } }.orEmpty()
            return ToolDetails(query = query, resultCount = list?.length(), hits = hits.take(5))
        }
    }
    if (name == "clarify") {
        parsed?.remove("notice") // Hermes writes it for the model, not the person reading the card.
        clarifyDetails(args, parsed)?.let { return it }
    }
    return ToolDetails(arguments = args?.let(::toolFields), result = parsed?.let(::toolFields))
}

/**
 * Hermes' clarify (tools/clarify_tool.py) as words: its questions (`questions[]`, or an older call's single `question`) and the owner's
 * answers (`responses[]`: `user_response` is text, a list for multi-select, or null unless answered). Null for any other shape.
 */
private fun clarifyDetails(args: JSONObject?, result: JSONObject?): ToolDetails? {
    val responses = result?.optJSONArray("responses")?.let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it) } }.orEmpty()
    val unanswered = when (result?.string("outcome")) {
        "cancelled", "timed_out", "undelivered" -> true
        "submitted" -> responses.any { it.string("status") in setOf("skipped", "unanswered") }
        else -> false
    }
    if (responses.isNotEmpty()) {
        val given = responses.map { response ->
            val value = response.opt("user_response")
            val answer = if (value is JSONArray) (0 until value.length()).mapNotNull { value.opt(it) as? String }.filter(String::isNotBlank).joinToString(", ")
                else (value as? String).orEmpty()
            answer.takeIf { it.isNotBlank() && response.string("status") == "answered" }
        }
        val none = "Not answered" to ""
        // Once some were answered, the line stands at the question it is about.
        val rows = responses.zip(given).flatMap { (response, answer) ->
            listOfNotNull("Question" to response.string("question"), answer?.let { "Your answer" to it } ?: none.takeIf { unanswered && given.any { it != null } })
        }
        return ToolDetails(arguments = emptyList(), result = if (unanswered && none !in rows) rows + none else rows)
    }
    val asked = args?.optJSONArray("questions")?.let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it)?.string("question")?.takeIf(String::isNotBlank) } }
        ?: listOfNotNull(args?.string("question")?.takeIf(String::isNotBlank))
    return if (asked.isEmpty()) null else ToolDetails(arguments = asked.map { "Question" to it })
}

/** What the owner answered, for the folded clarify card's line; null when nothing was answered. */
internal fun clarifyAnswerSummary(rows: List<Pair<String, String>>?): String? =
    rows?.filter { it.first == "Your answer" }?.map { it.second }?.joinDots()?.takeIf(String::isNotBlank)

internal fun clarifyUnanswered(rows: List<Pair<String, String>>?): Boolean = rows?.any { it.first == "Not answered" } == true

/** R2 #244: which chip an agent_phone row shows: Watch while it runs, What it did once it is finished, and none on any other row. */
internal enum class AgentPhoneChip { Watch, Did }

internal fun agentPhoneChip(toolName: String, running: Boolean): AgentPhoneChip? =
    if (toolName != AGENT_PHONE_TOOL) null else if (running) AgentPhoneChip.Watch else AgentPhoneChip.Did

/** Row 185: the one row an opened or copied tool card reads whole, from the conversation the card belongs to. */
private fun fullResultLoader(vm: BeaconViewModel, scope: Scope?): suspend (JSONObject) -> String? = { row -> vm.fullToolResult(row, scope) }
/** Row 185: the whole text already read for a row; the card shows it instead of the preview and holds none of it. */
private fun fullResultReader(vm: BeaconViewModel, scope: Scope?): (JSONObject?) -> String? = { row -> vm.fullToolResultText(row, scope) }

@SuppressLint("FlowOperatorInvokedInComposition") // Compose 1.11 lint mistakes these Map.map calls for Flow.map
@Composable internal fun ToolCard(tool: JSONObject, streaming: Boolean = false, messageTime: Long = 0L, onExpandedChange: (Boolean) -> Unit = {}, foldedResult: FoldedToolResult? = null, onCopyResult: (String) -> Unit = {}, scope: Scope? = null, fullResultText: ((JSONObject?) -> String?)? = null, loadFullResult: (suspend (JSONObject) -> String?)? = null, turnUnasked: Boolean = false) {
    val calls = remember(tool) { tool.ranCalls() }
    val rawName = tool.rawToolName(calls)
    val hues = rememberBeaconHues()
    val arguments = (calls.singleOrNull() ?: tool).ownArguments()
    val argumentsText = arguments?.detailText()
    val embeddedResult = tool.recordedValue("result", "output")?.detailText()
    val resultText = foldedResult?.content ?: embeddedResult.orEmpty()
    val toolKey = tool.toolKey(0, rawName)
    val openedLiveTools = LocalOpenedLiveTools.current
    val callId = toolCallResultId(tool)
    var expanded by rememberSaveable(toolKey) { mutableStateOf(openedLiveTools?.contains(callId) == true) }
    // Row 185: a stored result that came back as a bounded preview is read whole when the card opens, never during the page read.
    // The whole text stays in the view model, by chat and stored row, so a rebuilt row, a send or a scroll away keeps it.
    val truncatedRow = foldedResult?.historyRow?.takeIf { it.optBoolean("content_truncated") }
    val rowId = truncatedRow?.let(::historyRowId)
    val fullResult = fullResultText?.invoke(truncatedRow)
    var fullResultMissing by remember(toolKey, rowId, scope) { mutableStateOf(false) }
    // The row itself stays a key: a rebuilt row retries a read that failed, and finds one that succeeded without a request.
    LaunchedEffect(expanded, truncatedRow, scope) {
        // A live disclosure carried into history shows the saved preview without making a new read.
        if (!expanded || truncatedRow == null || fullResult != null || openedLiveTools?.contains(callId) == true) return@LaunchedEffect
        fullResultMissing = false
        if (loadFullResult?.invoke(truncatedRow).isNullOrBlank()) fullResultMissing = true
    }
    val shownResult = fullResult ?: resultText
    // Row 185: an interrupted call is told from the whole text once it is read, not only from the preview it was cut from.
    val outcome = toolOutcomeOf(tool, streaming, foldedResult?.copy(content = shownResult), cut = fullResult == null && truncatedRow != null, rawName = rawName)
    val running = outcome == ToolOutcome.Running
    // Until Hermes has said whether the turn still runs, a call without a result says nothing about it.
    val open = turnUnasked && outcome == ToolOutcome.NoResult
    val preparing = outcome == ToolOutcome.Preparing
    val finished = outcome == ToolOutcome.Completed || outcome == ToolOutcome.Failed || outcome == ToolOutcome.Dispatched || outcome == ToolOutcome.Stopped
    val duration = toolDurationLabel(tool.durationSeconds())
    // Native tool events carry a duration but no clock time; like Relay, a finished call shows its message's recorded time.
    val time = messageTimeLabel(messageTime.takeIf { finished } ?: 0L, java.util.TimeZone.getDefault(), uiLocale(), is24Hour = phoneIs24Hour())
    val inlineDiff by produceState<String?>(null, expanded, foldedResult?.historyRow, tool) {
        value = null
        if (expanded) value = withContext(Dispatchers.Default) {
            foldedResult?.historyRow?.let(::inlineDiffFromHistoryRow) ?: inlineDiffFromTool(tool)
        }
    }
    val previewText = tool.recordedValue("preview")?.detailText().orEmpty().takeIf { shownResult.isBlank() && it.isNotBlank() }
    val details = remember(rawName, argumentsText, shownResult) { toolDetails(rawName, arguments, shownResult.takeIf(String::isNotBlank)) }
    // A question Hermes asked: its rows are the app's own labels (Question, Your answer), and the folded card says what was answered.
    val clarify = rawName == "clarify"
    val argumentRows = if (clarify) details.arguments?.map { (label, value) -> uiText(label) to value } else details.arguments
    val resultRows = if (clarify) details.result?.map { (label, value) -> uiText(label) to value } else details.result
    val answered = if (clarify) clarifyAnswerSummary(details.result) else null
    val unanswered = clarify && outcome == ToolOutcome.Completed && clarifyUnanswered(details.result)
    val name = toolCardName(tool, calls, uiText("and {0} more"), uiTextLookup())
    val meta = when (outcome) {
        ToolOutcome.Dispatched -> uiText(toolOutcomeLabel(outcome))
        ToolOutcome.NoResult -> if (open) "" else uiText("No result")
        else -> listOfNotNull(duration, time).joinDots()
    }
    val label = uiText(if (unanswered) "Not answered" else toolOutcomeLabel(outcome))
    Surface(Modifier.fillMaxWidth().rowFailureNudge(outcome, toolKey, owned = streaming).testTag("tool-card"), shape = RoundedCornerShape(BeaconCorners.Bubble), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = uiText(if (expanded) "Hide details" else "Details")) {
                expanded = !expanded
                if (callId.isNotBlank() && openedLiveTools != null) {
                    if (expanded && streaming) {
                        if (openedLiveTools.size >= 256) openedLiveTools.remove(openedLiveTools.first())
                        openedLiveTools.add(callId)
                    } else if (!expanded) openedLiveTools.remove(callId)
                }
                onExpandedChange(expanded)
            }.semantics { contentDescription = if (open) name else "$name, $label" + (if (meta.isNotBlank() && outcome != ToolOutcome.Dispatched && outcome != ToolOutcome.NoResult) ", $meta" else "") }
                .testTag("tool-card-toggle"), verticalAlignment = Alignment.CenterVertically) {
                Icon(HermesGlyphs.toolGlyph(rawName), null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(6.dp))
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = if (preparing) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (meta.isNotBlank()) { Text(meta, Modifier.testTag("tool-card-meta"), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1); Spacer(Modifier.width(6.dp)) }
                // The outcome is said once, here; the opened card does not repeat it as a "Status" line.
                if (!open) ToolStatusMoment(outcome, toolKey) { shown ->
                    val (icon, tint) = when (shown) {
                        ToolOutcome.Completed -> if (unanswered) Icons.AutoMirrored.Rounded.HelpOutline to MaterialTheme.colorScheme.onSurfaceVariant else Icons.Rounded.Check to hues.ok
                        ToolOutcome.Failed -> Icons.Rounded.Close to MaterialTheme.colorScheme.error
                        ToolOutcome.Preparing -> Icons.Rounded.MoreHoriz to MaterialTheme.colorScheme.onSurfaceVariant
                        ToolOutcome.Running -> Icons.Rounded.HourglassTop to MaterialTheme.colorScheme.primary
                        ToolOutcome.Dispatched -> Icons.AutoMirrored.Rounded.Send to MaterialTheme.colorScheme.secondary
                        ToolOutcome.NoResult -> Icons.AutoMirrored.Rounded.HelpOutline to MaterialTheme.colorScheme.onSurfaceVariant
                        ToolOutcome.Stopped -> Icons.Rounded.Stop to MaterialTheme.colorScheme.onSurfaceVariant
                    }
                    val shownLabel = if (unanswered && shown == ToolOutcome.Completed) label else uiText(toolOutcomeLabel(shown))
                    Icon(icon, shownLabel, Modifier.size(16.dp).testTag("tool-card-status"), tint = tint)
                }
                Spacer(Modifier.width(4.dp))
                Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // R2 #244: the row running a task on Beacon's phone is the one that opens the phone, and only to watch it; once the row is
            // finished the same slot opens what the agent did there.
            val chip = LocalContext.current
            when (if (scope != null) agentPhoneChip(rawName, running) else null) {
                AgentPhoneChip.Watch -> TextButton(
                    onClick = { runCatching { chip.startActivity(AgentPhoneLiveView.intent(chip, scope)) } },
                    contentPadding = PaddingValues(start = 22.dp, end = 12.dp, top = 0.dp, bottom = 0.dp),
                    modifier = Modifier.testTag("tool-card-watch")) { Text(uiText("Watch"), style = MaterialTheme.typography.labelMedium) }
                AgentPhoneChip.Did -> TextButton(
                    onClick = { runCatching { chip.startActivity(AgentPhoneLogActivity.intent(chip, null)) } },
                    contentPadding = PaddingValues(start = 22.dp, end = 12.dp, top = 0.dp, bottom = 0.dp),
                    modifier = Modifier.testTag("tool-card-what")) {
                    Text(uiText("What it did"), style = MaterialTheme.typography.labelMedium, maxLines = 1) }
                null -> Unit
            }
            val foldedLine = listOfNotNull(label.takeIf { unanswered }, answered?.let { uiText("You answered: {0}").replace("{0}", it) }).joinDots()
            if (foldedLine.isNotBlank() && !expanded) Text(foldedLine, Modifier.fillMaxWidth().padding(start = 22.dp, bottom = 10.dp).testTag("tool-card-answer"),
                style = MaterialTheme.typography.bodySmall.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (running) {
                tool.string("message").takeIf(String::isNotBlank)?.let { message ->
                    Text(message, Modifier.fillMaxWidth().padding(start = 22.dp, bottom = 4.dp).testTag("tool-card-progress-message"),
                        style = MaterialTheme.typography.bodySmall.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                val percent = tool.optInt("percent", -1)
                if (percent >= 0) BeaconThread(percent / 100f, Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    testTag = "tool-card-progress", kind = BeaconMeterKind.Progress)
                else GoldThread(true, Modifier.fillMaxWidth().padding(bottom = 6.dp), testTag = "tool-card-progress")
            }
            ToolDetailVisibility(expanded) {
                val details: @Composable () -> Unit = {
                    Column(Modifier.padding(bottom = 12.dp).testTag("tool-card-details"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (outcome == ToolOutcome.Dispatched) Text(uiText("Handed off. See Tasks for the result."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                tool.string("description").takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodySmall.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
                val errorInk = MaterialTheme.colorScheme.error
                val resultTitle = uiText(if (outcome == ToolOutcome.Failed) "Error" else "Result")
                val copyResult = if (!clarify && foldedResult != null && (truncatedRow == null || fullResult != null)) ({ onCopyResult(shownResult) }) else null
                val command = details.command
                val query = details.query
                val contentDiff = inlineDiff
                if (contentDiff != null) InlineDiffView(contentDiff)
                else when {
                    // A terminal: the command line, its exit code, then what it printed.
                    command != null -> {
                        ToolCommandRow(command, details.exitCode)
                        details.output?.let { ToolDetailBlock(uiText("Output"), it, "tool-card-result", if (outcome == ToolOutcome.Failed) errorInk else MaterialTheme.colorScheme.onSurface, toolKey, onCopy = copyResult) }
                        details.error?.let { ToolDetailBlock(uiText("Error"), it, "tool-card-error", errorInk, toolKey) }
                    }
                    // A web search: what was asked, how many came back, and the first few hits.
                    query != null -> {
                        ToolSearchRow(query, details.resultCount)
                        if (details.hits.isNotEmpty()) ToolHits(details.hits)
                        else if (shownResult.isNotBlank() && details.resultCount == null) ToolDetailBlock(resultTitle, shownResult, "tool-card-result", if (outcome == ToolOutcome.Failed) errorInk else MaterialTheme.colorScheme.onSurface, toolKey, onCopy = copyResult)
                    }
                    else -> {
                        // JSON reads as labelled rows; plain recorded text keeps its own lines in a bounded scroll area.
                        val fields = argumentRows
                        if (fields != null) ToolFieldRows(uiText("Arguments"), fields, "tool-card-arguments")
                        else argumentsText?.let { ToolDetailBlock(uiText("Arguments"), it, "tool-card-arguments", MaterialTheme.colorScheme.onSurface, toolKey) }
                        val rows = resultRows
                        if (shownResult.isNotBlank() && !rows.isNullOrEmpty()) ToolFieldRows(resultTitle, rows, "tool-card-result", if (outcome == ToolOutcome.Failed) errorInk else Color.Unspecified, onCopy = copyResult)
                        else if (!clarify && shownResult.isNotBlank()) ToolDetailBlock(resultTitle, shownResult, "tool-card-result", if (outcome == ToolOutcome.Failed) errorInk else MaterialTheme.colorScheme.onSurface, toolKey, onCopy = copyResult)
                        else if (shownResult.isBlank() && (outcome == ToolOutcome.Completed || outcome == ToolOutcome.Failed)) Text(uiText("Finished with no output."), Modifier.testTag("tool-card-empty-result"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                // Row 185: a stored preview says it is only part of the result until the whole row is read, and says so when it cannot be.
                if (truncatedRow != null && fullResult == null) Text(
                    uiText(if (fullResultMissing) "Couldn't load the full result." else "Showing part of the result."),
                    Modifier.fillMaxWidth().testTag("tool-card-truncated"), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                // Partial output is shown as such; it never marks the call finished.
                if (!clarify) previewText?.let { ToolDetailBlock(uiText("Preview (partial)"), it, "tool-card-preview", MaterialTheme.colorScheme.onSurface, toolKey) }
                if (outcome == ToolOutcome.NoResult && !open) Text(uiText("No result saved."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                // Cut text is never selectable: selecting it could copy the partial result as though it were whole.
                if (truncatedRow == null || fullResult != null) SelectionContainer { details() } else details()
            }
        }
    }
}

/** "$ sleep 15" in the code face, and the exit code as a status pill (0 is OK, anything else failed). */
@Composable private fun ToolCommandRow(command: String, exitCode: Int?) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(BeaconCorners.Chip)).background(MaterialTheme.colorScheme.surfaceContainerLowest).padding(horizontal = 10.dp, vertical = 8.dp).testTag("tool-card-command"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("$ $command", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace).codeDirection(), maxLines = 4, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (exitCode != null) SettingsStatusPill(if (exitCode == 0) SettingsStatus.Ok else SettingsStatus.Error, uiText("Exit {0}").replace("{0}", "$exitCode"), testTag = "tool-card-exit")
    }
}

/** The search as asked, with how many results came back. */
@Composable private fun ToolSearchRow(query: String, count: Int?) {
    Row(Modifier.fillMaxWidth().testTag("tool-card-query"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Rounded.Search, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(query, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium.contentDirection(), maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (count != null) SettingsBadge(uiText(if (count == 1) "1 result" else "{0} results").replace("{0}", "$count"), testTag = "tool-card-count")
    }
}

/** The first hits of a search: the page title, and its address under it. */
@Composable private fun ToolHits(hits: List<Pair<String, String>>) {
    Column(Modifier.fillMaxWidth().testTag("tool-card-result"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        hits.forEach { (title, url) ->
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
                Text(title, style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium).contentDirection(), maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (url.isNotBlank() && url != title) Text(url, style = nativeMetadataStyle().contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
}

/** JSON as label/value rows: each value clamped to three lines, tap a row to read it whole. */
@Composable private fun ToolFieldRows(title: String, fields: List<Pair<String, String>>, tag: String, color: Color = Color.Unspecified, onCopy: (() -> Unit)? = null) {
    if (fields.isEmpty()) return
    ToolDetailTitle(title, tag, onCopy)
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(BeaconCorners.Chip)).background(MaterialTheme.colorScheme.surfaceContainerLowest).padding(horizontal = 10.dp, vertical = 6.dp).testTag(tag)) {
        fields.forEachIndexed { index, (label, value) ->
            var open by remember(label, value) { mutableStateOf(false) }
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .45f))
            Column(Modifier.fillMaxWidth().clickable(onClickLabel = uiText(if (open) "Show less" else "Show more")) { open = !open }.padding(vertical = 6.dp).semantics(mergeDescendants = true) {}) {
                // A row with no value is the statement itself, so it reads as body text.
                Text(label, style = if (value.isBlank()) MaterialTheme.typography.bodySmall else nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                // Row 185: a closed row shows three lines, so it is laid out from a few lines of text, not from a whole long value.
                if (value.isNotBlank()) Text(boundedDetail(value, if (open) ToolDetailLimit else 600), style = MaterialTheme.typography.bodySmall.contentDirection(), color = color, maxLines = if (open) Int.MAX_VALUE else 3, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable private fun ToolDetailTitle(title: String, tag: String, onCopy: (() -> Unit)?) {
    if (onCopy == null) Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    else Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val copyLabel = uiText("Copy result")
        IconButton(onCopy, Modifier.size(48.dp).testTag("$tag-copy").semantics { contentDescription = copyLabel }) {
            Icon(Icons.Rounded.ContentCopy, null)
        }
    }
}

@Composable private fun ToolDetailBlock(title: String, text: String, tag: String, color: Color, toolKey: String, onCopy: (() -> Unit)? = null) {
    var detailLimit by rememberSaveable(toolKey, tag) { mutableIntStateOf(ToolDetailPageSize) }
    val shownLimit = detailLimit.coerceAtMost(ToolDetailLimit)
    ToolDetailTitle(title, tag, onCopy)
    Box(Modifier.fillMaxWidth().heightIn(max = 320.dp).clip(RoundedCornerShape(BeaconCorners.Chip)).background(MaterialTheme.colorScheme.surfaceContainerLowest).verticalScroll(rememberScrollState()).padding(8.dp)) {
        Text(boundedDetail(text, shownLimit), Modifier.fillMaxWidth().testTag(tag), style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace).codeDirection(), color = color)
    }
    if (text.length > shownLimit && shownLimit < ToolDetailLimit) TextButton(onClick = { detailLimit = nextToolDetailLimit(shownLimit) }, modifier = Modifier.testTag("$tag-show-more")) { Text(uiText("Show more")) }
    if (shownLimit > ToolDetailPageSize) TextButton(onClick = { detailLimit = ToolDetailPageSize }, modifier = Modifier.testTag("$tag-show-less")) { Text(uiText("Show less")) }
}

/** The Chat tab shows a new chat with no conversation behind it and nothing is opening one: its controls stay idle until one exists, so it is asked for. */
internal fun initialChatNeedsOpening(ui: AppState, sessionId: String): Boolean =
    ui.authenticated && ui.tab == "Chat" && ui.initialChatReady && !ui.setupWizard && !ui.newChatOpening && ui.newChatError.isBlank() && sessionId.isBlank()
/** Attach works in a conversation, and in a new chat that can be written to (its tap opens the conversation first); never while a call runs, the chat is read-only, or it is a retained page (nothing can be sent from there). */
internal fun composerAttachEnabled(canonical: Boolean, editable: Boolean, callActive: Boolean, readOnly: Boolean, retainedPage: Boolean = false): Boolean = (canonical || editable) && !callActive && !readOnly && !retainedPage
/** The menu row that sends (or queues) a draft starting with "/" as plain text: like Send, never on a retained page. */
internal fun sendAsTextEnabled(canonical: Boolean, activeHere: Boolean, unconfirmedSend: Boolean, retainedPage: Boolean): Boolean = canonical && !activeHere && !unconfirmedSend && !retainedPage
/** The submission id of his send on its way, else the displayed turn's, else the last copy in the queue. A send nothing is queued behind went out
 *  under its own id (PendingSend.create), and Hermes stamps that on its row from the admission's own event, before its yes reaches the phone. */
internal fun ownSendSubmissionId(chat: ChatState): String =
    chat.uncertain.takeIf(String::isNotBlank)?.let { id -> chat.queued.firstOrNull { it.id == id }?.submissionId ?: id }
        ?: chat.raw.string("_display_submission_id").ifBlank { chat.queued.lastOrNull()?.submissionId.orEmpty() }

internal fun waitingForReply(chat: ChatState): Boolean = chat.uncertain.isNotBlank() && chat.status == "Sending" &&
    chat.approval == null && chat.clarification == null && chat.queued.none { it.id == chat.uncertain && it.kind == "steer" }

internal fun sendReceived(chat: ChatState): Boolean =
    waitingForReply(chat) && chat.raw.string("_display_submission_id") == ownSendSubmissionId(chat)

/** Only a direct send without a timeline copy needs a separate bubble. */
internal fun chatSendInFlight(chat: ChatState): Boolean = chat.uncertain.isNotBlank() && chat.status == "Sending" && chat.queued.none { it.id == chat.uncertain }
/** 231: nothing of this chat could be read, so its page says that with Retry, never that the chat is empty or new. */
internal fun chatLoadFailed(chat: ChatState): Boolean = chat.status == "Couldn't load this chat · retry" && chat.messages.isEmpty() && chat.streamId.isBlank()
/** P2-11: the transcript is drawn (no skeleton): once the chat is ready, or at once for a chat shown before in this run, whose kept rows draw while its
 *  saved draft is still being read. The list, its place and its entry are keyed on this, so the chat becoming ready moves nothing.
 *  231: a ready chat still being read for the first time keeps its skeleton, unless the owner's own message, a running reply or a question is there to draw. */
internal fun chatTranscriptShown(chat: ChatState): Boolean = chat.messages.isNotEmpty() || waitingForReply(chat) || chat.fresh || chat.projectionReady &&
    (!chat.reading || chat.streamId.isNotBlank() || chat.uncertain.isNotBlank() || chat.approval != null || chat.clarification != null || localCopies(chat.messages, chat.queued).isNotEmpty())
/**
 * Whether the composer's send action may act. Never on a retained page (the chat stays that chat because Hermes does not serve Beacon for the profile, or because opening it was
 * refused): the page's own line says why, and a tap that did nothing would look like a lost message. Typing there stays allowed and is saved with the chat; only Send follows this rule.
 */
internal fun composerSendEnabled(editable: Boolean, preparing: Boolean, readOnly: Boolean, retainedPage: Boolean): Boolean =
    // queue-design-129 (Root msg_a9622bf3c1e8, steer-129): a send on its way or in doubt no longer turns Send off; the tap queues behind it.
    editable && !preparing && !readOnly && !retainedPage

/** The message being sent, as its stored bubble will look (with a clock tick), so its arrival does not shift the list. */
@Composable private fun SendingMessage(vm: BeaconViewModel, text: String, sentAt: Long, group: BubbleGroup, bubbleMax: Dp) {
    Column(Modifier.fillMaxWidth().padding(top = if (group.startsRun) 10.dp else 3.dp).testTag("sending-message"), horizontalAlignment = Alignment.End) {
        PhoneMessageActions(vm, SENDING_MESSAGE_ID, text) { modifier, heading ->
            ChatBubble(own = true, group, bubbleMax, modifier.alpha(.7f), at = sentAt, heading = heading) {
                LastLineMeta({ BubbleMetaRow(sentAt, SENDING_MESSAGE_ID, SendTick.Pending) }) {
                    OwnMessageText(text.ifBlank { uiText("Attachment") }, vm, vm.authenticatedScope(), SENDING_MESSAGE_ID)
                    OutgoingUploadCards(vm.pendingSendAttachments(), vm.authenticatedScope()?.key.orEmpty(), vm.authenticatedScope())
                }
            }
        }
    }
}

/** A quiet line under the reply it followed: one Learned card for the turn's learned work, or its own row for any other kept line. */
@Composable internal fun LearningLine(message: Message, vm: BeaconViewModel, scope: Scope? = null, maxWidth: Dp = 560.dp, live: Boolean = false) {
    val notes = message.learning
    if (notes.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val learned = notes.filter { dev.hermes.android.isLearnedCardNote(it) }
        if (learned.isNotEmpty()) Box(Modifier.padding(horizontal = 4.dp)) { LearnedCard(learned, vm, scope, live, maxWidth) }
        notes.filterNot { dev.hermes.android.isLearnedCardNote(it) }.forEach { note -> ChatNoteView(note, maxWidth) { vm.dismissBackgroundReceipt(note) } }
    }
}

@Composable internal fun GlobalPauseBar(reason: String, resumeEnabled: Boolean = true, onResume: () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        StatusStackCard(Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = 2.dp).testTag("global-pause")
        .semantics { liveRegion = LiveRegionMode.Polite }) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(reason.takeIf { it.isNotBlank() && it != "null" }?.let { joinDots(uiText("Paused"), it.take(120)) } ?: uiText("Paused"),
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (resumeEnabled) TextButton(onClick = onResume, modifier = Modifier.testTag("global-pause-resume")) { Text(uiText("Resume")) }
        }
        }
    }
}

internal fun backgroundModesHeight(windowHeight: Dp) = minOf(240.dp, windowHeight / 4)

/** Hermes' loop and heartbeat modes in the composer's status stack. */
@Composable internal fun BackgroundModesBlock(plan: ChatPlan, busy: Boolean = false, failed: Boolean = false, windowHeight: Dp = 960.dp, compact: Boolean = false, onControl: ((String) -> Unit)? = null) {
    if (plan.loop == null && plan.heartbeat == null) return
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 840.dp).fillMaxWidth().padding(horizontal = 20.dp, vertical = if (compact) 0.dp else 2.dp).heightIn(max = backgroundModesHeight(windowHeight))
            .verticalScroll(rememberScrollState()).testTag("chat-modes"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (compact) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    plan.loop?.let { value -> StatusStackCard(Modifier.weight(1f)) { AutomationCard("Loop task", "loop", value, busy, onControl, compact = true, canEnd = dev.hermes.android.loopStopAvailable(value)) } }
                    plan.heartbeat?.let { value -> StatusStackCard(Modifier.weight(1f)) { AutomationCard("Heartbeat", "heartbeat", value, busy, onControl, compact = true) } }
                } else {
                    plan.loop?.let { value -> StatusStackCard { AutomationCard("Loop task", "loop", value, busy, onControl, canEnd = dev.hermes.android.loopStopAvailable(value)) } }
                    plan.heartbeat?.let { value -> StatusStackCard { AutomationCard("Heartbeat", "heartbeat", value, busy, onControl) } }
                }
                if (failed) Text(uiText("Couldn't update. Try again."), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable private fun AutomationCard(label: String, kind: String, value: JSONObject, busy: Boolean, onControl: ((String) -> Unit)?, compact: Boolean = false, canEnd: Boolean = true) {
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = if (compact) 2.dp else 8.dp).testTag("chat-control-$kind")) {
        if (compact) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(uiText(label), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            AutomationStatus(value)
        } else Text(uiText(label), style = MaterialTheme.typography.labelMedium)
        Text(value.string("prompt"), style = MaterialTheme.typography.bodySmall, maxLines = if (compact) 1 else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        if (!compact) AutomationStatus(value)
        val due = (value.opt("next_due_at") as? Number)?.toLong()?.takeIf { it > 0 && value.string("status") == "active" && !value.optBoolean("deferred_by_goal") }
        val locale = uiLocale()
        val next = due?.let { seconds -> runCatching {
            java.time.format.DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.SHORT).withLocale(locale)
                .withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochSecond(seconds))
        }.getOrNull() }
        if (next != null && !compact) Text(uiText("Next: {0}").replace("{0}", next), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (kind == "loop") {
            val interval = value.optLong("interval_seconds").takeIf { it > 0 }
            val cap = value.optLong("times").takeIf { it > 0 }
            val cadence = interval?.let {
                if (it % 60 == 0L && it / 60 <= Int.MAX_VALUE) dev.hermes.android.tasks.describeMinutes((it / 60).toInt(), rememberScheduleFormat())
                else uiText("Every") + " " + uiText("{0} seconds").replace("{0}", "$it")
            }
            val details = listOfNotNull(cadence, cap?.let { uiText("Repeats: {0}").replace("{0}", "$it") }).joinDots()
            if (details.isNotEmpty()) Text(details, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            val until = value.string("until")
            if (until.isNotBlank()) Text(until, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        if (canEnd) AutomationActions(kind, value, busy, onControl)
        else if (onControl != null) Spacer(Modifier.height(48.dp))
    }
}

@Composable private fun AutomationStatus(value: JSONObject) {
    val label = if (value.optJSONObject("wait_barrier") != null) "Waiting" else when (value.string("status")) {
        "active" -> "Running"
        "paused" -> "Paused"
        "completed", "done" -> "Completed"
        "failed" -> "Failed"
        else -> "Can't check now"
    }
    Text(uiText(label), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun AutomationActions(kind: String, value: JSONObject, busy: Boolean, onControl: ((String) -> Unit)?) {
    if (kind !in setOf("loop", "heartbeat") || onControl == null) return
    val status = value.string("status")
    FlowRow {
        if (status == "active" || status == "paused") {
            val action = if (status == "paused") "resume" else "pause"
            TextButton(enabled = !busy, onClick = { onControl("$kind.$action") }, modifier = Modifier.testTag("chat-control-$kind-$action")) { Text(uiText(if (action == "pause") "Pause" else "Resume")) }
        }
        val end = if (kind == "loop") "stop" else "clear"
        TextButton(enabled = !busy, onClick = { onControl("$kind.$end") }, modifier = Modifier.testTag("chat-control-$kind-$end")) { Text(uiText(if (end == "stop" && status in setOf("active", "paused")) "Stop" else "Clear")) }
    }
}
@Composable internal fun AnimatedBackgroundActivityStrip(
    activity: BackgroundActivitySummary?, motionEnabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit,
) {
    val running = activity?.takeIf { it.active }
    var last by remember { mutableStateOf<Pair<BackgroundActivitySummary, BackgroundActivityItem?>?>(null) }
    var observed by remember { mutableStateOf(emptyMap<String, BackgroundActivityItem>()) }
    var notice by remember { mutableStateOf<BackgroundActivityItem?>(null) }
    LaunchedEffect(activity) {
        if (activity == null) {
            observed = emptyMap()
            notice = null
        } else if (activity.available) {
            val finished = activity.items.lastOrNull { observed[it.id]?.running == true && it.status in setOf("Completed", "Failed") }
            if (finished != null) notice = finished
            observed = activity.items.associateBy { it.id }
        }
    }
    LaunchedEffect(notice) {
        if (notice?.status == "Completed") { delay(6_000); notice = null }
    }
    // The line goes out as it last stood: a finished job never leaves as the older line before it.
    val shown = activity?.takeIf { running != null || notice != null }?.let { it to notice }
    SideEffect { if (shown != null) last = shown }
    AnimatedVisibility(
        visible = running != null || notice != null,
        modifier = modifier,
        enter = if (motionEnabled) fadeIn(tween(BeaconMotion.Standard)) + expandVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) else EnterTransition.None,
        exit = if (motionEnabled) fadeOut(tween(BeaconMotion.Standard)) + shrinkVertically(tween(BeaconMotion.Standard, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) else ExitTransition.None,
        label = "background-activity-strip",
    ) {
        (shown ?: last.takeIf { motionEnabled })?.let { (summary, ended) ->
            Box(Modifier.fillMaxWidth()) { ChatActivityStrip(summary, ended, onClick) }
        }
    }
}

@Composable internal fun CompactBackgroundActivity(activity: BackgroundActivitySummary, onClick: () -> Unit) {
    val texts = (BackgroundActivityStrings + "Background activity").associateWith { uiText(it) }
    val heading = compactBackgroundActivityHeading(activity) { texts.getValue(it) }
    Text(
        heading,
        Modifier.padding(start = 4.dp).alpha(activity.displayAlpha).testTag("chat-activity-header-count")
            .clickable(onClickLabel = uiText("Open background activity"), role = Role.Button, onClick = onClick),
        style = MaterialTheme.typography.labelSmall.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
    )
}

/** Compact summary of background work, separate from the current reply's transcript activity. */
@Composable internal fun ChatActivityStrip(activity: BackgroundActivitySummary, notice: BackgroundActivityItem? = null, onClick: () -> Unit) {
    if (!activity.active && notice == null) return
    val texts = BackgroundActivityStrings.associateWith { uiText(it) }
    val status = notice?.let { item -> joinDots(uiText(if (item.status == "Failed") "Failed" else "Done"), item.title.ifBlank { uiText(item.kind) }) }
        ?: backgroundActivityStatus(activity) { texts.getValue(it) }
    val title = uiText("Background activity")
    val openLabel = uiText("Open background activity")
    val job = activity.items.firstOrNull { it.running && it.title.isNotBlank() }
    val description = listOfNotNull(title, status, job?.title).joinToString(", ")
    val modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp).fillMaxWidth().widthIn(max = 840.dp).heightIn(min = 48.dp)
        .alpha(activity.displayAlpha)
        .testTag("chat-activity-strip").semantics { contentDescription = description; stateDescription = status }
        .clickable(onClickLabel = openLabel, onClick = onClick)
    val content: @Composable () -> Unit = {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            StatusDot(if (notice?.status == "Failed") BeaconState.Error else if (notice != null) BeaconState.Ok else if (activity.working) BeaconState.Working else BeaconState.Off)
            Spacer(Modifier.width(8.dp))
            Text(status, style = MaterialTheme.typography.labelSmall, maxLines = 1)
            job?.takeIf { notice == null }?.let { item ->
                Text(" · ${item.title}", Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (activity.working) BackgroundElapsedClock(item)
            }
        }
    }
    if (LocalGlassEnabled.current) GlassPanel(modifier, GlassMaterial.Regular, RoundedCornerShape(BeaconCorners.Card)) { content() }
    else Surface(modifier, shape = RoundedCornerShape(BeaconCorners.Card), color = MaterialTheme.colorScheme.surfaceContainerHigh) { content() }
}

internal class BackgroundStopQueue(private val scope: kotlinx.coroutines.CoroutineScope) {
    var pending by mutableStateOf<BackgroundActivityItem?>(null); private set
    var dueAt by mutableLongStateOf(0L); private set
    var stopping by mutableStateOf(emptySet<String>()); private set
    var failure by mutableStateOf(""); private set
    private var job: kotlinx.coroutines.Job? = null

    fun schedule(item: BackgroundActivityItem, stop: suspend (BackgroundActivityItem) -> String?) {
        if (pending != null) return
        failure = ""
        dueAt = android.os.SystemClock.uptimeMillis() + 3_000
        pending = item
        job = scope.launch {
            delay(3_000)
            pending = null
            stopping = stopping + item.id
            val error = try { stop(item) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { backgroundStopFailureMessage(item) }
            stopping = stopping - item.id
            if (!error.isNullOrBlank()) failure = error
        }
    }

    fun undo() { job?.cancel(); job = null; pending = null }
    fun clearFailure() { failure = "" }
}

/** Helper controls use the same resident parent runtime as the roster; never discover another session here. */
private fun helperRequestParams(source: BeaconClient, profile: String, activity: BackgroundActivitySummary, item: BackgroundActivityItem): JSONObject? {
    val id = item.id.removePrefix("agent:").takeIf { item.id.startsWith("agent:") && it.isNotBlank() } ?: return null
    val runtime = activity.runtimeSessionId.takeIf { it.isNotBlank() && activity.available && source.scope.profile == profile } ?: return null
    return json("session_id" to runtime, "profile" to profile, "subagent_id" to id)
}

internal suspend fun helperActivityRequest(source: BeaconClient, profile: String, activity: BackgroundActivitySummary,
    item: BackgroundActivityItem, text: String? = null): JSONObject? {
    val params = helperRequestParams(source, profile, activity, item) ?: return null
    if (text != null && (!item.running || !item.acceptingSteer || text.isBlank())) return null
    if (text != null) params.put("text", text)
    return try { withTimeoutOrNull(30_000) {
            source.nativeRpc(if (text == null) "subagent.tail" else "subagent.steer", params)
        } }
    catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
}

internal suspend fun helperTranscriptRequest(source: BeaconClient, profile: String, activity: BackgroundActivitySummary,
    item: BackgroundActivityItem, cursor: String? = null): JSONObject? {
    val params = helperRequestParams(source, profile, activity, item) ?: return null
    params.put("limit", 100).put("order", "latest")
    if (!cursor.isNullOrBlank()) params.put("cursor", cursor)
    return try { withTimeoutOrNull(30_000) { source.nativeRpc("session.transcript", params) } }
    catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { null }
}

@Composable private fun BackgroundStopUndo(queue: BackgroundStopQueue) {
    queue.pending?.let { item ->
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        var now by remember(item.id, queue.dueAt) { mutableLongStateOf(android.os.SystemClock.uptimeMillis()) }
        LaunchedEffect(item.id, queue.dueAt, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    now = android.os.SystemClock.uptimeMillis()
                    val remaining = queue.dueAt - now
                    if (remaining <= 0) break
                    delay(minOf(1_000L, remaining))
                }
            }
        }
        val seconds = ((queue.dueAt - now + 999) / 1_000).coerceIn(1, 3)
        Box(Modifier.fillMaxWidth().testTag("chat-activity-stop-undo")) {
            QueueUndo(queue::undo, message = uiText("Stopping in {0}").replace("{0}", "$seconds"), icon = Icons.Rounded.Stop)
        }
    }
}

@Composable private fun BackgroundStopError(queue: BackgroundStopQueue) {
    Surface(shape = RoundedCornerShape(BeaconCorners.Field), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(uiText(queue.failure), Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
            TextButton(onClick = queue::clearFailure) { Text(uiText("Close")) }
        }
    }
}

@Composable internal fun ChatActivitySheet(
    activity: BackgroundActivitySummary?,
    stopBackground: (suspend (BackgroundActivityItem) -> String?)? = null,
    stopQueue: BackgroundStopQueue? = null,
    helperTail: (suspend (BackgroundActivityItem) -> JSONObject?)? = null,
    helperSteer: (suspend (BackgroundActivityItem, String) -> Boolean)? = null,
    openHelper: (suspend (BackgroundActivityItem, String?) -> JSONObject?)? = null,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val localQueue = remember(scope) { BackgroundStopQueue(scope) }
    val queue = stopQueue ?: localQueue
    val density = LocalDensity.current
    val page = LocalSaveableStateRegistry.current // The sheet's own window would hand half-typed words to Android: see PrivatePageInMemory.
    ModalBottomSheet(onDismissRequest = onDismiss, dragHandle = null, containerColor = if (LocalGlassEnabled.current) Color.Transparent else MaterialTheme.colorScheme.surfaceContainerLow) {
        DialogEscapeHandler(onDismiss = onDismiss)
        CompositionLocalProvider(LocalDensity provides density, LocalSaveableStateRegistry provides page) {
        val sheet: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth().testTag("chat-activity-sheet").heightIn(max = 560.dp).imePadding().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { BottomSheetDefaults.DragHandle() }
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    TextReveal(uiText("Running now"), textKey = "chat-activity-title", modifier = Modifier.testTag("chat-activity-title"), style = MaterialTheme.typography.titleLarge)
                }
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp).testTag("chat-activity-close")) { Icon(Icons.Rounded.Close, uiText("Close background activity")) }
            }
            ChatActivityBody(activity, queue, stopBackground, helperTail, helperSteer, openHelper)
        }
        }
        if (LocalGlassEnabled.current) CompositionLocalProvider(LocalGlassHaze provides null) {
            GlassPanel(Modifier.fillMaxWidth(), GlassMaterial.Thick, RoundedCornerShape(topStart = BeaconCorners.Sheet, topEnd = BeaconCorners.Sheet)) { sheet() }
        } else sheet()
        }
    }
}

/** A chat's running and finished work with its buttons, and their dialogs. */
@Composable internal fun ChatActivityBody(
    activity: BackgroundActivitySummary?, queue: BackgroundStopQueue, stopBackground: (suspend (BackgroundActivityItem) -> String?)?,
    helperTail: (suspend (BackgroundActivityItem) -> JSONObject?)?, helperSteer: (suspend (BackgroundActivityItem, String) -> Boolean)?,
    openHelper: (suspend (BackgroundActivityItem, String?) -> JSONObject?)?, sayNothing: Boolean = true,
) {
    val context = LocalContext.current
    var watching by remember { mutableStateOf<String?>(null) }
    // Row 270 ruling 4: the steer dialog survives a lock and finds its row again by id, so its half-typed words stay with it.
    var steeringId by rememberSaveable { mutableStateOf<String?>(null) }
    val steering = activity?.items.orEmpty().firstOrNull { it.id == steeringId }
    var opening by remember { mutableStateOf<BackgroundActivityItem?>(null) }
    // First entry only: freeze the row order when the sheet first has rows, so a refresh never replays the stagger.
    val entryItems = activity?.items.orEmpty()
    val entryOrder = remember(entryItems.isEmpty()) { entryItems.mapIndexed { index, item -> item.id to index }.toMap() }
    Column(Modifier.fillMaxWidth()) {
        if (queue.pending != null && activity?.items?.none { it.id == queue.pending?.id } != false) BackgroundStopUndo(queue)
        if (queue.failure.isNotBlank()) Text(
            uiText(queue.failure),
            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 4.dp).testTag("chat-activity-stop-error").semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error,
        )
        if (activity == null) { if (sayNothing)
            // Nothing has settled for this chat yet: the skeleton keeps "nothing running" for a real empty answer.
            Box(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp).testTag("chat-activity-loading")) { SettingsSkeletonRows(3) }
        } else if (activity.items.isNotEmpty()) {
            val (running, done) = activity.items.partition { it.running || it.status == "Status unknown" }
            listOf(uiText("Running") to running, uiText("Done") to done).forEach { (label, items) ->
                if (items.isNotEmpty()) ActivitySection(label, items.size)
                items.forEach { item ->
                    key(item.id) { Box(Modifier.fillMaxWidth().then(entryOrder[item.id]?.let { Modifier.beaconStagger(it) } ?: Modifier)) {
                        if (queue.pending?.id == item.id) {
                            BackgroundStopUndo(queue)
                        } else {
                        var expanded by remember { mutableStateOf(false) }
                        val stoppingNow = item.id in queue.stopping
                        val isProcess = item.id.startsWith("process:")
                        val lastOutput = if (isProcess) item.outputTail.lineSequence().lastOrNull { it.isNotBlank() }.orEmpty() else ""
                        val unavailable = activity.unavailableStatus().forUnconfirmed(item)
                        val detail = when {
                            stoppingNow -> uiText("Stopping…")
                            unavailable != null -> uiText(unavailable)
                            !isProcess && item.status == "Running" -> listOfNotNull(
                                uiText(backgroundHelperAction(item.lastTool)),
                                item.steps.takeIf { it > 0 }?.let { uiText(if (it == 1) "1 step" else "{0} steps").replace("{0}", "$it") },
                            ).joinDots()
                            else -> uiText(item.status)
                        }
                        ActivityRow(
                            item.title.ifBlank { uiText(item.kind) }, detail, activity.available && item.running && !stoppingNow, icon = backgroundItemIcon(item),
                            onStop = stopBackground?.takeIf { activity.available && item.status == "Running" && queue.pending == null }?.let { action -> { queue.schedule(item, action) } },
                            stopTag = "chat-activity-stop-${item.id}",
                            stopLabel = uiText("Stop {0}").replace("{0}", item.title.ifBlank { uiText(item.kind) }),
                            stopping = stoppingNow, alpha = activity.displayAlpha,
                            clock = item.takeIf { it.running && !stoppingNow }, clockLive = activity.available,
                            singleLine = isProcess, lastOutput = lastOutput, expanded = expanded,
                            onExpand = if (isProcess && item.outputTail.isNotBlank()) ({ expanded = !expanded }) else null,
                        )
                        if (item.id.startsWith("agent:") && (helperTail != null || helperSteer != null || openHelper != null)) {
                            FlowRow(Modifier.fillMaxWidth().padding(start = 62.dp, end = 20.dp)) {
                                if (helperTail != null && activity.available) TextButton(onClick = { watching = item.id }) { Text(uiText("Watch")) }
                                if (helperSteer != null && activity.available && item.running && item.acceptingSteer) TextButton(onClick = { steeringId = item.id }) { Text(uiText("Steer")) }
                                if (openHelper != null && activity.available) TextButton(onClick = { opening = item }) { Text(uiText("Open chat")) }
                            }
                        }
                        if (expanded && item.outputTail.isNotBlank()) {
                            Column(Modifier.fillMaxWidth().padding(start = 62.dp, end = 20.dp, bottom = 8.dp)) {
                                SelectionContainer {
                                    Text(item.outputTail, Modifier.fillMaxWidth().heightIn(max = 180.dp).verticalScroll(rememberScrollState())
                                        .testTag("process-output-${item.id}"), style = nativeMetadataStyle())
                                }
                                TextButton(onClick = { runCatching { writeClipboardText(context, "Process output", item.outputTail) } }, modifier = Modifier.testTag("process-copy-${item.id}")) { Text(uiText("Copy")) }
                            }
                        }
                        }
                        }
                    }
                }
            }
        } else if (!activity.active) { if (sayNothing) Text(
            uiText(if (activity.available) "Nothing running in the background." else if (activity.checking) "Checking" else "Can't check now"),
            Modifier.padding(horizontal = 20.dp, vertical = 16.dp).testTag("chat-activity-empty"),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        ) } else {
            val total = activity.agents + activity.processes
            ActivitySection(uiText("Running"), total)
            if (activity.agents > 0) ActivityRow(uiText("Helper task"), uiText("{0} running").replace("{0}", "${activity.agents}"), activity.available, icon = HermesGlyphs.noun(HermesGlyphs.Noun.Helper), alpha = activity.displayAlpha)
            if (activity.processes > 0) ActivityRow(uiText("Background process"), uiText("{0} running").replace("{0}", "${activity.processes}"), activity.available, icon = HermesGlyphs.tool(HermesGlyphs.ToolFamily.Terminal), alpha = activity.displayAlpha)
        }
    }
    watching?.let { id ->
        val item = activity?.items?.firstOrNull { it.id == id }
        if (item != null && helperTail != null) HelperWatchDialog(item, activity?.available == true, activity?.runtimeSessionId.orEmpty(), helperTail) { watching = null }
    }
    steering?.let { item -> if (helperSteer != null) HelperSteerDialog(item, helperSteer) { steeringId = null } }
    opening?.let { item -> if (openHelper != null) HelperTranscriptDialog(item, openHelper) { opening = null } }
}

@Composable private fun HelperWatchDialog(item: BackgroundActivityItem, available: Boolean, runtime: String, load: suspend (BackgroundActivityItem) -> JSONObject?, onDismiss: () -> Unit) {
    var refresh by remember(item.id) { mutableIntStateOf(0) }
    var result by remember(item.id) { mutableStateOf<JSONObject?>(null) }
    var loading by remember(item.id) { mutableStateOf(true) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(item.id, item.steps, item.lastTool, item.status, item.eventRevision, refresh, available, runtime, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            loading = true
            result = if (available) load(item) else null
            loading = false
        }
    }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(item.title.ifBlank { uiText("Helper task") }) }, text = {
        val text = when {
            loading -> uiText("Loading...")
            result?.optBoolean("available") != true -> uiText("Can't check now")
            else -> result?.string("text")?.takeLast(32_768)?.ifBlank { uiText("Nothing yet") } ?: uiText("Nothing yet")
        }
        SelectionContainer { Text(text, Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()).testTag("helper-watch-text")) }
    }, confirmButton = { TextButton(onClick = { refresh++ }, enabled = !loading) { Text(uiText("Refresh")) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(uiText("Close")) } })
}

@Composable private fun HelperSteerDialog(item: BackgroundActivityItem, send: suspend (BackgroundActivityItem, String) -> Boolean, onDismiss: () -> Unit) {
    var draft by rememberSaveable(item.id) { mutableStateOf("") }
    var sending by remember(item.id) { mutableStateOf(false) }
    var failed by remember(item.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    AlertDialog(onDismissRequest = { if (!sending) onDismiss() }, title = { Text(uiText("Steer")) }, text = {
        Column {
            OutlinedTextField(draft, { draft = it }, label = { Text(uiText("Message")) }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("helper-steer-message"))
            if (failed) Text(uiText("Couldn't send. Try again."), color = MaterialTheme.colorScheme.error)
        }
    }, confirmButton = { TextButton(enabled = !sending && draft.isNotBlank(), onClick = {
        sending = true; failed = false
        scope.launch { if (send(item, draft)) onDismiss() else { sending = false; failed = true } }
    }) { Text(uiText("Send")) } }, dismissButton = { TextButton(onClick = onDismiss, enabled = !sending) { Text(uiText("Cancel")) } })
}

@Composable private fun HelperTranscriptDialog(item: BackgroundActivityItem, load: suspend (BackgroundActivityItem, String?) -> JSONObject?, onDismiss: () -> Unit) {
    var rows by remember(item.id) { mutableStateOf(emptyList<JSONObject>()) }
    var cursor by remember(item.id) { mutableStateOf<String?>(null) }
    var loading by remember(item.id) { mutableStateOf(true) }
    var unavailable by remember(item.id) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    suspend fun read(next: String?) {
        loading = true
        val page = load(item, next)
        unavailable = page?.optBoolean("available") != true
        if (!unavailable && page != null) {
            val received = page.rows("rows")
            rows = if (next == null || page.optBoolean("reset")) received else received + rows
            cursor = page.string("next_cursor").takeIf(String::isNotBlank)
        }
        loading = false
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(item.id, lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { read(null) } }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(item.title.ifBlank { uiText("Helper task") }) }, text = {
        if (unavailable) Text(uiText("Can't check now"))
        else if (rows.isEmpty()) Text(uiText(if (loading) "Loading..." else "Nothing yet"))
        else SelectionContainer {
            Column(Modifier.fillMaxWidth().heightIn(max = 360.dp).verticalScroll(rememberScrollState()).testTag("helper-transcript")) {
                if (cursor != null) TextButton(enabled = !loading, onClick = { scope.launch { read(cursor) } }) { Text(uiText("Load more")) }
                rows.forEach { row ->
                    val body = if (row.string("role") == "user") steerRowText(row) else (row.opt("text") as? String ?: row.opt("content") as? String).orEmpty()
                    if (body.isNotBlank()) {
                        Text(uiText(when (row.string("role")) { "user" -> "You"; "assistant" -> "Assistant"; "tool" -> "Tool"; else -> "Message" }), style = MaterialTheme.typography.labelMedium)
                        Text(body, Modifier.padding(bottom = 12.dp), style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }, confirmButton = {
        if (unavailable) TextButton(enabled = !loading, onClick = { scope.launch { read(null) } }) { Text(uiText("Refresh")) }
        TextButton(onClick = onDismiss) { Text(uiText("Close")) }
    })
}

/** A process and a helper keep the kit's glyphs after they stop. */
internal fun backgroundItemIcon(item: BackgroundActivityItem): androidx.compose.ui.graphics.vector.ImageVector =
    if (item.id.startsWith("process:")) HermesGlyphs.tool(HermesGlyphs.ToolFamily.Terminal) else HermesGlyphs.noun(HermesGlyphs.Noun.Helper)

@Composable private fun ActivitySection(label: String, count: Int) {
    Text(joinDots(label, "$count"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable private fun ActivityRow(
    title: String,
    detail: String,
    spinning: Boolean,
    icon: androidx.compose.ui.graphics.vector.ImageVector = Icons.Rounded.Build,
    onStop: (() -> Unit)? = null,
    stopTag: String = "",
    stopLabel: String = "",
    stopping: Boolean = false,
    alpha: Float = 1f,
    clock: BackgroundActivityItem? = null,
    clockLive: Boolean = true,
    singleLine: Boolean = false,
    lastOutput: String = "",
    expanded: Boolean = false,
    onExpand: (() -> Unit)? = null,
) {
    val expandLabel = uiText("Output")
    val expandState = uiText(if (expanded) "Expanded" else "Collapsed")
    val rowAction = if (onExpand == null) Modifier else Modifier.semantics { stateDescription = expandState }
        .clickable(onClickLabel = expandLabel, role = Role.Button, onClick = onExpand)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).alpha(alpha).then(rowAction).padding(horizontal = 20.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
            BeaconEventTile(icon, BeaconEventState.None)
            if (spinning) StatusDot(BeaconState.Working, Modifier.align(Alignment.BottomEnd), dotSize = 4.dp)
        }
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = if (singleLine) 1 else 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            if (lastOutput.isNotBlank()) Text(lastOutput, Modifier.testTag("process-last-output"), style = nativeMetadataStyle(),
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(detail, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                if (clock != null) BackgroundElapsedClock(clock, clockLive)
            }
        }
        if (onStop != null) IconButton(onClick = onStop, enabled = !stopping, modifier = Modifier.size(48.dp).testTag(stopTag)) {
            if (stopping) BeaconWorkingCore(size = 18.dp) else Icon(Icons.Rounded.Stop, stopLabel, Modifier.size(20.dp))
        }
    }
}

@Composable private fun BackgroundElapsedClock(item: BackgroundActivityItem, live: Boolean = true) {
    if (item.startedAtSeconds == null && item.elapsedSeconds == null) return
    var visible by remember(item.id) { mutableStateOf(false) }
    var now by remember(item.id) { mutableLongStateOf(if (!live && item.startedAtSeconds != null && item.elapsedSeconds != null)
        item.startedAtSeconds + item.elapsedSeconds else System.currentTimeMillis() / 1000) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(item.id, item.startedAtSeconds, live, visible, lifecycle) {
        if (live && visible && item.startedAtSeconds != null) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                withFrameNanos { now = System.currentTimeMillis() / 1000 }
                delay(1_000L)
            }
        }
    }
    val elapsed = backgroundElapsedLabel(item, now) ?: return
    Text(" · $elapsed", Modifier.onGloballyPositioned { coordinates ->
        val bounds = coordinates.boundsInWindow()
        visible = bounds.width > 0f && bounds.height > 0f
    }.testTag("background-elapsed-${item.id}"), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
}

internal data class ConnectionInstallInfo(val launchTarget: String, val repo: String)

/** 164 review: what an install row will run or fetch, so the owner sees it before approving that row. */
internal fun connectionInstallInfo(target: JSONObject): ConnectionInstallInfo {
    val launch = target.optJSONObject("launch")?.optString("target").orEmpty().trim()
    val repo = target.optString("repo").trim()
    return ConnectionInstallInfo(launch, repo)
}

/** 164 review: only an https sign-in link may leave the card; another scheme or a hostless URL is not opened. */
internal fun connectionSignInUrl(raw: String): String? {
    val url = raw.trim()
    if (url.isEmpty()) return null
    val parsed = runCatching { java.net.URI(url) }.getOrNull() ?: return null
    return url.takeIf { parsed.scheme.equals("https", ignoreCase = true) && !parsed.host.isNullOrBlank() }
}

/** Hermes 1.1.0: the card's words follow the operation's action; anything else stays the old Connect card. */
internal fun connectionActionTitle(action: String): String = when (action.trim().lowercase()) {
    "remove" -> "Remove a tool"
    "disable" -> "Turn off a tool"
    "install" -> "Install a tool"
    else -> "Connect a tool"
}

internal fun connectionActionLabel(action: String): String = when (action.trim().lowercase()) {
    "remove" -> "Remove"
    "disable" -> "Turn off"
    "install" -> "Install"
    else -> "Connect"
}

/** Hermes asks for required_env on an MCP install; the phone draws no field, so say where the key goes. */
internal fun connectionNeedsKey(target: JSONObject): Boolean =
    target.string("action").trim().lowercase() == "install" && target.rows("required_env").any { it.optBoolean("required") }

/** What every row asks for, blank when they differ. */
private fun connectionAction(targets: List<JSONObject>): String = targets.map { it.string("action") }.distinct().singleOrNull().orEmpty()

/** 164: Hermes' connect card, so the turn waiting on its tool has something to tap. */
@Composable internal fun ConnectionRequestCard(vm: BeaconViewModel, prompt: JSONObject, promptScope: Scope?) {
    val context = LocalContext.current
    val links = androidx.compose.ui.platform.LocalUriHandler.current
    val targets = prompt.rows("targets")
    val action = connectionAction(targets)
    val hasSignIn = targets.any { connectionSignInUrl(it.string("connect_url")) != null }
    val canAnswer = promptScope != null && targets.any { it.string("state") !in setOf("connected", "skipped") }
    // 269: another app's overlay stays off the screen while at least one row can still be answered.
    if (canAnswer) WindowOverlayGuard()
    var covered by remember(prompt) { mutableStateOf(false) }
    val settle = rememberPromptSettle(prompt)
    val settled = settle.settled()
    Surface(Modifier.fillMaxWidth().promptSettle(settle).testTag("connection-card"), shape = RoundedCornerShape(BeaconCorners.Card), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(uiText(connectionActionTitle(action)), style = MaterialTheme.typography.titleMedium)
            if (hasSignIn) Text(uiText("Open its sign-in, then tap Done."), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            targets.forEachIndexed { index, target ->
                val install = remember(target.toString()) { connectionInstallInfo(target) }
                val answerable = target.string("state") !in setOf("connected", "skipped")
                Column(Modifier.fillMaxWidth().testTag("connection-target:" + index)) {
                    Text(target.string("name").ifBlank { uiText("Tool") }, style = MaterialTheme.typography.titleSmall)
                    target.string("detail").takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    if (install.launchTarget.isNotBlank()) Text(install.launchTarget, Modifier.testTag("connection-launch:" + index), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (install.repo.isNotBlank()) Text(uiText("Repo") + " " + install.repo, Modifier.testTag("connection-repo:" + index), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    val url = target.string("connect_url")
                    if (connectionSignInUrl(url) != null) {
                        TextButton(onClick = { links.openUri(url) }, modifier = Modifier.testTag("connection-open:" + index)) {
                            Text(uiText("Open sign-in"))
                        }
                    }
                    if (connectionNeedsKey(target)) Text(uiText("Enter the key on the computer."), Modifier.testTag("connection-key:" + index), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (answerable) Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        // 269: the one answer that gives a tool reach refuses a tap another app's overlay carried; Skip stays open.
                        Button(onClick = ObscuredTouch.answer(settled {
                            covered = false
                            vm.connectionRespond(prompt, approve = true, target = target)
                        }) { covered = true },
                            enabled = promptScope != null, modifier = Modifier.testTag("connection-approve:" + index)) { Text(uiText(connectionActionLabel(target.string("action")))) }
                        TextButton(onClick = settled {
                            covered = false
                            vm.connectionRespond(prompt, approve = false, target = target)
                        }, enabled = promptScope != null, modifier = Modifier.testTag("connection-skip:" + index)) { Text(uiText("Skip")) }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = settled {
                    covered = false
                    vm.connectionRespond(prompt, approve = false, done = true)
                }, enabled = promptScope != null, modifier = Modifier.testTag("connection-done")) { Text(uiText("Done")) }
            }
            if (covered) Text(uiText("Another app covers this screen."), Modifier.testTag("connection-covered").semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** One approval card: while it waits for an answer its amber outline breathes twice, then holds; the outline leaves once an answer is in flight. */
@Composable
internal fun ApprovalPromptCard(vm: BeaconViewModel, p: JSONObject, promptScope: Scope?, motionEnabled: Boolean) {
    val exactBeaconAction = p.string("approval_id").startsWith("beacon-cf:")
    val face = approvalFace(p)
    // A card that comes up after another one was answered or ended is shown as a new request, and its buttons stay off for a moment.
    val promoted = p.has(PROMPT_PROMOTED_AT)
    val guarded = rememberPromptGuard(p)
    val settle = rememberPromptSettle(p)
    val settled = settle.settled()
    val haptics = rememberBeaconHaptics()
    val answer = promptAnswerInFlight(vm, promptScope, "approval", p)
    // 269: the window hides another app's overlay only while this card still waits; an answered card keeps nothing hidden.
    if (answer == null) WindowOverlayGuard()
    var covered by remember(p) { mutableStateOf(false) }
    // 272: a yes to a card fill or payment passes this phone's own unlock first, the same rule the agent-phone card follows; deny
    // never asks, and a phone with no secure lock says so here instead of sending the yes.
    val context = LocalContext.current
    // Read here: a card button's handler is not a composable, so the words and the host it asks are settled at composition.
    val unlockTitle = uiText("Confirm payments with fingerprint")
    val activity = androidx.activity.compose.LocalActivity.current
    var lockLine by remember(p) { mutableStateOf("") }
    fun answerWithUnlock(choice: String) {
        val scope = promptScope ?: return
        when (chatApprovalYesGate(face.payment, choice, PaymentConfirmStore.enabled(context), PaymentUnlock.hasSecureLock(context))) {
            PaymentYesGate.NotNeeded -> vm.approval(choice, p, scope)
            PaymentYesGate.NoSecureLock -> lockLine = PAYMENT_NO_SECURE_LOCK
            PaymentYesGate.AskUnlock -> (activity as? androidx.activity.ComponentActivity)?.let { host ->
                PaymentUnlock.prompt(host, unlockTitle) { unlocked ->
                    if (unlocked) vm.approval(choice, p, scope)
                }
            }
        }
    }
    // 269: a tap another app's overlay carried answers nothing, and says so (Android 10 and 11, where overlays cannot be hidden).
    fun yes(choice: String): () -> Unit = ObscuredTouch.answer(settled { covered = false; haptics.allow(); answerWithUnlock(choice) }) { covered = true }
    PromptEntrance(promoted, motionEnabled) { Glass(Modifier.padding(top = 10.dp).needsYouOutline(waiting = answer == null, corner = 24.dp)) { Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (promoted) Text(uiText("Next request"), Modifier.testTag("next-request"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        val kindTitle = approvalKindTitle(p)
        ApprovalHeading(p, kindTitle ?: uiText(face.title), face.payment)
        // A card fill asks one short question naming the card and the site; any other approval keeps the description over its command.
        if (face.payment) Text(cardQuestion(face), Modifier.testTag("approval-line"))
        else if (kindTitle == null || approvalKindKey(p) in setOf("Schedule this job?", "Change this job?")) Text(p.string("description", p.string("command", uiText("Hermes asks to continue."))))
        val jobs = p.rows("jobs")
        if (jobs.isNotEmpty()) Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            jobs.forEachIndexed { index, job ->
                val name = job.string("name")
                if (name.isNotBlank()) Text(name, Modifier.fillMaxWidth().testTag("approval-job:$index"), style = MaterialTheme.typography.bodyMedium)
            }
        }
        if (face.detail.isNotBlank()) Text(face.detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("approval-detail"))
        ApprovalKindDetails(p)
        if (face.amount.isNotBlank()) Text(uiText("Amount") + ": " + face.amount, modifier = Modifier.testTag("approval-amount"))
        if (face.code && approvalKindKey(p) !in setOf("Open a folder", "Visit a site", "Schedule this job?", "Change this job?")) CodeBlock(if (exactBeaconAction) "json" else if (isCommandApproval(p)) "shell" else "", p.string("command"), vm, labelled = exactBeaconAction || isCommandApproval(p))
        if (answer != null) Text(uiText(when (answer) {
            "once" -> "Allow once"
            "session" -> "Allow for this chat"
            "always" -> approvalAlwaysLabel(p)
            else -> "Deny"
        }), Modifier.testTag("prompt-answer"))
        else FlowRow(Modifier.promptSettle(settle), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // UX-121 P3-13: one pair for every Hermes request card (filled yes, outlined Deny); the other choices are text buttons.
            Button(onClick = yes("once"), enabled = !guarded && promptScope != null && "once" in p.optJSONArray("choices")?.strings().orEmpty()) { Text(uiText("Allow once")) }
            OutlinedButton(onClick = settled { haptics.deny(); promptScope?.let { vm.approval("deny", p, it) } }, enabled = !guarded && promptScope != null && "deny" in p.optJSONArray("choices")?.strings().orEmpty()) { Text(uiText("Deny")) }
            if (!exactBeaconAction && "session" in p.optJSONArray("choices")?.strings().orEmpty()) TextButton(onClick = yes("session"), enabled = !guarded && promptScope != null) { Text(uiText("For this chat")) }
            if (!exactBeaconAction && "always" in p.optJSONArray("choices")?.strings().orEmpty()) TextButton(onClick = yes("always"), enabled = !guarded && promptScope != null) { Text(uiText(approvalAlwaysLabel(p))) }
        }
        if (covered && answer == null) Text(uiText("Another app covers this screen."), Modifier.testTag("prompt-covered").semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        if (lockLine.isNotBlank()) Text(uiText(lockLine), Modifier.testTag("approval-lock").semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
    } } }
}

@Composable private fun Clarification(vm: BeaconViewModel, prompt: JSONObject, promptScope: Scope?, answers: Map<String, String>, onAnswer: (String, String) -> Unit) {
    val answer = answers[""].orEmpty()
    val questions = prompt.rows("questions")
    // A question that comes up after another one was answered or ended is shown as a new request, and its buttons stay off for a moment.
    val promoted = prompt.has(PROMPT_PROMOTED_AT)
    val guarded = rememberPromptGuard(prompt)
    val settle = rememberPromptSettle(prompt)
    val settled = settle.settled()
    val sent = promptAnswerInFlight(vm, promptScope, "clarify", prompt)
    val offered = prompt.optJSONArray("choices")?.strings().orEmpty()
    // Words already typed under Other keep their field when the card is built again (a fold, the same question sent once more).
    var other by remember(prompt) { mutableStateOf(answer.isNotBlank()) }
    PromptEntrance(promoted, rememberNativeMotionEnabled()) { Glass(Modifier.needsYouOutline(waiting = sent == null, corner = 24.dp)) { Column(Modifier.promptSettle(settle).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (promoted) Text(uiText("Next request"), Modifier.testTag("next-request"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
        Text(prompt.string("question", uiText("Question for you")), style = MaterialTheme.typography.titleMedium)
        // #345: a tapped choice stays in its place and turns gold; anything else that was sent is shown as its words.
        if (sent != null && (questions.isNotEmpty() || sent !in offered)) Text(sent, Modifier.testTag("prompt-answer"), style = MaterialTheme.typography.bodyLarge.contentDirection())
        else if (questions.any { it.string("qid").isBlank() || it.string("question").isBlank() }) {
            Text(uiText("Couldn't read the question. Refresh it."), color = MaterialTheme.colorScheme.error)
            // Re-selecting the open chat keeps what it shows until the new snapshot replaces it; the question that could not be read is asked for again, not kept.
            TextButton(onClick = { vm.selectSession(vm.chat.value.sessionId, dropQuestion = true) }) { Text(uiText("Refresh question")) }
        } else if (questions.isNotEmpty()) {
            // A choice is a gold pill, Other sits last and reveals the field; Continue sends every question at once.
            var others by remember(prompt) { mutableStateOf(questions.filter { q -> answers[q.string("qid")].orEmpty().let { it.isNotBlank() && it !in q.optJSONArray("choices")?.strings().orEmpty() } }.map { it.string("qid") }.toSet()) }
            questions.forEach { q ->
                val id = q.getString("qid")
                val choices = q.optJSONArray("choices")?.strings().orEmpty()
                Text(q.getString("question"))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    choices.forEach { choice -> ClarifyChoice(choice, selected = answers[id] == choice, enabled = !guarded) { onAnswer(id, choice) } }
                    ClarifyChoice(uiText("Other…"), selected = id in others, enabled = !guarded) { others = others + id }
                }
                if (id in others || choices.isEmpty()) OutlinedTextField(answers[id].orEmpty(), { onAnswer(id, it) }, label = { Text(uiText("Your answer")) }, modifier = Modifier.fillMaxWidth())
            }
            Button(onClick = settled { promptScope?.let { vm.clarifyBatch(JSONObject(questions.associate { question -> question.getString("qid") to answers[question.getString("qid")] }), prompt, it) } }, enabled = !guarded && promptScope != null && questions.all { answers[it.string("qid")].orEmpty().isNotBlank() }) { Text(uiText("Continue")) }
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                offered.forEach { choice -> ClarifyChoice(choice, selected = choice == sent, enabled = sent == null && !guarded && promptScope != null,
                    tag = if (choice == sent) "prompt-answer" else "clarify-choice", onClick = settled { promptScope?.let { vm.clarify(choice, prompt, it) } }) }
                ClarifyChoice(uiText("Other…"), selected = other && sent == null, enabled = sent == null && !guarded) { other = true }
            }
            if (sent == null && (other || offered.isEmpty())) {
                val tooLong = answer.length > CLARIFICATION_ANSWER_LIMIT
                OutlinedTextField(answer, { onAnswer("", it) }, label = { Text(uiText("Your answer")) }, modifier = Modifier.fillMaxWidth(),
                    isError = tooLong, supportingText = if (tooLong) ({ Text(uiText("This message is too long. Shorten it.")) }) else null)
                Button(onClick = settled { promptScope?.let { vm.clarify(answer, prompt, it) } }, enabled = !guarded && promptScope != null && !tooLong && answer.isNotBlank()) { Text(uiText("Continue")) }
            }
        }
    } } }
}

/**
 * True while a card that took the front from another card is still unanswerable ([PromptGuard]): the tap that answered the last card, repeated, must not answer this one unseen.
 * The wait is on the phone's real clock, whatever animation clock the screen runs on.
 */
@Composable internal fun rememberPromptGuard(prompt: JSONObject): Boolean {
    val until = promptGuardedUntil(prompt)
    var guarded by remember(until) { mutableStateOf(until > android.os.SystemClock.elapsedRealtime()) }
    if (guarded) LaunchedEffect(until) {
        withContext(Dispatchers.Default) { while (android.os.SystemClock.elapsedRealtime() < until) delay(40) }
        guarded = false
    }
    return guarded
}

@Composable private fun promptAnswerInFlight(vm: BeaconViewModel, scope: Scope?, kind: String, prompt: JSONObject): String? {
    val answers by vm.answering.collectAsStateWithLifecycle()
    return scope?.let { owner -> listOf("${kind}_id", "prompt_id", "request_id", "id").firstNotNullOfOrNull {
        answers[Triple(owner, kind, prompt.string(it))]
    } }
}

/**
 * The card's own guard against moving under a finger ([PromptSettle]): its buttons' place is watched, and a tap is taken only once they have stood still and the finger went down after.
 * One per request, so a card that has only just come up is where it is, not a card that moved; one that came with another chat waits until that chat's picture is gone.
 */
@Composable private fun rememberPromptSettle(prompt: JSONObject): PromptSettle {
    val turnedAt = LocalChatTurnedAt.current
    return remember(prompt.string("approval_id", prompt.string("clarify_id", prompt.string("op_id", prompt.string("id"))))) { PromptSettle(turnedIn = android.os.SystemClock.elapsedRealtime() - turnedAt < PromptSettleWindow.ms) }
}

/** Wraps a card button's click: it runs only when the card is still ([PromptSettle.admits]); the check is made when the click arrives, so a move in the last frame is counted. */
internal fun PromptSettle.settled(): (() -> Unit) -> (() -> Unit) = { action -> { if (admits(android.os.SystemClock.elapsedRealtime())) action() } }

/** Reports where the card's buttons are, and when a finger goes down on the card or comes up from it, without taking part in the touch. */
internal fun Modifier.promptSettle(settle: PromptSettle): Modifier = this
    .onGloballyPositioned { c -> val at = c.positionInWindow(); settle.placed(at.x, at.y, c.size.width, c.size.height, android.os.SystemClock.elapsedRealtime()) }
    .pointerInput(settle) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                val now = android.os.SystemClock.elapsedRealtime()
                if (event.changes.any { it.pressed && !it.previousPressed }) settle.pressed(now)
                if (event.changes.none { it.pressed }) settle.released(now)
            }
        }
    }

/** Reports a finger going down on a row, without taking part in the touch: the row's own click still lands. */
private fun Modifier.pressReport(onPress: () -> Unit): Modifier = this.pointerInput(onPress) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
            if (event.changes.any { it.pressed && !it.previousPressed }) { onPress(); return@awaitPointerEventScope }
        }
    }
}

/** A card that came up after another one fades in, so the owner sees a new request arrive; the first card of a chat appears as it always did. */
@Composable private fun PromptEntrance(promoted: Boolean, motionEnabled: Boolean, content: @Composable () -> Unit) {
    if (!promoted) { content(); return }
    val state = remember { MutableTransitionState(false).apply { targetState = true } }
    AnimatedVisibility(visibleState = state, enter = if (motionEnabled) fadeIn(tween(240)) + expandVertically() else EnterTransition.None, exit = ExitTransition.None) { content() }
}

internal fun CallState.acceptsSharingAnswer(expected: String) = active && expected.isNotBlank() && callId == expected

@Composable private fun BeaconCallStage(vm: BeaconViewModel, call: CallState, watchPhone: () -> Unit, motionEnabled: Boolean, showHistory: Boolean, shortWindow: Boolean, onHistory: (Boolean) -> Unit, modifier: Modifier, presenceMorph: PresenceMorphState, conversation: @Composable (Modifier, Boolean) -> Unit, onOpenResult: () -> Unit = {}) {
    val context = LocalContext.current
    val sharing = LocalCallSharing.current
    val cameraPermissionNotice = assistantText("Allow camera access to share your camera with Beacon.")
    val actions = CallUiActions(vm.app.calls::mute, { sharing?.camera?.invoke(call, cameraPermissionNotice) }, vm.app.calls::flipCamera, {
        (context as? BeaconActivity)?.allowFloatingCall(call.callId)
    }, vm.app.calls::hangup, vm.app.calls::route, { sharing?.screen?.invoke(call) })
    val pending by vm.voiceHandoff.collectAsStateWithLifecycle()
    LaunchedEffect(call.callId,pending?.targetCall,call.canStartSharing) {
        if(call.canStartSharing&&call.visionAvailable&&vm.app.calls.uiVisible) when(vm.consumeVisionHandoff(call.callId)) {
            "camera" -> actions.camera()
            "screen" -> actions.screen()
        }
    }
    val at = call.conversationScope
    val helpers = rememberHelpersAtWork(vm, at?.origin.orEmpty(), at?.owner.orEmpty(), at?.profile.orEmpty(), shown = at != null)
    val stage: @Composable (Modifier, (() -> Unit)?) -> Unit = { area, onConversation ->
        LiveCallSurface(call,actions,motionEnabled,area,onConversation=onConversation, presenceMorph = presenceMorph, onOpenResult = onOpenResult, helpers = helpers, watchPhone = watchPhone) { preview ->
            if (call.cameraSharing || call.cameraBusy) CameraPreview(vm.app.calls, call.callId, preview.testTag("beacon-camera-preview"))
        }
    }
    BoxWithConstraints(modifier.fillMaxSize().testTag("beacon-call-stage")) {
        if (maxWidth >= CALL_TWO_PANE_WIDTH_DP.dp) {
            // The conversation pane is the one transcript at this width and is shown at once; only the call pane rises into it.
            val pane = remember { Animatable(if (motionEnabled) 0f else 1f) }
            LaunchedEffect(Unit) { if (motionEnabled) pane.animateTo(1f, BeaconMotion.enter(BeaconMotion.Emphasis)) }
            Row(Modifier.fillMaxSize()) {
                stage(Modifier.weight(1f).graphicsLayer { alpha = pane.value }, null);VerticalDivider();conversation(Modifier.width(320.dp).fillMaxHeight(), false)
            }
        } else {
            // View chat is the outer scene state; each side keeps its own state and the dock holds the bottom.
            val conversationPanel: @Composable () -> Unit = {
                StatusBarGivesWay()
                Column(Modifier.fillMaxSize()) {
                    val typing = WindowInsets.isImeVisible
                    val focus = LocalFocusManager.current
                    val back = { focus.clearFocus(); onHistory(false) }
                    val toggle = Modifier.testTag("beacon-conversation-toggle")
                    if (!shortWindow && !typing) TextButton(back, toggle.heightIn(min = 48.dp)) { Text(uiText("Return to call")) }
                    conversation(Modifier.weight(1f), true)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (shortWindow) IconButton(back, toggle.size(48.dp)) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText("Return to call"))
                        }
                        val dock = when {
                            shortWindow -> Modifier.height(48.dp)
                            typing -> Modifier.heightIn(max = CallCompactHangupSize + 12.dp)
                            else -> Modifier
                        }
                        LiveCallDock(call, actions, motionEnabled, dock, compact = true)
                    }
                }
            }
            if (showHistory) conversationPanel() else stage(Modifier.fillMaxSize()) { onHistory(true) }
        }
    }
}

/** Whether the open chat is pinned, as History lists it; the chat's own snapshot never carries it, so only an action in this chat leaves a mark there. */
internal fun openChatPinned(rows: List<JSONObject>, chat: ChatState, profile: String): Boolean =
    nativeSessionFlagOrNull(rows.firstOrNull { sessionRowId(it) == chat.sessionId && it.string("profile", profile) == profile }, "pinned")
        ?: nativeSessionFlagOrNull(chat.raw, "pinned") ?: false

/** Chat actions that destroy something: shown last in the menu, apart and in the error colour. */
internal val destructiveConversationActions = setOf("Delete conversation")

/** The chat menu's rows: the daily groups (empty ones dropped) and, apart, the destructive actions, wherever a group lists them. */
internal data class ConversationMenuGroups(val daily: List<List<String>>, val destructive: List<String>)

internal fun conversationMenuGroups(groups: List<List<String>>, dropNewConversation: Boolean = false): ConversationMenuGroups {
    val shown = groups.map { titles -> titles.filterNot { dropNewConversation && it == "New conversation" } }
    return ConversationMenuGroups(
        daily = shown.map { titles -> titles.filterNot { it in destructiveConversationActions } }.filter { it.isNotEmpty() },
        destructive = shown.flatten().filter { it in destructiveConversationActions }.distinct(),
    )
}

private fun chatAction(vm: BeaconViewModel, title: String) {
    if (title == "New conversation") { vm.newChat(); return }
    if (title in setOf("Branch", "Compress context", "Shorten history", "Undo last turn")) {
        runPhoneConversationAction(vm, title)
        return
    }
    if (!nativeConversationAction(title)) return vm.notice("${chatActionFormTitle(title)} isn't available on this Hermes.")
    val chat = vm.chat.value
    val seed = json("session_id" to chat.sessionId)
    val result: suspend (JSONObject) -> Unit = { response -> vm.selectSession((response.optJSONObject("session") ?: response).string("session_id", chat.sessionId), titleHint = branchTitle(response)); vm.refreshSessions() }
    when (title) {
        "Rename" -> vm.openForm(ActionForm(chatActionFormTitle(title), "/api/session/rename", listOf(Field("title", "Chat name", required = true)), seed.put("title", chat.title), onResult = result))
        "Model & provider", "Reasoning", "Toolsets" -> vm.openCatalog(title)
        "Archive" -> vm.sessionAction("/api/session/archive", json("archived" to !chat.raw.optBoolean("archived")))
        "Pin" -> openChatPinned(vm.ui.value.sessions, chat, vm.ui.value.profile).let { pinned -> vm.conversationAction(chat.sessionId, "/api/session/pin", json("pinned" to !pinned)) }
        "Usage" -> { vm.more("Session usage") }
        "Delete conversation" -> vm.openForm(ActionForm(chatActionFormTitle(title), "/api/session/delete", emptyList(), seed, explanation = "This deletes it and its calls from Hermes on every device. It can’t be undone.", actionLabel = "Delete", onResult = { vm.newChat(); vm.refreshSessions() }, destructive = true))
    }
}

internal fun runPhoneConversationAction(vm: BeaconViewModel, title: String, argument: String = "", beforeNew: () -> Unit = {}, onRetryStarted: () -> Unit = {}): Boolean {
    val chat = vm.chat.value
    when (title) {
        "New conversation" -> {
            if (vm.signedOutNudge()) return false
            beforeNew()
            vm.openNewChat()
        }
        "History" -> vm.toggleSessions(true)
        "Stop reply" -> vm.cancel()
        "Undo last turn" -> return vm.openUndoForm()
        "Branch", "Compress context", "Shorten history", "Try again" -> {
            if (!chat.projectionReady || chat.streamId.isNotBlank() || chat.uncertain.isNotBlank() || chat.approval != null || chat.clarification != null)
                return false.also { vm.notice("Wait for the reply and attachments first.") }
            if (vm.app.calls.state.value.active) return false.also { vm.notice("End the call before changing this chat.") }
            if (title != "Branch" && (chat.raw.optBoolean("read_only") || chat.raw.optBoolean("is_read_only")))
                return false.also { vm.notice("This chat is read-only. Branch it to continue.") }
            when (title) {
                "Branch" -> {
                    val ids = branchRowIds(chat.raw.rows("messages").filter(::isLiveTurnHistoryRow))
                    if (ids.length() == 0) return false.also { vm.notice("Nothing to show here yet") }
                    val seed = json("session_id" to chat.sessionId, "title" to argument, "keep_count" to ids.length(), "branch_row_ids" to ids)
                    vm.openForm(ActionForm(chatActionFormTitle(title), "/api/session/branch", listOf(Field("title", "Branch title"), Field("keep_count", "Messages to keep", FieldType.INTEGER)), seed, onResult = { response ->
                        branchSessionId(response).takeIf(String::isNotBlank)?.let { vm.selectSession(it, titleHint = branchTitle(response)); vm.refreshSessions() }
                    }))
                }
                "Try again" -> {
                    val saved = savedTurnsForMessageMenu(chat).entries.lastOrNull { (id, turn) -> id != turn.userMessageId }?.value
                    val scope = vm.authenticatedScope()
                    if (scope == null || saved == null) return false.also { vm.notice("The chat changed. Try again.") }
                    vm.replaceSavedTurn(scope, saved.userRowId, saved.tailRowId, saved.text, editing = false, started = onRetryStarted)
                }
                else -> vm.sessionAction("/api/session/compress", json("focus_topic" to argument)) { response ->
                    vm.notice(when (response.string("status")) {
                        "compressed" -> "Earlier messages summarized"
                        "aborted" -> "Nothing to shorten."
                        "pending", "lock_held" -> vm.compressPendingNotice()
                        else -> "Couldn't confirm. Refresh the chat."
                    })
                }
            }
        }
        else -> return false
    }
    return true
}

/** Keyed by the label the menu row shows ([conversationActionLabel]); the action ids stay as aliases. */
internal fun chatActionIcon(title: String): androidx.compose.ui.graphics.vector.ImageVector = when (title) {
    "New conversation", "New chat" -> Icons.Rounded.Add
    "Rename" -> Icons.Rounded.Edit
    "Pin", "Unpin" -> Icons.Rounded.PushPin
    "Archive" -> Icons.Rounded.Archive
    "Unarchive" -> Icons.Rounded.Unarchive
    "Branch" -> Icons.AutoMirrored.Rounded.CallSplit
    "Model & provider", "Reasoning" -> Icons.Rounded.Tune
    "Toolsets", "Tools" -> Icons.Rounded.Build
    "Compress context", "Shorten history" -> Icons.Rounded.UnfoldLess
    "Undo last turn", "Undo last message" -> Icons.AutoMirrored.Rounded.Undo
    "Usage" -> Icons.Rounded.DataUsage
    "Delete conversation", "Delete chat" -> Icons.Rounded.DeleteOutline
    else -> Icons.Rounded.MoreHoriz
}

/** Voice, send and stop share one footprint, so the control does not jump when the draft changes. The circle is
 * 42dp; minimumInteractiveComponentSize keeps a 48dp tap space so a near miss never lands on Dictate. */
internal val composerActionSize = 42.dp
internal val composerActionIconSize = 22.dp

@Composable
private fun attachmentPreparationError(file: JSONObject): String {
    val limit = file.optLong("attachment_limit")
    return if (limit > 0) uiText(dev.hermes.android.data.ATTACHMENT_TOO_LARGE_ROW).replace("{0}", dev.hermes.android.data.megabytes(limit))
    else uiText(file.string("error"))
}

internal fun attachmentPreparationLabel(name: String, status: String, error: String, failed: String = "Upload failed. Remove and attach again.", preparing: String = "Preparing…"): String =
    joinDots(name, if (status == "error") error.ifBlank { failed } else preparing)

internal fun composerUsesVoice(text: String, readyAttachments: Int, preparingAttachments: Int): Boolean =
    text.isBlank() && readyAttachments == 0 && preparingAttachments == 0

@Composable
internal fun ComposerModelError(pickError: String, onOpenProviders: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(uiText(pickError), Modifier.weight(1f).testTag("composer-model-error"),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        if (pickError == MODEL_SIGN_IN_ERROR) TextButton(onClick = onOpenProviders, modifier = Modifier.testTag("composer-model-error-fix")) {
            Text(uiText("Providers"))
        }
    }
}

@Composable private fun ChatSphere(modifier: Modifier, sphere: dev.hermes.android.ui.sphere.SphereState, intensity: State<Float>, toolCallBurst: State<Float>, motionEnabled: Boolean, morph: PresenceMorphState) {
    val amplitude = maxOf(intensity.value, toolCallBurst.value).coerceIn(0f, 1f)
    val call = when (sphere) {
        dev.hermes.android.ui.sphere.SphereState.Idle -> CallState()
        dev.hermes.android.ui.sphere.SphereState.Listening -> CallState(active = true, state = "listening", userSpeaking = amplitude > .01f, localAudioLevel = amplitude)
        dev.hermes.android.ui.sphere.SphereState.Thinking -> CallState(active = true, state = "thinking")
        dev.hermes.android.ui.sphere.SphereState.Speaking -> CallState(active = true, state = "speaking", remoteSpeaking = amplitude > .01f, remoteAudioLevel = amplitude)
        dev.hermes.android.ui.sphere.SphereState.Streaming -> CallState(active = true, state = "speaking", remoteSpeaking = amplitude > .01f, remoteAudioLevel = amplitude)
        dev.hermes.android.ui.sphere.SphereState.Error -> CallState(active = true, error = "Error")
    }
    VoicePresence(call, modifier, motionEnabled, morph = morph, ambient = true)
}
