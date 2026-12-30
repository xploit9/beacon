@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.data.NativeMemoryDocument
import dev.hermes.android.data.NativeMemoryState
import dev.hermes.android.data.WaitingChange
import dev.hermes.android.data.memoryEntries
import dev.hermes.android.data.memoryDeleteNote
import dev.hermes.android.data.memoryReplaceNote
import dev.hermes.android.data.storedMemoryEntries
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs

/** Lines a note's body shows before it folds; a longer one opens on tap. */
internal const val MemoryNoteBodyLines = 2

/** How long the page waits for the asked note's card to reach the list before it stays where it is (row 422). */
private const val MemoryNoteWaitMs = 2_000L

/** How full a memory document is. Idea 379: from 80% the page says so, and at 100% Hermes stops adding notes. */
internal enum class MemoryFill { Room, AlmostFull, Full }

/** The fill at which the page, and the hub row, start saying "Almost full" (4/5 of the document's own limit). */
internal const val MemoryAlmostFull = 0.8f

internal fun memoryFill(length: Int, limit: Int): MemoryFill = when {
    limit <= 0 -> MemoryFill.Room
    length >= limit -> MemoryFill.Full
    length * 5 >= limit * 4 -> MemoryFill.AlmostFull
    else -> MemoryFill.Room
}

/** The document's fill as 0..1, for the kit's ring; a limit Hermes did not send draws no fill. */
internal fun memoryFraction(length: Int, limit: Int): Float = if (limit <= 0) 0f else (length.toFloat() / limit).coerceIn(0f, 1f)

/**
 * 386: the row that opens the Memory page — the profile page's "For this profile › Memory" — draws the page's own ring, and only
 * from 80%: a quiet row says nothing about a document with room left. The fullest enabled document decides, because that is the
 * one Hermes will stop adding to first.
 */
internal fun memoryRowFill(state: NativeMemoryState): Float? =
    state.documents.filter { it.enabled }.map { memoryFraction(it.content.length, it.limit) }.maxOrNull()?.takeIf { it >= MemoryAlmostFull }

/** 386: the ring itself, on the row that opens the page: a state, not a second label. */
@Composable internal fun MemoryRing(fill: Float) = Box(Modifier.testTag("settings-row-memory-ring")) { BeaconRing(value = fill, size = 18.dp) }

/**
 * A `settings:memory` screen as the page reads it: Hermes' status and its note documents under [key], the scope the page was
 * bound to. Null when the saved copy is not one this build reads, so a row draws nothing rather than an empty fill.
 */
internal fun savedMemoryState(saved: org.json.JSONObject?, key: String): NativeMemoryState? =
    saved?.let { runCatching { NativeMemoryState.parse(key, it.getJSONObject("status"), it.getJSONObject("notes")) }.getOrNull() }

/** The length counter is only worth showing when the limit is close: from 80% of it on. */
internal fun memoryCounterVisible(length: Int, limit: Int): Boolean = limit > 0 && length * 5 >= limit * 4

/**
 * Idea 378: a note's own first line is its title, with any heading marks taken off, so a page of notes reads as a list of
 * titled cards instead of one grey block repeated. A note whose first line is blank keeps the first line it has.
 */
internal fun noteTitle(entry: String): String {
    val line = entry.trim().lines().firstOrNull { it.isNotBlank() }.orEmpty().trim().trimStart('#').trim()
    return line.ifBlank { entry.trim() }
}

/** What is left of the note after its title line: the part the card folds. */
internal fun noteBody(entry: String): String {
    val lines = entry.trim().lines()
    val first = lines.indexOfFirst { it.isNotBlank() }
    if (first < 0) return ""
    return lines.drop(first + 1).joinToString("\n").trim()
}

