@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.*
import org.json.JSONObject
import dev.hermes.android.tasks.*
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
/** Every state [scheduleState] names; the card shows it through uiText. */
internal val ScheduleStateStrings = listOf("Paused", "Completed", "Running", "Failed", "Waiting", "Not confirmed")

/** Tasks' two inner views: the board first, the schedules second; Tasks opens on Schedules so schedules keep their tab. */
internal val TasksTabs = listOf("Board", "Schedules")
internal const val DefaultTasksTab = "Schedules"

/** The Model drop-down's own two words (row 430), translated where uiText can run. */
internal class ScheduleModelWords(val sameAsChat: String = "Same as chat", val notSetUp: String = "Not set up")

@Composable internal fun rememberScheduleModelWords(): ScheduleModelWords {
    val same = uiText("Same as chat")
    val notSetUp = uiText("Not set up")
    return remember(same, notSetUp) { ScheduleModelWords(same, notSetUp) }
}

/** The phone's clock and language, with the app's own schedule words translated and carrying the assistant's name. */
@Composable internal fun rememberScheduleFormat(): ScheduleFormat {
    val is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val locale = uiLocale()
    val words = ScheduleBuilderStrings.associateWith { assistantText(it) }
    val plural = pluralTextLookup()
    return remember(is24Hour, locale, words, plural) { ScheduleFormat(is24Hour, locale, text = { words[it] ?: it }, plural = plural) }
}

/** The schedule the form would save, in words, under the "When" fields; nothing while it is incomplete. */
@Composable fun ScheduleSummary(values: Map<String, String>, timezone: String) {
    val format = rememberScheduleFormat()
    val zoneName = rememberScheduleZoneNamer()
    val state = scheduleStateFrom { values[it].orEmpty() }
    val built = buildScheduleString(state).takeIf { it.isNotBlank() && (state.mode != ScheduleMode.Weekly || state.weekdays.isNotEmpty()) } ?: return
    // Typed text that is no schedule shape comes back as typed; that tells the owner nothing.
    // A typed cron code the pickers cannot hold is still described, so the owner sees what it means before saving.
    val text = (if (looksLikeCron(built)) describeCron(built, format) else null)
        ?: describeSchedule(scheduleObject(built), built, timezone, format).takeIf { it != built } ?: return
    Text(if (state.mode != ScheduleMode.Every) scheduleSummaryWithZone(text, timezone, zoneName) else text, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
}

/** The form's summary with the schedule's zone in plain words ("· Lisbon"), never its zone id ("Europe/Lisbon"); the text alone without a zone. */
internal fun scheduleSummaryWithZone(text: String, timezone: String, zoneName: (String) -> String): String =
    if (timezone.isBlank()) text else joinDots(text, zoneName(timezone))

@Composable fun TasksScreen(vm: BeaconViewModel, back: (() -> Unit)? = null) {
    if (back != null) rememberPredictiveBackState(true, back)
    val ui by vm.ui.collectAsStateWithLifecycle()
    val selectedTab = ui.tasksTab.takeIf { it in TasksTabs } ?: DefaultTasksTab
    val glyphDestination = if (selectedTab == "Board") "Kanban" else "Schedules"
    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Header(uiText("Tasks"), back = back, menu = LocalOpenNavigationMenu.current, glyphDestination = glyphDestination) {
                if (selectedTab == DefaultTasksTab) IconButton(onClick = { refreshSchedules(vm) }) { Icon(Icons.Rounded.Refresh, uiText("Refresh schedules")) }
            }
            TabRow(selectedTabIndex = TasksTabs.indexOf(selectedTab).coerceAtLeast(0)) {
                TasksTabs.forEach { tab ->
                    Tab(selected = selectedTab == tab, onClick = { vm.selectTasksTab(tab) }, modifier = Modifier.heightIn(min = 48.dp).testTag("tasks-tab-${tab.lowercase()}"),
                        text = { Text(uiText(tab), maxLines = 1, overflow = TextOverflow.Ellipsis) })
                }
            }
            if (selectedTab == "Board") KanbanScreen(vm, embedded = true, modifier = Modifier.weight(1f).fillMaxWidth())
            else Schedules(vm, Modifier.weight(1f).fillMaxWidth())
        }
    }
}
/**
 * One schedule card's rule in the phone's clock, or Hermes' when the rule cannot move without changing its meaning ([zoneNamed]).
 * [inHermesClock] is only the time of day in Hermes' clock ("8:00 AM"; the card adds "in Lisbon") when it differs from [description].
 */
internal class ScheduleCardClock(val description: String, val inHermesClock: String?, val zoneLabel: String, val zoneNamed: Boolean) {
    fun words(template: String): String = if (zoneNamed) scheduleZoneNamed(description, zoneLabel, template) else description
}

/** Hermes' zone as people say it when no localized name is known: "Europe/Lisbon" is "Lisbon". */
internal fun scheduleZoneCity(zoneId: String): String = zoneId.substringAfterLast('/').replace('_', ' ')

/**
 * Hermes' zone named in the app's language ("لشبونة" in Arabic): the localized exemplar city that [exemplar] gives for the zone, else the IANA city.
 * [exemplar] is the ICU lookup, passed in so the rule runs without the Android runtime.
 */
