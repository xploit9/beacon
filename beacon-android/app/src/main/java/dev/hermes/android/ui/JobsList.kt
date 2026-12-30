@file:OptIn(ExperimentalLayoutApi::class)

package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.push.activityDuration
import dev.hermes.android.tasks.scheduleTitle
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.UUID

private const val LANE_ROWS = 3

/** The jobs list as it is drawn: its [lanes], how the last reading went, and what is open in it. */
internal class JobsList(
    val vm: BeaconViewModel, val lanes: List<JobLane>, val now: Long, val online: Boolean, val profile: String, val loading: Boolean, val failed: Boolean,
    val profileName: ((String) -> String)?, open: MutableState<String>, whole: MutableState<List<String>>, val refresh: () -> Unit,
) {
    /** One row is open at a time. */
    var open by open
    /** The lanes shown with all their rows. */
    var whole by whole
}

/** Reads the jobs of [profiles] while the list is [shown], again every few seconds while one runs. [profileName] heads the lanes when they are of several profiles. */
@Composable internal fun rememberJobsList(
    vm: BeaconViewModel, shown: Boolean, profiles: List<String>, data: Map<String, JSONObject>, schedules: Map<String, JSONObject>, profileName: ((String) -> String)?,
): JobsList {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val open = rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf("") }
    val whole = rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf(emptyList<String>()) }
    var reading by remember { mutableIntStateOf(0) }
    val assistantTitle = LocalAssistantName.current
    val assistantProfile = vm.preferences.collectAsStateWithLifecycle().value.assistantProfile
    val format = rememberScheduleFormat()
    val untitledSchedule = uiText("Untitled schedule")
    val untitledChat = uiText("Untitled chat")
    val record = data[JOBS_KEY].takeIf { shown }
    val wanted = remember(profiles) { profiles.distinctBy(::historyProfileKey) }
    val histories = remember(data, shown) { if (shown) data.filterKeys { it.startsWith("cron-history:") } else emptyMap() }
    val now = remember(record, schedules, histories, ui.connected) { System.currentTimeMillis() / 1000 }
    val lanes = remember(record, schedules, histories, ui.connected, ui.sessions, wanted, assistantTitle, format) {
        if (record == null) return@remember emptyList()
        val keys = wanted.mapTo(HashSet(), ::historyProfileKey)
        jobLanes(record.rows("chats").filter { historyProfileKey(it.string("profile")) in keys },
            schedules.filterKeys { historyProfileKey(it) in keys },
            { histories["cron-history:$it"] }, now, ui.connected,
            chatTitle = { chat ->
                val row = jobChatRow(chat.string("session"), chat.string("profile"), ui.sessions, ui.profile)
                if (isAssistantSessionRow(row, ui.profile, assistantProfile, ui.assistantSessionId)) assistantTitle
                else row.string("title").ifBlank { chat.string("title") }.ifBlank { untitledChat }
            },
            scheduleTitle = { scheduleTitle(it, untitledSchedule, format.text("Call back"), format.text) },
            outputs = record.optJSONObject("outputs"), reading = record.optBoolean("_loading"))
    }
    val running by rememberUpdatedState(lanes.any { lane -> lane.runs.any(JobRun::running) })
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(vm, lifecycle, shown, wanted, ui.connected, ui.origin, ui.owner, ui.profile, reading) {
        if (shown) lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            do {
                vm.readJobs(wanted)
                delay(if (running) RUNNING_NOW_REFRESH_MS else RUNNING_NOW_IDLE_REFRESH_MS)
            } while (ui.connected)
        }
    }
    return JobsList(vm, lanes, now, ui.connected, ui.profile, record == null || record.optBoolean("_loading"), record?.has("_error") == true, profileName, open, whole) { reading++ }
}