/** The digest the phone caches a note under, so "New since your last visit" survives a restart without asking Hermes. Hermes on Windows stores CRLF and fingerprints LF. */
internal fun noteDigest(entry: String): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(entry.trim().replace("\r\n", "\n").toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

/** Which notes have no cached digest yet: those are the ones added since the last visit. */
internal fun newNoteIndices(entries: List<String>, seen: Set<String>): Set<Int> =
    entries.indices.filterTo(mutableSetOf()) { noteDigest(entries[it]) !in seen }

/**
 * Which cards wear the New dot. A document this phone holds no digests for is the baseline, not a document whose every note
 * is new: the first visit after the update (a new profile, a failed cache read) records the digests and dots nothing, or all
 * thirty of the owner's notes would say New at once.
 */
internal fun unseenNoteIndices(entries: List<String>, stored: Set<String>?): Set<Int> =
    if (stored == null) emptySet() else newNoteIndices(entries, stored)

/** The "Off for new chats" pill follows the open tab: the settings read's switch speaks for agent notes only, and only
 * once it loaded, so the About you tab keeps its own document's user_profile_enabled flag. */
internal fun memoryOffForNewChats(target: String, enabled: Boolean, memoryEnabled: Boolean?): Boolean =
    !(if (target == "memory" && memoryEnabled != null) memoryEnabled else enabled)

/** A tab says how many notes its document holds, so the two are comparable at a glance (idea 378). */
@Composable internal fun memoryTabLabel(document: NativeMemoryDocument): String =
    "${uiText(document.title)} ${memoryEntries(document.content).size}"

/** A "New" dot has done its job once the note has been on screen this long. */
internal const val MemoryNewDotMs = 1_200L

/**
 * The document and place of the note Hermes calls "memory:<memory|profile>:<place>:<start of its digest>", where a profile's
 * place is global past the agent notes. The indexed copy wins when its digest matches; a stale place still names its note by
 * a unique digest, else the document opens with no note selected (place -1).
 */
internal fun askedNote(documents: List<NativeMemoryDocument>, asked: String): Pair<String, Int>? {
    val id = asked.split(':').takeIf { it.size == 4 } ?: return null
    val profile = id[1] == "profile"
    val document = documents.firstOrNull { it.target == if (profile) "user" else "memory" } ?: return null
    val entries = storedMemoryEntries(document.content)
    val offset = if (profile) documents.firstOrNull { it.target == "memory" }?.let { memoryEntries(it.content).size } ?: 0 else 0
    val index = id[2].toIntOrNull()?.minus(offset) ?: -1
    val fingerprint = id[3]
    fun matches(place: Int) = place in entries.indices && noteDigest(entries[place]).startsWith(fingerprint)
    if (matches(index)) return document.target to index
    return document.target to (entries.indices.filter(::matches).singleOrNull() ?: -1)
}

/** Body only: the shell owns navigation, profile scope, drafts and safe-area insets. */
@Composable fun NativeMemoryScreen(
    state: NativeMemoryState,
    onEdit: (String) -> Unit,
    onDraft: (String) -> Unit,
    onSave: () -> Unit,
    onCancel: () -> Unit,
    onRetry: (() -> Unit)? = null,
    renderNotes: @Composable (String) -> Unit = {
        val maxLines = LocalMarkdownMaxLines.current
        val cut = LocalMarkdownCut.current
        SelectionContainer { Text(it, style = MaterialTheme.typography.bodyLarge.contentDirection(), maxLines = maxLines, overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis, onTextLayout = { layout -> if (layout.hasVisualOverflow) cut() }) }
    },
    readOnly: Boolean = false,
    /** 372: the writes Hermes is holding for this profile, the decisions taken on this visit, and what Hermes said it did. */
    waiting: List<WaitingChange> = emptyList(), decided: Map<String, Boolean> = emptyMap(), answers: Map<String, String> = emptyMap(),
    onDecide: (WaitingChange, Boolean) -> Unit = { _, _ -> },
    /** 378: the digests the phone has already shown, and the report of the ones it has just shown. */
    onSeen: (String, Set<String>) -> Unit = { _, _ -> },
    /** The profile's saved memory switch, when loaded: the page keeps the old off-for-new-chats pill only when that value is off. */
    memoryEnabled: Boolean? = null,
    hermesSettings: (@Composable () -> Unit)? = null,
    /** 372: Hermes' reason for each waiting change it would not apply or discard. */
    refused: Map<String, String> = emptyMap(),
    /** The note to open at, see [askedNote]. */
    asked: String = "",
    /** Whether the owner already touched the open note's page: a rebuilt window keeps the page where they left it. */
    askedTouched: Boolean = false,
    /** Told once when the owner first drags, edits, deletes or taps on the asked note's page. */
    onAskedTouched: () -> Unit = {},
    waitingLoading: Boolean = false,
    running: Set<String> = emptySet(),
) {
    var selected by rememberSaveable(state.scope) { mutableStateOf("memory") }
    val wanted = remember(state.scope, asked, state.documents) { askedNote(state.documents, asked) }
    val list = rememberLazyListState()
    val margin = with(LocalDensity.current) { 12.dp.toPx() }
    var attached by remember(state.scope, asked) { mutableStateOf<Pair<String, Int>?>(null) }
    var touched by remember(state.scope, asked) { mutableStateOf(askedTouched) }
    // 422: where the asked note and the page's own top last laid out. The top, not a rectangle as high as the page: nothing below the
    // last note can scroll that far, so such a request cannot be satisfied there.
    val tops = remember(state.scope, asked) { floatArrayOf(Float.NaN, 0f) }
    // A press while the notes are still being read is not a touch: the asked note is not on the page yet.
    fun touch() { if (wanted != null && !touched) { touched = true; onAskedTouched() } }
    LaunchedEffect(state.scope, asked, wanted, touched) {
        if (touched) return@LaunchedEffect
        val target = wanted ?: return@LaunchedEffect
        val (document, place) = target
        selected = document
        if (place < 0) return@LaunchedEffect
        withFrameNanos { }
        // The notes may stand below the fold, not composed yet; only the service row follows them.
        list.scrollToItem((list.layoutInfo.totalItemsCount - 2).coerceAtLeast(0))
        // A saved copy can resolve another place, and a fresh answer can land before the note's card is in the list.
        withTimeoutOrNull(MemoryNoteWaitMs) { snapshotFlow { attached }.first { it == target } } ?: return@LaunchedEffect
        if (touched) return@LaunchedEffect
        // The notes' words are read off this thread and push the note down after its first layout, so its top is brought back each frame until the
        // wait is over; a touch or any other scroll ends it. A note near the end stops at the page's end.
        withTimeoutOrNull(MemoryNoteWaitMs) {
            while (true) {
                withFrameNanos { }
                if (list.isScrollInProgress) break
                val away = tops[0] - tops[1] - margin
                if (abs(away) > 1f) list.dispatchRawDelta(away)
            }
        }
    }
    var explanation by rememberSaveable(state.scope) { mutableStateOf(false) }
    val target = state.editing.ifBlank { selected }
    val current = state.documents.firstOrNull { it.target == target } ?: state.documents.firstOrNull()
    var editingNote by rememberSaveable(current?.target) { mutableIntStateOf(-1) }
    // A save in flight has no open editor but keeps the note's place, so a refusal opens it again with the typed words (372).
    LaunchedEffect(state.editing, state.saving) { if (state.editing.isBlank() && !state.saving) editingNote = -1 }
    var undoDelete by remember(current?.target) { mutableStateOf<Pair<String, List<String>>?>(null) }
    val noteOpen = state.editing == current?.target && editingNote >= 0
    // 328: a note Hermes writes while the page is up, or since the saved copy it opened with, gets the learned moment; his own saves don't.
    val noteIds = remember(state.documents) { state.documents.flatMap { document -> memoryEntries(document.content).map { "${document.target}:$it" } } }
    val arrivals = remember(state.scope) { Arrivals() }.also { it.see(noteIds, own = state.saving || state.editing.isNotBlank()) }
    // A background read keeps the notes and their Edit action usable; a save or an open draft still blocks them.
    val canEdit = state.editing.isBlank() && !state.saving && !readOnly
    // Notes already loaded stay on screen while a refresh or save runs; the thin bar is the only sign of it.
    SettingsList(modifier = Modifier.pointerInput(state.scope, asked, wanted != null) {
        awaitPointerEventScope {
            while (true) {
                if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Press) touch()
            }
        }
    }.onGloballyPositioned { tops[1] = it.positionInRoot().y },
        refreshing = (state.loading && state.documents.isNotEmpty()) || state.saving, testTag = "memory-page", state = list) {
        if (hermesSettings != null) item(key = "memory-page-settings") { hermesSettings() }
        // 372: what Hermes is holding sits above the notes, as the same cards the chat draws.
        if ((waitingLoading || waiting.isNotEmpty()) && state.editing.isBlank()) item(key = "waiting") { WaitingForYou(waiting, decided, state.saving || readOnly, onDecide, answers, refused, waitingLoading, running) }
        if (state.documents.isNotEmpty()) item(key = "tabs") {
            val ids = state.documents.map { it.target }
            val labels = state.documents.map { memoryTabLabel(it) }
            val tags = state.documents.associate { it.target to "memory-tab-${it.target}" }
            val enabled = state.editing.isBlank() && !state.saving
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (settingsSegmentsFit(widestLabelWidth(labels, MaterialTheme.typography.labelLarge), ids.size, maxWidth)) {
                    SegmentedChoice("memory", current?.target.orEmpty(), ids, labels, { touch(); selected = it }, enabled = enabled, testTags = tags)
                } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ids.forEachIndexed { index, id ->
                        FilterChip(selected = current?.target == id, onClick = { if (current?.target != id) { touch(); selected = id } }, enabled = enabled, label = { Text(labels[index]) },
                            leadingIcon = if (current?.target == id) ({ Icon(Icons.Rounded.Check, null, Modifier.size(FilterChipDefaults.IconSize)) }) else null,
                            modifier = Modifier.heightIn(min = 48.dp).testTag(tags.getValue(id)))
                    }
                }
            }
        }
        val recallNotReady = !state.loading && state.provider.isNotBlank() && !state.providerReady
        val off = current != null && memoryOffForNewChats(current.target, current.enabled, memoryEnabled)
        // Idea 379: a document at 80% of its limit says so, open tab or not, and a tap opens it; at 100% Hermes stops adding.
        val nearly = state.documents.filter { it.enabled || it.target == current?.target }.mapNotNull { document ->
            val length = if (state.editing == document.target) state.draft.length else document.content.length
            memoryFill(length, document.limit).takeIf { it != MemoryFill.Room }?.let { Triple(document, length, it) }
        }
        if (recallNotReady || off || nearly.isNotEmpty() || state.message.isNotBlank()) item(key = "status") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (recallNotReady) SettingsStatusPill(SettingsStatus.Attention, uiText("Memory not ready"), testTag = "memory-recall-pill")
                if (off) SettingsStatusPill(SettingsStatus.Off, uiText("Off for new chats"), testTag = "memory-off-pill")
                nearly.forEach { (document, length, fill) ->
                    val words = rememberSettingsStatusWords()
                    val full = fill == MemoryFill.Full
                    val label = uiText(if (full) "Memory full" else "Almost full")
                    Row(Modifier.testTag("memory-fill-${document.target}").heightIn(min = 48.dp)
                        .clickable(enabled = state.editing.isBlank() && !state.saving) { touch(); selected = document.target; if (canEdit) onEdit(document.target) },
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        // The ring is the words' own colour: amber while there is room, red at the limit.
                        BeaconRing(value = memoryFraction(length, document.limit), size = 18.dp, ink = if (full) null else rememberBeaconHues().attention)
                        Text(if (state.documents.size > 1) joinDots(uiText(document.title), label) else label, style = MaterialTheme.typography.labelMedium,
                            color = words.word(if (full) SettingsStatus.Error else SettingsStatus.Attention))
                        // The open file's editor counts it under the field; the amount is said once.
                        if (state.editing != document.target || editingNote >= 0) Text("$length / ${document.limit}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                    }
                }
                if (state.message.isNotBlank()) SettingsStatusPill(SettingsStatus.Ok, uiText(state.message))
            }
        }
        // 372: while an editor is open the reason stands under its field; here only a failed read speaks.
        if (state.error.isNotBlank() && state.editing.isBlank()) item(key = "error") { ReadErrorRow(state.error, onRetry, "memory-retry", saved = !current?.content.isNullOrBlank()) { SettingsSection { it() } } }
        if (state.documents.isEmpty() && state.loading) item(key = "skeleton") { SettingsSection { SettingsSkeletonRows(3) } }
        // After a failed read an empty saved document doesn't know that there are no notes.
        if (current != null && (state.error.isBlank() || state.editing.isNotBlank() || current.content.isNotBlank())) item(key = "document:${current.target}") {
            val editLabel = uiText(if (current.target == "memory") "Edit agent notes" else "Edit about you")
            SettingsSection(testTag = "memory-document") {
                if (state.editing == current.target && editingNote < 0) Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val over = state.draft.length > current.limit
                    // Held here: fed from the page, the field could take the old words back over the ones just typed.
                    var typed by remember(state.scope) { mutableStateOf(state.draft) }
                    OutlinedTextField(typed, { typed = it; onDraft(it) }, modifier = Modifier.fillMaxWidth(), label = { Text(editLabel) }, minLines = 6, maxLines = 12, enabled = !state.saving,
                        supportingText = if (memoryCounterVisible(state.draft.length, current.limit) || over) ({ Text("${state.draft.length} / ${current.limit}") }) else null, isError = over)
                    if (state.error.isNotBlank()) Refusal(state.error, "memory-refusal")
                    Button(onClick = { undoDelete = null; onSave() }, enabled = !state.saving && state.draft != current.content && !over, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text(uiText(if (state.saving) "Saving…" else "Save notes")) }
                    TextButton(onClick = onCancel, enabled = !state.saving, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Cancel edit")) }
                } else {
                    val entries = remember(current.content) { memoryEntries(current.content) }
                    if (entries.isEmpty() && !state.loading) {
                        LaunchedEffect(current.target, state.seen[current.target]) {
                            if (state.seen[current.target] == null) onSeen(current.target, emptySet())
                        }
                    }
                    if (entries.isEmpty()) BeaconEmpty(
                        title = uiText("No notes yet"),
                        action = if (canEdit) uiText("Add notes") else "",
                        onAction = if (canEdit) ({ touch(); onEdit(current.target) }) else null,
                        ghost = {
                            Surface(
                                Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(BeaconCorners.Card),
                                color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .6f),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .6f)),
                            ) {
                                Text(uiText("Prefers morning replies"), Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                                    style = MaterialTheme.typography.titleSmall.contentDirection(), fontWeight = FontWeight.Medium,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        },
                        testTag = "memory-empty",
                        actionTestTag = "memory-add",
                    )
                    else {
                        val wantedPlace = wanted?.takeIf { it.first == current.target }?.second ?: -1
                        val expanded = remember(current.target, current.content) { mutableStateListOf<Int>().apply { if (wantedPlace >= 0) add(wantedPlace) } }
                        // 378: the digests this document was last seen with; a note outside them is new since that visit. A
                        // document this phone holds no digests for is the baseline, not thirty notes that are all new: the
                        // first visit after the update records them and dots nothing.
                        val stored = state.seen[current.target]
                        val unseen = remember(entries, stored) { unseenNoteIndices(entries, stored) }
                        LaunchedEffect(current.target, current.content, unseen, stored) {
                            if (stored == null) { onSeen(current.target, entries.map(::noteDigest).toSet()); return@LaunchedEffect }
                            if (unseen.isEmpty()) return@LaunchedEffect
                            delay(MemoryNewDotMs)
                            onSeen(current.target, entries.map(::noteDigest).toSet())
                        }
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            entries.forEachIndexed { index, entry ->
                                if (index == wantedPlace) SideEffect { attached = wanted }
                                LearnedArrival(arrivals, "${current.target}:$entry") {
                                    NoteCard(
                                        entry, index in unseen, index in expanded, index,
                                        { touch(); if (index in expanded) expanded.remove(index) else expanded.add(index) },
                                        editing = noteOpen && editingNote == index,
                                        editEnabled = canEdit,
                                        onEdit = { touch(); editingNote = index; onEdit(current.target) },
                                        onCancelEdit = { touch(); editingNote = -1; onEdit("") },
                                        typed = if (noteOpen && editingNote == index) memoryEntries(state.draft).getOrNull(index) ?: entry else entry,
                                        refusal = if (noteOpen && editingNote == index) state.error else "",
                                        onSaveEdit = { replacement ->
                                            touch()
                                            val updated = memoryReplaceNote(current.content, index, replacement)
                                            if (updated != null) {
                                                undoDelete = null
                                                onDraft(updated)
                                                onSave()
                                            }
                                        },
                                        onDelete = {
                                            touch()
                                            val updated = memoryDeleteNote(current.content, index)
                                            if (updated != null) {
                                                editingNote = -1
                                                undoDelete = current.content to memoryEntries(updated)
                                                onEdit(current.target)
                                                onDraft(updated)
                                                onSave()
                                            }
                                        },
                                        modifier = Modifier.testTag("memory-note-$index").then(if (index == wantedPlace) Modifier.onGloballyPositioned { tops[0] = it.positionInRoot().y } else Modifier),
                                        onDraft = { text -> memoryReplaceNote(current.content, index, text)?.let(onDraft) },
                                        canSave = { text -> text != entry && memoryReplaceNote(current.content, index, text) != null },
                                    ) { text -> renderNotes(text) }
                                }
                            }
                        }
                    }
                    val undo = undoDelete?.takeIf { it.second == entries }
                    if (undo != null && canEdit) {
                        SettingsDivider()
                        SettingsActionRow(uiText("Undo"), onClick = {
                            touch()
                            undoDelete = null
                            onEdit(current.target)
                            onDraft(undo.first)
                            onSave()
                        }, testTag = "memory-note-undo")
                    }
                    if (entries.isNotEmpty()) {
                        SettingsDivider()
                        SettingsActionRow(editLabel, { touch(); onEdit(current.target) }, icon = Icons.Rounded.Edit, enabled = canEdit, testTag = "memory-edit")
                    }
                }
            }
        }
        item(key = "service") { SettingsSection {
            SettingsActionRow(uiText(if (explanation) "Hide how memory works" else "How memory works"), { explanation = !explanation }, icon = Icons.Rounded.Info, testTag = "memory-how")
            if (explanation) {
                SettingsDivider()
                SettingsValueRow(uiText("Memory service"), icon = MemoryIcon, value = uiText(state.activeLabel), testTag = "memory-service")
                if (state.provider.isNotBlank()) Text(uiText("{0} keeps more than these notes").replace("{0}", state.activeLabel), Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } }
    }
}

