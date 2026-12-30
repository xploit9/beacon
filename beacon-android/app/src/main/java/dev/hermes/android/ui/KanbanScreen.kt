@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.Saver
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.UUID

/** Fixed texts the board shows through variables: its column names and the errors it keeps in state. */
internal val KanbanStrings = boardStatuses.values.toList() + listOf(
    "Add a short result before marking this task done.",
    "Couldn't update this task. Refresh the board and try again.",
    "Hermes starts a task when its worker claims it.", "Stop its run before moving it.",
)

internal fun kanbanLaterColumnTaskCount(cards: List<NativeBoardCard>, shownStatuses: List<String>): Int {
    val laterStatuses = shownStatuses.drop(3).toSet()
    return cards.count { it.status in laterStatuses }
}

internal fun kanbanCompletionFields(result: String): JSONObject {
    val evidence = result.trim()
    require(evidence.isNotBlank()) { "Enter a short result before marking the task done." }
    return boardMoveFields("done").put("result", evidence)
}

internal fun kanbanErrorMessage(error: Throwable): String =
    if (((error as? ApiFailure)?.detail ?: error.message.orEmpty()).contains("has no result or summary evidence", ignoreCase = true))
        "Add a short result before marking this task done."
    else "Couldn't update this task. Refresh the board and try again."

internal fun kanbanDraftKey(id: String) = if (id.isBlank()) "new" else "task:$id"

internal fun kanbanDraftRecords(value: String): JSONObject {
    if (value.isEmpty()) return JSONObject()
    val saved = runCatching { JSONObject(value) }.getOrNull() ?: return JSONObject()
    // Keep drafts written by earlier versions, which stored a single task per board.
    return if (saved.has("key")) JSONObject().put(kanbanDraftKey(saved.string("id")), saved) else saved
}

internal fun kanbanDraftExclusions(listed: Set<String>, selected: String): Set<String> =
    if (selected.isBlank() || selected in listed) listed else listed + selected

internal inline fun updateKanbanDraft(raw: String, slot: String, change: (JSONObject?) -> JSONObject?): String {
    val records = kanbanDraftRecords(raw)
    val next = change(records.optJSONObject(slot))
    if (next == null) records.remove(slot) else records.put(slot, next)
    return if (records.length() == 0) "" else records.toString()
}

internal fun recoverableBoardDraft(value: String): Boolean {
    val records = kanbanDraftRecords(value)
    return records.keys().asSequence().any { slot ->
        val draft = records.optJSONObject(slot) ?: return@any false
        val id = draft.opt("id") as? String ?: return@any false
        slot == kanbanDraftKey(id) && draft.opt("key") is String && draft.opt("title") is String && kanbanDraftChanged(draft)
    }
}

internal fun kanbanDraftChanged(record: JSONObject): Boolean {
    val base = record.optJSONObject("base")
    return listOf("title", "body", "assignee").any { record.string(it) != base?.string(it).orEmpty() }
}

internal fun kanbanMissingTarget(board: String, record: JSONObject, error: Throwable): String? {
    val detail = (error as? ApiFailure)?.takeIf { it.status == 404 && !it.pluginBehind }?.detail ?: return null
    return when {
        detail == "board '$board' is archived" || detail == "board '$board' does not exist" -> "board"
        record.string("id").let { it.isNotBlank() && (detail == "task $it not found" || detail == "task not found") } -> "task"
        else -> null
    }
}

/** How long "Given to Beacon" offers Undo before the hand-off reaches Hermes (Hermes has no call to take an assignment back). */
internal const val KANBAN_GIVE_UNDO_MS = 5_000L

/** The view model owns one hand-off and any unlisted receipts for this board, including while the board is closed. */
internal class KanbanHandOff {
    class Pending(val card: NativeBoardCard, val assignee: String) {
        var sending by mutableStateOf(false)
    }

    var pending by mutableStateOf<Pending?>(null)
        private set
    var receipts by mutableStateOf(emptyMap<String, NativeBoardCard>())
        private set
    /** Hand-offs that never reached Hermes, by task, until each is given again or the owner refreshes the board. */
    var lost by mutableStateOf(emptyMap<String, Pending>())

    /** [undoMs]: how long Undo is offered before the hand-off is sent (the screen passes Android's recommended time for the person's settings). */
    fun give(scope: CoroutineScope, card: NativeBoardCard, assignee: String, undoMs: Long = KANBAN_GIVE_UNDO_MS, assign: suspend () -> NativeBoardCard?): Boolean {
        if (pending != null || !scope.isActive) return false
        val handOff = Pending(card, assignee)
        pending = handOff
        lost = lost - card.id
        scope.launch {
            try {
                delay(undoMs)
                if (pending !== handOff) return@launch
                handOff.sending = true
                // No receipt means nothing was sent (signed out or reconnecting): the card goes back and the board says so.
                val receipt = assign() ?: throw IllegalStateException("The hand-off was not sent")
                receipts = receipts + (receipt.id to receipt)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                lost = lost + (card.id to handOff)
            } finally {
                if (pending === handOff) pending = null
            }
        }
        return true
    }

    fun undo(handOff: Pending) {
        if (pending === handOff && !handOff.sending) pending = null
    }

    fun overlay(server: List<NativeBoardCard>): List<NativeBoardCard> {
        val handOff = pending
        if (receipts.isEmpty() && handOff == null) return server
        val cards = server.associateByTo(linkedMapOf(), NativeBoardCard::id)
        cards.putAll(receipts)
        if (handOff != null) {
            val id = handOff.card.id
            cards[id] = (cards[id] ?: handOff.card).copy(assignee = handOff.assignee)
        }
        return cards.values.toList()
    }

    // A list only replaces receipts that had already settled when its request started.
    fun acknowledge(beforeRead: Map<String, NativeBoardCard>) {
        receipts = receipts.filter { (id, receipt) -> receipt !== beforeRead[id] }
    }

    fun forget(id: String) { receipts = receipts - id }
}

/** How often an open board reads Hermes again while a bot may be moving one of its tasks. */
internal const val KANBAN_LIVE_POLL_MS = 10_000L
internal const val KANBAN_ASKED_KEY = "kanban-asked"
/** The columns of the everyday flow; Hermes' other columns show only while they hold a task. */
private val kanbanEverydayStatuses = setOf("todo", "ready", "running", "done")
internal fun kanbanShownStatuses(cards: List<NativeBoardCard>): List<String> =
    boardStatuses.keys.filter { it in kanbanEverydayStatuses || cards.any { card -> card.status == it } }
/** A bot may move a task by itself: one is running, or waits in To do or Ready with someone to run it. */
internal fun kanbanBoardLive(cards: List<NativeBoardCard>): Boolean =
    cards.any { it.status == "running" || it.status in setOf("todo", "ready") && it.assignee.isNotBlank() }
/** Tasks that reached Done between two reads of the board. */
internal fun kanbanNewlyDone(before: List<NativeBoardCard>, after: List<NativeBoardCard>): List<NativeBoardCard> {
    val was = before.associateBy { it.id }
    return after.filter { it.status == "done" && was[it.id]?.status.let { status -> status != null && status != "done" } }
}
/**
 * After a read, the column to show: when the open column ([selected], or the first task's when nothing was picked) has emptied because a
 * task moved on, follow that task; otherwise keep it (null). A bot finishing the task you watched no longer leaves "No tasks here".
 */
