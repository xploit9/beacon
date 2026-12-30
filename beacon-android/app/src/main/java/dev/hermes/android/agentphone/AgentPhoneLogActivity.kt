@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.agentphone

import dev.hermes.android.phone.joinDots

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.automirrored.rounded.KeyboardReturn
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Keyboard
import androidx.compose.material.icons.rounded.SearchOff
import androidx.compose.material.icons.rounded.Swipe
import androidx.compose.material.icons.rounded.TouchApp
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope as lifecycleScope
import dev.hermes.android.withStorageFailures
import dev.hermes.android.BeaconApplication
import dev.hermes.android.data.AgentPhoneRecentTasks
import dev.hermes.android.data.AgentPhoneTicks
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.data.parseAgentPhoneActivity
import dev.hermes.android.phone.PhoneDayName
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.phone.phoneDayName
import dev.hermes.android.preferences
import dev.hermes.android.shortcuts.openChatIntent
import dev.hermes.android.ui.SettingsAction
import dev.hermes.android.ui.LockGate
import dev.hermes.android.ui.LockBeaconScreen
import dev.hermes.android.ui.applyBeaconWindowPrivacy
import dev.hermes.android.ui.askForUnlock
import dev.hermes.android.ui.SettingsActionRow
import dev.hermes.android.ui.SettingsDivider
import dev.hermes.android.ui.SettingsEmpty
import dev.hermes.android.ui.SettingsKit
import dev.hermes.android.ui.SettingsMetricRow
import dev.hermes.android.ui.SettingsSearchField
import dev.hermes.android.ui.SettingsSection
import dev.hermes.android.ui.SettingsSkeletonRows
import dev.hermes.android.ui.SettingsIconTile
import dev.hermes.android.ui.SettingsStatusTint
import dev.hermes.android.ui.rememberSettingsStatusPalette
import dev.hermes.android.ui.rememberSettingsStatusWords
import dev.hermes.android.ui.chatBeaconBackground
import dev.hermes.android.ui.nativeDayPattern
import dev.hermes.android.ui.uiLocale
import dev.hermes.android.ui.messageTimeLabel
import dev.hermes.android.ui.phoneIs24Hour
import dev.hermes.android.ui.named
import dev.hermes.android.ui.LocalAssistantName
import dev.hermes.android.ui.uiTextLookup
import dev.hermes.android.ui.uiText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import org.json.JSONObject

/**
 * "What {name} did on its phone" (EMU-DESIGN §5.5, §8): every line the agent phone's tool wrote, newest first, by day, with a search
 * and a result filter. A done notification opens it at its own row ([EXTRA_SEQ]); the phone page (L4) can open it by class name.
 * Text only: labels, never an image.
 */
class AgentPhoneLogActivity : ComponentActivity() {
    private val model: AgentPhoneLogModel by viewModels()
    private val lock = LockGate(this)
    private val locked get() = lock.locked

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lock.onCreate(savedInstanceState)
        applyBeaconWindowPrivacy(this)
        enableEdgeToEdge(SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT))
        val highlight = intent.getLongExtra(EXTRA_SEQ, 0L).takeIf { it > 0 }
        model.load()
        setContent {
            val app = application as BeaconApplication
            val state by model.state.collectAsStateWithLifecycle()
            AgentPhoneTheme(app) {
                // The theme's own background first (the window's is the system's light or dark, not Beacon's choice), then the glow.
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).chatBeaconBackground().windowInsetsPadding(WindowInsets.safeDrawing)) {
                    val title = uiText("Lock Beacon")
                    if (locked) LockBeaconScreen(uiText("Beacon is locked. Unlock to read your chats."), uiText("Unlock")) {
                        askForUnlock(this@AgentPhoneLogActivity, title) { lock.unlocked() }
                    } else AgentPhoneLogScreen(state, highlight, onBack = ::finish, onRetry = model::load,
                        onOpenChat = { startActivity(openChatIntent(this@AgentPhoneLogActivity, it)) })
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        lock.onStart()
        applyBeaconWindowPrivacy(this)
    }

    override fun onStop() {
        if (lock.onStop()) {
            applyBeaconWindowPrivacy(this)
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        lock.save(outState)
    }

    companion object {
        internal const val EXTRA_SEQ = "dev.hermes.android.agentphone.SEQ"

        /** Opens the list, at the row numbered [seq] when one is given. */
        internal fun intent(context: Context, seq: Long?): Intent = Intent(context, AgentPhoneLogActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP).apply { seq?.let { putExtra(EXTRA_SEQ, it) } }
    }
}