/**
 * One note as a titled card (idea 378): its first line is the title, the rest folds to two lines ending in an ellipsis and opens on
 * tap, and a note added since the last visit wears a gold dot until it has been on screen a moment. The text is limited by lines,
 * never by a fixed height, so a line is never cut in half at any text size.
 */
@Composable private fun NoteCard(
    entry: String, isNew: Boolean, expanded: Boolean, index: Int, onToggle: () -> Unit,
    editing: Boolean = false, editEnabled: Boolean = false,
    onEdit: () -> Unit = {}, onCancelEdit: () -> Unit = {}, onSaveEdit: (String) -> Unit = {}, onDelete: (() -> Unit)? = null,
    modifier: Modifier = Modifier, onDraft: (String) -> Unit = {}, canSave: (String) -> Boolean = { it.isNotBlank() && it != entry },
    typed: String = entry, refusal: String = "",
    content: @Composable (String) -> Unit,
) {
    var folds by remember(entry) { mutableStateOf(false) }
    var draft by rememberSaveable(entry, editing) { mutableStateOf(if (editing) typed else entry) }
    val shape = RoundedCornerShape(BeaconCorners.Card)
    val scheme = MaterialTheme.colorScheme
    val title = remember(entry) { noteTitle(entry) }
    val body = remember(entry) { noteBody(entry) }
    val newDot = rememberBeaconHues().ink(BeaconState.Learned)
    val moreLabel = uiText("Show more"); val lessLabel = uiText("Show less")
    val collapsedWord = uiText("Collapsed"); val expandedWord = uiText("Expanded")
    Surface(
        modifier.fillMaxWidth().clip(shape).then(if (folds && !editing) Modifier.clickable(onClickLabel = if (expanded) lessLabel else moreLabel, role = Role.Button, onClick = onToggle).semantics { stateDescription = if (expanded) expandedWord else collapsedWord } else Modifier),
        shape = shape, color = scheme.surfaceContainerHigh.copy(alpha = .6f), border = BorderStroke(1.dp, scheme.outlineVariant.copy(alpha = .6f)),
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (editing) {
                OutlinedTextField(draft, { draft = it; onDraft(it) }, modifier = Modifier.fillMaxWidth().testTag("memory-note-draft-$index"), label = { Text(uiText("Note")) }, minLines = 2, maxLines = 8)
                if (refusal.isNotBlank()) Refusal(refusal, "memory-refusal")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    TextButton(onClick = onCancelEdit, modifier = Modifier.heightIn(min = 48.dp).testTag("memory-note-cancel-$index")) { Text(uiText("Cancel")) }
                    Button(onClick = { onSaveEdit(draft) }, enabled = canSave(draft),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("memory-note-save-$index")) { Text(uiText("Save")) }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(title, Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall.contentDirection(), fontWeight = FontWeight.Medium, maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis, onTextLayout = { if (it.hasVisualOverflow) folds = true })
                    if (isNew) Box(Modifier.size(8.dp).clip(CircleShape).background(newDot).testTag("memory-new"))
                }
                if (body.isNotBlank()) {
                    CompositionLocalProvider(LocalMarkdownMaxLines provides (if (expanded) Int.MAX_VALUE else MemoryNoteBodyLines), LocalMarkdownCut provides { folds = true }) {
                        Box(Modifier.fillMaxWidth().animateContentSize(tween(if (rememberNativeMotionEnabled()) BeaconMotion.Standard else 0))) { content(body) }
                    }
                }
                if (folds) Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.align(Alignment.End).size(20.dp), tint = scheme.onSurfaceVariant)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { draft = entry; onEdit() }, enabled = editEnabled,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("memory-note-edit-$index")) {
                        Icon(Icons.Rounded.Edit, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(uiText("Edit"))
                    }
                    if (onDelete != null) TextButton(onClick = onDelete, enabled = editEnabled,
                        modifier = Modifier.heightIn(min = 48.dp).testTag("memory-note-delete-$index")) {
                        Icon(Icons.Rounded.DeleteOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(uiText("Delete"))
                    }
                }
            }
        }
    }
}