internal fun kanbanFollowColumn(selected: String, before: List<NativeBoardCard>, after: List<NativeBoardCard>): String? {
    val open = selected.ifBlank { before.firstOrNull()?.status.orEmpty() }
    if (open.isBlank() || after.any { it.status == open }) return null
    val was = before.associateBy { it.id }
    return after.lastOrNull { card -> was[card.id]?.status == open }?.status
}
/** Who "Give to Beacon" assigns: the assistant's own profile, and only when this Hermes lists it. */
internal fun kanbanAssistantAssignee(assistantProfile: String, profiles: List<JSONObject>): String =
    assistantProfile.takeIf { profile -> profile.isNotBlank() && profiles.any { it.string("name") == profile } }.orEmpty()
/** A task can go to [assignee] while nobody runs it and it isn't finished. */
internal fun kanbanCanGive(card: NativeBoardCard, assignee: String): Boolean =
    assignee.isNotBlank() && card.assignee != assignee && card.status !in setOf("running", "done", "archived")
/** The board's first-run hint is remembered on this phone per Hermes account and profile. */
internal const val KANBAN_HINT_PREFS = "kanban-hints"
internal fun kanbanHintKey(scope: Scope): String = "actions:" + scope.copy(session = "").key
/** The hint shows until it is dismissed or its action is done once, and only while a task is there to act on. */
internal fun kanbanHintShown(dismissed: Boolean, cards: List<NativeBoardCard>): Boolean = !dismissed && cards.any { it.status != "archived" }

/** Row 113: Ready and other plain moves apply at the tap. Done asks for its result; Running is refused. */
internal enum class KanbanDropOutcome { None, RefuseRunning, Confirm, Move }

internal fun kanbanDropOutcome(from: String, target: String): KanbanDropOutcome = when {
    from !in boardStatuses || target !in boardStatuses || from == target -> KanbanDropOutcome.None
    target == "running" || from == "running" -> KanbanDropOutcome.RefuseRunning
    target == "done" -> KanbanDropOutcome.Confirm
    else -> KanbanDropOutcome.Move
}

@Composable private fun kanbanProfileLabel(profile: String, profiles: List<JSONObject>, loading: Boolean, assistantProfile: String): String = when {
    profile.isBlank() -> uiText("Unassigned")
    // The board names the assistant's own profile as the assistant, matching "Give to Beacon", whatever Hermes calls the profile.
    profile == assistantProfile && profiles.any { it.string("name") == profile } -> LocalAssistantName.current
    profiles.any { it.string("name") == profile } -> distinctProfileTitle(profile, profiles, LocalAssistantName.current, assistantProfile)
    loading -> uiText("Loading profiles…")
    else -> uiText("Unavailable profile")
}