/** The list's state: the rows read (null before the first read), whether the last read failed, and what its groups are called. */
internal data class LogState(val rows: List<AgentPhoneLogRow>? = null, val failed: Boolean = false, val loading: Boolean = true, val names: ActivityNames = ActivityNames())

/** Rows of the last read, per account, for this process: the list opens at once the next time, then reads again. */
private val lastRows = HashMap<String, List<AgentPhoneLogRow>>()

/** Chat join (rules22): sign-out, an account change and a phone removed on the computer: what this process holds of [scope]'s account goes,
 *  the activity list's last rows and the approval board's records, and the task texts on this phone. */
internal suspend fun forgetAgentPhoneAccount(context: Context, scope: dev.hermes.android.core.Scope) {
    val prefs = context.getSharedPreferences(AgentPhoneTicks.PREFS, Context.MODE_PRIVATE)
    withContext(Dispatchers.IO) { prefs.edit().apply { prefs.all.keys.filter { it.startsWith(AgentPhoneRecentTasks.key(scope, "")) }.forEach(::remove) }.apply() }
    val account = approvalAccount(scope)
    synchronized(lastRows) { lastRows.remove(account) }
    AgentApprovals.board.forget(account)
    dev.hermes.android.phone.HermesPhoneRequests.clear(context)
}

/** The first page as it came, kept on this phone per account and profile (the app's encrypted cache), so the list opens filled after
 *  a restart too (cache review, Root msg_8b7aac5cc13b); sign-out drops it with the account's screens. Labels only, never a secret. */
internal const val AGENT_PHONE_LOG_KIND = "agent-phone-log"
internal const val AGENT_PHONE_LOG_LIMIT = 200

internal sealed interface AgentPhoneLogResult {
    data class Rows(val rows: List<AgentPhoneLogRow>) : AgentPhoneLogResult
    data object Failed : AgentPhoneLogResult
    /** Nobody is signed in on this phone, so there was nothing to ask. */
    data object SignedOut : AgentPhoneLogResult
}

private suspend fun cachedAgentPhoneRows(app: BeaconApplication, link: ApprovalLink): List<AgentPhoneLogRow>? =
    runCatching {
        link.scope?.let { scope -> app.cache.read(scope, AGENT_PHONE_LOG_KIND)?.let { parseAgentPhoneActivity(JSONObject(it)) } }
    }.getOrNull()?.sortedByDescending { it.seq }

/**
 * The first page as the signed-in account holds it: the process copy, otherwise the encrypted local cache, reported through [onCached]
 * before Hermes answers. Each caller keeps its own loading and failure state.
 */
