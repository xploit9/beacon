package dev.hermes.android.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.hermesSessionTitle
import dev.hermes.android.core.json
import dev.hermes.android.data.MessageHit
import dev.hermes.android.data.NativeBoardCard
import dev.hermes.android.data.cutAround
import dev.hermes.android.data.boardStatuses
import dev.hermes.android.data.failureWords
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.data.searchableFailureText
import dev.hermes.android.data.SearchQuery
import dev.hermes.android.data.SearchText
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** What the message search knows now; [note] is the one short line where the messages would stand when Hermes cannot be asked, [unanswered] when it may hold more than is shown. */
internal data class MessageSearch(val hits: List<MessageHit> = emptyList(), val loading: Boolean = false, val note: String = "", val unanswered: Boolean = false, val retry: (() -> Unit)? = null, val query: String = "", val answered: Boolean = false)

/** The messages that hold [query], asked 250 ms after the last letter; a new letter ends the search before it. Blank or not [wanted]: none. */
@Composable internal fun rememberMessageSearch(vm: BeaconViewModel, query: String, wanted: Boolean, connected: Boolean, threads: Boolean, archived: Boolean, hidden: Set<String>, profile: String): MessageSearch = key(threads, archived, hidden, profile) {
    var attempt by remember { mutableIntStateOf(0) }
    val uiWords = uiTextLookup()
    var settled by remember { mutableStateOf<List<MessageHit>?>(null) }
    val wantedQuery = query.trim()
    val current by produceState(MessageSearch(), wantedQuery, wanted, connected, attempt, uiWords) {
        if (wantedQuery.isEmpty() || !wanted || !connected) {
            if (wantedQuery.isEmpty() || !wanted) settled = null
            value = MessageSearch()
            return@produceState
        }
        val previous = settled
        val kept = withContext(Dispatchers.Default) { filterMessageHits(previous.orEmpty(), wantedQuery, uiWords) }
        value = MessageSearch(kept, loading = true, query = wantedQuery, answered = previous != null)
        delay(historyRefreshDelay(wantedQuery))
        val answer = vm.searchMessages(wantedQuery, threads, archived)
        if (answer.note.isBlank()) settled = answer.hits
        value = if (answer.unanswered) answer.copy(hits = kept, retry = { attempt++ }, query = wantedQuery, answered = previous != null)
            else answer.copy(query = wantedQuery, answered = true)
    }
    when {
        wantedQuery.isEmpty() || !wanted -> MessageSearch()
        !connected -> MessageSearch(note = "You're offline", unanswered = true)
        current.query == wantedQuery -> current
        else -> current.copy(loading = true, note = "", retry = null)
    }
}

internal suspend fun filterMessageHits(previous: List<MessageHit>, query: String, translate: (String) -> String = { it }): List<MessageHit> {
    val terms = SearchQuery(query, history = true)
    val context = kotlinx.coroutines.currentCoroutineContext()
    return previous.filter { hit ->
        context.ensureActive()
        val words = hit.failure?.let { searchableFailureText(it, translate) + "\n" + hit.snippet }
            ?: if (hit.kind == "cron_delivery") hit.sender + "\n" + hitWords(hit, translate) else hitWords(hit, translate)
        terms.matches(SearchText(words), every = true)
    }
}

/** Projects, schedules, cards, skills and settings that hold [query], from what the phone already has; matched off the main thread, null until then. */
@Composable internal fun rememberSavedSearch(vm: BeaconViewModel, query: String, data: Map<String, JSONObject>): List<SearchSection>? {
    if (query.isBlank()) return emptyList()
    val ui = vm.ui.collectAsStateWithLifecycle().value
    val skills = vm.phoneSettings.skills.collectAsStateWithLifecycle().value.let { if (it.profile == ui.profile) it.skills else emptyList() }
    val saved = remember(data) { data.filterKeys { it == "native-projects" || it == "crons" || it.startsWith(kanbanBoardKey("")) } }
    val text = uiTextLookup()
    val assistant = LocalAssistantName.current
    val entries = remember(ui.profile) { profileSettingSearchEntries(vm.cachedHermesSettings(ui.profile) ?: JSONObject()) + generalSettingsSearchEntries(vm.app.firebaseConfigured) }
    return key(ui.origin, ui.owner, ui.profile) {
        // Consecutive searches may overlap. Don't keep replaced board documents alive.
        val boards = remember { java.util.Collections.synchronizedMap(java.util.WeakHashMap<JSONObject, List<NativeBoardCard>>()) }
        produceState<List<SearchSection>?>(null, query, saved, skills, text, assistant) {
            value = withContext(Dispatchers.Default) { savedSearchSections(query, saved, skills, shownSettingsPages(text, assistant), shownSettingsEntries(entries, text, assistant), boards) }
        }.value
    }
}