@Composable fun KanbanScreen(vm: BeaconViewModel, embedded: Boolean = false, modifier: Modifier = Modifier) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val client = vm.client
    val origin = client?.scope
    // One read: every repeated `origin?.key` doubles the Kotlin compiler's work on this function (28 of them took minutes).
    val originKey = remember(origin) { origin?.key }
    val profileCatalog = data["navigation-profiles"]
    val profileRows = remember(profileCatalog) { profileCatalog?.rows("profiles").orEmpty() }
    val catalogProfiles = remember(profileCatalog) { profileCatalogIds(profileCatalog) }
    val catalogKnown = profileCatalog != null && !profileCatalog.optBoolean("_loading") && profileCatalog.string("_error").isBlank()
    val profileLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    val currentProfile = origin?.profile ?: ui.profile
    val unreachableOrigins by HermesReach.origins.collectAsStateWithLifecycle()
    val hermesReachable = ui.connected && ui.origin !in unreachableOrigins
    var originCycle by remember(originKey) { mutableLongStateOf(vm.newChatOriginCycle()) }
    val repo = remember(client, originKey) { client?.let { active -> NativeBoards(active) { key, document -> vm.keepScreen(active.scope, key, document) } } }
    // The last boards and cards seen for this account open at once; the refresh below replaces them.
    val cachedChoices = remember(originKey) { vm.data.value[KANBAN_BOARDS_KEY]?.let { runCatching { nativeBoardChoices(it) }.getOrNull() } }
    var boards by remember(originKey) { mutableStateOf(cachedChoices?.first.orEmpty()) }
    var board by rememberSaveable(originKey) { mutableStateOf(cachedChoices?.let { (list, current) -> current.takeIf { slug -> list.any { it.slug == slug } } ?: list.firstOrNull()?.slug }.orEmpty()) }
    val handOff = remember(vm, origin, board) { origin?.takeIf { board.isNotBlank() }?.let { vm.kanbanHandOff(it, board) } }
    val savedCards = remember(originKey, board) {
        board.takeIf(String::isNotBlank)?.let { vm.data.value[kanbanBoardKey(it)] }
            ?.let { runCatching { nativeBoardCards(it) }.getOrNull() }
    }
    var serverCards by remember(originKey, board) { mutableStateOf(savedCards.orEmpty()) }
    // A saved board is already the whole screen: no skeleton, bar or disabled cards while it refreshes.
    var haveBoard by remember(originKey, board) { mutableStateOf(savedCards != null) }
    val cards by remember(vm, origin, board, handOff) { derivedStateOf { handOff?.overlay(serverCards) ?: serverCards } }
    var loading by remember(originKey, board) { mutableStateOf(savedCards == null) }
    var refreshing by remember(originKey, board) { mutableStateOf(false) }
    var busy by remember(originKey, board) { mutableStateOf(false) }
    var error by remember(originKey, board) { mutableStateOf("") }
    var menu by rememberSaveable(originKey) { mutableStateOf(false) }
    var selectedColumn by rememberSaveable(originKey, board) { mutableStateOf("") }
    var draftTaskKey by rememberSaveable(originKey, board) { mutableStateOf("new") }
    var savedDrafts by rememberSaveable(originKey, board, stateSaver = Saver(
        save = { value: String -> kanbanDraftRecords(value).optJSONObject(draftTaskKey)?.let { JSONObject().put(draftTaskKey, it).toString() }.orEmpty() },
        restore = { it },
    )) { mutableStateOf("") }
    var missingDrafts by remember(originKey) { mutableStateOf(emptyMap<String, String>()) }
    var orphanKind by rememberSaveable(originKey) { mutableStateOf("") }
    var boardListKnown by remember(originKey) { mutableStateOf(cachedChoices != null) }
    var boardListAsk by remember(originKey) { mutableIntStateOf(0) }
    val records = remember(savedDrafts) { kanbanDraftRecords(savedDrafts) }
    val recovered = orphanKind.isNotBlank()
    var editing by rememberSaveable(originKey, board) { mutableStateOf(false) }
    val missing = if (recovered || boardListKnown && boards.none { it.slug == board }) "board"
        else records.optJSONObject(draftTaskKey)?.string("missing").orEmpty()
    var recoveryBoard by rememberSaveable(originKey, board, draftTaskKey) { mutableStateOf("") }
    // Row 270 ruling 4: the result dialog survives a lock; the card is found again by id, its destination kept beside it.
    var confirmCardId by rememberSaveable(originKey, board) { mutableStateOf("") }
    var confirmDestination by rememberSaveable(originKey, board) { mutableStateOf("") }
    val confirm = if (confirmCardId.isBlank()) null else cards.firstOrNull { it.id == confirmCardId }?.let { it to confirmDestination }
    var conflict by remember(originKey, board) { mutableStateOf<NativeBoardCard?>(null) }
    var detailTask by key(originKey, board) { rememberTaskDetail(cards) }
    var movingId by rememberSaveable(originKey, board) { mutableStateOf("") }
    // A card asked for by the search opens on its board; the wish waits for the card, and ends with the page.
    val asked = data[KANBAN_ASKED_KEY]
    LaunchedEffect(asked, boards, board, cards) {
        val wanted = asked?.string("board")?.takeIf(String::isNotBlank) ?: return@LaunchedEffect
        if (wanted != board) { if (boards.any { it.slug == wanted }) board = wanted; return@LaunchedEffect }
        detailTask = ProjectTask(board, cards.firstOrNull { it.id == asked.string("id") } ?: return@LaunchedEffect)
        vm.storeData(KANBAN_ASKED_KEY, JSONObject())
    }
    DisposableEffect(Unit) { onDispose { vm.storeData(KANBAN_ASKED_KEY, JSONObject()) } }
    var draggedCardId by remember(originKey, board) { mutableStateOf("") }
    var dragPoint by remember(originKey, board) { mutableStateOf(Offset.Zero) }
    val moveErrors = remember(originKey, board) { mutableStateMapOf<String, String>() }
    val dropTabBounds = remember(originKey, board) { mutableMapOf<String, Rect>() }
    val dropColumnBounds = remember(originKey, board) { mutableMapOf<String, Rect>() }
    val latestBoard by rememberUpdatedState(board)
    val scope = rememberCoroutineScope()
    val draftSaveFailed = uiText("This task draft could not be saved on the phone")
    val draftReadFailed = uiText("Couldn't read the saved draft. It stays on this phone.")
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val assistantName = LocalAssistantName.current
    // Hand-offs go to the assistant's own profile, and are offered only once this Hermes lists it.
    val assistant = kanbanAssistantAssignee(preferences.assistantProfile, profileRows)
    val givenTo = uiText("Given to {0}").replace("{0}", assistantName)
    val cantStart = uiText("Hermes can't start tasks right now.")
    val finished = uiText("Finished: {0}")
    @Composable fun label(profile: String) = kanbanProfileLabel(profile, profileRows, profileLoading, preferences.assistantProfile)
    val context = LocalContext.current
    val hintPrefs = remember(context) { context.getSharedPreferences(KANBAN_HINT_PREFS, Context.MODE_PRIVATE) }
    val hintKey = remember(origin) { origin?.let(::kanbanHintKey).orEmpty() }
    var hintDismissed by remember(hintKey) { mutableStateOf(hintKey.isBlank() || hintPrefs.getBoolean(hintKey, false)) }
    fun retireHint() { if (!hintDismissed) { hintDismissed = true; hintPrefs.edit().putBoolean(hintKey, true).apply() } }
    // Counts saves and moves, so a background read that started before one never puts the older board back.
    var mutations by remember(originKey, board) { mutableIntStateOf(0) }
    val undoHost = remember(origin, board) { SnackbarHostState() }
    val undoLabel = uiText("Undo")
    val undoable = handOff?.pending?.takeUnless { it.sending }
    LaunchedEffect(undoHost, undoable) {
        if (undoable != null && undoHost.showSnackbar(givenTo, undoLabel, duration = SnackbarDuration.Indefinite) == SnackbarResult.ActionPerformed)
            handOff?.undo(undoable)
    }
    val draftLock = remember(originKey) { Mutex() }
    val draftKind = "kanban-draft:$board"
    val openedOrphan = orphanKind
    fun current(requestedBoard: String? = null) = client != null && vm.client === client && vm.client?.scope == origin && vm.ui.value.profile == ui.profile && (requestedBoard == null || latestBoard == requestedBoard)
    fun liveRecord() = kanbanDraftRecords(if (recovered) missingDrafts[openedOrphan].orEmpty() else savedDrafts).optJSONObject(draftTaskKey)
    fun editRecord(change: (JSONObject?) -> JSONObject?) {
        val taskKey = draftTaskKey
        val raw = if (recovered) missingDrafts[openedOrphan].orEmpty() else savedDrafts
        var value: JSONObject? = null
        val next = updateKanbanDraft(raw, taskKey) { change(it).also { edited -> value = edited } }
        fun update(raw: String) = updateKanbanDraft(raw, taskKey) { value }
        if (recovered) {
            missingDrafts = if (next.isBlank()) missingDrafts - openedOrphan else missingDrafts + (openedOrphan to next)
        } else savedDrafts = next
        if (origin != null && (board.isNotBlank() || recovered)) vm.viewModelScope.launch {
            draftLock.withLock { try {
                vm.app.cache.edit {
                    if (recovered) updateProtectedRow(origin, openedOrphan, ::update) else {
                        val next = update(read(origin, draftKind).orEmpty())
                        if (next.isBlank()) delete(origin, draftKind) else write(origin, draftKind, next, protected = true)
                    }
                }
            } catch (e: Exception) { if (e is CancellationException) throw e; if (current()) vm.notice(draftSaveFailed) } }
        }
    }
    fun persist(value: JSONObject?) = editRecord { value }
    suspend fun refresh() {
        if (repo == null || refreshing) return
        refreshing = true
        try {
            if (board.isBlank()) {
                loading = true; error = ""
                try {
                    val choices = repo.choices()
                    if (current()) { boards = choices.first; boardListKnown = true; board = choices.second.takeIf { candidate -> boards.any { it.slug == candidate } } ?: boards.firstOrNull()?.slug.orEmpty() }
                } catch (e: Exception) { if (e is CancellationException) throw e; if (current()) error = appErrorText(e) }
                finally { if (current()) loading = false }
                return
            }
            val requestedBoard = board
            val quiet = haveBoard
            if (!quiet) loading = true
            error = ""; mutations++
            val mark = mutations
            val receipts = handOff?.receipts.orEmpty()
            try {
                val result = repo.read(requestedBoard)
                if (current(requestedBoard)) {
                    haveBoard = true
                    // A save or move that landed while this read ran wins; its own state is newer.
                    if (mark == mutations) {
                        val before = cards
                        serverCards = result
                        handOff?.acknowledge(receipts)
                        kanbanFollowColumn(selectedColumn, before, cards)?.let { selectedColumn = it }
                    }
                }
            }
            catch (e: Exception) { if (e is CancellationException) throw e; if (current(requestedBoard)) {
                error = appErrorText(e)
                // Archived on the computer: the list says which board to go on with.
                if (kanbanMissingTarget(requestedBoard, JSONObject(), e) == "board") boardListAsk++
            } }
            finally { if (!quiet && current(requestedBoard)) loading = false }
        } finally { refreshing = false }
    }
    /** Asks the cards' chats again too, like a fresh board opening. */
    fun refreshFromUser() {
        originCycle = vm.newChatOriginCycle()
        scope.launch { refresh() }
    }
    LaunchedEffect(ui.origin, ui.owner, ui.connected) { if (ui.connected) vm.ensureLoaded("navigation-profiles", "/api/profiles") }
    // The board read starts first; the list below only feeds the switcher and must not hold it up.
    LaunchedEffect(client, originKey, board) {
        if (origin != null && board.isNotBlank()) refresh()
    }
    LaunchedEffect(client, originKey, boardListAsk) {
        try {
            val result = repo?.choices() ?: return@LaunchedEffect
            if (current()) { boards = result.first; boardListKnown = true; if (!editing && boards.none { it.slug == board }) board = result.second.takeIf { choice -> boards.any { it.slug == choice } } ?: boards.firstOrNull()?.slug.orEmpty(); if (board.isBlank()) loading = false }
        } catch (e: Exception) { if (e is CancellationException) throw e; if (current() && board.isBlank()) { error = appErrorText(e); loading = false } }
    }
    LaunchedEffect(client, originKey, board) {
        if (origin != null && board.isNotBlank()) {
            val requestedBoard = board
            try { draftLock.withLock {
                val saved = vm.app.cache.read(origin, draftKind)
                if (current(requestedBoard)) {
                    val merged = kanbanDraftRecords(saved.orEmpty())
                    val restored = kanbanDraftRecords(savedDrafts)
                    restored.keys().forEach { merged.put(it, restored.opt(it)) }
                    savedDrafts = if (merged.length() == 0) "" else merged.toString()
                }
            } }
            catch (e: Exception) { if (e is CancellationException) throw e; if (current(requestedBoard)) vm.notice(draftReadFailed) }
        }
    }
    val listedSlugs = remember(boards) { boards.map { it.slug }.toSet() }
    val draftExclusions = kanbanDraftExclusions(listedSlugs, board)
    LaunchedEffect(client, originKey, draftExclusions, boardListKnown) {
        if (origin == null || !boardListKnown) return@LaunchedEffect
        try {
            draftLock.withLock {
                val before = missingDrafts
                val kept = vm.app.cache.missingBoardDrafts(origin, draftExclusions, ::recoverableBoardDraft)
                if (current()) {
                    val live = missingDrafts
                    missingDrafts = if (live === before) kept else kept.mapNotNull { (id, saved) ->
                        (if (live[id] == before[id]) saved else live[id])?.let { id to it }
                    }.toMap()
                    if (orphanKind.isNotBlank() && orphanKind !in missingDrafts) { orphanKind = ""; editing = false }
                }
            }
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (current()) vm.notice(draftReadFailed) }
    }
    fun act(editorRecord: JSONObject? = null, targetBoard: String = board, action: suspend () -> Unit) {
        if (!current() || busy || loading) return
        val requestedBoard = board
        busy = true; error = ""; mutations++
        scope.launch { try { if (current(requestedBoard)) action() } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (current(requestedBoard)) {
                val gone = editorRecord?.let { kanbanMissingTarget(targetBoard, it, e) }
                if (editorRecord != null && gone != null && (targetBoard == requestedBoard || gone == "board")) {
                    if (kanbanDraftChanged(editorRecord)) persist(editorRecord.copy().put("missing", gone))
                    else { persist(null); editing = false }
                    if (gone == "task") {
                        val id = editorRecord.string("id")
                        handOff?.forget(id); serverCards = serverCards.filterNot { it.id == id }
                    }
                    conflict = null
                    if (gone == "board") { boards = boards.filterNot { it.slug == targetBoard }; recoveryBoard = "" }
                    if (!editing) {
                        error = if (gone == "task") "That task is gone." else "That board is gone."
                        if (gone == "board") boardListAsk++
                    }
                } else error = kanbanErrorMessage(e)
            }
        } finally { if (current(requestedBoard)) busy = false } }
    }
    fun put(card: NativeBoardCard) {
        handOff?.forget(card.id)
        serverCards = serverCards.filterNot { it.id == card.id } + card
    }
    /** 433: the card moves at the tap. A refusal stays on that card instead of becoming a toast. */
    fun move(card: NativeBoardCard, target: String) {
        if (!current() || busy || loading) return
        val requestedBoard = board
        busy = true; error = ""; mutations++
        moveErrors.remove(card.id)
        scope.launch {
            try {
                val changed = repo!!.update(requestedBoard, card.id, boardMoveFields(target))
                if (current(requestedBoard)) { put(changed); selectedColumn = changed.status; retireHint() }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                if (current(requestedBoard)) moveErrors[card.id] = kanbanErrorMessage(e)
            } finally { if (current(requestedBoard)) busy = false }
        }
    }
    fun moveOrConfirm(card: NativeBoardCard, target: String) {
        error = ""
        moveErrors.remove(card.id)
        when (kanbanDropOutcome(card.status, target)) {
            KanbanDropOutcome.None -> {}
            KanbanDropOutcome.RefuseRunning -> moveErrors[card.id] =
                if (card.status == "running") "Stop its run before moving it." else "Hermes starts a task when its worker claims it."
            KanbanDropOutcome.Confirm -> { confirmCardId = card.id; confirmDestination = target }
            KanbanDropOutcome.Move -> move(card, target)
        }
    }
    fun dropAt(card: NativeBoardCard, point: Offset, expandedLayout: Boolean) {
        val shown = kanbanShownStatuses(cards)
        val bounds = if (expandedLayout) dropColumnBounds else dropTabBounds
        val target = shown.firstOrNull { status -> bounds[status]?.contains(point) == true } ?: return
        moveOrConfirm(card, target)
    }
    fun give(card: NativeBoardCard, assignee: String = assistant) {
        if (handOff == null || origin == null || !current() || busy || loading || !kanbanCanGive(card, assignee)) return
        val requestedBoard = board
        // WCAG 2.2.1: a person who asked Android for more time to act gets it (5 s otherwise).
        val undoMs = context.getSystemService(AccessibilityManager::class.java)
            ?.getRecommendedTimeoutMillis(KANBAN_GIVE_UNDO_MS.toInt(), AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT)?.toLong() ?: KANBAN_GIVE_UNDO_MS
        val accepted = handOff.give(vm.viewModelScope, card, assignee, undoMs) {
            vm.client?.takeIf { it.scope.sameAccount(origin) }
                ?.let { NativeBoards(it).update(requestedBoard, card.id, json("assignee" to assignee)) }
        }
        if (!accepted) return
        mutations++
        error = ""
        retireHint()
    }
    /** [assignee] starts a new task already given to someone (the empty board's "Give Beacon a task"). */
    fun edit(card: NativeBoardCard?, assignee: String = "") {
        if (busy || loading) return
        draftTaskKey = kanbanDraftKey(card?.id.orEmpty())
        kanbanDraftRecords(savedDrafts).optJSONObject(draftTaskKey)?.let { saved ->
            if (assignee.isNotBlank()) persist(saved.put("assignee", assignee))
            editing = true; return
        }
        val requestedBoard = board
        act {
            val fresh = card?.let { repo!!.detail(requestedBoard, it.id) }
            // A new task's base holds its preset assignee, so closing it untouched still leaves no draft behind.
            if (current(requestedBoard)) { persist(json("id" to fresh?.id.orEmpty(), "title" to fresh?.title.orEmpty(), "body" to fresh?.body.orEmpty(), "assignee" to (fresh?.assignee ?: assignee), "key" to UUID.randomUUID().toString(), "base" to (fresh?.json() ?: json("assignee" to assignee)))); editing = true }
        }
    }
    // While a bot may be moving a task, the open board reads Hermes again on its own, quietly: no bar, no blocked buttons.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val live = kanbanBoardLive(cards)
    LaunchedEffect(repo, board, live) {
        if (repo == null || board.isBlank() || !live) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                awaitForegroundTurn(KANBAN_LIVE_POLL_MS)
                if (busy || loading || refreshing || editing || confirm != null || detailTask != null || handOff?.pending != null) continue
                val requestedBoard = board; val mark = mutations; val before = cards
                val receipts = handOff?.receipts.orEmpty()
                val fresh = try { repo.read(requestedBoard) } catch (e: Exception) { if (e is CancellationException) throw e; continue }
                if (!current(requestedBoard) || mark != mutations || busy || loading) continue
                serverCards = fresh
                handOff?.acknowledge(receipts)
                val updated = cards
                kanbanFollowColumn(selectedColumn, before, updated)?.let { selectedColumn = it }
                kanbanNewlyDone(before, updated).lastOrNull()?.let { vm.notice(finished.replace("{0}", it.title)) }
            }
        }
    }
    // Said bar or no bar, but only while the board still shows the task as it was before the tap.
    val unsent = handOff?.lost.orEmpty()
    // Perhaps only the answer was lost: Hermes' board says whether the task was taken.
    LaunchedEffect(unsent, busy, editing) { if (unsent.isNotEmpty() && !busy && !editing && error.isBlank() && board.isNotBlank()) refresh() }
    val lost = unsent.values.mapNotNull { gone ->
        val now = cards.firstOrNull { it.id == gone.card.id } ?: gone.card.takeUnless { haveBoard }
        now?.takeIf { it.assignee == gone.card.assignee && kanbanCanGive(it, gone.assignee) }?.let { it to gone.assignee }
    }
    fun refreshByOwner() { handOff?.lost = emptyMap(); refreshFromUser() }
    val emptyBoard = !loading && board.isNotBlank() && cards.isEmpty() && error.isBlank()
    @Composable fun KanbanBoard(modifier: Modifier, embedded: Boolean) {
        Box(modifier.fillMaxSize().testTag("kanban-screen")) {
        Column(Modifier.fillMaxSize()) {
            if (!embedded) {
                Header(uiText("Kanban"), menu = LocalOpenNavigationMenu.current) {
                    IconButton(onClick = ::refreshByOwner, enabled = !loading && !busy && !refreshing) { Icon(Icons.Rounded.Refresh, uiText("Refresh board")) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                // One board needs no switcher (Hermes starts every install with one); with more, the pill reads as the board picker.
                if (boards.size > 1) Box { OutlinedButton(onClick = { menu = true }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Icon(Icons.Rounded.ViewKanban, null, Modifier.padding(end = 8.dp).size(18.dp)); Text(boards.firstOrNull { it.slug == board }?.name ?: uiText("Choose board")); Icon(Icons.Rounded.ExpandMore, null) }; GlassDropdownMenu(menu, { menu = false }) { boards.forEach { choice -> DropdownMenuItem({ Text(choice.name) }, { menu = false; editing = false; board = choice.slug }) } } }
                Spacer(Modifier.weight(1f)); if (cards.isNotEmpty()) Text(uiText(if (cards.size == 1) "1 task" else "{0} tasks").replace("{0}", "${cards.size}"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (embedded) IconButton(onClick = ::refreshByOwner, enabled = !loading && !busy && !refreshing, modifier = Modifier.testTag("kanban-refresh")) { Icon(Icons.Rounded.Refresh, uiText("Refresh board")) }
            }
            if (!editing) {
                val kept = remember(savedDrafts, missingDrafts) {
                    buildList {
                        records.keys().forEach { slot -> records.optJSONObject(slot)?.let { add(Triple("", slot, it.string("title"))) } }
                        missingDrafts.forEach { (id, raw) ->
                            val drafts = kanbanDraftRecords(raw)
                            drafts.keys().forEach { slot -> drafts.optJSONObject(slot)?.takeIf(::kanbanDraftChanged)?.let { add(Triple(id, slot, it.string("title"))) } }
                        }
                    }
                }
                var chooseDraft by remember { mutableStateOf(false) }
                fun resume(id: String, slot: String) { orphanKind = id; draftTaskKey = slot; editing = true; chooseDraft = false }
                if (kept.isNotEmpty()) Box {
                    OutlinedButton(onClick = {
                        if (kept.size == 1) resume(kept.single().first, kept.single().second) else chooseDraft = true
                    }, enabled = !busy && !loading, modifier = Modifier.padding(horizontal = 16.dp).heightIn(min = 48.dp)) {
                        Icon(Icons.Rounded.EditNote, null); Text(uiText("Continue saved task draft"), Modifier.padding(start = 8.dp))
                    }
                    GlassDropdownMenu(chooseDraft, { chooseDraft = false }) {
                        kept.forEach { (id, slot, title) -> DropdownMenuItem({ Text(title.ifBlank { uiText("New task") }) }, { resume(id, slot) }) }
                    }
                }
            }
            if (error.isNotBlank() && !editing) ReadErrorRow(error, { if (!loading && !busy) scope.launch { refresh() } }, "kanban-retry", saved = cards.isNotEmpty()) { Glass(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { it() } }
            lost.forEach { (card, assignee) -> Glass(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                SettingsErrorRow(uiText("Couldn't give {0} to {1}").replace("{1}", kanbanProfileLabel(assignee, profileRows, profileLoading, preferences.assistantProfile)).replace("{0}", card.title), { give(card, assignee) }.takeUnless { busy || loading || handOff?.pending != null },
                    uiText("Retry"), retryTestTag = "kanban-give-again:${card.id}")
            } }
            if (kanbanHintShown(hintDismissed, cards)) KanbanHint(uiText(if (assistant.isNotBlank()) "Tap {1} on a task to move it or give it to {0}." else "Tap {1} on a task to move it.").replace("{0}", assistantName), ::retireHint)
            // Cards already shown: a thin bar while the board refreshes or a move is saved; the skeleton is for the first read only.
            if (busy || loading && cards.isNotEmpty()) GoldThread(true, Modifier.fillMaxWidth())
            if (!loading && board.isBlank() && error.isBlank()) EmptyState(uiText("No boards yet"), uiText("Create a board in the Hermes dashboard."), Icons.Rounded.ViewKanban)
            val shownStatuses = remember(cards) { kanbanShownStatuses(cards) }
            val visibleColumn = selectedColumn.takeIf { it in shownStatuses } ?: cards.firstOrNull { it.status in shownStatuses }?.status ?: "todo"
            if (loading && cards.isEmpty() && error.isBlank()) Glass(Modifier.padding(16.dp).testTag("kanban-skeleton")) { SettingsSkeletonRows(3) }
            else if (emptyBoard) Box(Modifier.weight(1f).fillMaxWidth().testTag("kanban-empty"), contentAlignment = Alignment.Center) {
                KanbanFirstSteps()
            }
            else if (board.isNotBlank()) Box(Modifier.weight(1f)) {
                val expanded = currentWindowClasses().width == WindowWidth.Expanded
                val places = shownStatuses.associateWith { status -> key(originKey, board, status) { rememberLazyListState() } }
                val columns = remember(cards) { cards.groupBy { it.status } }
                val sessions = ui.sessions
                val listedChats by remember(sessions) { lazy { listedChatsById(sessions) } }
                val laterTaskCount = if (expanded) remember(cards) { kanbanLaterColumnTaskCount(cards, shownStatuses) } else 0
                @Composable fun column(status: String, modifier: Modifier, header: Boolean) {
                    val rows = columns[status].orEmpty()
                    Column(modifier) {
                        if (header) Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) { Text(uiText(boardStatuses.getValue(status)), style = MaterialTheme.typography.titleSmall); if (rows.isNotEmpty()) SettingsBadge(rows.size.toString()) }
                        // The bottom inset keeps the last card's menu clear of the Add task button.
                        LazyColumn(Modifier.fillMaxSize().testTag("kanban-list:$status"), state = places.getValue(status), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            if (rows.isEmpty() && !loading && !failedAndEmpty(error, cards)) item { Text(uiText("No tasks here"), Modifier.fillMaxWidth().padding(32.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
                            items(rows, key = { it.id }) { card ->
                                val beingGiven = handOff?.pending?.card?.id == card.id
                                var cardOrigin by remember(card.id) { mutableStateOf(Offset.Zero) }
                                val dragging = draggedCardId == card.id
                                Surface(
                                    onClick = { edit(card) },
                                    enabled = !busy && !loading && !beingGiven,
                                    shape = MaterialTheme.shapes.medium,
                                    color = MaterialTheme.colorScheme.surfaceContainer,
                                    modifier = Modifier.testTag("kanban-edit:${card.id}").semantics { isTraversalGroup = true }
                                        .onGloballyPositioned { cardOrigin = it.positionInRoot() }
                                        .graphicsLayer { alpha = if (dragging) 0.6f else 1f }
                                        .pointerInput(card.id, card.status, busy, loading, beingGiven, expanded) {
                                            if (busy || loading || beingGiven) return@pointerInput
                                            detectDragGesturesAfterLongPress(
                                                onDragStart = { at -> draggedCardId = card.id; dragPoint = cardOrigin + at; error = "" },
                                                onDrag = { change, amount -> change.consume(); dragPoint += amount },
                                                onDragEnd = {
                                                    val point = dragPoint
                                                    val currentCard = cards.firstOrNull { it.id == card.id } ?: card
                                                    draggedCardId = ""
                                                    dropAt(currentCard, point, expanded)
                                                },
                                                onDragCancel = { draggedCardId = "" },
                                            )
                                        },
                                ) {
                                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), verticalAlignment = Alignment.Top) {
                                        // The status edge: running is the accent, blocked the error ink, review a soft success.
                                        Box(Modifier.width(3.dp).fillMaxHeight().background(kanbanStatusEdge(card.status)))
                                        Column(Modifier.weight(1f).padding(start = 11.dp, top = 14.dp, bottom = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                Text(card.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                                if (card.status == "running") KanbanRunClock(card.runStartedAt)
                                            }
                                            if (card.body.isNotBlank()) Text(card.body, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                                // The avatar stands for the name (TalkBack still says it); a card with nobody keeps its word.
                                                if (card.assignee.isBlank()) Text(label(card.assignee), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                else {
                                                    ChatAvatar(label(card.assignee), card.assignee, size = 24.dp, description = label(card.assignee))
                                                    Spacer(Modifier.weight(1f))
                                                }
                                                KanbanCardMarks(card.priority, kanbanStaleLabel(card.createdAgeSeconds, card.status, uiText("{0} d")), card.failures)
                                            }
                                            if (card.summary.isNotBlank()) Text(card.summary, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                            moveErrors[card.id]?.let { message ->
                                                Text(uiText(message), Modifier.testTag("kanban-move-error:${card.id}"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                            }
                                            if (card.sessionId.isNotBlank()) {
                                                val listedRow = listedChats[card.sessionId]
                                                var readOrigin by remember(card.sessionId, originKey) { mutableStateOf(vm.cachedChatOrigin(card.sessionId)) }
                                                // The loaded list answers first. A chat it does not hold is read by id, once per board
                                                // opening and Refresh, and again when the list or Hermes' reachability changes.
                                                LaunchedEffect(card.sessionId, listedRow == null, client, hermesReachable, originCycle, profileCatalog) {
                                                    if (listedRow == null && client != null && hermesReachable && profileCatalog != null)
                                                        readOrigin = vm.resolveChatOrigin(card.sessionId, card.createdBy, catalogProfiles, catalogKnown, originCycle)
                                                }
                                                val fromChat = (listedRow?.let { chatOriginOf(it, currentProfile).copy(id = card.sessionId) } ?: readOrigin)?.takeIf { chatOriginShown(it.source) }
                                                if (fromChat != null) {
                                                    val title = if (vm.isAssistantChat(card.sessionId)) assistantName else fromChat.title.ifBlank { uiText("Untitled chat") }
                                                    val from = uiText("From: {0}").replace("{0}", title)
                                                    val otherProfile = fromChat.profile.isNotBlank() && historyProfileKey(fromChat.profile) != historyProfileKey(currentProfile)
                                                    TextButton(onClick = { vm.openFromBoard(fromChat.row()) }, enabled = !busy && !beingGiven,
                                                        contentPadding = PaddingValues(horizontal = 0.dp, vertical = 0.dp),
                                                        modifier = Modifier.heightIn(min = 48.dp).testTag("kanban-from:${card.id}")) {
                                                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                            if (otherProfile) {
                                                                val profileLabel = distinctProfileTitle(fromChat.profile, profileRows, assistantName, preferences.assistantProfile)
                                                                Box(Modifier.testTag("kanban-from-profile:${card.id}")) {
                                                                    ChatAvatar(profileLabel, fromChat.profile, size = 17.dp, description = profileLabel)
                                                                }
                                                            }
                                                            Text(from, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                        Box {
                                            IconButton(onClick = { movingId = card.id }, enabled = !busy && !beingGiven) { Icon(Icons.Rounded.MoreVert, uiText("Task actions")) }
                                            GlassDropdownMenu(movingId == card.id, { movingId = "" }) {
                                                DropdownMenuItem({ Text(uiText("Task details")) }, { movingId = ""; detailTask = ProjectTask(board, card) }, leadingIcon = { Icon(Icons.Rounded.OpenInFull, null) }, modifier = Modifier.testTag("kanban-task-details:${card.id}"))
                                                HorizontalDivider()
                                                if (kanbanCanGive(card, assistant)) {
                                                    DropdownMenuItem({ Text(uiText("Give to {0}").replace("{0}", assistantName)) }, { movingId = ""; give(card) },
                                                        enabled = !loading && !busy && handOff?.pending == null, leadingIcon = { BeaconMark(size = 20.dp) })
                                                    HorizontalDivider()
                                                }
                                                boardStatuses.filterKeys { it != card.status && it != "running" }.forEach { (target, label) ->
                                                    val destination = uiText(label)
                                                    DropdownMenuItem({ Text(uiText("Move to {0}").replace("{0}", destination)) }, { movingId = ""; moveOrConfirm(card, target) })
                                                }
                                                HorizontalDivider()
                                                DropdownMenuItem({ Text(uiText("Delete"), color = MaterialTheme.colorScheme.error) }, { movingId = ""; error = ""; confirmCardId = card.id; confirmDestination = "delete" })
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (expanded) Column(Modifier.fillMaxSize()) {
                    if (laterTaskCount > 0) Text(uiText(if (laterTaskCount == 1) "1 task in later columns" else "{0} tasks in later columns").replace("{0}", "$laterTaskCount"),
                        style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp))
                    val columnWidth = with(LocalDensity.current) { 300.dp.roundToPx() }
                    val across = key(originKey, board) { rememberScrollState(shownStatuses.indexOf(selectedColumn).coerceAtLeast(0) * columnWidth) }
                    LaunchedEffect(across, shownStatuses, columnWidth) {
                        var moved = false
                        snapshotFlow { across.isScrollInProgress }.collect { scrolling ->
                            if (moved && !scrolling) {
                                val index = if (across.value == across.maxValue) shownStatuses.lastIndex else (across.value + columnWidth / 2) / columnWidth
                                selectedColumn = shownStatuses[index.coerceIn(shownStatuses.indices)]
                            }
                            moved = scrolling
                        }
                    }
                    Row(Modifier.weight(1f).horizontalScroll(across)) { shownStatuses.forEach { status ->
                        column(status, Modifier.width(300.dp).fillMaxHeight().onGloballyPositioned { dropColumnBounds[status] = it.boundsInRoot() }, header = true)
                    } }
                }
                else Column {
                    key(shownStatuses) {
                        val pagerState = rememberPagerState(initialPage = shownStatuses.indexOf(visibleColumn).coerceAtLeast(0)) { shownStatuses.size }
                        LaunchedEffect(pagerState, shownStatuses) {
                            snapshotFlow { pagerState.isScrollInProgress to pagerState.settledPage }.collect { (scrolling, page) ->
                                if (!scrolling) shownStatuses.getOrNull(page)?.let { status -> if (selectedColumn != status) selectedColumn = status }
                            }
                        }
                        LaunchedEffect(selectedColumn, shownStatuses) {
                            val index = shownStatuses.indexOf(visibleColumn)
                            if (index >= 0 && index != pagerState.currentPage) pagerState.animateScrollToPage(index)
                        }
                        ScrollableTabRow(selectedTabIndex = shownStatuses.indexOf(visibleColumn), edgePadding = 8.dp) { shownStatuses.forEach { status ->
                            val count = columns[status].orEmpty().size
                            // The open tab reads at full strength, the others stay quiet; a count only where there is something to count.
                            Tab(selected = visibleColumn == status, onClick = { selectedColumn = status }, selectedContentColor = MaterialTheme.colorScheme.onSurface, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("kanban-tab:$status").onGloballyPositioned { dropTabBounds[status] = it.boundsInRoot() }, text = { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(uiText(boardStatuses.getValue(status)), maxLines = 1)
                                    if (count > 0) SettingsBadge(count.toString(), testTag = "kanban-count:$status")
                                } })
                        } }
                        HorizontalPager(state = pagerState, modifier = Modifier.weight(1f).fillMaxWidth().testTag("kanban-pager")) { page ->
                            shownStatuses.getOrNull(page)?.let { status -> column(status, Modifier.fillMaxSize(), header = false) }
                        }
                    }
                }
                SnackbarHost(undoHost, Modifier.align(Alignment.BottomCenter).padding(bottom = 80.dp).testTag("kanban-undo")) { BeaconSnackbar(it) }
            }
        }
        if (board.isNotBlank() && !loading && error.isBlank()) {
            val choices = if (emptyBoard && (assistant.isNotBlank() || profileLoading)) listOf(
                BeaconCreateAction(uiText("Add task"), { edit(null) }, "kanban-add-first", enabled = !busy),
                BeaconCreateAction(uiText("Give {0} a task").replace("{0}", assistantName), { edit(null, assistant) }, "kanban-give-first", enabled = !busy && assistant.isNotBlank()),
            ) else emptyList()
            BeaconCreateFab(
                label = uiText("Add task"),
                onClick = { edit(null) },
                actions = choices,
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                testTag = "kanban-new-task",
                enabled = !busy,
            )
        }
        }
    }
    KanbanBoard(modifier, embedded)
    confirm?.let { (card, destination) ->
        var completionResult by rememberSaveable(card.id, destination) { mutableStateOf("") }
        val destinationLabel = boardStatuses[destination]?.let { uiText(it) }.orEmpty()
        AlertDialog(
            onDismissRequest = { if (!busy) { confirmCardId = ""; error = "" } },
            title = { Text(if (destination == "delete") uiText("Delete task?") else uiText("Move to {0}?").replace("{0}", destinationLabel)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(card.title, style = MaterialTheme.typography.titleMedium)
                when (destination) {
                    "delete" -> {}
                    "done" -> Text(uiText("Add a short result before marking this task done."))
                }
                if (destination == "done") OutlinedTextField(completionResult, { completionResult = it }, label = { Text(uiText("Result")) }, minLines = 2, maxLines = 3, modifier = Modifier.fillMaxWidth().testTag("kanban-completion-result"), enabled = !busy)
                if (error.isNotBlank()) Text(uiText(error), color = MaterialTheme.colorScheme.error)
            } },
            confirmButton = {
                TextButton(
                    enabled = !busy && (destination != "done" || completionResult.isNotBlank()),
                    onClick = { act {
                        if (destination == "delete") {
                            repo!!.delete(board, card.id)
                            if (current()) { handOff?.forget(card.id); serverCards = serverCards.filterNot { it.id == card.id } }
                        } else {
                            val fields = if (destination == "done") kanbanCompletionFields(completionResult) else boardMoveFields(destination)
                            val changed = repo!!.update(board, card.id, fields)
                            if (current()) { put(changed); selectedColumn = changed.status; retireHint() }
                        }
                        if (current()) confirmCardId = ""
                    } },
                ) { Text(uiText(if (destination == "delete") "Delete" else "Move")) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirmCardId = ""; error = "" }) { Text(uiText("Cancel")) } },
        )
    }
    if (editing) {
        // The view only reads this copy. Changes and Save still read the latest draft at the tap.
        val book = if (recovered) missingDrafts[orphanKind].orEmpty().let { raw -> remember(raw) { kanbanDraftRecords(raw) } } else records
        val record = book.optJSONObject(draftTaskKey)
        if (record != null) {
            val editable = !busy && !loading
            var profileMenu by remember(record.string("key")) { mutableStateOf(false) }
            var waited by remember { mutableStateOf(false) }
            fun change(update: (JSONObject) -> Unit) {
                if (editing && !busy && current(board)) editRecord { it?.apply(update) }
            }
            fun change(key: String, value: String) = change { it.put(key, value) }
            fun closeEdit() { editing = false; orphanKind = ""; recoveryBoard = ""; error = ""; conflict = null; if (boards.none { it.slug == board }) boardListAsk++ }
            fun cancelEdit() { if (missing != "board" && liveRecord()?.let(::kanbanDraftChanged) == false) persist(null); closeEdit() }
            val create = missing.isNotBlank() || record.string("id").isBlank()
            val destinations = if (recovered) boards else boards.filter { it.slug != board }
            val target = if (missing == "board") recoveryBoard.takeIf { slug -> destinations.any { it.slug == slug } }.orEmpty() else board
            var chooseTarget by remember { mutableStateOf(false) }
            BackHandler { if (editable) cancelEdit() }
            AlertDialog(onDismissRequest = { if (editable) cancelEdit() }, title = { Text(uiText(if (record.string("id").isBlank()) "New task" else "Edit task")) }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                var title by rememberTyped(record.string("title"))
                var body by rememberTyped(record.string("body"))
                OutlinedTextField(title, { title = it.take(160); change("title", title) }, label = { Text(uiText("Title")) }, modifier = Modifier.fillMaxWidth().testTag("kanban-title"), enabled = editable)
                OutlinedTextField(body, { body = it.take(16_000); change("body", body) }, label = { Text(uiText("Description")) }, minLines = 3, maxLines = 7, modifier = Modifier.fillMaxWidth(), enabled = editable)
                // An opened task shows what came of it (the worker's latest result), not only fields to edit.
                cards.firstOrNull { it.id == record.string("id") }?.summary?.takeIf(String::isNotBlank)?.let { result ->
                    Column(Modifier.fillMaxWidth().testTag("kanban-result"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(uiText("Result"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(result, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Box(Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { waited = profileCatalog == null || profileCatalog.optBoolean("_loading"); profileMenu = true }, enabled = editable, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(uiText("Bot profile: {0}").replace("{0}", label(record.string("assignee"))), Modifier.weight(1f))
                        Icon(Icons.Rounded.ExpandMore, null)
                    }
                    // Opened before the phone knows any profile (waited) it keeps one height: a longer list would open to the other side of the button.
                    GlassDropdownMenu(profileMenu, { profileMenu = false }, if (waited) Modifier.height(208.dp) else Modifier) {
                        DropdownMenuItem(text = { Text(uiText("Unassigned")) }, onClick = { profileMenu = false; change("assignee", "") })
                        when {
                            profileCatalog == null || profileCatalog.optBoolean("_loading") -> DropdownMenuItem(text = { Text(uiText("Loading profiles…")) }, onClick = {}, enabled = false)
                            failedAndEmpty(profileCatalog.string("_error"), profileRows) -> DropdownMenuItem(text = { Text(uiText("Retry profiles")) }, onClick = { vm.load("navigation-profiles", "/api/profiles", quiet = true) })
                            else -> profileRows.forEach { profile ->
                                val name = profile.string("name")
                                if (name.isNotBlank()) DropdownMenuItem(text = { Text(label(name)) }, onClick = { profileMenu = false; change("assignee", name) })
                            }
                        }
                    }
                }
                if (missing == "task") Text(uiText("That task is gone."), color = MaterialTheme.colorScheme.error)
                if (missing == "board") {
                    Text(uiText("That board is gone."), color = MaterialTheme.colorScheme.error)
                    Box {
                        OutlinedButton(onClick = { chooseTarget = true }, enabled = editable && destinations.isNotEmpty()) { Text(boards.firstOrNull { it.slug == target }?.name ?: uiText("Choose board")) }
                        GlassDropdownMenu(chooseTarget, { chooseTarget = false }) {
                            destinations.forEach { choice -> DropdownMenuItem({ Text(choice.name) }, { recoveryBoard = choice.slug; chooseTarget = false }) }
                        }
                    }
                }
                if (error.isNotBlank()) Text(uiText(error), color = MaterialTheme.colorScheme.error)
            } }, confirmButton = { TextButton(enabled = editable && target.isNotBlank() && record.string("title").isNotBlank(), modifier = if (missing.isNotBlank()) Modifier.testTag("kanban-create-from-draft") else Modifier, onClick = save@{
                val record = liveRecord()?.takeIf { it.string("title").isNotBlank() } ?: return@save
                act(record, target) {
                    val fields = boardTaskFields(record.string("title"), record.string("body"), record.string("assignee"), if (create) "" else record.optJSONObject("base")?.string("assignee").orEmpty())
                    val id = record.string("id")
                    var warning = ""
                    val result = if (create) repo!!.create(target, fields, record.getString("key")).let { (task, note) -> warning = note; task } else {
                        val fresh = repo!!.detail(board, id)
                        val base = record.optJSONObject("base")
                        if (base == null || listOf("title", "body", "assignee").any { fresh.json().string(it) != base.string(it) }) { conflict = fresh; return@act }
                        repo.update(board, id, fields)
                    }
                    if (current()) {
                        persist(null); closeEdit()
                        if (target == board) { put(result); selectedColumn = result.status } else board = target
                        if (create && warning.isNotBlank()) vm.notice(cantStart)
                    }
                }
            }) { Text(uiText(if (busy) "Saving…" else if (missing.isNotBlank()) "New task" else "Save")) } }, dismissButton = { Row {
                TextButton(enabled = editable, onClick = { persist(null); closeEdit() }, modifier = Modifier.testTag("kanban-discard")) { Text(uiText("Discard")) }
                TextButton(enabled = editable, onClick = ::cancelEdit) { Text(uiText("Keep draft")) }
            } })
            conflict?.let { latest -> AlertDialog(onDismissRequest = { conflict = null }, title = { Text(uiText("Task changed on the dashboard")) }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { Text(latest.title); Text(latest.body); Text(uiText("Bot: {0}").replace("{0}", label(latest.assignee))) } }, confirmButton = { TextButton(onClick = { change { it.put("base", latest.json()) }; conflict = null; error = "" }) { Text(uiText("Keep my edits")) } }, dismissButton = { TextButton(onClick = { change { it.put("title", latest.title).put("body", latest.body).put("assignee", latest.assignee).put("base", latest.json()) }; conflict = null; error = "" }) { Text(uiText("Use latest")) } }) }
        }
    }
    val openedDetail = detailTask?.card
    if (openedDetail != null && repo != null && board.isNotBlank()) key(originKey, board, openedDetail.id) {
        KanbanTaskDetailDialog(
            repo = repo, board = board, card = openedDetail, label = { label(it) },
            onDismiss = { detailTask = null },
            onRefreshBoard = { refreshFromUser() },
        )
    }
}

/** The board's one first-run hint: a line with the task-menu icon inline and a close button. */
@Composable private fun KanbanHint(text: String, onDismiss: () -> Unit) {
    val menuIcon = "menu"
    val (before, after) = text.split("{1}", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
    // TalkBack reads the icon as the menu button's own name.
    val iconName = uiText("Task actions")
    val line = buildAnnotatedString { append(before); if (text.contains("{1}")) appendInlineContent(menuIcon, iconName); append(after) }
    val icons = mapOf(menuIcon to InlineTextContent(Placeholder(1.25.em, 1.25.em, PlaceholderVerticalAlign.TextCenter)) {
        Icon(Icons.Rounded.MoreVert, null, Modifier.fillMaxSize(), tint = MaterialTheme.colorScheme.primary)
    })
    Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.medium, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth().testTag("kanban-hint")) {
        Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(line, Modifier.weight(1f).padding(vertical = 12.dp), inlineContent = icons, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
            IconButton(onClick = onDismiss, modifier = Modifier.testTag("kanban-hint-dismiss")) { Icon(Icons.Rounded.Close, uiText("Dismiss")) }
        }
    }
}

/** The empty board: what a board is (its own three main columns, To do to Done) before the shared create button adds the first task. */
@Composable private fun KanbanFirstSteps() {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        // The board before its first task: the columns a task moves through, in Hermes' own words.
        FlowRow(Modifier.testTag("kanban-flow"), horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("todo", "running", "done").forEachIndexed { index, status ->
                if (index > 0) Icon(Icons.AutoMirrored.Rounded.ArrowForward, null, Modifier.align(Alignment.CenterVertically).size(16.dp), tint = scheme.onSurfaceVariant)
                Surface(shape = MaterialTheme.shapes.small, color = if (status == "done") scheme.primaryContainer else scheme.surfaceContainerHigh, border = BorderStroke(1.dp, scheme.outlineVariant)) {
                    Text(uiText(boardStatuses.getValue(status)), Modifier.padding(horizontal = 12.dp, vertical = 8.dp), style = MaterialTheme.typography.labelLarge,
                        color = if (status == "done") scheme.onPrimaryContainer else scheme.onSurface)
                }
            }
        }
        Text(uiText("No tasks yet"), Modifier.semantics { heading() }, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        // The board shows what it does instead of explaining it: a ghost card hops To do, Running, Done once, then rests in Done.
        KanbanGhostCard()
    }
}