internal suspend fun readAgentPhoneLog(app: BeaconApplication, onCached: (List<AgentPhoneLogRow>) -> Unit = {}): AgentPhoneLogResult {
    val link = try {
        AgentApprovals.link(app)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
    if (link == null) return AgentPhoneLogResult.SignedOut
    val kept = synchronized(lastRows) { lastRows[link.account] } ?: cachedAgentPhoneRows(app, link)
    kept?.let(onCached)
    val answer = try {
        link.endpoint.call("GET", "$ACTIVITY_ROUTE?limit=$AGENT_PHONE_LOG_LIMIT", null, APPROVAL_CALL_MS)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return AgentPhoneLogResult.Failed
    }
    return when {
        answer.ok -> {
            val rows = runCatching { parseAgentPhoneActivity(answer.body) }.getOrElse { return AgentPhoneLogResult.Failed }.sortedByDescending { it.seq }
            synchronized(lastRows) { lastRows[link.account] = rows }
            link.scope?.let { scope -> runCatching { app.cache.write(scope, AGENT_PHONE_LOG_KIND, answer.body.toString()) } }
            AgentPhoneLogResult.Rows(rows)
        }
        answer.status == 404 -> AgentPhoneLogResult.Rows(emptyList())
        else -> AgentPhoneLogResult.Failed
    }
}

internal class AgentPhoneLogModel(application: Application) : AndroidViewModel(application) {
    private val viewModelScope = lifecycleScope.withStorageFailures()
    private val app = application as BeaconApplication
    private val _state = MutableStateFlow(LogState())
    val state: StateFlow<LogState> = _state.asStateFlow()

    fun load() {
        _state.value = _state.value.copy(loading = true, failed = false)
        viewModelScope.launch {
            val names = try { savedNames() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { return@launch }
            _state.value = _state.value.copy(names = names)
        }
        viewModelScope.launch {
            val result = readAgentPhoneLog(app) { cached ->
                if (_state.value.rows == null) _state.value = _state.value.copy(rows = cached)
            }
            _state.value = when (result) {
                is AgentPhoneLogResult.Rows -> _state.value.copy(rows = result.rows, loading = false)
                AgentPhoneLogResult.Failed, AgentPhoneLogResult.SignedOut -> _state.value.copy(loading = false, failed = true)
            }
        }
    }

    /** From what this phone already keeps: the saved chat list and the tasks given here. */
    private suspend fun savedNames(): ActivityNames = withContext(Dispatchers.IO) {
        val scope = try {
            AgentApprovals.link(app)?.scope
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } ?: return@withContext ActivityNames()
        val settings = AppPreferences.read(app.preferences.data.first())
        val tasks = AgentPhoneRecentTasks(app.getSharedPreferences(AgentPhoneTicks.PREFS, Context.MODE_PRIVATE), AgentPhoneRecentTasks.key(scope, settings.assistantProfile)).read()
        ActivityNames(app.cache.read(scope, "conversation-index")?.let(::JSONObject), tasks,
            app.cache.beaconChat(scope.copy(profile = settings.assistantProfile)).orEmpty(), settings.assistantName)
    }
}

private fun actionIcon(row: AgentPhoneLogRow): ImageVector = when (row.action) {
    "type" -> Icons.Rounded.Keyboard
    "fill", "save" -> Icons.Rounded.Key
    "swipe" -> Icons.Rounded.Swipe
    "key" -> Icons.AutoMirrored.Rounded.KeyboardReturn
    "answer" -> Icons.Rounded.Android
    else -> Icons.Rounded.TouchApp
}

/** A row as the owner reads it: what was done in plain words, then the app (when the sentence doesn't name it), the [time] and (when it
 *  didn't simply run) how it ended. The phone page's Recent activity reads its rows the same way. */
@Composable internal fun logRowText(record: AgentPhoneLogRow, time: String): Pair<String, String> =
    logRowText(record, time, uiTextLookup(), LocalAssistantName.current)

private fun logRowText(record: AgentPhoneLogRow, time: String, words: (String) -> String, name: String): Pair<String, String> {
    val home = words(HOME_SCREEN)
    val row = record.copy(app = appWords(record.app) { home })
    val line = logLine(row)
    val title = PhoneLine(words(line.title.template), line.title.args).shown().replace("{name}", name)
    val value = listOf(
        row.app.takeIf { it.isNotBlank() && row.action != "save" && !line.appInTitle }?.let { PhoneLine("{0}", listOf(it)).shown() }.orEmpty(),
        line.verb.takeIf(String::isNotBlank)?.let(words).orEmpty(),
        time,
        line.outcome.takeIf(String::isNotBlank)?.let { words(it).replace("{name}", name) }.orEmpty(),
    ).filter(String::isNotBlank).joinDots()
    return title to value
}

@Composable internal fun rowText(row: AgentPhoneLogRow, zone: ZoneId): Pair<String, String> = rowTextLookup(zone)(row)

/** [logRowText] for the rows of [zone], read once here so a list of them can be kept between draws. */
@Composable private fun rowTextLookup(zone: ZoneId): (AgentPhoneLogRow) -> Pair<String, String> {
    val words = uiTextLookup()
    val name = LocalAssistantName.current
    val locale = uiLocale()
    val hours24 = phoneIs24Hour()
    return remember(zone, words, name, locale, hours24) {
        { row -> logRowText(row, messageTimeLabel(row.atMillis, java.util.TimeZone.getTimeZone(zone), locale, hours24).orEmpty(), words, name) }
    }
}

/** A day's heading: Today, Yesterday, else the date in the phone's own order (with the weekday this year, the year before). */
@Composable private fun dayLabel(day: LogDay, today: LocalDate): String = when (phoneDayName(day.day, today)) {
    PhoneDayName.Today -> uiText("Today")
    PhoneDayName.Yesterday -> uiText("Yesterday")
    PhoneDayName.Date -> {
        val locale = uiLocale()
        val sameYear = day.day.year == today.year
        SimpleDateFormat(nativeDayPattern(locale, withYear = !sameYear, withWeekday = sameYear), locale).format(Date(day.rows.first().atMillis))
    }
}

@Composable internal fun AgentPhoneLogScreen(state: LogState, highlight: Long?, onBack: () -> Unit, onRetry: () -> Unit, onOpenChat: (String) -> Unit = {}, zone: ZoneId = ZoneId.systemDefault(), today: LocalDate = LocalDate.now(zone)) {
    var query by rememberSaveable { mutableStateOf("") }
    var resultKey by rememberSaveable { mutableStateOf("") }
    var pages by rememberSaveable { mutableIntStateOf(1) }
    val rows = state.rows
    var expanded by remember(rows) { mutableStateOf(emptySet<String>()) }
    val filter = LogFilter(query, LogResult.entries.firstOrNull { it.name == resultKey })
    // The search reads each row as it is shown, in the shown language.
    val rowText = rowTextLookup(zone)
    val texts = remember(rows, state.names, rowText) {
        rows.orEmpty().associate { it.seq to rowText(it).let { (title, value) -> "$title $value ${state.names.of(ActivityFold(it.session.trim(), it.task.trim(), emptyList())).orEmpty()}" } }
    }
    val matching = remember(rows, filter, texts) { filterLog(rows.orEmpty(), filter) { texts[it.seq].orEmpty() } }
    // A notification's row is always in the first pages shown.
    val needed = highlight?.let { seq -> matching.indexOfFirst { it.seq == seq }.takeIf { it >= 0 }?.let { it / PAGE + 1 } } ?: 1
    val visible = matching.take(PAGE * maxOf(pages, needed))
    val days = remember(visible, zone) { groupLogByDay(visible, zone) }
    val list = rememberLazyListState()
    var revealed by rememberSaveable(highlight) { mutableStateOf(false) }
    val targetDay = if (highlight == null || revealed) -1 else days.indexOfFirst { day -> day.rows.any { it.seq == highlight } }
    val requester = remember(highlight) { BringIntoViewRequester() }
    val rowPlaced = remember(highlight, targetDay) { CompletableDeferred<Unit>() }
    val revealModifier = Modifier.bringIntoViewRequester(requester).onGloballyPositioned { rowPlaced.complete(Unit) }
    LaunchedEffect(highlight, targetDay) {
        if (targetDay < 0) return@LaunchedEffect
        val fold = days.getOrNull(targetDay)?.let { day ->
            foldAgentActivity(day.rows).firstOrNull { candidate -> candidate.rows.any { it.seq == highlight } }
        }
        if (fold != null && fold.rows.size > 1) expanded = expanded + activityFoldKey(fold)
        // A lazy item is a whole day. Wait for the marked row's placement before asking the list to reveal it.
        list.scrollToItem(targetDay + LIST_HEAD)
        rowPlaced.await()
        requester.bringIntoView()
        revealed = true
    }
    Column(Modifier.fillMaxSize().testTag("agent-phone-log")) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack, Modifier.size(48.dp).testTag("agent-phone-log-back")) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText("Back")) }
            // The whole title, on more than one line at large text: it says whose phone this is.
            Text(uiText("What {name} did on its phone").named(), Modifier.weight(1f).semantics { heading() }.testTag("agent-phone-log-title"),
                style = MaterialTheme.typography.titleLarge, maxLines = 3)
        }
        LazyColumn(Modifier.fillMaxSize(), state = list, horizontalAlignment = Alignment.CenterHorizontally,
            contentPadding = PaddingValues(start = SettingsKit.PagePadding, end = SettingsKit.PagePadding, top = 4.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
            item("summary") {
                Column(Modifier.widthIn(max = 720.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (rows != null && rows.isNotEmpty()) Summary(rows, zone, today)
                    if (rows != null && rows.isNotEmpty()) {
                        SettingsSearchField(query, { query = it; pages = 1 }, uiText("Search activity"), testTag = "agent-phone-log-search")
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // Each chip is a full 48 dp target, however short its word ("All").
                            FilterChip(filter.result == null, { resultKey = ""; pages = 1 }, label = { Text(uiText("All")) },
                                modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 64.dp).testTag("agent-phone-log-filter:all"))
                            LogResult.entries.forEach { result ->
                                FilterChip(filter.result == result, { resultKey = if (filter.result == result) "" else result.name; pages = 1 },
                                    label = { Text(uiText(result.words)) }, modifier = Modifier.heightIn(min = 48.dp).widthIn(min = 64.dp).testTag("agent-phone-log-filter:${result.name.lowercase()}"))
                            }
                        }
                    }
                    // Also over rows this phone kept: without it an old day reads as today's.
                    if (state.failed) SettingsSection(testTag = "agent-phone-log-error") { OfflineRow(onRetry) }
                    when {
                        state.failed && rows.isNullOrEmpty() -> Unit
                        rows == null -> SettingsSection { SettingsSkeletonRows(4) }
                        rows.isEmpty() -> SettingsSection(testTag = "agent-phone-log-empty") { SettingsEmpty(uiText("Nothing yet"), Icons.Rounded.History) }
                        matching.isEmpty() -> SettingsSection(testTag = "agent-phone-log-no-matches") {
                            SettingsEmpty(uiText("No matches"), Icons.Rounded.SearchOff, action = SettingsAction(uiText("Reset filters"), onClick = { query = ""; resultKey = ""; pages = 1 }, testTag = "agent-phone-log-reset"))
                        }
                    }
                }
            }
            days.forEach { day ->
                item("day:${day.day}") {
                    SettingsSection(dayLabel(day, today), Modifier.widthIn(max = 720.dp), testTag = "agent-phone-log-day") {
                        val folds = foldAgentActivity(day.rows)
                        var written = 0
                        folds.forEach { fold ->
                            val key = activityFoldKey(fold)
                            if (fold.rows.size > 1) {
                                if (written++ > 0) SettingsDivider()
                                ActivityFoldRow(fold, state.names.of(fold), key in expanded) { expanded = if (key in expanded) expanded - key else expanded + key }
                                if (key in expanded && state.names.opens(fold)) {
                                    SettingsDivider()
                                    SettingsActionRow(uiText("Open chat"), onClick = { onOpenChat(fold.session) }, icon = Icons.AutoMirrored.Rounded.Chat, testTag = "agent-phone-log-open-chat")
                                }
                                if (key in expanded) fold.rows.forEach { row ->
                                    SettingsDivider()
                                    val marked = row.seq == highlight
                                    LogRow(row, zone, marked, if (marked && targetDay >= 0) revealModifier else Modifier)
                                }
                            } else {
                                val row = fold.rows.single()
                                if (written++ > 0) SettingsDivider()
                                val marked = row.seq == highlight
                                LogRow(row, zone, marked, if (marked && targetDay >= 0) revealModifier else Modifier)
                            }
                        }
                    }
                }
            }
            if (matching.size > visible.size) item("more") {
                SettingsSection(modifier = Modifier.widthIn(max = 720.dp)) { SettingsActionRow(uiText("Show more"), onClick = { pages = maxOf(pages, needed) + 1 }, testTag = "agent-phone-log-more") }
            }
        }
    }
}