/** The jobs beside a chat (row 21): what [here] has running with its buttons, then History's own list without those. */
@Composable internal fun JobsPane(vm: BeaconViewModel, here: RunningHere?, modifier: Modifier = Modifier) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val asked = vm.workbench.jobs
    // The pane that leaves still shows what it held.
    val last = remember { arrayOfNulls<JobsAsked>(1) }
    if (asked != null) last[0] = asked
    val all = last[0]?.all == true
    val catalog = data["navigation-profiles"]
    val jobs = rememberJobsList(vm, true, if (all) profileCatalogIds(catalog) + ui.profile else listOf(ui.profile), data, remember(data, ui.profile) { schedulesByProfile(data, ui.profile) },
        profileNamer(vm, catalog?.rows("profiles").orEmpty()).takeIf { all })
    val lanes = remember(jobs.lanes, here?.scope, here?.ids) { if (here == null) jobs.lanes else jobs.lanes.without(here) }
    val list = rememberLazyListState()
    val first = remember { asked }
    LaunchedEffect(asked) { if (asked != null && asked !== first) list.scrollToItem(0) }
    LazyColumn(modifier.fillMaxWidth().testTag("workbench-jobs"), list) {
        // Another chat's rows are other rows: a dialog open on one closes with its chat.
        if (here != null) item("running:${here.scope?.key}", contentType = "running-here") { here.draw() }
        if (lanes.isNotEmpty() || jobs.lanes.isEmpty() && here == null) jobItems(jobs, lanes)
    }
}

/** The lanes without the jobs that already stand above them. */
internal fun List<JobLane>.without(here: RunningHere): List<JobLane> = mapNotNull { lane ->
    if (lane.session.isBlank() || lane.session != here.scope?.session || historyProfileKey(lane.profile) != historyProfileKey(here.scope?.profile.orEmpty())) lane
    else lane.copy(runs = lane.runs.filter { it.id !in here.ids }).takeIf { it.runs.isNotEmpty() }
}

/** The schedules of every profile read so far. */
internal fun schedulesByProfile(data: Map<String, JSONObject>, profile: String): Map<String, JSONObject> = buildMap {
    for ((key, value) in data) if (key.startsWith("thread-schedules:")) put(key.removePrefix("thread-schedules:"), value)
    data["crons"]?.let { put(profile, it) }
}

/** History's own row for a chat with jobs, or what is known of one it does not list. */
private fun jobChatRow(session: String, profile: String, rows: List<JSONObject>, current: String): JSONObject =
    rows.firstOrNull { rowIsChat(it, session) && historyProfileKey(it.string("profile", current)) == historyProfileKey(profile) } ?: json("session_id" to session, "profile" to profile)

internal fun LazyListScope.jobItems(jobs: JobsList, lanes: List<JobLane> = jobs.lanes) {
    if (jobs.lanes.isEmpty()) item("jobs-empty", contentType = "jobs-empty") {
        if (jobs.failed && !jobs.loading) Box(Modifier.testTag("jobs-failed")) { EmptyState(uiText("Couldn't load jobs"), "", icon = null, action = uiText("Retry"), onAction = jobs.refresh) }
        else if (jobs.loading) Box(Modifier.testTag("jobs-loading")) { SettingsSkeletonRows(4) }
        else Box(Modifier.testTag("jobs-none")) { EmptyState(uiText("No jobs yet"), "", icon = null) }
    }
    else if (jobs.failed) item("jobs-failed", contentType = "jobs-failed") {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).testTag("jobs-failed"), verticalAlignment = Alignment.CenterVertically) {
            Text(uiText("Couldn't load jobs"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(jobs.refresh) { Text(uiText("Retry")) }
        }
    }
    for (lane in lanes) {
        item("job-lane:${lane.key}", contentType = "job-lane") { JobLaneHeader(lane, jobs) }
        val whole = lane.key in jobs.whole
        items(if (whole) lane.runs else lane.runs.take(LANE_ROWS), key = { "job:${lane.key}:${it.id}" }, contentType = { "job" }) { run -> JobRow(lane, run, jobs) }
        item("job-lane-end:${lane.key}", contentType = "job-lane-end") {
            Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                if (lane.runs.size > LANE_ROWS) TextButton({ jobs.whole = if (whole) jobs.whole - lane.key else jobs.whole + lane.key }, Modifier.padding(horizontal = 4.dp).testTag("job-lane-all:${lane.key}")) {
                    Text(uiText(if (whole) "Show less" else "Show all"))
                }
                JobBar(lane, jobs.now)
            }
        }
    }
}