/** [value], but not while a finger is on the list: what comes in meanwhile waits until it lifts, so no row moves away under a tap. */
@Composable internal fun <T> heldWhile(held: Boolean, value: T): T {
    val shown = remember { arrayOf<Any?>(value) }
    if (!held) shown[0] = value
    @Suppress("UNCHECKED_CAST") return shown[0] as T
}

internal fun Modifier.fingerReport(onFinger: (Boolean) -> Unit): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        onFinger(true)
        try { do { val event = awaitPointerEvent(PointerEventPass.Final) } while (event.changes.any { it.pressed }) } finally { onFinger(false) }
    }
}

internal fun hitWords(hit: MessageHit, translate: (String) -> String = { it }): String =
    hit.failure?.let { failureWords(it, translate) } ?: historySnippetText(hit.snippet, translate = translate)

internal fun LazyListScope.searchHeading(group: SearchGroup) =
    item("search-group:${group.name}", contentType = "search-heading") { HistoryHeading(group.label, "search-group:${group.name.lowercase()}") }

/** The groups under the chats, in [SearchGroup]'s order: the messages, then what the phone has saved. */
internal fun LazyListScope.searchGroupItems(query: String, messages: MessageSearch, saved: List<SearchSection>, open: List<String>, motion: Boolean,
    onOpenGroup: (SearchGroup) -> Unit, onMessage: (MessageHit) -> Unit, onRow: (SearchGroup, SearchRow) -> Unit, onAsk: ((String) -> Unit)?) {
    if (messages.hits.isNotEmpty() || messages.loading || messages.note.isNotBlank()) searchHeading(SearchGroup.Messages)
    if (messages.note.isNotBlank()) item("search-note") {
        if (messages.retry != null) SettingsErrorRow(uiText(messages.note), messages.retry, uiText("Retry"), retryTestTag = "search-retry", messageTestTag = "search-note")
        else Text(uiText(messages.note), Modifier.padding(horizontal = 16.dp, vertical = 8.dp).testTag("search-note"), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    // It holds the messages' place, so the groups below move once, not with every answer.
    if (messages.loading && !messages.answered && messages.hits.isEmpty()) item("search-messages-loading") { Box(Modifier.testTag("search-messages-loading")) { HistorySearchSkeleton() } }
    items(messages.hits, key = { "message:${it.id}" }, contentType = { "message" }) { hit -> Box(historyRowMotion(motion)) { MessageHitRow(hit, messages.query) { onMessage(hit) } } }
    for (section in saved) {
        val all = section.group.name in open
        searchHeading(section.group)
        items(section.shown(all), key = { "${section.group.name}:${it.board}:${it.target}:${it.title}" }, contentType = { "saved" }) { row ->
            Box(historyRowMotion(motion)) { SavedRow(section.group, row, query) { onRow(section.group, row) } }
        }
        if (!all && section.rows.size > SEARCH_GROUP_PEEK) item("search-all:${section.group.name}") {
            TextButton(onClick = { onOpenGroup(section.group) }, modifier = Modifier.padding(horizontal = 8.dp).heightIn(min = 48.dp).testTag("search-all:${section.group.name.lowercase()}")) {
                Text("${uiText("Show all")} (${section.rows.size})")
            }
        }
    }
    if (onAsk != null) searchAskItem(query, onAsk)
}

/** Words that ask rather than name: the assistant's row then stands before what was found, or nobody scrolls down to it. */
internal fun asksInWords(query: String): Boolean = query.trim().run { lastOrNull()?.let { it in "?\uFF1F\u061F" } == true || split(' ').count(String::isNotEmpty) >= 4 }

internal fun LazyListScope.searchAskItem(query: String, onAsk: (String) -> Unit) = item("search-ask") { AskHistoryRow(query, onAsk) }

/** Asks the assistant for what the search cannot find by its words: a new chat, with a message that says all that is sent. */
@Composable private fun AskHistoryRow(query: String, onAsk: (String) -> Unit) {
    val message = "$query\n\n${uiText("Please look through our earlier chats for this, and link the ones you use.")}"
    SearchTileRow(Icons.Rounded.AutoAwesome, "search-ask", { onAsk(message) }) {
        Text("${uiText("Ask your history")}: $query", style = MaterialTheme.typography.titleMedium.rowStart(), maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable private fun SearchTileRow(glyph: ImageVector, tag: String, onOpen: () -> Unit, words: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).heightIn(min = 56.dp).padding(horizontal = 12.dp, vertical = 8.dp).testTag(tag), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) { SettingsIconTile(glyph) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) { words() }
    }
}

@Composable private fun MessageHitRow(hit: MessageHit, query: String, onOpen: () -> Unit) {
    val translate = uiTextLookup()
    val title = hermesSessionTitle(hit.title, hit.titleSource, translate).ifBlank { uiText("Untitled chat") }
    val post = hit.kind == "cron_delivery"
    val sender = cutAround(hit.sender, at = 0, before = 0)
    val scheduleName = sender.takeIf { post }.orEmpty()
    val who = sender.ifBlank { if (post) uiText("Scheduled post") else if (hit.role == "user") uiText("You") else assistantText("Beacon") }
    val words = remember(hit, translate) { hitWords(hit, translate) }
    val found = remember(hit, query) { historySnippetWords(if (hit.failure == null) hit.snippet else "", query) }
    val time = chatListTime((hit.at * 1000).toLong(), locale = uiLocale(), is24Hour = phoneIs24Hour())
    val style = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant).rowStart()
        // The message says which way the line reads, not the name in front of it.
        .copy(textDirection = if (android.text.TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(words, 0, words.length)) TextDirection.Rtl else TextDirection.Ltr)
    Row(Modifier.fillMaxWidth().clickable(onClick = onOpen).heightIn(min = 72.dp).padding(horizontal = 12.dp, vertical = 8.dp).testTag("search-message:${hit.id}"), verticalAlignment = Alignment.CenterVertically) {
        HistoryAvatarBadges(title, hit.chat, hit.titleSource, isThreadSource(hit.source), "", hit.profile, size = 48.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                val titleStyle = MaterialTheme.typography.titleMedium.rowStart()
                if (scheduleName.isNotBlank()) {
                    val nameWords = remember(query) { historySnippetWords("", query) }
                    HighlightedMatchText(scheduleName, query, titleStyle, Modifier.weight(1f), maxLines = 1,
                        overflow = TextOverflow.Ellipsis, words = nameWords, whole = true, frameMatch = true)
                } else Text(plainTitle(title), Modifier.weight(1f), style = titleStyle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(time, Modifier.padding(start = 8.dp), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            val prefix = if (scheduleName.isBlank()) "$who: " else ""
            HighlightedMatchText(prefix + words, "", style, maxLines = 2, overflow = TextOverflow.Ellipsis, words = found, from = prefix.length, whole = true, frameMatch = true)
        }
    }
}

@Composable private fun SavedRow(group: SearchGroup, row: SearchRow, query: String, onOpen: () -> Unit) {
    val glyph = when (group) {
        SearchGroup.Projects -> Icons.Rounded.Folder
        SearchGroup.Skills -> Icons.Rounded.AutoAwesome
        else -> sharedGlyphIcon(group.name)
    }
    SearchTileRow(glyph, "search-row:${group.name.lowercase()}:${row.target}", onOpen) {
        HighlightedMatchText(row.title, query, MaterialTheme.typography.titleMedium.rowStart(), maxLines = 1, overflow = TextOverflow.Ellipsis)
        val detail = if (group == SearchGroup.Kanban) uiText(boardStatuses[row.detail] ?: row.detail) else row.detail
        if (detail.isNotBlank()) HighlightedMatchText(detail, query, MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onSurfaceVariant).rowStart(), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Opens a saved row on the page that already shows such things; Back comes back to the search. */
internal fun openSearchRow(vm: BeaconViewModel, group: SearchGroup, row: SearchRow) {
    when (group) {
        SearchGroup.Projects -> openProjectFromChat(vm, row.target)
        SearchGroup.Schedules -> vm.openBotSchedule(vm.ui.value.profile, row.target)
        SearchGroup.Kanban -> { vm.storeData(KANBAN_ASKED_KEY, json("id" to row.target, "board" to row.board)); vm.navigate("Kanban") }
        SearchGroup.Skills -> openLearningSkill(vm, row.target)
        SearchGroup.Settings -> vm.more(row.target, row.lookedFor)
        SearchGroup.Chats, SearchGroup.Messages -> return
    }
    vm.backToSearch = true
}