private fun activityFoldKey(fold: ActivityFold): String = listOf(fold.session, fold.task, fold.rows.first().seq).joinToString("\u0000")

@Composable private fun ActivityFoldRow(fold: ActivityFold, name: String?, open: Boolean, onClick: () -> Unit) {
    val label = name ?: uiText(if (fold.task.isNotEmpty()) "Task" else "Chat")
    val approved = fold.rows.count { it.approved }
    val steps = listOfNotNull(uiText("{0} steps").replace("{0}", fold.rows.size.toString()),
        uiText("{0} approved by you").replace("{0}", approved.toString()).takeIf { approved > 0 }).joinDots()
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 56.dp)
        .semantics(mergeDescendants = true) {}.padding(horizontal = 16.dp, vertical = 8.dp).testTag("agent-phone-log-fold"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(Icons.Rounded.History, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(steps, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, uiText(if (open) "Collapse" else "Expand"), Modifier.size(22.dp))
    }
}

/**
 * One row: the action's tile, the thing done, then app · what was done · time · how it ended, and "Approved by you". Nothing is cut at
 * any text size (the settings row stops its label at two lines; a row here is the owner's record, read whole). A done notice's row is
 * marked. TalkBack reads the row as one item.
 */
@Composable private fun LogRow(row: AgentPhoneLogRow, zone: ZoneId, marked: Boolean, modifier: Modifier) {
    val (title, value) = rowText(row, zone)
    val scheme = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().then(if (marked) Modifier.background(scheme.primary.copy(alpha = .10f)) else Modifier)
        .semantics(mergeDescendants = true) {}.heightIn(min = SettingsKit.RowMinHeightTwoLine).padding(horizontal = 16.dp, vertical = 12.dp)
        .testTag("agent-phone-log-row:${row.seq}"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SettingsIconTile(actionIcon(row))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, color = scheme.onSurface)
            Text(value, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant)
            if (row.approved) ApprovedMark()
        }
    }
}