internal fun scheduleZoneName(zoneId: String, exemplar: (String) -> String? = { null }): String =
    runCatching { exemplar(zoneId) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: scheduleZoneCity(zoneId)

/** The zone namer for [locale], on Android's ICU zone names (the exemplar location name, e.g. the city a zone is known by). */
internal fun scheduleZoneNamer(locale: java.util.Locale): (String) -> String {
    val names = runCatching { android.icu.text.TimeZoneNames.getInstance(locale) }.getOrNull()
    return { zoneId -> scheduleZoneName(zoneId) { names?.getExemplarLocationName(it) } }
}

/** The zone namer for the app language, which is the phone's language when the app has it (see [nativeLanguageFor]). */
@Composable internal fun rememberScheduleZoneNamer(): (String) -> String {
    val locale = uiLocale()
    return remember(locale) { scheduleZoneNamer(locale) }
}

/** [text] with Hermes' zone after it, through the phone-language template "{0} ({1})". */
internal fun scheduleZoneNamed(text: String, label: String, template: String): String = template.replace("{0}", text).replace("{1}", label)

/** The instant a card's rule is read at: the next run when there is one, so the description agrees with the Next line; else [now]. */
internal fun scheduleReference(nextRunAt: String, now: java.time.Instant): java.time.Instant =
    runCatching { java.time.OffsetDateTime.parse(nextRunAt).toInstant() }.getOrDefault(now)

private sealed interface PhoneClock {
    /** The rule in the phone's clock. */
    class Moved(val schedule: JSONObject) : PhoneClock
    /** The rule holds no clock time, so it reads the same anywhere. */
    object Same : PhoneClock
    /** The rule has a clock time that cannot move (a day rule across midnight, a window that wraps): it stays in Hermes' clock. */
    object Fixed : PhoneClock
}

private val plainCronNumbers = Regex("\\d+(,\\d+)*")

// A star, a number or a-b, each with an optional step, and comma lists of those.
private fun cronNumbers(field: String, low: Int, high: Int): List<Int>? = field.split(',').flatMap { item ->
    val range = item.substringBefore('/')
    val gap = item.substringAfter('/', "1").toIntOrNull()?.takeIf { it >= 1 } ?: return null
    val (from, to) = when {
        range == "*" -> low to high
        '-' in range -> (range.substringBefore('-').toIntOrNull() ?: return null) to (range.substringAfter('-').toIntOrNull() ?: return null)
        else -> if ('/' in item) return null else (range.toIntOrNull() ?: return null).let { it to it }
    }
    if (from < low || to > high || from > to) return null
    (from..to step gap).toList()
}.distinct().sorted().takeIf { it.isNotEmpty() }

/** A schedule object as the phone's clock reads it, read at [reference] so a daylight-saving change in either zone is the one that applies to that run. */
private fun moveToPhoneClock(schedule: JSONObject?, hermes: java.time.ZoneId, phone: java.time.ZoneId, reference: java.time.Instant): PhoneClock = if (schedule == null) PhoneClock.Same else when (schedule.string("kind")) {
    "once" -> {
        val at = onceInZone(schedule.string("run_at"), hermes)
        if (at == null) PhoneClock.Same else PhoneClock.Moved(json("kind" to "once", "run_at" to at.toString()))
    }
    "cron" -> moveCronToPhoneClock(schedule.string("expr", schedule.string("expression")), hermes, phone, reference)
    else -> PhoneClock.Same
}

private fun moveCronToPhoneClock(expr: String, hermes: java.time.ZoneId, phone: java.time.ZoneId, reference: java.time.Instant): PhoneClock {
    // What the describer cannot put in words shows no clock time either way.
    if (describeCron(expr, ScheduleFormat(locale = java.util.Locale.ROOT)) == null) return PhoneClock.Same
    val p = expr.trim().split(Regex("\\s+")).takeIf { it.size == 5 } ?: return PhoneClock.Same
    val minutes = cronNumbers(p[0], 0, 59) ?: return PhoneClock.Same
    val hours = cronNumbers(p[1], 0, 23) ?: return PhoneClock.Same
    val date = reference.atZone(hermes).toLocalDate()
    val dayRule = p[2] != "*" || p[4] != "*"
    // Every time of day the rule fires, as the phone's clock reads it on the day of the reference run, and how many days that moves it.
    class Fired(val hour: Int, val minute: Int, val originalMinute: Int, val days: Long)
    val fired = hours.flatMap { h -> minutes.map { m ->
        val at = java.time.ZonedDateTime.of(date, java.time.LocalTime.of(h, m), hermes).withZoneSameInstant(phone)
        Fired(at.hour, at.minute, m, java.time.temporal.ChronoUnit.DAYS.between(date, at.toLocalDate()))
    } }
    val crossesMidnight = fired.any { it.days != 0L }
    val rest = "${p[2]} ${p[3]} ${p[4]}"
    val rewritten: String = when {
        // A few fixed times a day ("8:00", "9:00, 17:00"): each moves on its own.
        plainCronNumbers.matches(p[0]) && plainCronNumbers.matches(p[1]) && (minutes.size == 1 || hours.size == 1) -> {
            if (dayRule && crossesMidnight) return PhoneClock.Fixed
            val times = fired.map { it.hour to it.minute }.distinct().sortedWith(compareBy({ it.first }, { it.second }))
            when {
                times.map { it.second }.distinct().size == 1 -> "${times[0].second} ${times.map { it.first }.joinToString(",")} $rest"
                times.map { it.first }.distinct().size == 1 -> "${times.map { it.second }.joinToString(",")} ${times[0].first} $rest"
                else -> return PhoneClock.Fixed
            }
        }
        // Every few minutes all day names no time of day.
        hours.size == 24 && minutes.size > 1 -> return PhoneClock.Same
        // Hourly at a minute past: only the minute moves.
        hours.size == 24 -> {
            if (dayRule && crossesMidnight) return PhoneClock.Fixed
            "${fired.map { it.minute }.distinct().singleOrNull() ?: return PhoneClock.Fixed} * $rest"
        }
        // A window of hours moves as a whole, never wrapping past midnight and never off its minutes.
        else -> {
            if (crossesMidnight || fired.any { it.minute != it.originalMinute }) return PhoneClock.Fixed
            "${p[0]} ${fired.map { it.hour }.distinct().sorted().joinToString(",")} $rest"
        }
    }
    // A rewritten rule the describer cannot read would show less than the original did.
    if (describeCron(rewritten, ScheduleFormat(locale = java.util.Locale.ROOT)) == null) return PhoneClock.Fixed
    return PhoneClock.Moved(json("kind" to "cron", "expr" to rewritten))
}

/** Just the times of day [rule] fires at in [hermes]' clock: "8:00 AM", "9:00 AM, 5:00 PM" or the window "7:00 AM–10:00 PM"; null when it names none. */
private fun scheduleClockOnly(rule: JSONObject, hermes: java.time.ZoneId, f: ScheduleFormat): String? = when (rule.string("kind")) {
    "once" -> rule.string("run_at").let { runAt ->
        onceInZone(runAt, hermes)?.atZoneSameInstant(hermes)?.let { f.clock(it.hour, it.minute) }
    }
    "cron" -> cronClockOnly(rule.string("expr", rule.string("expression")), f)
    else -> null
}

private fun cronClockOnly(expr: String, f: ScheduleFormat): String? {
    val p = expr.trim().split(Regex("\\s+")).takeIf { it.size == 5 } ?: return null
    val minutes = cronNumbers(p[0], 0, 59) ?: return null
    val hours = cronNumbers(p[1], 0, 23) ?: return null
    // A few fixed times a day, as the describer words them.
    if (plainCronNumbers.matches(p[0]) && plainCronNumbers.matches(p[1]) && (minutes.size == 1 || hours.size == 1) && minutes.size * hours.size <= 6)
        return hours.flatMap { h -> minutes.map { m -> f.clock(h, m) } }.joinToString(", ")
    if (hours.size == 24) return null
    // A window: several minutes an hour read from the first hour to the end of the last; one minute from its first run to its last.
    if (minutes.size == 1) return "${f.clock(hours.first(), minutes[0])}–${f.clock(hours.last(), minutes[0])}"
    val runs = hours.fold(mutableListOf<IntRange>()) { runs, h ->
        if (runs.isNotEmpty() && runs.last().last + 1 == h) runs[runs.lastIndex] = runs.last().first..h else runs.add(h..h)
        runs
    }
    return runs.joinToString(", ") { "${f.clock(it.first, 0)}–${f.clock(it.last + 1, 0)}" }
}

/**
 * A schedule card's rule and clock (UX-38): every time on the card in the phone's zone, Hermes' time of day only on a second line and only when it
 * differs, and a rule that cannot be converted kept whole in Hermes' zone, named. A blank or unknown [hermesZoneId] (no plugin) changes nothing.
 */
internal fun scheduleCardClock(schedule: JSONObject?, display: String, hermesZoneId: String, phone: java.time.ZoneId, reference: java.time.Instant, f: ScheduleFormat, zoneName: (String) -> String = ::scheduleZoneCity): ScheduleCardClock {
    val own = describeSchedule(schedule, display, hermesZoneId, f)
    val city = zoneName(hermesZoneId)
    val hermes = runCatching { java.time.ZoneId.of(hermesZoneId) }.getOrNull()
    if (hermes == null) return ScheduleCardClock(own, null, city, false)
    val rule = schedule?.takeIf { it.string("kind") in setOf("interval", "once", "cron") } ?: scheduleObject(display)
    val at = rule?.takeIf { it.string("kind") == "once" }?.let { onceInZone(it.string("run_at"), hermes)?.toInstant() } ?: reference
    if (hermes.rules.getOffset(at) == phone.rules.getOffset(at)) return ScheduleCardClock(own, null, city, false)
    return when (val moved = moveToPhoneClock(rule, hermes, phone, reference)) {
        PhoneClock.Same -> ScheduleCardClock(own, null, city, false)
        PhoneClock.Fixed -> ScheduleCardClock(own, null, city, true)
        is PhoneClock.Moved -> describeSchedule(moved.schedule, "", phone.id, f).let { mine -> ScheduleCardClock(mine, if (own != mine) rule?.let { scheduleClockOnly(it, hermes, f) } else null, city, false) }
    }
}

/** The phone's own words for "when it runs next", already translated. */
@Composable internal fun rememberScheduleWhen(): ScheduleWhenWords {
    val due = uiText("Due now"); val minutes = uiText("in {0} min"); val today = uiText("Today {0}"); val tomorrow = uiText("Tomorrow {0}")
    return remember(due, minutes, today, tomorrow) { ScheduleWhenWords(due, minutes, today, tomorrow) }
}

/** A schedule's state as a glyph-plus-word pill: Active (Waiting while the scheduler is stopped), Paused, Failed or Running. */
@Composable internal fun ScheduleStatusChip(job: JSONObject, modifier: Modifier = Modifier) {
    val chip = ScheduleChip.of(job)
    // Under a stopped scheduler a job would run but cannot: it waits, it is not Active (the banner above says why).
    val stalled = chip == ScheduleChip.Active && scheduleGatewayNeedsAttention(job)
    val status = if (stalled) SettingsStatus.Attention else when (chip) {
        ScheduleChip.Active -> SettingsStatus.Ok
        ScheduleChip.Paused, ScheduleChip.Completed -> SettingsStatus.Off
        ScheduleChip.Failed -> SettingsStatus.Error
        ScheduleChip.Running -> SettingsStatus.Working
        ScheduleChip.Unconfirmed -> SettingsStatus.Attention
    }
    val word = uiText(if (stalled) "Waiting" else when (chip) {
        ScheduleChip.Active -> "Active"
        ScheduleChip.Paused -> "Paused"
        ScheduleChip.Failed -> "Failed"
        ScheduleChip.Running -> "Running"
        ScheduleChip.Completed -> "Completed"
        ScheduleChip.Unconfirmed -> "Not confirmed"
    })
    val words = uiTextLookup()
    val reason = remember(chip, job, words) { if (chip == ScheduleChip.Failed) scheduleFailureReason(job, words) else "" }
    if (reason.isBlank()) SettingsStatusPill(status, word, modifier.testTag("schedule-status:${job.string("id")}"))
    else FlowRow(modifier, horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        SettingsStatusPill(status, word, Modifier.testTag("schedule-status:${job.string("id")}"))
        ScheduleFailureLine(job.string("id"), reason)
    }
}

internal const val SCHEDULE_DIDNT_RUN = "Didn't run."
private val schedulerBeforeStart = Regex(
    """^(?:Dispatch claim rejected;|Executor dispatch failed:|Dispatch preparation failed:|\[blocked_config(?::silent)?\]|Failed to compute next run for recurring schedule \()"""
)
private val schedulerInterrupted = Regex(
    """^(?:Interrupted by (?:gateway )?shutdown before |Gateway shutdown \([^)]+\) killed the job's tool subprocess before the run finished\.|Stale in-flight claim force-released after )"""
)
/** Known Hermes reasons get catalog copy. The raw details stay in run history. */
internal fun scheduleFailureReason(job: JSONObject, translate: (String) -> String = { it }): String {
    val status = job.string("last_status")
    if (scheduleState(job) != "Failed") return ""
    if (status == "delivery_failed") return if (job.string("last_delivery_error").isBlank()) translate(NOT_DELIVERED_LINE) else ""
    val raw = job.string("last_error").trimStart()
    val line = raw.lineSequence().firstOrNull().orEmpty().trimEnd()
    val knownName = job.string("job_name").ifBlank { job.string("name") }
    scheduleFailure(raw, knownName)?.let { return failureWords(it, translate) }
    if (line.startsWith("live adapter send failed:") || line.startsWith("live adapter delivery to ")) {
        return scheduleDeliveryFailure(line)?.line?.let(translate).orEmpty()
    }
    return when {
        status == "blocked_config" || schedulerBeforeStart.containsMatchIn(line) -> translate(SCHEDULE_DIDNT_RUN)
        schedulerInterrupted.containsMatchIn(line) -> translate("The run was interrupted.")
        line == "Agent completed but produced empty response (model error, timeout, or misconfiguration)" -> translate("No reply came back.")
        line == "RuntimeError: Every tool call in this run was refused before it ran (by a plugin, guardrail, scope, terminal guard or approval policy); no work was done." -> translate("Its tools were blocked.")
        else -> translate(rawScheduleFailureCause(raw, job.optBoolean("no_agent"))?.line ?: COULDNT_FINISH_LINE)
    }
}

@Composable private fun ScheduleFailureLine(id: String, reason: String) {
    Text(reason, Modifier.testTag("schedule-failure:$id"), style = MaterialTheme.typography.bodySmall.contentDirection(),
        color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/** Edit, run history, pause or resume, and delete behind one overflow button. */
@Composable internal fun ScheduleMenu(id: String, paused: Boolean, ended: Boolean, canEdit: Boolean, enabled: Boolean, onPause: () -> Unit, onEdit: () -> Unit, onHistory: (() -> Unit)?, onDelete: () -> Unit) {
    var open by rememberSaveable(id) { mutableStateOf(false) }
    val error = MaterialTheme.colorScheme.error
    Box {
        SettingsIconButton(Icons.Rounded.MoreVert, uiText("Schedule actions"), { open = true }, Modifier.testTag("schedule-menu:$id"))
        GlassDropdownMenu(open, { open = false }) {
            if (canEdit) DropdownMenuItem({ Text(uiText("Edit")) }, { open = false; onEdit() }, Modifier.testTag("schedule-action:$id:edit"), leadingIcon = { Icon(Icons.Rounded.Edit, null) }, enabled = enabled)
            if (onHistory != null) DropdownMenuItem({ Text(uiText("Run history")) }, { open = false; onHistory() }, Modifier.testTag("schedule-action:$id:history"), leadingIcon = { Icon(Icons.Rounded.History, null) })
            DropdownMenuItem({ Text(uiText(if (paused) "Resume" else "Pause")) }, { open = false; onPause() }, Modifier.testTag("schedule-action:$id:pause"),
                leadingIcon = { Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, null) }, enabled = enabled && !ended)
            HorizontalDivider()
            DropdownMenuItem({ Text(uiText("Delete"), color = error) }, { open = false; onDelete() }, Modifier.testTag("schedule-action:$id:delete"), leadingIcon = { Icon(Icons.Rounded.Delete, null, tint = error) }, enabled = enabled)
        }
    }
}

/** What a card is doing now: nothing, a run, a pause or a resume. */
internal enum class ScheduleBusy { None, Run, Pause, Resume, Stop }
/** The Run now button's words: Run now at rest, otherwise the action in flight on that card. */
internal fun scheduleRunLabel(busy: ScheduleBusy): String = when (busy) {
    ScheduleBusy.None -> "Run now"
    ScheduleBusy.Run -> "Running…"
    ScheduleBusy.Pause -> "Pausing…"
    ScheduleBusy.Resume -> "Resuming…"
    ScheduleBusy.Stop -> "Stopping…"
}
/** The fixed words [scheduleRunLabel] can return; each must be translated. */
internal val ScheduleRunStrings = listOf("Run now", "Running…", "Pausing…", "Resuming…", "Stopping…")

/**
 * Row 449: four rows at rest. The words are measured first; when they would be cut beside the buttons' words, each button is given
 * only its icon's width.
 */
@Composable private fun ScheduleWordsAndButtons(words: @Composable () -> Unit, buttons: @Composable () -> Unit) {
    Layout(listOf(words, buttons), Modifier.fillMaxWidth()) { (head, tail), constraints ->
        val gap = 6.dp.roundToPx()
        val width = constraints.maxWidth
        val line = head.single()
        val wanted = line.maxIntrinsicWidth(constraints.maxHeight) + tail.sumOf { gap + it.maxIntrinsicWidth(constraints.maxHeight) }
        val widest = if (wanted > width) ButtonDefaults.MinWidth.roundToPx() else width
        val placed = tail.map { it.measure(Constraints(maxWidth = widest)) }
        val taken = placed.sumOf { gap + it.width }
        val said = line.measure(Constraints(maxWidth = (width - taken).coerceAtLeast(0)))
        val height = maxOf(said.height, placed.maxOf { it.height })
        layout(width, height) {
            said.placeRelative(0, (height - said.height) / 2)
            var x = width - taken + gap
            placed.forEach { it.placeRelative(x, (height - it.height) / 2); x += it.width + gap }
        }
    }
}

/** A button's word, drawn only when all of it fits; TalkBack hears it either way. */
private fun Modifier.wholeOrHidden(): Modifier = clipToBounds().layout { measurable, constraints ->
    val whole = measurable.maxIntrinsicWidth(constraints.maxHeight)
    val fits = whole <= constraints.maxWidth
    val word = measurable.measure(if (fits) constraints else constraints.copy(minWidth = 0, maxWidth = whole))
    layout(if (fits) word.width else 0, word.height) { word.place(0, 0) }
}

/** Run now, or, while [busy], the same place saying which action is in flight (the card's progress bar shows it too). */
@Composable internal fun ScheduleRunNow(id: String, enabled: Boolean, busy: ScheduleBusy = ScheduleBusy.None, onClick: () -> Unit) {
    TextButton(onClick, Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.surfaceContainerHigh).testTag("schedule-run:$id"), enabled = enabled && busy == ScheduleBusy.None) {
        Icon(Icons.Rounded.Bolt, null, Modifier.size(18.dp)); Text(uiText(scheduleRunLabel(busy)), Modifier.wholeOrHidden().padding(start = 6.dp), maxLines = 1)
    }
}

/** Idea 235: Stop, beside Run now, while Hermes is in the middle of a run of this schedule. */
@Composable internal fun ScheduleStop(id: String, enabled: Boolean, busy: Boolean = false, tag: String = "schedule-stop:$id", onClick: () -> Unit) {
    TextButton(onClick, Modifier.heightIn(min = 48.dp).testTag(tag), enabled = enabled && !busy) {
        Icon(Icons.Rounded.StopCircle, null, Modifier.size(18.dp)); Text(uiText("Stop"), Modifier.wholeOrHidden().padding(start = 6.dp), maxLines = 1)
    }
}

internal fun scheduleCountFailure(shown: String, failures: Map<String, String>, aggregate: String): String? =
    aggregate.takeUnless { it.isBlank() || failures.size == 1 && failures[shown] == it }

@Composable internal fun ScheduleDeliveryCount(count: Int, failure: String?) {
    val label = "+$count"
    val ink = if (failure == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
    if (failure != null) Icon(Icons.Rounded.Error, null, Modifier.size(14.dp), tint = ink)
    Text(label, Modifier.semantics { if (failure != null) contentDescription = "$label \u00b7 $failure" },
        style = MaterialTheme.typography.labelSmall, color = ink, maxLines = 1)
}

@Composable private fun deliveryTargetErrors(error: String, targets: List<String>): Map<String, String> = key(error, targets) {
    produceState(emptyMap<String, String>()) {
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { scheduleDeliveryTargets(error, targets) }
    }.value
}

/** A result that could not be delivered: the error glyph and Hermes' words, never colour alone. */
@Composable internal fun ScheduleDeliveryError(text: String) {
    val ink = rememberSettingsStatusPalette().error
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.Top) {
        Icon(Icons.Rounded.Error, null, Modifier.size(16.dp).padding(top = 2.dp), tint = ink)
        Text(text, style = MaterialTheme.typography.bodySmall, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** The one schedule another page asked Schedules to open. */
internal const val SCHEDULE_ASKED_KEY = "schedule-asked"

internal fun scheduleListAnswered(crons: JSONObject, askedAt: Long): Boolean =
    askedAt > 0 && crons.optLong("_crons_read_at") > askedAt &&
        !crons.has("_error") && !crons.optBoolean("cron_unavailable") && crons.optJSONArray("jobs") != null

internal fun scheduleWishOnPage(wantedProfile: String, profile: String, tab: String, tasksTab: String): Boolean =
    wantedProfile == profile && tab == "Tasks" && tasksTab == "Schedules"

internal fun scheduleListNeedsFollowUp(crons: JSONObject, askedAt: Long, followed: Boolean): Boolean =
    !followed && crons.optLong("_crons_attempt_at", crons.optLong("_crons_read_at")) in 1..askedAt

@Composable private fun Schedules(vm: BeaconViewModel, modifier: Modifier) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val profileCatalog = data["navigation-profiles"]
    val profileRows = remember(profileCatalog) { profileCatalog?.rows("profiles").orEmpty() }
    val profileName = profileNamer(vm, profileRows)
    val profileLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    var selected by rememberSaveable(ui.profile) { mutableStateOf("") }
    var showCompleted by rememberSaveable(ui.profile) { mutableStateOf(false) }
    val actionScope = rememberCoroutineScope()
    var pending by remember(ui.profile) { mutableStateOf("") }
    var busy by remember(ui.profile) { mutableStateOf(ScheduleBusy.None) }
    val crons = data["crons"]
    val jobs = remember(crons) { crons?.rows("jobs").orEmpty() }
    val gatewayNeedsAttention = remember(crons) { jobs.any { !schedulePaused(it) && scheduleGatewayNeedsAttention(it) } }
    val (active, completed) = remember(crons) { splitSchedules(jobs) }
    // Beacon's own background jobs are not the owner's day, as on the drawer's tile; "What needs you" is one the owner knows by name.
    val ribbonJobs = remember(crons) { jobs.filter { !scheduleNameOnly(it) || proactiveKind(it) == "watch_email" } }
    val refresh: () -> Unit = { refreshSchedules(vm) }
    val stop: (JSONObject) -> Unit = { job -> pending = job.string("id"); busy = ScheduleBusy.Stop; actionScope.launch { stopSchedule(vm, job, refresh).join(); pending = ""; busy = ScheduleBusy.None } }
    LaunchedEffect(ui.origin, ui.owner, ui.profile) { refresh(); if (ui.connected) vm.ensureLoaded("navigation-profiles", "/api/profiles") }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, selected, crons) {
        if (selected.isNotBlank()) jobs.firstOrNull { it.string("id") == selected }?.let { reloadScheduleRun(vm, it) }
    }
    val capabilities = data["task-capabilities"]
    val timezone = capabilities?.string("timezone").orEmpty()
    val format = rememberScheduleFormat()
    val whenWords = rememberScheduleWhen()
    val modelWords = rememberScheduleModelWords()
    val effortWords = rememberScheduleEffortWords()
    val phoneZone = remember { java.time.ZoneId.systemDefault() }
    val phoneZoneId = remember { runCatching { java.time.ZoneId.systemDefault().id }.getOrNull() }
    val schedulePageSettings = rememberNativeHermesPageSettings(vm, vm.settingsProfileClient(), enabled = ui.connected)
    val offerVisible = schedulePageSettings.settings != null && phoneTimeZoneOfferVisible(schedulePageSettings.state, timezone, phoneZoneId)
    val zoneName = rememberScheduleZoneNamer()
    // A minute at a time while Schedules is open, so the countdown and the words under it move with the clock (row 363, Root review
    // 15 Dec: read once per list, an hourly job still showed its first minute two runs later).
    val now = rememberNowEvery()
    val today = now.atZone(phoneZone).toLocalDate()
    val readRuns: (JSONObject) -> Unit = { job ->
        if (ui.connected && scheduleHistoryWanted(data["cron-history:${job.string("id")}"], job.string("last_run_at"))) reloadScheduleRun(vm, job, quiet = true)
    }
    LaunchedEffect(crons, today, ui.connected) {
        ribbonJobs.filter { job -> scheduleInstant(job.string("last_run_at"))?.atZone(phoneZone)?.toLocalDate() == today }.forEach(readRuns)
    }
    // A run writes its time when it ends, so the list is asked again each minute until a run that came due shows up in it.
    var openRuns by remember(ui.origin, ui.owner, ui.profile) { mutableStateOf(emptyMap<String, java.time.Instant>()) }
    var following by remember { mutableStateOf(false) }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, now) {
        openRuns = openScheduleRuns(openRuns, ribbonJobs, now)
        if (ui.connected && openRuns.values.any { java.time.Duration.between(it, now) <= ScheduleDueWatch }) {
            following = true
            try { vm.load("crons", "/api/crons", quiet = true).join() } finally { following = false }
        }
    }
    val histories = ribbonJobs.map { data["cron-history:${it.string("id")}"] }
    val untitled = uiText("Untitled schedule")
    val lanes = remember(ribbonJobs, histories, now, phoneZone, timezone, untitled, format) {
        todayLanes(ribbonJobs, now, phoneZone, timezone, { scheduleTitle(it, untitled, format.text("Call back"), format.text) }) { data["cron-history:$it"] }
    }
    val deliveries = data["cron-delivery"]?.rows("targets").orEmpty()
    // Idea 236: the automations Hermes ships, read once per answer of the plugin route, so the strip does not rebuild on every clock tick.
    val blueprintAnswer = data["schedule-blueprints"]
    val blueprints = remember(blueprintAnswer) { blueprintCards(blueprintAnswer) }
    val suggestionAnswer = data["cron-suggestions"]
    val suggestions = remember(suggestionAnswer) { cronSuggestions(suggestionAnswer) }
    val deleteTitle = uiText("Delete schedule")
    val deleteAction = uiText("Delete")
    val callBack = format.text("Call back")
    val delete: (JSONObject) -> Unit = { job -> vm.openForm(ActionForm(deleteTitle, "/api/crons/delete", emptyList(), json("job_id" to job.string("id")), explanation = scheduleTitle(job, untitled, callBack, format.text), actionLabel = deleteAction, onResult = { refresh() }, destructive = true)) }
    val ranTemplate = uiText("Ran {0}")
    val lastTemplate = uiText("Last: {0}")
    val notScheduled = uiText("Not scheduled")
    val noRun = uiText("No recorded run")
    val zoneNamedTemplate = uiText("{0} ({1})")
    val chipsText = uiTextLookup()
    val aThread = uiText("A thread")
    val gridState = rememberLazyGridState()
    val motionEnabled = rememberNativeMotionEnabled()
    // Counted, so a second tap on the same lane scrolls again.
    var jump by remember(ui.profile) { mutableStateOf(0 to "") }
    // Row 365: a run tapped on the bots' agenda opens its own card.
    val wish = data[SCHEDULE_ASKED_KEY]?.takeIf { it.string("profile", ui.profile) == ui.profile }
    val asked = wish?.string("id").orEmpty()
    val askedAt = wish?.optLong("asked_at") ?: 0L
    fun ownsWish(): Boolean = wish != null && vm.data.value[SCHEDULE_ASKED_KEY] === wish &&
        vm.ui.value.let { scheduleWishOnPage(ui.profile, it.profile, it.tab, it.tasksTab) }
    fun selectTappedSchedule(id: String, toggle: Boolean = false) {
        val previous = vm.data.value[SCHEDULE_ASKED_KEY]?.string("id").orEmpty()
        val closing = toggle && selected == id
        if (previous.isNotEmpty() && (previous != id || closing)) vm.storeData(SCHEDULE_ASKED_KEY, JSONObject())
        selected = if (closing) "" else id
    }
    val fresh = crons?.let { scheduleListAnswered(it, askedAt) } == true
    LaunchedEffect(asked, askedAt) {
        if (wish == null || asked.isBlank() || fresh || wish.optBoolean("followed")) return@LaunchedEffect
        vm.load("crons", "/api/crons", quiet = true).join()
        val answer = vm.data.value["crons"] ?: return@LaunchedEffect
        if (ownsWish() && vm.ui.value.connected && scheduleListNeedsFollowUp(answer, askedAt, wish.optBoolean("followed"))) {
            wish.put("followed", true)
            vm.load("crons", "/api/crons", quiet = true)
        }
    }
    val scheduleGone = uiText("That schedule is gone.")
    LaunchedEffect(asked, askedAt, crons) {
        if (asked.isBlank() || !ownsWish()) return@LaunchedEffect
        val found = jobs.any { it.string("id") == asked }
        if (found) {
            if (selected != asked) {
                selected = asked
                if (completed.any { it.string("id") == asked }) showCompleted = true
                jump = jump.first + 1 to asked
            }
        } else if (fresh) {
            if (selected == asked) selected = ""
            vm.notice(scheduleGone)
        }
        // An older hit can open the card immediately, but only a new read can confirm it still exists.
        if (fresh) vm.storeData(SCHEDULE_ASKED_KEY, JSONObject())
    }
    val header = mutableListOf<Pair<String, @Composable () -> Unit>>()
    fun row(key: String, content: @Composable () -> Unit) { header += key to content }
    // One row: a day without runs leaves no gap, and a ribbon that comes with the answer is not added above what is on screen.
    row("inbox") {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            ScheduleTodayRibbon(lanes, now, phoneZone, format) { id ->
                selectTappedSchedule(id)
                if (completed.any { it.string("id") == id }) showCompleted = true
                jump = jump.first + 1 to id
            }
            InboxSection(vm, Modifier.fillMaxWidth(), schedulesFailed = crons?.has("_error") == true)
        }
    }
    if (gatewayNeedsAttention) row("schedules-stopped") { Glass { SettingsErrorRow(uiText("Schedules aren't running. Start Hermes on your computer."), null, "") } }
    if (offerVisible) row("schedule-time-zone-offer") { NativeScheduleTimeZoneOffer(vm, schedulePageSettings, visible = true, scope = actionScope) }
    if (suggestions.isNotEmpty()) row("schedule-suggestions") { SuggestedSchedules(suggestions) { id, add -> decideSuggestion(vm, id, add, refresh) } }
    // Idea 236: Hermes' own ready-made automations, one quiet card each; a card opens Create schedule already saying what it says.
    if (blueprints.isNotEmpty()) row("schedule-templates") {
        // A card's timing in the words and clock of the schedules below it; Hermes' own English only for a timing Beacon cannot describe.
        BlueprintStrip(blueprints.map { it to scheduleCardClock(scheduleObject(blueprintSchedule(it)), it.runs, timezone, phoneZone, now, format, zoneName).words(zoneNamedTemplate) }) { card -> cronForm(vm, null, deliveries, timezone, refresh, format = format, modelWords = modelWords, start = card, effortWords = effortWords) }
    }
    if (crons?.optBoolean("cron_unavailable") == true) row("schedules-unavailable") { EmptyState(uiText("Schedules are unavailable"), uiText("Schedules aren't enabled. Check the connection in Settings."), Icons.Rounded.EventBusy) }
    if (crons?.has("_error") == true) row("schedules-error") { ReadErrorRow(recordError(crons), refresh, saved = jobs.isNotEmpty()) { Glass { it() } } }
    if (crons == null) row("schedules-loading") { Glass { SettingsSkeletonRows(3) } }
    LaunchedEffect(jump) {
        // The cards follow the header rows; the completed ones follow the cards and their own heading.
        val at = (active.map { it.string("id") } + "" + completed.map { it.string("id") }).indexOf(jump.second.ifBlank { return@LaunchedEffect })
        if (at >= 0) { if (motionEnabled) gridState.animateScrollToItem(header.size + at) else gridState.scrollToItem(header.size + at) }
    }
    Box(modifier.fillMaxSize()) {
            LazyVerticalGrid(GridCells.Adaptive(278.dp), Modifier.align(androidx.compose.ui.Alignment.TopCenter).widthIn(max = 720.dp).fillMaxSize().testTag("schedules-list"), state = gridState, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 100.dp), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        items(header, key = { it.first }, span = { GridItemSpan(maxLineSpan) }) { it.second() }
        items(active.size, key = { active[it].string("id") }) { index ->
            val job = active[index]
            val id = job.string("id")
            val callback = scheduleIsCallback(job)
            val paused = schedulePaused(job)
            val idle = pending.isBlank()
            val opened = selected == id
            val toggle = { selectTappedSchedule(id, toggle = true) }
            val strip = data["cron-history:$id"]
            val state = scheduleState(job, strip)
            Glass(Modifier.testTag("schedule-card:$id").semantics { isTraversalGroup = true }.animateContentSize().alpha(if (state == "Paused") .85f else 1f).clip(MaterialTheme.shapes.large).clickable(onClick = toggle)) {
                Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val nextRunAt = scheduleNextRunAt(job)
                    val clock = scheduleCardClock(job.optJSONObject("schedule"), scheduleDisplay(job), scheduleZone(job, timezone).id, phoneZone, scheduleReference(nextRunAt, now), format, zoneName)
                    val named: (String) -> String = { text -> if (clock.zoneNamed) scheduleZoneNamed(text, clock.zoneLabel, zoneNamedTemplate) else text }
                    val nextText = if (paused) uiText(state) else scheduleNextRun(nextRunAt, notScheduled, whenWords, now, phoneZone, format.is24Hour, format.locale)
                    val lastRun = job.string("last_run_at")
                    LaunchedEffect(id, lastRun, ui.connected) { readRuns(job) }
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ScheduleCountdownRing(job, scheduleRingFraction(lastRun, nextRunAt, now), nextText.takeUnless { paused }.orEmpty(), uiText("Run history"), stateLabel = uiText(state), history = strip, onOpen = toggle)
                        Text(scheduleTitle(job, untitled, format.text("Call back"), format.text), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, maxLines = if (opened) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                        ScheduleMenu(id, paused, scheduleEnded(job), !callback, idle,
                            onPause = { pending = id; busy = if (paused) ScheduleBusy.Resume else ScheduleBusy.Pause; actionScope.launch { pauseSchedule(vm, job, refresh).join(); pending = ""; busy = ScheduleBusy.None } },
                            onEdit = { cronForm(vm, job, deliveries, timezone, refresh, format = format, modelWords = modelWords, effortWords = effortWords) },
                            onHistory = { selectTappedSchedule(id) }, onDelete = { delete(job) })
                    }
                    val rule = if (scheduleRepeatsOver(job)) null else clock  // an ended rule names no time that will not come
                    val meta = listOf(nextText.takeIf(String::isNotBlank), rule?.description?.takeIf(String::isNotBlank)?.let(named), rule?.inHermesClock?.let { "$it ${clock.zoneLabel}" }).filterNotNull().joinToString(" \u00b7 ")
                    // Row 449: four rows at rest (title, when, what with what it runs on, where it goes), however much a schedule has to say.
                    val metaLines = if (opened) Int.MAX_VALUE else 2
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(meta, Modifier.weight(1f).testTag("schedule-description:$id"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = metaLines, overflow = TextOverflow.Ellipsis)
                        ScheduleRunStrip(strip)
                    }
                    val pinnedWords = schedulePinnedSummary(data["picker:models"], job.string("provider"), job.string("model"), job.string("reasoning_effort"), effortWords)
                    val body = scheduleBody(job, callbackReason(capabilities, id), format.text)
                    if (body.isNotBlank() || pinnedWords.isNotBlank()) Row(verticalAlignment = androidx.compose.ui.Alignment.Top, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(body, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (opened) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                        if (pinnedWords.isNotBlank()) Text(pinnedWords, Modifier.widthIn(max = 140.dp).padding(top = 2.dp).testTag("schedule-pinned:$id"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (opened) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
                    }
                    val profileLabel = if (profileLoading) profileDisplayLabel(job.string("profile", ui.profile), profileRows, true) else profileName(job.string("profile", ui.profile))
                    val chips = if (callback) emptyList() else deliveryChips(scheduleDeliver(job), deliveryNames(deliveries, job), deliveries, aThread)
                    val deliveryError = remember(job) { scheduleDeliveryError(job) }
                    val failures = if (deliveryError.isBlank()) emptyMap() else deliveryTargetErrors(job.string("last_delivery_error"), chips.map { it.id })
                    ScheduleWordsAndButtons(words = {
                        // One line: further places are a count until the card opens.
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            // How the last run went; a run under way has its Stop here instead.
                            if (scheduleRunFailed(job) && !scheduleRunLive(job, strip)) Text(uiText("Failed"), Modifier.clip(RoundedCornerShape(50)).background(MaterialTheme.colorScheme.errorContainer).padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onErrorContainer, maxLines = 1)
                            if (profileLabel.isNotBlank()) Text(profileLabel, Modifier.widthIn(max = 120.dp), style = MaterialTheme.typography.labelSmall.contentDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            // Row 362: a thread is the place named first, with its own avatar.
                            if (!opened) (chips.firstOrNull { it.kind == DeliveryChipKind.Thread } ?: chips.firstOrNull())?.let { chip ->
                                ScheduleDeliveryChip(chip, failures[chip.id], chipsText, Modifier.weight(1f, fill = false))
                                if (chips.size > 1) {
                                    val aggregate = if (job.string("last_status") == "delivery_failed") deliveryError.ifBlank { NOT_DELIVERED_LINE } else ""
                                    ScheduleDeliveryCount(chips.size - 1, scheduleCountFailure(chip.id, failures, aggregate)?.let(chipsText))
                                }
                            }
                        }
                    }, buttons = {
                        if (scheduleRunLive(job, strip)) ScheduleStop(id, idle) { stop(job) }
                        ScheduleRunNow(id, idle, busy = if (pending == id) busy else ScheduleBusy.None) { pending = id; busy = ScheduleBusy.Run; actionScope.launch { runSchedule(vm, job, refresh).join(); pending = ""; busy = ScheduleBusy.None } }
                    })
                    if (pending == id) GoldThread(true, Modifier.fillMaxWidth())
                    if (opened) {
                        Text(lastRun.takeIf(String::isNotBlank)?.let { lastTemplate.replace("{0}", scheduleTime(it, phoneZone.id, noRun, format.is24Hour, format.locale)) } ?: noRun, Modifier.testTag("schedule-last:$id"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        val reason = remember(job, chipsText) { scheduleFailureReason(job, chipsText) }
                        if (reason.isNotBlank()) ScheduleFailureLine(id, reason)
                        if (!callback) ScheduleDeliveryChips(chips, failures, chipsText) { thread -> vm.goToChat(thread) }
                        deliveryError.takeIf(String::isNotBlank)?.let { line ->
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Box(Modifier.weight(1f)) { ScheduleDeliveryError(uiText(line)) }
                                TextButton(onClick = { cronForm(vm, job, deliveries, timezone, refresh, format = format, modelWords = modelWords, effortWords = effortWords) },
                                    modifier = Modifier.heightIn(min = 48.dp).testTag("schedule-change-place:$id")) { Text(uiText("Change")) }
                            }
                        }
                        RunHistory(vm, job, strip, idle, format, phoneZone) { stop(job) }
                    }
                }
            }
        }
        if (completed.isNotEmpty()) {
            item(key = "completed-schedules", span = { GridItemSpan(maxLineSpan) }) {
                CompletedHeader(completed.size, showCompleted, format.text("Completed schedules")) {
                    if (showCompleted && ownsWish() && completed.any { it.string("id") == asked }) {
                        if (selected == asked) selected = ""
                        vm.storeData(SCHEDULE_ASKED_KEY, JSONObject())
                    }
                    showCompleted = !showCompleted
                }
            }
            if (showCompleted) items(completed.size, key = { completed[it].string("id") }) { index ->
                val job = completed[index]
                val id = job.string("id")
                CompletedScheduleRow(id, scheduleTitle(job, untitled, format.text("Call back"), format.text), if (scheduleIsCallback(job)) callbackReason(capabilities, id) else "",
                    job.string("last_run_at").takeIf(String::isNotBlank)?.let { ranTemplate.replace("{0}", scheduleTime(it, phoneZone.id, "", format.is24Hour, format.locale)) } ?: noRun,
                    onHistory = { selectTappedSchedule(id, toggle = true) }, historyOpen = selected == id, onDelete = { delete(job) }) { RunHistory(vm, job, data["cron-history:$id"], pending.isBlank(), format, phoneZone) { stop(job) } }
            }
        }
        if (crons != null && !crons.has("_error") && jobs.isEmpty() && !crons.optBoolean("cron_unavailable")) item(span = { GridItemSpan(maxLineSpan) }) { EmptyState(uiText("Nothing scheduled yet"), "", Icons.Rounded.EventNote) }
    }
    val atTop by remember(gridState) { derivedStateOf { gridState.firstVisibleItemIndex == 0 && gridState.firstVisibleItemScrollOffset == 0 } }
    BeaconCreateFab(
        label = uiText("Create schedule"),
        onClick = { cronForm(vm, null, deliveries, timezone, refresh, format = format, modelWords = modelWords, effortWords = effortWords) },
        modifier = Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(16.dp),
        testTag = "tasks-create",
        expanded = atTop && selected.isBlank(),
    )
    // A background refresh over rows already shown: a thin bar, never a blank page. Not for the read of each minute, or it would flash all through a run.
    if (crons != null && "crons" in refreshing && !following) GoldThread(true, Modifier.fillMaxWidth().align(androidx.compose.ui.Alignment.TopCenter), testTag = "schedules-refreshing")
    }
}
/** When a run began, by the phone's clock: Hermes' own title for it names the schedule again and a time in UTC. */
internal fun scheduleRunLabel(run: JSONObject, format: ScheduleFormat, zone: java.time.ZoneId): String =
    ribbonRunTime(run)?.let { scheduleTime(it.atZone(zone).toOffsetDateTime().toString(), zone.id, "", format.is24Hour, format.locale) } ?: run.string("title")

/** One run per line, each opening the conversation it made; the run Hermes is in the middle of has its Stop beside it (235). */
@Composable private fun RunHistory(vm: BeaconViewModel, job: JSONObject, history: JSONObject?, idle: Boolean, format: ScheduleFormat, zone: java.time.ZoneId, onStop: () -> Unit) {
    if (history == null) SettingsSkeletonRows(2)
    else if (failedAndEmpty(history.string("_error"), history.rows("runs"))) ReadErrorRow(recordError(history), { reloadScheduleRun(vm, job, quiet = true) }, "schedule-history-retry:${job.string("id")}", saved = false)
    else if (history.rows("runs").isEmpty()) Text(uiText("No recorded runs yet."))
    else history.rows("runs").take(20).forEach { run ->
        val session = run.string("session_id", run.string("id"))
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            TextButton(enabled = session.isNotBlank(), onClick = { vm.goToChat(session) }, modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp).testTag("schedule-run-open:$session")) { val label = scheduleRunLabel(run, format, zone).ifBlank { uiText("Open result chat") }
              val tick = when (scheduleRunTick(run)) { RunTick.Running -> uiText("Running"); RunTick.Failed -> uiText("Failed"); else -> "" }
              Text(if (tick.isBlank()) label else joinDots(label, tick)) }
            if (run.optBoolean("is_active")) ScheduleStop(job.string("id"), idle, tag = "schedule-run-stop:${job.string("id")}", onClick = onStop)
        }
    }
}
/** "Completed schedules (3)": closed until opened. */
@Composable internal fun CompletedHeader(count: Int, expanded: Boolean, title: String, onToggle: () -> Unit) {
    TextButton(onClick = onToggle, modifier = Modifier.heightIn(min = 48.dp).testTag("completed-schedules")) { Text("$title ($count)"); Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null) }
}
/** A finished one-time schedule in one compact row: what it was, when it ran, its results, and delete. [onHistory] is null where a place has no run history. */
@Composable internal fun CompletedScheduleRow(id: String, title: String, reason: String, ran: String, onHistory: (() -> Unit)?, historyOpen: Boolean, onDelete: () -> Unit, history: @Composable () -> Unit = {}) {
    Glass(Modifier.testTag("completed-schedule:$id").semantics { isTraversalGroup = true }.animateContentSize().clip(MaterialTheme.shapes.large).then(if (onHistory != null) Modifier.clickable(onClick = onHistory) else Modifier)) { Column(Modifier.padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall.contentDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (reason.isNotBlank()) Text(reason, style = MaterialTheme.typography.bodySmall.contentDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (historyOpen || onHistory == null) Text(ran, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (onHistory != null) IconButton(onClick = onHistory) { Icon(Icons.Rounded.History, uiText("Run history"), tint = if (historyOpen) MaterialTheme.colorScheme.primary else LocalContentColor.current) }
            IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, uiText("Delete"), tint = MaterialTheme.colorScheme.error) }
        }
        if (historyOpen) Column(Modifier.padding(end = 12.dp)) { history() }
    } }
}
internal fun pauseSchedule(vm: BeaconViewModel, job: JSONObject, refresh: () -> Unit): Job =
    vm.action(if (schedulePaused(job)) "/api/crons/resume" else "/api/crons/pause", json("job_id" to job.string("id")), refresh = false) { _, _ -> refresh() }