@Composable private fun JobLaneHeader(lane: JobLane, jobs: JobsList) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("job-lane:${lane.key}").semantics(mergeDescendants = true) { heading() }) {
        Text(lane.title, style = MaterialTheme.typography.titleSmall.contentDirection(), maxLines = 2, overflow = TextOverflow.Ellipsis)
        jobs.profileName?.let { Text(it(lane.profile), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
    }
}

/** How it ended and the last thing it said come first, then when and how long. */
@Composable private fun JobRow(lane: JobLane, run: JobRun, jobs: JobsList) {
    val key = "${lane.key}:${run.id}"
    val open = jobs.open == key
    val words = uiTextLookup()
    val lastLine = remember(lane, run, words) { scheduleRunLine(lane, run, words) }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val hours = uiText("{0} h"); val minutes = uiText("{0} min")
    val locale = uiLocale(); val is24Hour = phoneIs24Hour()
    val length = activityDuration(((if (run.running) jobs.now else run.endedAt) - run.startedAt) * 1000, { hours.replace("{0}", "$it") }, { minutes.replace("{0}", "$it") })
    val time = remember(run.startedAt, jobs.now, locale, is24Hour) {
        val at = run.startedAt * 1000
        val day = chatListTime(at, jobs.now * 1000, locale = locale, is24Hour = is24Hour)
        val clock = java.text.SimpleDateFormat(nativeClockPattern(locale, is24Hour), locale).format(java.util.Date(at))
        if (day == clock) clock else "$day $clock"
    }
    Column(Modifier.fillMaxWidth().testTag("job:$key")) {
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = uiText(if (open) "Collapse" else "Expand")) { jobs.open = if (open) "" else key }
            .padding(horizontal = 16.dp, vertical = 8.dp).testTag("job-row:$key"), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            JobDot(run.tick, Modifier.padding(top = 6.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(uiText(run.status), style = MaterialTheme.typography.bodyLarge, color = if (run.tick == RunTick.Failed) MaterialTheme.colorScheme.error else Color.Unspecified)
                if (run.title.isNotBlank()) Text(run.title, style = MaterialTheme.typography.bodyMedium.contentDirection(), maxLines = if (open) 4 else 1, overflow = TextOverflow.Ellipsis)
                if (!open && lastLine.isNotBlank()) Text(lastLine, Modifier.testTag("job-last-line:$key"), style = MaterialTheme.typography.bodyMedium.contentDirection(), color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (length.isBlank()) time else joinDots(time, length), style = nativeMetadataStyle(), color = muted)
            }
        }
        if (open) JobOpened(lane, run, jobs, key)
    }
}