/** Hermes didn't answer: the line wraps at any text size (the shared error row stops at two lines), Try again under it when it must. */
@Composable private fun OfflineRow(onRetry: () -> Unit) {
    val ink = rememberSettingsStatusPalette().error
    // The glyph is a graphic; the line beside it is a word, so it draws at 4.5:1.
    val word = rememberSettingsStatusWords().error
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.padding(vertical = 8.dp).padding(end = 12.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Rounded.Error, null, Modifier.size(20.dp), tint = ink)
            Text(uiText("Can't reach Hermes"), style = MaterialTheme.typography.bodyMedium, color = word)
        }
        TextButton(onRetry, Modifier.heightIn(min = 48.dp).testTag("agent-phone-log-retry")) { Text(uiText("Try again")) }
    }
}

/** "Approved by you" in the success colour, as a settings status pill looks, but it wraps instead of cutting at large text. */
@Composable private fun ApprovedMark() {
    val ink = rememberSettingsStatusPalette().ok
    val word = rememberSettingsStatusWords().ok
    Row(Modifier.clip(RoundedCornerShape(50)).background(ink.copy(alpha = SettingsStatusTint)).padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Icon(Icons.Rounded.CheckCircle, null, Modifier.size(16.dp), tint = ink)
        Text(uiText("Approved by you"), style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium), color = word)
    }
}