/** Idea 235: Stop ends the run Hermes is in the middle of; the schedule itself stays exactly as it is. */
internal fun stopSchedule(vm: BeaconViewModel, job: JSONObject, refresh: () -> Unit): Job =
    vm.action("/api/crons/stop", json("job_id" to job.string("id")), refresh = false) { _, _ -> reloadScheduleRun(vm, job); refresh() }

/** Runs [job] at once: no window to wait in; the caller shows the run on the card until Hermes answers. */
internal fun runSchedule(vm: BeaconViewModel, job: JSONObject, refresh: () -> Unit): Job =
    vm.action("/api/crons/run", json("job_id" to job.string("id")), refresh = false, successNotice = "") { _, result ->
        // The request left and nothing says whether the job ran: neither a failure nor another try is said.
        if (result.optBoolean(dev.hermes.android.tasks.SCHEDULE_RUN_NOT_KNOWN)) vm.notice("Not confirmed")
        reloadScheduleRun(vm, job); refresh()
    }

/** 236: the tap is the decision, so the card goes at once; Hermes' answer is the list as it then stands, and a failure reads it back. */
internal fun decideSuggestion(vm: BeaconViewModel, id: String, add: Boolean, refresh: () -> Unit): Job {
    // Without a client the action sends nothing and reports no failure, so the card stays.
    vm.data.value["cron-suggestions"]?.takeIf { vm.client != null }?.let { held ->
        vm.storeData("cron-suggestions", json("suggestions" to org.json.JSONArray(held.rows("suggestions").filterNot { it.string("id") == id })))
    }
    return vm.action(CRON_SUGGESTIONS_PATH, json("id" to id, "decision" to if (add) "accept" else "dismiss"), refresh = false, successNotice = "", onFailure = { refresh() }) { _, result ->
        vm.storeData("cron-suggestions", result)
        result.string("message").takeIf(String::isNotBlank)?.let(vm::notice)
        if (add) refresh()
    }
}