@Composable private fun JobOpened(lane: JobLane, run: JobRun, jobs: JobsList, key: String) {
    val vm = jobs.vm
    val context = LocalContext.current
    var detail by remember(key) { mutableStateOf<JobDetail?>(null) }
    var asked by remember(key) { mutableIntStateOf(0) }
    var failed by remember(key) { mutableStateOf(false) }
    // The tap's own id: the button goes at the first tap, and the same id never sends twice.
    val attempt = remember(key) { UUID.randomUUID().toString() }
    var sent by remember(key) { mutableStateOf(false) }
    // A chat's job tells its steps, the same at each status; a schedule's output grows with them.
    LaunchedEffect(key, if (lane.schedule != null) run.status else "", jobs.online, asked) {
        if (!jobs.online) return@LaunchedEffect
        failed = false
        val read = vm.readJob(lane, run)
        if (read != null) detail = read
        failed = read == null && detail == null
    }
    val output = detail?.output.orEmpty().ifBlank { run.output }
    val message = detail?.message.orEmpty()
    Column(Modifier.fillMaxWidth().padding(start = 36.dp, end = 16.dp, bottom = 8.dp).testTag("job-open:$key"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (output.isNotBlank()) Surface(shape = RoundedCornerShape(BeaconCorners.Field), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                SelectionContainer(Modifier.weight(1f).padding(12.dp)) {
                    Text(output.trim(), Modifier.testTag("job-output:$key"), style = MaterialTheme.typography.bodySmall.let { if (run.session.isBlank()) it.copy(fontFamily = FontFamily.Monospace) else it }.contentDirection())
                }
                IconButton({ writeClipboardText(context, "Job", output) }, Modifier.testTag("job-copy:$key")) { Icon(Icons.Rounded.ContentCopy, uiText("Copy"), Modifier.size(18.dp)) }
            }
        }
        if (message.isNotBlank()) Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(uiText("Started by"), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(message, Modifier.testTag("job-message:$key"), style = MaterialTheme.typography.bodyMedium.contentDirection())
        }
        if (failed) Row(verticalAlignment = Alignment.CenterVertically) {
            Text(uiText("Couldn't load"), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton({ asked++ }) { Text(uiText("Retry")) }
        } else if (jobs.online && detail == null) SettingsSkeletonRows(1)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (jobCanRunAgain(lane, run, jobs.online, jobs.profile) && (lane.schedule != null || detail?.repeatable == true)) Button(enabled = !sent, modifier = Modifier.testTag("job-again:$key"), onClick = {
                if (!sent) {
                    sent = true
                    val schedule = lane.schedule
                    if (schedule == null) vm.sendAgain(lane.session, message, attempt) { sent = false }
                    else {
                        var started = false
                        runSchedule(vm, schedule) { started = true; jobs.refresh() }.invokeOnCompletion { if (!started) sent = false }
                    }
                }
            }) { Text(uiText("Run again")) }
            val chat = lane.session.ifBlank { run.session }
            if (chat.isNotBlank()) TextButton({ vm.openConversation(jobChatRow(chat, lane.profile, vm.ui.value.sessions, jobs.profile)) }, Modifier.testTag("job-chat:$key")) { Text(uiText("Open chat")) }
        }
    }
}

@Composable private fun JobDot(tick: RunTick, modifier: Modifier = Modifier) =
    Box(modifier.size(10.dp).background(rememberRunTickInks().getValue(tick), if (tick == RunTick.Failed) CutCornerShape(50) else CircleShape))

/** The lane's last 24 hours. The rows say all of it in words, so it is silent for TalkBack. */
@Composable private fun JobBar(lane: JobLane, now: Long) {
    val spans = remember(lane, now) { jobSpans(lane.runs, now) }
    if (spans.isEmpty()) return
    val inks = rememberRunTickInks()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("job-bar:${lane.key}").clearAndSetSemantics { }) {
        BoxWithConstraints(Modifier.fillMaxWidth().height(20.dp), contentAlignment = Alignment.CenterStart) {
            val dot = 10.dp
            val day = maxWidth - dot
            HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.outlineVariant)
            // A failure stays on top of what it overlaps.
            spans.sortedBy { it.tick == RunTick.Failed }.forEach { span ->
                Box(Modifier.offset(x = day * span.from).width(day * (span.to - span.from) + dot).height(dot)
                    .background(inks.getValue(span.tick), if (span.tick == RunTick.Failed && span.from == span.to) CutCornerShape(50) else CircleShape))
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(uiText("Yesterday"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(uiText("Now"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