/** Today's count, what the owner approved, and what didn't run: the figures large, one per line when the text is large. */
@Composable private fun Summary(rows: List<AgentPhoneLogRow>, zone: ZoneId, today: LocalDate) {
    val todayCount = rows.count { java.time.Instant.ofEpochMilli(it.atMillis).atZone(zone).toLocalDate() == today }
    val metrics = listOf(
        uiText("Today") to "$todayCount",
        uiText("Approved by you") to "${rows.count { it.approved }}",
        uiText("Didn't run") to "${rows.count { LogResult.NotDone in logResultOf(it) }}",
    )
    SettingsSection(testTag = "agent-phone-log-summary") {
        if (LocalDensity.current.fontScale >= 1.3f) metrics.forEachIndexed { index, metric -> if (index > 0) SettingsDivider(); SettingsMetricRow(listOf(metric)) }
        else SettingsMetricRow(metrics)
    }
}

private const val PAGE = 20
/** Items above the first day in the list: the summary and filters. */
private const val LIST_HEAD = 1

/** The screen's fixed words; the words test checks each one. */
internal val AgentPhoneLogScreenWords = listOf("What {name} did on its phone", "Search activity", "All", "Can't reach Hermes", "Try again", "Nothing yet", "No matches", "Reset filters", "Show more", "Today", "Yesterday", "Back")