/**
 * Reads [job]'s runs again. A run that just started or stopped re-reads them at once (Should 3 of the S3 review): the list answers
 * later than the run strip does.
 */
internal fun reloadScheduleRun(vm: BeaconViewModel, job: JSONObject, quiet: Boolean = false) {
    vm.load("cron-history:${job.string("id")}", "/api/crons/history", scheduleHistoryQuery(job), quiet = quiet)
}
/** `deliver` is where a new task's result goes; the thread sheet starts it on its own thread. [format] is the phone's clock and language, for the hour and date choices. */
internal fun cronForm(
    vm: BeaconViewModel, job: JSONObject?, targets: List<JSONObject>, timezone: String, refresh: () -> Unit, deliver: String = "local",
    format: ScheduleFormat, modelWords: ScheduleModelWords = ScheduleModelWords(), start: BlueprintCard? = null,
    effortWords: ScheduleEffortWords = ScheduleEffortWords(),
) {
    val zone = scheduleZone(job, timezone)
    val seed = job?.let { schedulePayload(it).apply { if (has("deliver")) put("deliver", scheduleDeliver(it)) } } ?: json("deliver" to deliver)
    listOf("name", "prompt").forEach { if (!seed.has(it)) seed.put(it, "") }
    // Row 430: one Model drop-down of the profile's own models, the first entry "Same as chat" (no model, no provider, so the
    // job follows the profile's main model). A saved pick that is no longer listed keeps its place, marked.
    vm.loadModelCatalog()
    // A save refused because the zone changed says to reopen the form, so opening one reads the zone for the next.
    vm.load("task-capabilities", "/api/plugins/beacon/mobile/tasks/capabilities", quiet = true)
    seed.put(SCHEDULE_MODEL_FIELD, scheduleModelValue(job?.string("provider").orEmpty(), job?.string("model").orEmpty()))
    seed.put(SCHEDULE_EFFORT_FIELD, job?.string("reasoning_effort").orEmpty())
    if (!seed.has("skills")) seed.put("skills", org.json.JSONArray())
    // A template card brings Hermes' own cron; a job saved with no schedule opens as Custom and empty, so saving it never invents one.
    val stored = job?.let(::nativeScheduleInput) ?: start?.let(::blueprintSchedule).orEmpty()
    val jobZone = runCatching { java.time.ZoneId.of(zone.id) }.getOrNull()
    val state = when { job == null && stored.isBlank() -> ScheduleBuilderState(); stored.isBlank() -> ScheduleBuilderState(ScheduleMode.Custom); else -> parseScheduleString(stored, jobZone) }
    val today = jobZone?.let(java.time.LocalDate::now) ?: java.time.LocalDate.now()
    state.formSeed(today).forEach { (key, value) -> seed.put(key, value) }
    if (start != null) blueprintFormWords(start, phone = targets.any { it.string("id") == "phone" }).forEach { (key, value) -> seed.put(key, value) }
    seed.put("_timezone", zone.id)
    seed.put("_timezone_pinned", zone.pinned)
    if (job == null && (start != null || deliver != "local")) seed.put("_for", "${start?.key.orEmpty()}:$deliver")
    if (job != null) {
        seed.put("job_id", job.string("id"))
        seed.put("schedule", stored)
        seed.put("_original", seed.copy())
    } else if (start != null) {
        // Nothing is edited yet, so Back asks nothing, and an untouched save keeps the blueprint's own timing string.
        seed.put("schedule", stored)
        seed.put("_original", seed.copy())
    }
    val names = deliveryNames(targets, job)
    val choices = targets.filter { it.string("id") == "local" || it.optBoolean("home_target_set") }.map { it.string("id") }.ifEmpty { listOf("local") }.toMutableList()
    seed.string("deliver").takeIf { it.isNotBlank() && it !in choices }?.let { choices.add(it) }
    // A target saved on the job but no longer listed (a deleted thread, an unset platform) keeps its place under a plain name.
    fun place(saved: String) = deliveryChips(saved, names, targets, format.text("A thread")).joinToString(", ") { deliveryChipLabel(it, format.text) }
    val labels = choices.associateWith(::place) +
        targets.filter { it.string("id") != "local" && !it.optBoolean("home_target_set") }.associate { it.string("id") to format.text("{0} (not set up)").replace("{0}", place(it.string("id"))) }
    val missing = targets.filter { it.string("id") != "local" && !it.optBoolean("home_target_set") }.joinToString { format.text("{0}: set up {1}").replace("{0}", place(it.string("id"))).replace("{1}", it.string("home_env_var")) }
    // The next 90 days, and the saved day when it falls outside them.
    val days = ((0L..90L).map { today.plusDays(it).toString() } + state.onceDate).filter { runCatching { java.time.LocalDate.parse(it) }.isSuccess }.distinct().sorted()
    val dayLabels = days.associateWith { format.fullDay(java.time.LocalDate.parse(it)) }
    val minutes = ((0..59 step 5) + state.minute).distinct().sorted().map(Int::toString)
    val weekdays = (1..7).map { it % 7 }.map { day -> Field("_wd_$day", format.weekday(day, java.time.format.TextStyle.FULL_STANDALONE).replaceFirstChar { it.titlecase(format.locale) }, FieldType.BOOLEAN, section = "When") }
    val fields = listOf(Field("name", "Schedule name"), Field("prompt", "What should ${dev.hermes.android.data.currentAssistantName} do?", FieldType.MULTILINE, true),
        Field("_schedule_mode", "How often", FieldType.CHOICE, options = ScheduleMode.entries.map { it.value }, optionLabels = ScheduleMode.entries.associate { it.value to it.label }, section = "When"),
        Field("_once_date", "Date", FieldType.CHOICE, options = days, optionLabels = dayLabels, section = "When"),
        Field("_every_n", "Every", FieldType.INTEGER, section = "When"), Field("_every_unit", "Unit", FieldType.CHOICE, options = listOf("minutes", "hours", "days"), optionLabels = mapOf("minutes" to "minutes", "hours" to "hours", "days" to "days"), section = "When")) +
        weekdays + listOf(Field("_dom", "Day of the month", FieldType.CHOICE, options = ((1..28) + state.dayOfMonth).distinct().sorted().map(Int::toString), section = "When"),
        Field("_hour", "Hour", FieldType.CHOICE, options = (0..23).map(Int::toString), optionLabels = (0..23).associate { it.toString() to format.hour(it) }, section = "When"),
        Field("_minute", "Minute", FieldType.CHOICE, options = minutes, optionLabels = minutes.associateWith { it.padStart(2, '0') }, section = "When"),
        Field("_start_hour", "Start hour", FieldType.CHOICE, options = (0..23).map(Int::toString), section = "When"), Field("_end_hour", "End hour", FieldType.CHOICE, options = (1..24).map(Int::toString), section = "When"),
        Field("_every_hours", "Every (hours)", FieldType.CHOICE, options = listOf("1", "2", "3", "4", "6", "12"), section = "When"), Field("_include_end", "Include the end hour", FieldType.BOOLEAN, help = "Off stops before the end hour.", section = "When"),
        Field("schedule", "When it runs", help = "For example: every 2h or weekdays at 9am", section = "When"),
        Field("deliver", "Deliver to", FieldType.CHOICE, options = choices, optionLabels = labels, labelsReady = true, help = missing),
        Field(SCHEDULE_MODEL_FIELD, "Model", FieldType.CHOICE, section = "Advanced",
            dynamicOptions = {
                val models = vm.dataValue("picker:models")
                remember(models, modelWords) { scheduleModelOptions(models, modelWords.sameAsChat).map { scheduleModelValue(it.provider, it.model) } }
            },
            dynamicOptionLabels = {
                val models = vm.dataValue("picker:models")
                val new = uiText("New")
                remember(models, modelWords, new) {
                    scheduleModelLabels(scheduleModelOptions(models, modelWords.sameAsChat, new), job?.string("provider").orEmpty(), job?.string("model").orEmpty(), modelWords.notSetUp)
                }
            }),
        Field(SCHEDULE_EFFORT_FIELD, "Effort", FieldType.CHOICE, options = listOf(""), section = "Advanced",
            dynamicOptions = { values ->
                val data by vm.data.collectAsStateWithLifecycle()
                scheduleEffortFieldOptions(data["picker:models"], values[SCHEDULE_MODEL_FIELD].orEmpty(), values[SCHEDULE_EFFORT_FIELD].orEmpty(), effortWords).options
            },
            dynamicOptionLabels = { values ->
                val data by vm.data.collectAsStateWithLifecycle()
                scheduleEffortFieldOptions(data["picker:models"], values[SCHEDULE_MODEL_FIELD].orEmpty(), values[SCHEDULE_EFFORT_FIELD].orEmpty(), effortWords).labels
            }),
        Field("skills", "Skills", FieldType.LIST, help = "One skill name per line", section = "Advanced"))
    val editableFields = if (job != null && scheduleNameOnly(job)) fields.filter { it.key == "name" } else fields
    seed.put("_model_profile", vm.ui.value.profile)
    vm.openForm(ActionForm(
        if (job == null) "Create schedule" else "Edit schedule", if (job == null) "/api/crons/create" else "/api/crons/update", editableFields, seed,
        onResult = { refresh() }, shape = { body ->
            body.remove("_model_profile")
            applyScheduleModel(applyScheduleEffort(body, SCHEDULE_EFFORT_FIELD), SCHEDULE_MODEL_FIELD)
        },
    ))
}

