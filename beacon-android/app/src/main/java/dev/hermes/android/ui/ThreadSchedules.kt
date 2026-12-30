package dev.hermes.android.ui
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.tasks.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
/** The jobs that post into this thread, read from the Cron list the app already holds so the sheet opens filled. */
internal fun threadJobs(jobs: List<JSONObject>, threadId: String): List<JSONObject> = jobs.filter { deliversTo(it, threadTarget(threadId)) }
/** A thread's "Scheduled posts": the tasks whose results land in it, with the Schedules screen's pause, run, edit and delete, and a new task that already posts here. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable internal fun ThreadSchedulesSheet(vm: BeaconViewModel, threadId: String, title: String, preset: ThreadPostPreset? = null, onDismiss: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val crons = data["crons"]
    val delivery = data["cron-delivery"]
    val timezone = data["task-capabilities"]?.string("timezone").orEmpty()
    val presetTimezone = timezone.ifBlank { if (ui.connected && data["task-capabilities"] == null) "" else java.time.ZoneId.systemDefault().id }
    val targets = withThreadTarget(delivery?.rows("targets").orEmpty(), threadId, title)
    val needsPlugin = delivery != null && delivery.rows("targets").none { it.string("id") == "phone" }
    val jobs = threadJobs(crons?.rows("jobs").orEmpty(), threadId)
    val (active, completed) = splitSchedules(jobs)
    // First entry only: rows present when the sheet first has jobs take one short stagger; scrolling or refreshes never replay it.
    val entryJobs = active + completed
    val motionTier = rememberMotionTier()
    var entryStarted by remember { mutableStateOf(false) }
    var entryOrder by remember { mutableStateOf<Map<String, Int>>(emptyMap()) }
    LaunchedEffect(entryJobs.isNotEmpty()) {
        if (entryJobs.isEmpty() || entryStarted) return@LaunchedEffect
        entryStarted = true
        val order = entryJobs.take(6).mapIndexed { index, job -> job.string("id") to index }.toMap()
        entryOrder = order
        try {
            delay((beaconStaggerDelay(order.size, motionTier) + BeaconMotion.Standard + 60).toLong())
        } finally {
            entryOrder = emptyMap()
        }
    }
    val format = rememberScheduleFormat()
    val modelWords = rememberScheduleModelWords()
    val effortWords = rememberScheduleEffortWords()
    val whenWords = rememberScheduleWhen()
    val phoneZone = remember { java.time.ZoneId.systemDefault() }
    // A minute at a time while the sheet is open, so the ring and the relative words move with the clock (row 363).
    val now = rememberNowEvery()
    val nextTemplate = uiText("Next: {0}")
    val ranTemplate = uiText("Ran {0}")
    var showCompleted by rememberSaveable(ui.profile, threadId) { mutableStateOf(false) }
    val refresh: () -> Unit = { refreshSchedules(vm) }
    var pending by remember(threadId) { mutableStateOf("") }
    var busy by remember(threadId) { mutableStateOf(ScheduleBusy.None) }
    val actionScope = rememberCoroutineScope()
    val delete: (String) -> Unit = { id -> vm.openForm(ActionForm("Delete scheduled post?", "/api/crons/delete", emptyList(), json("job_id" to id), explanation = "It stops posting here. This can't be undone.", actionLabel = "Delete", onResult = { refresh() }, destructive = true)) }
    // A thread made before it reserved itself is saved now, so the posts set up here can land before its first message.
    LaunchedEffect(ui.origin, ui.owner, ui.profile, threadId) { vm.reserveThread(threadId); refresh() }
    // Row 110 MUST 5: a preset schedule opens once the profile timezone is known, seeded through the existing
    // BlueprintCard start parameter — the form reads the preset's cron string as its schedule.
    var presetOpened by remember(threadId, preset) { mutableStateOf(false) }
    LaunchedEffect(preset, presetTimezone) {
        if (preset != null && !presetOpened && presetTimezone.isNotBlank()) {
            presetOpened = true
            val card = BlueprintCard(
                key = "preset-${preset.name}",
                title = preset.label,
                runs = preset.label,
                fill = json("schedule" to preset.schedule),
            )
            cronForm(vm, null, targets, presetTimezone, refresh, deliver = threadTarget(threadId), format = format, modelWords = modelWords, start = card, effortWords = effortWords)
        }
    }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        DialogEscapeHandler(onDismiss = onDismiss)
        // As tall as its content, up to this cap, so one post does not leave an empty sheet.
        Column(Modifier.fillMaxWidth().heightIn(max = 520.dp).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    TextReveal(uiText("Scheduled posts"), textKey = "thread-schedules-title", modifier = Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                    Text(plainTitle(title).ifBlank { uiText("This thread") }, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                }
                IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, uiText("Close")) }
            }
            if (needsPlugin) BeaconLinks { MissingBeaconPluginState(compact = true) }
            else Button(onClick = { cronForm(vm, null, targets, timezone, refresh, deliver = threadTarget(threadId), format = format, modelWords = modelWords, effortWords = effortWords) }, modifier = Modifier.heightIn(min = 48.dp)) { Icon(Icons.Rounded.Add, null); Text(uiText("Add scheduled post"), Modifier.padding(start = 8.dp)) }
            // Row 295: a failed refresh says so above the saved posts, never in their place.
            if (crons?.has("_error") == true) ReadErrorRow(recordError(crons), refresh, "thread-schedules-retry", saved = jobs.isNotEmpty()) { Glass { it() } }
            when {
                crons == null -> Glass { SettingsSkeletonRows(2) }
                failedAndEmpty(crons.string("_error"), jobs) -> Unit
                jobs.isEmpty() -> Text(uiText("Nothing posts here yet."), color = MaterialTheme.colorScheme.onSurfaceVariant)
                else -> LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(active, key = { it.string("id") }) { job ->
                        val id = job.string("id")
                        val paused = schedulePaused(job)
                        Glass { Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 4.dp, bottom = 4.dp).then(entryOrder[id]?.let { Modifier.beaconStagger(it) } ?: Modifier), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Column(Modifier.weight(1f).padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(scheduleTitle(job, uiText("Scheduled task"), format.text("Call back"), format.text), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    ScheduleStatusChip(job)
                                }
                                ScheduleMenu(id, paused, scheduleEnded(job), true, pending.isBlank(),
                                    onPause = { pending = id; busy = if (paused) ScheduleBusy.Resume else ScheduleBusy.Pause; actionScope.launch { pauseSchedule(vm, job, refresh).join(); pending = ""; busy = ScheduleBusy.None } },
                                    onEdit = { cronForm(vm, job, targets, timezone, refresh, format = format, modelWords = modelWords, effortWords = effortWords) },
                                    onHistory = null,
                                    onDelete = { delete(id) })
                            }
                            Column(Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                describeSchedule(job.optJSONObject("schedule"), scheduleDisplay(job), scheduleZone(job, timezone).id, format).takeIf { it.isNotBlank() && !scheduleRepeatsOver(job) }?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                if (!paused) Text(if (scheduleNextRunAt(job).isBlank()) uiText("Not scheduled") else nextTemplate.replace("{0}", scheduleNextRun(scheduleNextRunAt(job), "", whenWords, now, phoneZone, format.is24Hour, format.locale)), style = MaterialTheme.typography.bodyMedium)
                                scheduleDeliveryError(job).takeIf { it.isNotBlank() }?.let { ScheduleDeliveryError(uiText(it)) }
                                if (pending == id) GoldThread(true, Modifier.fillMaxWidth())
                            }
                            ScheduleRunNow(id, pending.isBlank(), busy = if (pending == id) busy else ScheduleBusy.None) { pending = id; busy = ScheduleBusy.Run; actionScope.launch { runSchedule(vm, job, refresh).join(); pending = ""; busy = ScheduleBusy.None } }
                        } }
                    }
                    if (completed.isNotEmpty()) {
                        item(key = "completed-schedules") { CompletedHeader(completed.size, showCompleted, format.text("Completed schedules")) { showCompleted = !showCompleted } }
                        if (showCompleted) items(completed, key = { it.string("id") }) { job ->
                            Box(Modifier.fillMaxWidth().then(entryOrder[job.string("id")]?.let { Modifier.beaconStagger(it) } ?: Modifier)) {
                                CompletedScheduleRow(job.string("id"), scheduleTitle(job, uiText("Scheduled task"), format.text("Call back"), format.text), "",
                                    job.string("last_run_at").takeIf(String::isNotBlank)?.let { ranTemplate.replace("{0}", scheduleTime(it, phoneZone.id, "", format.is24Hour, format.locale)) } ?: uiText("No recorded run"),
                                    onHistory = null, historyOpen = false, onDelete = { delete(job.string("id")) })
                            }
                        }
                    }
                }
            }
        }
    }
}
