@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import android.content.Context
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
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
import androidx.lifecycle.viewModelScope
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
    "Couldn't load boards. Check your connection and try again.", "Couldn't load this board. Check your connection and try again.",
    "This task no longer exists. Its saved draft was cleared.", "Add a short result before marking this task done.",
    "Couldn't update this task. Refresh the board and try again.",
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
    val saved = runCatching { JSONObject(value) }.getOrNull() ?: return JSONObject()
    // Keep drafts written by earlier versions, which stored a single task per board.
    return if (saved.has("key")) JSONObject().put(kanbanDraftKey(saved.string("id")), saved) else saved
}

internal fun kanbanDraftChanged(record: JSONObject): Boolean {
    val base = record.optJSONObject("base")
    return listOf("title", "body", "assignee").any { record.string(it) != base?.string(it).orEmpty() }
}

internal fun kanbanMissingSavedTask(record: JSONObject?, error: Throwable): Boolean =
    record?.string("id")?.isNotBlank() == true && error is ApiFailure && error.status == 404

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
    var failure by mutableStateOf("")

    /** [undoMs]: how long Undo is offered before the hand-off is sent (the screen passes Android's recommended time for the person's settings). */
    fun give(scope: CoroutineScope, card: NativeBoardCard, assignee: String, undoMs: Long = KANBAN_GIVE_UNDO_MS, assign: suspend () -> NativeBoardCard?): Boolean {
        if (pending != null || !scope.isActive) return false
        val handOff = Pending(card, assignee)
        pending = handOff
        failure = ""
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
                failure = kanbanErrorMessage(e)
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

@Composable private fun kanbanProfileLabel(profile: String, profiles: List<JSONObject>, loading: Boolean, assistantProfile: String): String = when {
    profile.isBlank() -> uiText("Unassigned")
    // The board names the assistant's own profile as the assistant, matching "Give to Beacon", whatever Hermes calls the profile.
    profile == assistantProfile && profiles.any { it.string("name") == profile } -> LocalAssistantName.current
    profiles.any { it.string("name") == profile } -> profileTitle(profile, profiles, LocalAssistantName.current, assistantProfile)
    loading -> uiText("Loading profiles…")
    else -> uiText("Unavailable profile")
}

@Composable fun KanbanScreen(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val client = vm.client
    val origin = client?.scope
    val profileCatalog = data["navigation-profiles"]
    val profileRows = profileCatalog?.rows("profiles").orEmpty()
    val profileLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    val repo = remember(client, origin?.key) { client?.let { active -> NativeBoards(active) { key, document -> vm.keepScreen(active.scope, key, document) } } }
    // The last boards and cards seen for this account open at once; the refresh below replaces them.
    val cachedChoices = remember(origin?.key) { vm.data.value[KANBAN_BOARDS_KEY]?.let { runCatching { nativeBoardChoices(it) }.getOrNull() } }
    var boards by remember(origin?.key) { mutableStateOf(cachedChoices?.first.orEmpty()) }
    var board by rememberSaveable(origin?.key) { mutableStateOf(cachedChoices?.let { (list, current) -> current.takeIf { slug -> list.any { it.slug == slug } } ?: list.firstOrNull()?.slug }.orEmpty()) }
    val handOff = remember(vm, origin, board) { origin?.takeIf { board.isNotBlank() }?.let { vm.kanbanHandOff(it, board) } }
    val savedCards = remember(origin?.key, board) {
        board.takeIf(String::isNotBlank)?.let { vm.data.value[kanbanBoardKey(it)] }
            ?.let { runCatching { nativeBoardCards(it) }.getOrNull() }
    }
    var serverCards by remember(origin?.key, board) { mutableStateOf(savedCards.orEmpty()) }
    // A saved board is already the whole screen: no skeleton, bar or disabled cards while it refreshes.
    var haveBoard by remember(origin?.key, board) { mutableStateOf(savedCards != null) }
    val cards by remember(vm, origin, board, handOff) { derivedStateOf { handOff?.overlay(serverCards) ?: serverCards } }
    var loading by remember(origin?.key, board) { mutableStateOf(savedCards == null) }
    var refreshing by remember(origin?.key, board) { mutableStateOf(false) }
    var busy by remember(origin?.key, board) { mutableStateOf(false) }
    var error by remember(origin?.key, board) { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var selectedColumn by rememberSaveable(origin?.key, board) { mutableStateOf("") }
    var draftTaskKey by rememberSaveable(origin?.key, board) { mutableStateOf("new") }
    var savedDrafts by rememberSaveable(origin?.key, board, stateSaver = Saver(
        save = { value: String -> kanbanDraftRecords(value).optJSONObject(draftTaskKey)?.let { JSONObject().put(draftTaskKey, it).toString() }.orEmpty() },
        restore = { it },
    )) { mutableStateOf("") }
    val records = kanbanDraftRecords(savedDrafts)
    val draft = records.optJSONObject(draftTaskKey)?.toString().orEmpty()
    var editing by rememberSaveable(origin?.key, board) { mutableStateOf(false) }
    var confirm by remember(origin?.key, board) { mutableStateOf<Pair<NativeBoardCard, String>?>(null) }
    var conflict by remember(origin?.key, board) { mutableStateOf<NativeBoardCard?>(null) }
    val latestBoard by rememberUpdatedState(board)
    val scope = rememberCoroutineScope()
    val draftSaveFailed = uiText("This task draft could not be saved on the phone")
    val draftReadFailed = uiText("Couldn't read the saved draft. It stays on this phone.")
    val movedTo = uiText("Moved to {0}")
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val assistantName = LocalAssistantName.current
    // Hand-offs go to the assistant's own profile, and are offered only once this Hermes lists it.
    val assistant = kanbanAssistantAssignee(preferences.assistantProfile, profileRows)
    val givenTo = uiText("Given to {0}").replace("{0}", assistantName)
    val taskAdded = uiText("Task added")
    val taskDeleted = uiText("Task deleted")
    val cantStart = uiText("Hermes can't start tasks right now.")
    val finished = uiText("Finished: {0}")
    @Composable fun label(profile: String) = kanbanProfileLabel(profile, profileRows, profileLoading, preferences.assistantProfile)
    val context = LocalContext.current
    val hintPrefs = remember(context) { context.getSharedPreferences(KANBAN_HINT_PREFS, Context.MODE_PRIVATE) }
    val hintKey = origin?.let(::kanbanHintKey).orEmpty()
    var hintDismissed by remember(hintKey) { mutableStateOf(hintKey.isBlank() || hintPrefs.getBoolean(hintKey, false)) }
    fun retireHint() { if (!hintDismissed) { hintDismissed = true; hintPrefs.edit().putBoolean(hintKey, true).apply() } }
    // Counts saves and moves, so a background read that started before one never puts the older board back.
    var mutations by remember(origin?.key, board) { mutableIntStateOf(0) }
    val undoHost = remember(origin, board) { SnackbarHostState() }
    val undoLabel = uiText("Undo")
    val undoable = handOff?.pending?.takeUnless { it.sending }
    LaunchedEffect(undoHost, undoable) {
        if (undoable != null && undoHost.showSnackbar(givenTo, undoLabel, duration = SnackbarDuration.Indefinite) == SnackbarResult.ActionPerformed)
            handOff?.undo(undoable)
    }
    val draftLock = remember(origin?.key, board) { Mutex() }
    val draftKind = "kanban-draft:$board"
    fun current(requestedBoard: String? = null) = client != null && vm.client === client && vm.client?.scope == origin && vm.ui.value.profile == ui.profile && (requestedBoard == null || latestBoard == requestedBoard)
    fun persist(value: String) {
        val updated = kanbanDraftRecords(savedDrafts)
        if (value.isBlank()) updated.remove(draftTaskKey) else updated.put(draftTaskKey, JSONObject(value))
        savedDrafts = if (updated.length() == 0) "" else updated.toString()
        val snapshot = savedDrafts
        if (origin != null && board.isNotBlank()) vm.viewModelScope.launch {
            draftLock.withLock { try {
                if (snapshot.isBlank()) vm.app.cache.delete(origin, draftKind) else vm.app.cache.write(origin, draftKind, snapshot, protected = true)
            } catch (e: Exception) { if (e is CancellationException) throw e; if (current()) vm.notice(draftSaveFailed) } }
        }
    }
    suspend fun refresh() {
        if (repo == null || refreshing) return
        refreshing = true
        try {
            handOff?.failure = ""
            if (board.isBlank()) {
                loading = true; error = ""
                try {
                    val choices = repo.choices()
                    if (current()) { boards = choices.first; board = choices.second.takeIf { candidate -> boards.any { it.slug == candidate } } ?: boards.firstOrNull()?.slug.orEmpty() }
                } catch (e: Exception) { if (e is CancellationException) throw e; if (current()) error = "Couldn't load boards. Check your connection and try again." }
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
            catch (e: Exception) { if (e is CancellationException) throw e; if (current(requestedBoard)) error = "Couldn't load this board. Check your connection and try again." }
            finally { if (!quiet && current(requestedBoard)) loading = false }
        } finally { refreshing = false }
    }
    LaunchedEffect(ui.origin, ui.owner, ui.connected) { if (ui.connected) vm.ensureLoaded("navigation-profiles", "/api/profiles") }
    // The board read starts first; the list below only feeds the switcher and must not hold it up.
    LaunchedEffect(client, origin?.key, board) {
        if (origin != null && board.isNotBlank()) refresh()
    }
    LaunchedEffect(client, origin?.key) {
        try {
            val result = repo?.choices() ?: return@LaunchedEffect
            if (current()) { boards = result.first; if (boards.none { it.slug == board }) board = result.second.takeIf { choice -> boards.any { it.slug == choice } } ?: boards.firstOrNull()?.slug.orEmpty(); if (board.isBlank()) loading = false }
        } catch (e: Exception) { if (e is CancellationException) throw e; if (current() && board.isBlank()) { error = "Couldn't load boards. Check your connection and try again."; loading = false } }
    }
    LaunchedEffect(client, origin?.key, board) {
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
    fun act(action: suspend () -> Unit) {
        if (!current() || busy || loading) return
        val requestedBoard = board
        busy = true; error = ""; mutations++
        handOff?.failure = ""
        scope.launch { try { if (current(requestedBoard)) action() } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (current(requestedBoard)) {
                val missingSavedTask = editing && kanbanMissingSavedTask(runCatching { JSONObject(draft) }.getOrNull(), e)
                if (missingSavedTask) { persist(""); editing = false; conflict = null }
                error = if (missingSavedTask) "This task no longer exists. Its saved draft was cleared." else kanbanErrorMessage(e)
            }
        } finally { if (current(requestedBoard)) busy = false } }
    }
    fun put(card: NativeBoardCard) {
        handOff?.forget(card.id)
        serverCards = serverCards.filterNot { it.id == card.id } + card
    }
    fun move(card: NativeBoardCard, target: String, notice: String) = act {
        val changed = repo!!.update(board, card.id, boardMoveFields(target))
        if (current()) { put(changed); selectedColumn = changed.status; retireHint(); vm.notice(notice) }
    }
    fun give(card: NativeBoardCard) {
        if (handOff == null || origin == null || !current() || busy || loading || !kanbanCanGive(card, assistant)) return
        val requestedBoard = board
        // WCAG 2.2.1: a person who asked Android for more time to act gets it (5 s otherwise).
        val undoMs = context.getSystemService(AccessibilityManager::class.java)
            ?.getRecommendedTimeoutMillis(KANBAN_GIVE_UNDO_MS.toInt(), AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT)?.toLong() ?: KANBAN_GIVE_UNDO_MS
        val accepted = handOff.give(vm.viewModelScope, card, assistant, undoMs) {
            vm.client?.takeIf { it.scope.sameAccount(origin) }
                ?.let { NativeBoards(it).update(requestedBoard, card.id, json("assignee" to assistant)) }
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
            if (assignee.isNotBlank()) persist(saved.copy().put("assignee", assignee).toString())
            editing = true; return
        }
        val requestedBoard = board
        act {
            val fresh = card?.let { repo!!.detail(requestedBoard, it.id) }
            // A new task's base holds its preset assignee, so closing it untouched still leaves no draft behind.
            if (current(requestedBoard)) { persist(json("id" to fresh?.id.orEmpty(), "title" to fresh?.title.orEmpty(), "body" to fresh?.body.orEmpty(), "assignee" to (fresh?.assignee ?: assignee), "key" to UUID.randomUUID().toString(), "base" to (fresh?.json() ?: json("assignee" to assignee))).toString()); editing = true }
        }
    }
    // While a bot may be moving a task, the open board reads Hermes again on its own, quietly: no bar, no blocked buttons.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val live = kanbanBoardLive(cards)
    LaunchedEffect(repo, board, live) {
        if (repo == null || board.isBlank() || !live) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(KANBAN_LIVE_POLL_MS)
                if (busy || loading || refreshing || editing || confirm != null || handOff?.pending != null) continue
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
    Column(Modifier.fillMaxSize().testTag("kanban-screen")) {
        Header(uiText("Kanban"), menu = LocalOpenNavigationMenu.current) {
            IconButton(onClick = { scope.launch { refresh() } }, enabled = !loading && !busy && !refreshing) { Icon(Icons.Rounded.Refresh, uiText("Refresh board")) }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            // One board needs no switcher (Hermes starts every install with one); with more, the pill reads as the board picker.
            if (boards.size > 1) Box { OutlinedButton(onClick = { menu = true }, enabled = !busy, modifier = Modifier.heightIn(min = 48.dp)) { Icon(Icons.Rounded.ViewKanban, null, Modifier.padding(end = 8.dp).size(18.dp)); Text(boards.firstOrNull { it.slug == board }?.name ?: uiText("Choose board")); Icon(Icons.Rounded.ExpandMore, null) }; GlassDropdownMenu(menu, { menu = false }) { boards.forEach { choice -> DropdownMenuItem({ Text(choice.name) }, { menu = false; editing = false; board = choice.slug }) } } }
            Spacer(Modifier.weight(1f)); if (cards.isNotEmpty()) Text(uiText(if (cards.size == 1) "1 task" else "{0} tasks").replace("{0}", "${cards.size}"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (records.length() > 0 && !editing) OutlinedButton(onClick = { if (!records.has(draftTaskKey)) draftTaskKey = records.keys().next(); editing = true }, enabled = !busy && !loading, modifier = Modifier.padding(horizontal = 16.dp).heightIn(min = 48.dp)) { Icon(Icons.Rounded.EditNote, null); Text(uiText("Continue saved task draft"), Modifier.padding(start = 8.dp)) }
        val boardError = error.ifBlank { handOff?.failure.orEmpty() }
        if (boardError.isNotBlank()) Glass(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) { SettingsErrorRow(uiText(boardError), { if (!loading && !busy) scope.launch { refresh() } }, uiText("Retry"), retryTestTag = "kanban-retry") }
        if (kanbanHintShown(hintDismissed, cards)) KanbanHint(uiText(if (assistant.isNotBlank()) "Tap {1} on a task to move it or give it to {0}." else "Tap {1} on a task to move it.").replace("{0}", assistantName), ::retireHint)
        // Cards already shown: a thin bar while the board refreshes or a move is saved; the skeleton is for the first read only.
        if (busy || loading && cards.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
        if (!loading && board.isBlank() && error.isBlank()) EmptyState(uiText("No boards yet"), uiText("Create a board in the Hermes dashboard."), Icons.Rounded.ViewKanban)
        val shownStatuses = kanbanShownStatuses(cards)
        val visibleColumn = selectedColumn.takeIf { it in shownStatuses } ?: cards.firstOrNull { it.status in shownStatuses }?.status ?: "todo"
        val emptyBoard = !loading && board.isNotBlank() && cards.isEmpty() && boardError.isBlank()
        if (loading && cards.isEmpty() && boardError.isBlank()) Glass(Modifier.padding(16.dp).testTag("kanban-skeleton")) { SettingsSkeletonRows(3) }
        else if (emptyBoard) Box(Modifier.weight(1f).fillMaxWidth().testTag("kanban-empty"), contentAlignment = Alignment.Center) {
            KanbanFirstSteps(assistantName, offerGive = assistant.isNotBlank() || profileLoading, giveReady = assistant.isNotBlank(), enabled = !busy && !loading,
                onGive = { edit(null, assistant) }, onAdd = { edit(null) })
        }
        else if (board.isNotBlank()) BoxWithConstraints(Modifier.weight(1f)) {
            val expanded = maxWidth >= 720.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val laterTaskCount = if (expanded) kanbanLaterColumnTaskCount(cards, shownStatuses) else 0
            @Composable fun column(status: String, modifier: Modifier, header: Boolean) {
                val rows = cards.filter { it.status == status }
                Column(modifier) {
                    if (header) Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) { Text(uiText(boardStatuses.getValue(status)), style = MaterialTheme.typography.titleSmall); if (rows.isNotEmpty()) SettingsBadge(rows.size.toString()) }
                    // The bottom inset keeps the last card's menu clear of the Add task button.
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (rows.isEmpty() && !loading) item { Text(uiText("No tasks here"), Modifier.fillMaxWidth().padding(32.dp), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
                        items(rows, key = { it.id }) { card ->
                            var moving by remember(card.id) { mutableStateOf(false) }
                            val beingGiven = handOff?.pending?.card?.id == card.id
                            Surface(onClick = { edit(card) }, enabled = !busy && !loading && !beingGiven, shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainer, modifier = Modifier.testTag("kanban-edit:${card.id}")) {
                                Row(Modifier.fillMaxWidth().padding(start = 14.dp, top = 14.dp, bottom = 14.dp, end = 4.dp), verticalAlignment = Alignment.Top) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Text(card.title, style = MaterialTheme.typography.titleMedium)
                                        if (card.body.isNotBlank()) Text(card.body, maxLines = 4, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                        Text(label(card.assignee), style = MaterialTheme.typography.labelMedium, color = if (card.assignee.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary)
                                        if (card.summary.isNotBlank()) Text(card.summary, style = MaterialTheme.typography.bodySmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                    }
                                    Box {
                                        IconButton(onClick = { moving = true }, enabled = !busy && !beingGiven) { Icon(Icons.Rounded.MoreVert, uiText("Task actions")) }
                                        GlassDropdownMenu(moving, { moving = false }) {
                                            if (kanbanCanGive(card, assistant)) {
                                                DropdownMenuItem({ Text(uiText("Give to {0}").replace("{0}", assistantName)) }, { moving = false; give(card) },
                                                    enabled = !loading && !busy && handOff?.pending == null, leadingIcon = { BeaconMark(size = 20.dp) })
                                                HorizontalDivider()
                                            }
                                            boardStatuses.filterKeys { it != card.status && it != "running" }.forEach { (target, label) ->
                                                val destination = uiText(label)
                                                DropdownMenuItem({ Text(uiText("Move to {0}").replace("{0}", destination)) }, { moving = false; error = ""; if (target == "done" || target == "ready" || card.status == "running") confirm = card to target else move(card, target, movedTo.replace("{0}", destination)) })
                                            }
                                            HorizontalDivider()
                                            DropdownMenuItem({ Text(uiText("Delete"), color = MaterialTheme.colorScheme.error) }, { moving = false; error = ""; confirm = card to "delete" })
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
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState())) { shownStatuses.forEach { status -> column(status, Modifier.width(300.dp).fillMaxHeight(), header = true) } }
            }
            else Column { key(shownStatuses) { ScrollableTabRow(selectedTabIndex = shownStatuses.indexOf(visibleColumn), edgePadding = 8.dp) { shownStatuses.forEach { status ->
                val count = cards.count { it.status == status }
                // The open tab reads at full strength, the others stay quiet; a count only where there is something to count.
                Tab(selected = visibleColumn == status, onClick = { selectedColumn = status }, selectedContentColor = MaterialTheme.colorScheme.onSurface, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("kanban-tab:$status"), text = { Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(uiText(boardStatuses.getValue(status)), maxLines = 1)
                        if (count > 0) SettingsBadge(count.toString(), testTag = "kanban-count:$status")
                    } })
            } } }; column(visibleColumn, Modifier.weight(1f), header = false) }
            val addLabel = uiText("Add task")
            ExtendedFloatingActionButton(onClick = { edit(null) }, modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp).heightIn(min = 56.dp).testTag("kanban-new-task"),
                icon = { Icon(Icons.Rounded.Add, null) }, text = { Text(addLabel) })
            SnackbarHost(undoHost, Modifier.align(Alignment.BottomCenter).padding(bottom = 80.dp).testTag("kanban-undo")) { BeaconSnackbar(it) }
        }
    }
    confirm?.let { (card, destination) ->
        var completionResult by remember(card.id, destination) { mutableStateOf("") }
        val destinationLabel = boardStatuses[destination]?.let { uiText(it) }.orEmpty()
        AlertDialog(
            onDismissRequest = { if (!busy) { confirm = null; error = "" } },
            title = { Text(if (destination == "delete") uiText("Delete task?") else uiText("Move to {0}?").replace("{0}", destinationLabel)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(card.title, style = MaterialTheme.typography.titleMedium)
                when (destination) {
                    "delete" -> {}
                    "ready" -> Text(uiText("An assigned bot may start this task."))
                    "done" -> Text(uiText("Add a short result before marking this task done."))
                }
                if (destination == "done") OutlinedTextField(completionResult, { completionResult = it }, label = { Text(uiText("Result")) }, minLines = 2, maxLines = 3, modifier = Modifier.fillMaxWidth().testTag("kanban-completion-result"), enabled = !busy)
                if (destination != "delete" && card.status == "running") Text(uiText("A bot is working on this task. Change it anyway?"), color = MaterialTheme.colorScheme.error)
                if (error.isNotBlank()) Text(uiText(error), color = MaterialTheme.colorScheme.error)
            } },
            confirmButton = {
                TextButton(
                    enabled = !busy && (destination != "done" || completionResult.isNotBlank()),
                    onClick = { act {
                        if (destination == "delete") {
                            repo!!.delete(board, card.id)
                            if (current()) { handOff?.forget(card.id); serverCards = serverCards.filterNot { it.id == card.id }; vm.notice(taskDeleted) }
                        } else {
                            val fields = if (destination == "done") kanbanCompletionFields(completionResult) else boardMoveFields(destination)
                            val changed = repo!!.update(board, card.id, fields)
                            if (current()) { put(changed); selectedColumn = changed.status; retireHint(); vm.notice(movedTo.replace("{0}", destinationLabel)) }
                        }
                        if (current()) confirm = null
                    } },
                ) { Text(uiText(if (destination == "delete") "Delete" else "Move")) }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { confirm = null; error = "" }) { Text(uiText("Cancel")) } },
        )
    }
    if (editing && draft.isNotBlank()) {
        val record = runCatching { JSONObject(draft) }.getOrNull()
        if (record != null) {
            val editable = !busy && !loading
            var profileMenu by remember(record.string("key")) { mutableStateOf(false) }
            fun change(key: String, value: String) { persist(record.copy().put(key, value).toString()) }
            fun cancelEdit() { if (!kanbanDraftChanged(record)) persist(""); editing = false; error = ""; conflict = null }
            BackHandler { if (editable) cancelEdit() }
            AlertDialog(onDismissRequest = { if (editable) cancelEdit() }, title = { Text(uiText(if (record.string("id").isBlank()) "New task" else "Edit task")) }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(record.string("title"), { change("title", it.take(160)) }, label = { Text(uiText("Title")) }, modifier = Modifier.fillMaxWidth().testTag("kanban-title"), enabled = editable)
                OutlinedTextField(record.string("body"), { change("body", it.take(16_000)) }, label = { Text(uiText("Description")) }, minLines = 3, maxLines = 7, modifier = Modifier.fillMaxWidth(), enabled = editable)
                // An opened task shows what came of it (the worker's latest result), not only fields to edit.
                cards.firstOrNull { it.id == record.string("id") }?.summary?.takeIf(String::isNotBlank)?.let { result ->
                    Column(Modifier.fillMaxWidth().testTag("kanban-result"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(uiText("Result"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(result, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Box(Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = { profileMenu = true }, enabled = editable, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text(uiText("Bot profile: {0}").replace("{0}", label(record.string("assignee"))), Modifier.weight(1f))
                        Icon(Icons.Rounded.ExpandMore, null)
                    }
                    GlassDropdownMenu(profileMenu, { profileMenu = false }) {
                        DropdownMenuItem(text = { Text(uiText("Unassigned")) }, onClick = { profileMenu = false; change("assignee", "") })
                        when {
                            profileCatalog == null || profileCatalog.optBoolean("_loading") -> DropdownMenuItem(text = { Text(uiText("Loading profiles…")) }, onClick = {}, enabled = false)
                            profileCatalog.string("_error").isNotBlank() -> DropdownMenuItem(text = { Text(uiText("Profiles unavailable")) }, onClick = {}, enabled = false)
                            else -> profileRows.forEach { profile ->
                                val name = profile.string("name")
                                if (name.isNotBlank()) DropdownMenuItem(text = { Text(label(name)) }, onClick = { profileMenu = false; change("assignee", name) })
                            }
                        }
                    }
                }
                if (error.isNotBlank()) Text(uiText(error), color = MaterialTheme.colorScheme.error)
            } }, confirmButton = { TextButton(enabled = editable && record.string("title").isNotBlank(), onClick = { act {
                val fields = boardTaskFields(record.string("title"), record.string("body"), record.string("assignee"))
                val id = record.string("id")
                var warning = ""
                val result = if (id.isBlank()) repo!!.create(board, fields, record.getString("key")).let { (task, note) -> warning = note; task } else {
                    val fresh = repo!!.detail(board, id)
                    val base = record.optJSONObject("base")
                    if (base == null || listOf("title", "body", "assignee").any { fresh.json().string(it) != base.string(it) }) { conflict = fresh; error("This task changed. Review the latest version before saving.") }
                    repo.update(board, id, fields)
                }
                if (current()) {
                    put(result); selectedColumn = result.status; persist(""); editing = false
                    // Hermes warns when an assigned task has no dispatcher to start it; say so rather than promise work.
                    if (id.isBlank()) vm.notice(if (warning.isBlank()) taskAdded else cantStart)
                }
            } }) { Text(uiText(if (busy) "Saving…" else "Save")) } }, dismissButton = { Row {
                TextButton(enabled = editable, onClick = { persist(""); editing = false; error = ""; conflict = null }, modifier = Modifier.testTag("kanban-discard")) { Text(uiText("Discard")) }
                TextButton(enabled = editable, onClick = ::cancelEdit) { Text(uiText("Keep draft")) }
            } })
            conflict?.let { latest -> AlertDialog(onDismissRequest = { conflict = null }, title = { Text(uiText("Task changed on the dashboard")) }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { Text(latest.title); Text(latest.body); Text(uiText("Bot: {0}").replace("{0}", label(latest.assignee))) } }, confirmButton = { TextButton(onClick = { persist(record.copy().put("base", latest.json()).toString()); conflict = null; error = "" }) { Text(uiText("Keep my edits")) } }, dismissButton = { TextButton(onClick = { persist(record.copy().put("title", latest.title).put("body", latest.body).put("assignee", latest.assignee).put("base", latest.json()).toString()); conflict = null; error = "" }) { Text(uiText("Use latest")) } }) }
        }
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

/**
 * The empty board: what a board is (its own three main columns, To do to Done) and the first steps, with buttons that do them.
 * [offerGive] shows the hand-off path (the assistant's profile is listed, or the profile list is still loading); [giveReady] enables it.
 */
@Composable private fun KanbanFirstSteps(assistantName: String, offerGive: Boolean, giveReady: Boolean, enabled: Boolean, onGive: () -> Unit, onAdd: () -> Unit) {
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
        Text(uiText("Tasks move across the board until they're done."), style = MaterialTheme.typography.bodyLarge, color = scheme.onSurfaceVariant, textAlign = TextAlign.Center)
        if (offerGive) Glass(Modifier.widthIn(max = 420.dp).fillMaxWidth().testTag("kanban-steps")) {
            Column(Modifier.padding(vertical = 8.dp)) {
                listOf(uiText("Add a task"), uiText("Give to {0}").replace("{0}", assistantName), uiText("{0} works on it").replace("{0}", assistantName)).forEachIndexed { index, step ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(28.dp).background(scheme.primaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                            Text("${index + 1}", style = MaterialTheme.typography.labelLarge, color = scheme.onPrimaryContainer)
                        }
                        Text(step, Modifier.padding(start = 14.dp), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        }
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val add = @Composable { Text(uiText("Add task")) }
            if (offerGive) {
                Button(onClick = onGive, enabled = enabled && giveReady, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("kanban-give-first")) {
                    Icon(androidx.compose.ui.res.painterResource(dev.hermes.android.R.drawable.ic_beacon), null, Modifier.size(20.dp)); Text(uiText("Give {0} a task").replace("{0}", assistantName), Modifier.padding(start = 8.dp))
                }
                OutlinedButton(onClick = onAdd, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("kanban-add-first")) { add() }
            } else Button(onClick = onAdd, enabled = enabled, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("kanban-add-first")) { add() }
        }
    }
}