internal fun refreshSchedules(vm: BeaconViewModel) {
    // Every read here is quiet: the page's own row says that Schedules could not be read, so no app-wide bar says it again.
    vm.load("crons", "/api/crons", quiet = true)
    vm.load("cron-delivery", "/api/crons/delivery-options", quiet = true)
    vm.load("task-capabilities", "/api/plugins/beacon/mobile/tasks/capabilities", quiet = true)
    // Idea 236: Hermes' own catalogue, in the shape its dashboard reads (`blueprint_catalog_entry` plus `blueprint_prefill`).
    // An older Hermes without the route, or a broken blueprint, only hides the strip; Schedules itself is fine.
    vm.load("schedule-blueprints", "/api/cron/blueprints", quiet = true)
    // An older plugin or Hermes has no suggestions, and the section is then absent.
    vm.load("cron-suggestions", CRON_SUGGESTIONS_PATH, quiet = true)
    vm.viewModelScope.launch { refreshInbox(vm) }
}

/** Idea 236: the automations Hermes suggests, each with Add and Dismiss. */
@Composable internal fun SuggestedSchedules(rows: List<CronSuggestion>, onDecide: (String, Boolean) -> Unit) {
    Column(Modifier.fillMaxWidth().testTag("schedule-suggestions"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(uiText("Suggested"), Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        rows.forEach { row ->
            Glass(Modifier.testTag("schedule-suggestion:${row.id}")) {
                Column(Modifier.padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(row.title, style = MaterialTheme.typography.titleMedium.contentDirection(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (row.description.isNotBlank()) Text(row.description, style = MaterialTheme.typography.bodyMedium.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton({ onDecide(row.id, false) }, Modifier.heightIn(min = 48.dp).testTag("schedule-suggestion-dismiss:${row.id}")) { Text(uiText("Dismiss")) }
                        TextButton({ onDecide(row.id, true) }, Modifier.heightIn(min = 48.dp).testTag("schedule-suggestion-add:${row.id}")) { Text(uiText("Add")) }
                    }
                }
            }
        }
    }
}

/** Idea 236: "Templates", a strip of Hermes' own automations under Create schedule. Each card is its title and the timing it fills. */
@Composable internal fun BlueprintStrip(cards: List<Pair<BlueprintCard, String>>, onStart: (BlueprintCard) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(uiText("Templates"), Modifier.padding(start = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(horizontal = 4.dp), modifier = Modifier.testTag("schedule-blueprints")) {
            items(cards, key = { it.first.key }) { (card, timing) -> BlueprintTemplateCard(card, timing) { onStart(card) } }
        }
    }
}

/** One automation card: its name on two lines at most, its [timing], and nothing else. A tap opens Create schedule. */
@Composable private fun BlueprintTemplateCard(card: BlueprintCard, timing: String, onStart: () -> Unit) {
    val shape = MaterialTheme.shapes.medium
    Surface(
        Modifier.widthIn(min = 148.dp, max = 220.dp).heightIn(min = SettingsKit.TouchMin)
            .clip(shape).clickable(role = Role.Button, onClick = onStart).testTag("schedule-blueprint:${card.key}"),
        shape = shape, color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = .7f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f)),
    ) {
        Column(Modifier.wrapContentHeight().padding(horizontal = 12.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(uiText(card.title), style = MaterialTheme.typography.labelLarge.contentDirection(), fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (timing.isNotBlank()) Text(timing, style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
