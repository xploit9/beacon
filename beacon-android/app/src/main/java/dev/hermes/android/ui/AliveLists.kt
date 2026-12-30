@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Article
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.AccountTree
import androidx.compose.material.icons.rounded.Android
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.CardGiftcard
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.CorporateFare
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.DesktopWindows
import androidx.compose.material.icons.rounded.Error
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.FolderZip
import androidx.compose.material.icons.rounded.GpsFixed
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Inventory2
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.KeyboardDoubleArrowUp
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.LocalFireDepartment
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PictureAsPdf
import androidx.compose.material.icons.rounded.Podcasts
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material.icons.rounded.RocketLaunch
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Science
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material.icons.rounded.Smartphone
import androidx.compose.material.icons.rounded.Star
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.TableChart
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.hermes.android.core.FileCategory
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeBoardChoice
import dev.hermes.android.tasks.scheduleIsCallback
import dev.hermes.android.tasks.scheduleNameOnly
import dev.hermes.android.tasks.scheduleNextRunAt
import dev.hermes.android.tasks.scheduleState
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime

/**
 * The parts the lists outside the chat draw to look alive (round 3, rows 359 and 362-370), built from the shared kit: the ring and
 * the thread, the status dot and the run strip, the dust core, the type ramp and the state hues. Each part reads its data from a
 * route Hermes already has; nothing here invents a field.
 */

// ---- Row 359: the drawer's live marks ----

/** Hermes' timestamps are ISO with an offset; anything else is no time at all. */
internal fun scheduleInstant(value: String): Instant? = value.takeIf(String::isNotBlank)
    ?.let { runCatching { OffsetDateTime.parse(it).toInstant() }.getOrNull() }

/** How much of the wait between two runs has passed, 0..1; null when there is no interval to measure. A past-due wait is full. */
internal fun scheduleRingFraction(lastRunAt: String, nextRunAt: String, now: Instant): Float? {
    val last = scheduleInstant(lastRunAt) ?: return null
    val next = scheduleInstant(nextRunAt) ?: return null
    val span = Duration.between(last, next).seconds
    if (span <= 0) return null
    return (Duration.between(last, now).seconds.toDouble() / span).toFloat().coerceIn(0f, 1f)
}

/**
 * The Schedules tile's one mark: the drain toward the soonest run that can still run, whether one is running now, and whether one
 * has failed. A one-time callback and the jobs the plugin keeps in shape itself are not the owner's routines.
 */
internal data class DrawerScheduleMark(val fraction: Float?, val running: Boolean, val failed: Boolean = false, val next: Instant? = null)

internal fun drawerScheduleMark(jobs: List<JSONObject>, now: Instant): DrawerScheduleMark {
    val live = jobs.filter { job -> !scheduleIsCallback(job) && !scheduleNameOnly(job) }
    val soonest = live.mapNotNull { job -> scheduleInstant(scheduleNextRunAt(job))?.let { it to job } }
        .minByOrNull { it.first }
    val running = live.any { job -> scheduleState(job) == "Running" }
    val failed = live.any { job -> scheduleState(job) == "Failed" }
    val fraction = soonest?.let { pair -> scheduleRingFraction(pair.second.string("last_run_at"), scheduleNextRunAt(pair.second), now) ?: 0f }
    return DrawerScheduleMark(fraction = fraction, running = running, failed = failed, next = soonest?.first)
}

/** Running plus review tasks over every board Beacon has read: what the Kanban tile counts. */
internal fun kanbanDrawerCount(boards: List<NativeBoardChoice>): Int =
    boards.sumOf { board -> (board.counts["running"] ?: 0) + (board.counts["review"] ?: 0) }

/**
 * The Schedules tile's ring and corner mark: a 2 dp ring around the glyph that drains toward the soonest run, a dust core while one
 * runs, an error dot after a failure. The ring keeps the tile's own accent whatever its fill, because a schedule nearing its next run
 * is not a warning; only a failed run draws red, as the dot beside it. It is drawn from the cached list, and the list is re-read
 * while the drawer is open, so the drain keeps moving with the clock.
 */
@Composable
internal fun NavigationScheduleMark(mark: DrawerScheduleMark?, icon: ImageVector, tint: Color?, iconSize: Dp = 20.dp) {
    val glyph = @Composable { Icon(icon, null, Modifier.size(iconSize), tint = tint ?: MaterialTheme.colorScheme.primary) }
    if (mark?.fraction == null) {
        Box(contentAlignment = Alignment.Center) {
            glyph()
            if (mark?.failed == true) StatusDot(BeaconState.Error, Modifier.align(Alignment.TopEnd).size(8.dp))
        }
        return
    }
    // Wider than the tile's glyph box, which would otherwise hold the ring to the glyph's own size and lay it across the icon (row 359).
    Box(Modifier.requiredSize(iconSize + 8.dp), contentAlignment = Alignment.Center) {
        BeaconRing(mark.fraction, size = iconSize + 8.dp, stroke = 2.dp, ink = tint ?: MaterialTheme.colorScheme.primary, center = { glyph() })
        if (mark.running) BeaconWorkingCore(10.dp, Modifier.align(Alignment.TopEnd))
        else if (mark.failed) StatusDot(BeaconState.Error, Modifier.align(Alignment.TopEnd).size(8.dp))
    }
}

/** The Kanban tile's count: running plus review tasks in the accent, never a word. */
@Composable
internal fun NavigationCountMark(count: Int) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary.copy(alpha = BeaconStateFill), modifier = Modifier.testTag("navigation-kanban-count")) {
        Text(
            text = if (count > 9) "9+" else "$count",
            // The tile says the number to TalkBack.
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp).semantics { hideFromAccessibility() },
            style = beaconLiveNumbers(MaterialTheme.typography.labelSmall).copy(fontWeight = FontWeight.Medium, fontSize = 10.sp),
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
        )
    }
}

// ---- Row 363: the countdown ring on a schedule card ----

/** What a card's ring holds in the middle. */
internal enum class ScheduleRingFace { Waiting, Running, Paused, Failed, Completed }

/** The face the job's own state chooses: the words the status pill used, now as a glyph. */
internal fun scheduleRingFace(job: JSONObject, history: JSONObject? = null): ScheduleRingFace = when (scheduleState(job, history)) {
    "Running" -> ScheduleRingFace.Running
    "Paused" -> ScheduleRingFace.Paused
    "Failed" -> ScheduleRingFace.Failed
    "Completed" -> ScheduleRingFace.Completed
    else -> ScheduleRingFace.Waiting
}

/** The glyph a face draws in its 44 dp ring; a running card holds the dust core and a waiting one the still mark. */
internal fun scheduleRingGlyph(face: ScheduleRingFace): ImageVector? = when (face) {
    ScheduleRingFace.Running -> null
    ScheduleRingFace.Paused -> Icons.Rounded.Pause
    ScheduleRingFace.Failed -> Icons.Rounded.Error
    ScheduleRingFace.Completed -> Icons.Rounded.Check
    ScheduleRingFace.Waiting -> null
}

/**
 * The state ink a countdown's arc draws with, or null for the card's own accent. A schedule's wait is not a meter running out: a
 * healthy job nearing its next run keeps the accent, a paused or finished one is quiet, and only a failed run is red (row 363,
 * Root review 15 Dec: the meter's amber and red made every healthy schedule look broken once a day).
 */
internal fun scheduleRingInk(face: ScheduleRingFace): BeaconState? = when (face) {
    ScheduleRingFace.Failed -> BeaconState.Error
    ScheduleRingFace.Paused, ScheduleRingFace.Completed -> BeaconState.Off
    ScheduleRingFace.Waiting, ScheduleRingFace.Running -> null
}

/**
 * A schedule's countdown: the ring drains from the last run toward the next, the middle holds the state (a dust core while it runs,
 * a pause, error or check glyph otherwise).
 */
@Composable
internal fun ScheduleCountdownRing(job: JSONObject, fraction: Float?, whenText: String, label: String, stateLabel: String = "", history: JSONObject? = null, onOpen: () -> Unit) {
    val face = scheduleRingFace(job, history)
    val glyph = scheduleRingGlyph(face)
    val hues = rememberBeaconHues()
    val ink = scheduleRingInk(face)?.let(hues::ink) ?: MaterialTheme.colorScheme.primary
    Column(
        Modifier.widthIn(min = 36.dp).semantics { if (stateLabel.isNotBlank()) contentDescription = stateLabel }.clickable(onClickLabel = label, onClick = onOpen).padding(vertical = 4.dp).testTag("schedule-ring:${job.string("id")}"),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (fraction == null) {
                // Nothing to measure (a one-time run, a rule with no previous run): a still track, never a made-up arc.
                Box(Modifier.size(32.dp).clip(CircleShape).border(2.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f), CircleShape))
            } else {
                BeaconRing(fraction, size = 32.dp, stroke = 3.dp, label = whenText, ink = ink)
            }
            when (face) {
                ScheduleRingFace.Running -> BeaconWorkingCore(18.dp)
                ScheduleRingFace.Waiting -> BeaconDustMarkIdle(18.dp)
                else -> glyph?.let { Icon(it, null, Modifier.size(18.dp), tint = ink) }
            }
        }
    }
}

internal enum class RunTick { Ok, Failed, Skipped, Running }

/** What a run's own status word means; an unknown or empty status is a run that was skipped. */
internal fun runTick(status: String, running: Boolean = false): RunTick {
    if (running) return RunTick.Running
    val word = status.trim().lowercase().substringBefore(' ').substringBefore('\u00b7').trim()
    return when {
        word in setOf("ok", "success", "succeeded", "done", "completed") -> RunTick.Ok
        word in setOf("failed", "failure", "error", "lost") -> RunTick.Failed
        else -> RunTick.Skipped
    }
}

/** How many ticks a strip draws: ten runs, no more. */
internal const val BeaconRunStripMax = 10

// ---- Row 364: each schedule's last ten runs ----

/**
 * The runs a card's strip draws: the newest [BeaconRunStripMax], oldest last. Hermes answers newest first (`_reconcile_cron_runs`
 * sorts by start, reverse), so the newest end is the start of its answer; taking the tail showed runs 6-15 of 15 and hid every new
 * failure (Root review, 15 Dec).
 */
internal fun scheduleRunRows(history: JSONObject?): List<JSONObject> =
    history?.rows("runs").orEmpty().take(BeaconRunStripMax).asReversed()

/**
 * The one shape Hermes writes a run's own status in: an upper-case label, then ` · `, then the reason or the doc's title
 * (`_execution_status_title`, `cron.py:389-395`). Nothing else in a run's title is a status.
 */
private val hermesRunStatusTitle = Regex("^([A-Z]+) · ")

/**
 * One run as its tick. A live run is running, also while it is quiet: Hermes' `is_active` only says that something was written in the last five minutes, and
 * `scheduler_owned` that the scheduler still holds the run. A ledger or doc row Hermes titled in its status form carries the label ("FAILED · 12:00").
 * An agent run is the session row of the chat it made, so its title is the chat's own auto title and says nothing about the run: a
 * healthy run the owner called "Failed logins digest" is not a failure, and its status is the `end_reason` the scheduler booked,
 * `cron_complete`, or `cron_incomplete_no_output` for a run that produced no reply (Root review, 15 Dec).
 */
internal fun scheduleRunTick(run: JSONObject): RunTick {
    if (run.optBoolean("is_active") || run.optBoolean("scheduler_owned")) return RunTick.Running
    val label = hermesRunStatusTitle.find(run.string("title").trim())?.groupValues?.get(1)
    val byTitle = label?.let { runTick(it) } ?: RunTick.Skipped
    if (byTitle != RunTick.Skipped) return byTitle
    return when (run.string("end_reason")) {
        "cron_complete" -> RunTick.Ok
        "cron_incomplete_no_output" -> RunTick.Failed
        else -> RunTick.Skipped
    }
}

/** Whether a job's runs must be read again: there is no answer, the last read failed, or a run has ended since (`last_run_at`). */
internal fun scheduleHistoryWanted(history: JSONObject?, lastRunAt: String): Boolean =
    history == null || history.has("_error") || scheduleInstant(lastRunAt)?.let { it.toEpochMilli() > history.optLong("_cached_at") } == true

/** The ink of a run's outcome, on a card's strip and on the Today ribbon. */
@Composable
internal fun rememberRunTickInks(): Map<RunTick, Color> {
    val hues = rememberBeaconHues()
    return mapOf(RunTick.Ok to hues.ok, RunTick.Failed to hues.error, RunTick.Skipped to MaterialTheme.colorScheme.outlineVariant, RunTick.Running to hues.working)
}

/**
 * The run strip on a card: display-only ticks; opening the card provides full-size run history actions.
 */
@Composable
internal fun ScheduleRunStrip(history: JSONObject?) {
    val runs = scheduleRunRows(history).map { run -> run to scheduleRunTick(run) }
    if (runs.isEmpty()) return
    val colour = rememberRunTickInks()
    Row(Modifier.testTag("schedule-run-strip"), verticalAlignment = Alignment.CenterVertically) {
        Row(horizontalArrangement = Arrangement.spacedBy(1.dp), verticalAlignment = Alignment.CenterVertically) {
            runs.forEachIndexed { index, (_, tick) ->
                Box(
                    Modifier.size(width = 7.dp, height = 24.dp).testTag("schedule-run:$index"),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(width = 4.dp, height = 10.dp)) {
                        drawRoundRect(colour.getValue(tick), cornerRadius = CornerRadius(BeaconCorners.Hair.toPx()), size = size)
                    }
                }
            }
        }
    }
}

// ---- Row 362: where a result goes, as chips ----

/** What a delivery target is: a thread of the Beacon plugin's own list, the Beacon chat, Save, or another platform. */
internal enum class DeliveryChipKind { Thread, BeaconChat, Saved, Named }

/** One place a schedule's result goes. [fixedLabel] is true only where [label] is one of the app's own words, never a thread's title. */
internal class DeliveryChip(
    val id: String,
    val label: String,
    val kind: DeliveryChipKind,
    val threadId: String = "",
    val fixedLabel: Boolean = false,
)

/**
 * [deliver] as chips: `phone:<id>` is that thread (its own title from the plugin's list, else [unlistedThread]), `phone` the Beacon
 * chat, `local` Save, `origin` as [names] has it, anything else Hermes' own target under its own name. Only the app's own words are dictionary keys, so a thread
 * titled "Done" keeps its title.
 */
internal fun deliveryChips(deliver: String, names: Map<String, String>, threads: List<JSONObject>, unlistedThread: String): List<DeliveryChip> =
    deliver.split(',').map(String::trim).filter(String::isNotEmpty).map { id ->
        when {
            // Only "phone:<id>" is a thread: the same list holds Hermes' own targets (local, phone, a messenger).
            id.startsWith("phone:") -> threads.firstOrNull { it.string("id") == id }.let { row -> DeliveryChip(id, row?.let { it.string("title").ifBlank { it.string("name") } }?.takeIf(String::isNotBlank)
                ?: names[id]?.takeIf(String::isNotBlank) ?: unlistedThread, DeliveryChipKind.Thread, threadId = id.removePrefix("phone:"), fixedLabel = row?.optBoolean("untitled") == true) }
            id == "phone" -> DeliveryChip(id, "Beacon chat", DeliveryChipKind.BeaconChat, fixedLabel = true)
            id == "local" -> DeliveryChip(id, "Save result in Beacon", DeliveryChipKind.Saved, fixedLabel = true)
            id == "origin" -> DeliveryChip(id, names.getValue(id), DeliveryChipKind.BeaconChat, fixedLabel = true)
            else -> DeliveryChip(id, names[id] ?: id, DeliveryChipKind.Named)
        }
    }

/**
 * The words a chip draws: the app's own labels go through [text] so they follow Beacon's language, and a thread's title or Hermes'
 * own target name is shown as it is, because a thread called "Done" is not a translation key.
 */
internal fun deliveryChipLabel(chip: DeliveryChip, text: (String) -> String): String =
    if (chip.fixedLabel) text(chip.label) else chip.label

@Composable
internal fun ScheduleDeliveryChips(chips: List<DeliveryChip>, failures: Map<String, String>, text: (String) -> String, onOpenThread: (String) -> Unit) {
    if (chips.isEmpty()) return
    FlowRow(
        Modifier.fillMaxWidth().testTag("delivery-chips"),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        chips.forEach { chip -> ScheduleDeliveryChip(chip, failures[chip.id], text, onOpenThread = onOpenThread) }
    }
}

/** One of those chips. [onOpenThread] is null on a closed card (row 362): there a tap belongs to the card. */
@Composable
internal fun ScheduleDeliveryChip(chip: DeliveryChip, failureLine: String?, text: (String) -> String, modifier: Modifier = Modifier, onOpenThread: ((String) -> Unit)? = null) {
    val failed = failureLine != null
    val scheme = MaterialTheme.colorScheme
    val hues = rememberBeaconHues()
    val edge = if (failed) hues.ink(BeaconState.Error) else scheme.outlineVariant
    val ink = if (failed) hues.ink(BeaconState.Error) else scheme.onSurfaceVariant
    val errorLine = failureLine?.let(text)
    val label = deliveryChipLabel(chip, text)
    Row(
        modifier.heightIn(min = 32.dp).clip(RoundedCornerShape(50)).background(scheme.surfaceContainerHigh.copy(alpha = .45f))
            .border(1.dp, edge, RoundedCornerShape(50))
            .then(if (onOpenThread == null) Modifier else Modifier.clickable(enabled = chip.kind == DeliveryChipKind.Thread && chip.threadId.isNotBlank()) { onOpenThread(chip.threadId) })
            .padding(start = 6.dp, end = 12.dp, top = 4.dp, bottom = 4.dp)
            .then(if (failed) Modifier.semantics(mergeDescendants = true) { contentDescription = joinDots(label, errorLine.orEmpty()) } else Modifier)
            .testTag("schedule-delivery:${chip.id}"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        when (chip.kind) {
            DeliveryChipKind.Thread -> ChatAvatar(label, chip.threadId.ifBlank { chip.id }, size = 20.dp)
            DeliveryChipKind.BeaconChat -> Icon(Icons.Rounded.Schedule, null, Modifier.size(16.dp), tint = ink)
            DeliveryChipKind.Saved -> Icon(Icons.Rounded.Inventory2, null, Modifier.size(16.dp), tint = ink)
            DeliveryChipKind.Named -> Icon(Icons.Rounded.Podcasts, null, Modifier.size(16.dp), tint = ink)
        }
        if (failed) Icon(Icons.Rounded.Error, null, Modifier.size(14.dp), tint = ink)
        Text(label, style = MaterialTheme.typography.labelMedium, color = if (failed) ink else scheme.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

// ---- Row 365: "Up next" as an agenda ----

/** A run within the hour carries the dust core: it is the next thing that will happen. */
internal fun upNextWithinHour(at: Instant, now: Instant): Boolean = Duration.between(now, at).seconds in 0..3599

/** The one width of the agenda's time column: its widest line at this text size, so no clock is cut and the spine stays one line. */
@Composable
internal fun rememberAgendaTimeWidth(clocks: List<String>, aways: List<String>): Dp {
    val measurer = rememberTextMeasurer()
    val clockStyle = beaconLiveNumbers(MaterialTheme.typography.labelLarge)
    val awayStyle = MaterialTheme.typography.labelSmall
    val widest = (clocks.map { measurer.measure(it, clockStyle, softWrap = false, maxLines = 1).size.width } +
        aways.map { measurer.measure(it, awayStyle, softWrap = false, maxLines = 1).size.width }).maxOrNull() ?: 0
    return with(LocalDensity.current) { widest.toDp() } + 9.dp
}

/**
 * One run on the agenda: its time and how far off it is, then the spine with a status dot, the schedule and its bot. A tap opens that
 * schedule.
 */
@Composable
internal fun UpNextAgendaRow(title: String, bot: String, profile: String, clock: String, away: String, soon: Boolean, tag: String, timeWidth: Dp = 72.dp, onOpen: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val spine = scheme.primary.copy(alpha = .40f)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(onClickLabel = uiText("Schedules"), onClick = onOpen).padding(start = 12.dp)
            .semantics(mergeDescendants = true) {}.testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.width(timeWidth).padding(end = 8.dp).testTag("$tag-time"), horizontalAlignment = Alignment.End) {
            Text(clock, style = beaconLiveNumbers(MaterialTheme.typography.labelLarge), maxLines = 1, softWrap = false)
            if (away.isNotBlank()) Text(away, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 1, softWrap = false)
        }
        // The spine is drawn by each row, so the rows join into one line with a dot per run.
        Canvas(Modifier.width(2.dp).fillMaxHeight()) { drawRect(spine, size = size) }
        Box(Modifier.width(24.dp).fillMaxHeight().testTag("$tag-status"), contentAlignment = Alignment.Center) {
            if (soon) BeaconWorkingCore(10.dp) else Box(Modifier.size(8.dp).clip(CircleShape).background(scheme.primary))
        }
        Row(Modifier.weight(1f).padding(start = 2.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            ChatAvatar(bot, profile, size = 32.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, Modifier.fillMaxWidth(), style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium).rowStart(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(bot, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyMedium.rowStart(), color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

// ---- Row 366: Kanban cards that show who, how long and how urgent ----

/** How many priority chevrons a card wears: one from 1, two from 2 (Hermes sorts a higher number first). */
internal fun kanbanPriorityMarks(priority: Int): Int = when {
    priority >= 2 -> 2
    priority >= 1 -> 1
    else -> 0
}

/** The stale mark a card wears while it waits: its age in whole days from three days up, else blank; [days] is the app's "{0} d". */
internal fun kanbanStaleLabel(createdAgeSeconds: Long?, status: String, days: String): String {
    if (status !in setOf("triage", "todo", "ready", "blocked") || createdAgeSeconds == null) return ""
    val age = createdAgeSeconds / 86_400
    return if (age >= 3) days.replace("{0}", "$age") else ""
}

/** How long a run has been going, m:ss or h:mm:ss, from that run's own start. */
internal fun kanbanRunElapsed(startedAtSeconds: Long?, nowSeconds: Long): String {
    if (startedAtSeconds == null || startedAtSeconds <= 0L) return ""
    val seconds = (nowSeconds - startedAtSeconds).coerceAtLeast(0L)
    return formatCallDuration(seconds)
}

/** The colour a status edge draws with: running is the accent, blocked the error ink, review a soft success, the rest neutral. */
@Composable
internal fun kanbanStatusEdge(status: String): Color {
    val hues = rememberBeaconHues()
    return when (status) {
        "running" -> MaterialTheme.colorScheme.primary
        "blocked" -> hues.ink(BeaconState.Error)
        "review" -> hues.ink(BeaconState.Ok).copy(alpha = .6f)
        else -> MaterialTheme.colorScheme.outlineVariant
    }
}

/** The small marks a card carries: the priority chevrons, the stale age, and failed attempts. */
@Composable
internal fun KanbanCardMarks(priority: Int, staleLabel: String, failures: Int, modifier: Modifier = Modifier) {
    val marks = kanbanPriorityMarks(priority)
    if (marks == 0 && staleLabel.isBlank() && failures <= 0) return
    val hues = rememberBeaconHues()
    val scheme = MaterialTheme.colorScheme
    val highPriority = uiText("High priority")
    val oldTask = uiText("Old task")
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        repeat(marks) { Icon(Icons.Rounded.KeyboardDoubleArrowUp, highPriority, Modifier.size(14.dp), tint = scheme.primary) }
        if (staleLabel.isNotBlank()) Text(staleLabel, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant,
            modifier = Modifier.semantics { contentDescription = oldTask }.testTag("kanban-stale"))
        if (failures > 0) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Icon(Icons.Rounded.Replay, null, Modifier.size(13.dp), tint = hues.ink(BeaconState.Error))
            Text("$failures", style = beaconLiveNumbers(MaterialTheme.typography.labelSmall), color = hues.ink(BeaconState.Error), maxLines = 1)
        }
    }
}

/** A running card's clock: how long this run has been going, stepped once a second while the card is on screen. */
@Composable
internal fun KanbanRunClock(startedAtSeconds: Long?) {
    if (startedAtSeconds == null || startedAtSeconds <= 0L) return
    // A counting number is text, not motion: it steps on a delay on every tier, so a still board still counts and no tier spends sixty
    // frames on a value that changes once a second (Root review, 15 Dec).
    val now = rememberNowEvery(BeaconSecondMs).epochSecond
    val format = rememberScheduleFormat()
    val runningSince = uiText("Running since {0}").replace("{0}", kanbanClock(startedAtSeconds, format.is24Hour, format.locale))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        BeaconWorkingCore(12.dp)
        Text(
            kanbanRunElapsed(startedAtSeconds, now),
            Modifier.testTag("kanban-run-clock").semantics { contentDescription = runningSince },
            style = beaconLiveNumbers(MaterialTheme.typography.labelMedium), color = MaterialTheme.colorScheme.primary, maxLines = 1,
        )
    }
}

/** The wall-clock time a run started, in the app's own language and its own 24-hour setting (row 366). */
internal fun kanbanClock(epochSeconds: Long, is24Hour: Boolean, locale: java.util.Locale, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): String =
    java.time.format.DateTimeFormatter.ofPattern(if (is24Hour) "HH:mm" else "h:mm a", locale).withZone(zone)
        .format(Instant.ofEpochSecond(epochSeconds))

// ---- Row 367: the empty board's one hop ----

/** How long each step of the ghost card's hop takes, and how long it rests between them. */
internal const val KanbanGhostHopMs = 280L
internal const val KanbanGhostRestMs = 400L

/** Whether the ghost card still owes its one hop: with motion, and only from the first show's step. */
internal fun kanbanGhostHopDue(step: Int, motion: Boolean): Boolean = motion && step == 0

/**
 * The ghost card: two skeleton lines in a thin card that hops To do, Running, Done once while the empty board shows, holding the
 * dust core while it "runs" and a check at the end. It plays once and then rests; under Still it starts in Done.
 */
@Composable
internal fun KanbanGhostCard(modifier: Modifier = Modifier) {
    val motion = rememberMotionTier().moments()
    var step by rememberSaveable { mutableIntStateOf(if (motion) 0 else 2) }
    LaunchedEffect(motion) {
        // A saved step is a hop already played, or left half way: a return from a card, a rotation or a tier change is not a first show.
        if (!kanbanGhostHopDue(step, motion)) { step = 2; return@LaunchedEffect }
        for (next in 1..2) {
            step = next
            if (next < 2) delay(KanbanGhostHopMs + KanbanGhostRestMs)
        }
    }
    val scheme = MaterialTheme.colorScheme
    val status = listOf("todo", "running", "done")[step.coerceIn(0, 2)]
    Surface(
        modifier.widthIn(max = 280.dp).fillMaxWidth().testTag("kanban-ghost"),
        shape = MaterialTheme.shapes.medium, color = scheme.surfaceContainerHigh.copy(alpha = .55f), border = BorderStroke(1.dp, scheme.outlineVariant),
    ) {
        Row(Modifier.height(64.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(3.dp).fillMaxHeight().background(kanbanStatusEdge(status)))
            Row(Modifier.weight(1f).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.fillMaxWidth(.7f).height(9.dp).clip(RoundedCornerShape(50)).background(scheme.onSurface.copy(alpha = .16f)))
                    Box(Modifier.fillMaxWidth(.45f).height(9.dp).clip(RoundedCornerShape(50)).background(scheme.onSurface.copy(alpha = .10f)))
                }
                when (status) {
                    "running" -> BeaconWorkingCore(12.dp)
                    "done" -> Icon(Icons.Rounded.Check, null, Modifier.size(16.dp).testTag("kanban-ghost-done"), tint = rememberBeaconHues().ink(BeaconState.Ok))
                }
            }
        }
    }
}

// ---- Row 368: a file's type ----

/** One glyph per file kind, matching the chat's received-file cards; a folder draws its own in the same quiet tile. */
internal fun fileCategoryGlyph(category: FileCategory): ImageVector = when (category) {
    FileCategory.Image -> Icons.Rounded.Image
    FileCategory.Pdf -> Icons.Rounded.PictureAsPdf
    FileCategory.Document -> Icons.Rounded.Description
    FileCategory.Spreadsheet -> Icons.Rounded.TableChart
    FileCategory.Presentation -> Icons.Rounded.Slideshow
    FileCategory.Archive -> Icons.Rounded.FolderZip
    FileCategory.Audio -> Icons.Rounded.AudioFile
    FileCategory.Video -> Icons.Rounded.VideoFile
    FileCategory.Text -> Icons.AutoMirrored.Rounded.Article
    FileCategory.App -> Icons.Rounded.Android
    FileCategory.Other -> Icons.AutoMirrored.Rounded.InsertDriveFile
}

// ---- Row 369: a project's own icon and colour ----

/**
 * Hermes stores a project's icon as the name its own desktop draws (a codicon, `tui_gateway/contracts/projects_pets.py:39`) and its
 * colour as the CSS colour its own picker writes (`apps/desktop/src/lib/profile-color.ts:47`). Beacon draws the same pick as a
 * glyph, and the colour only as a 6 dp dot: never a coloured tile.
 */
internal val projectIconGlyphs: Map<String, ImageVector> = mapOf(
    "folder-library" to Icons.Rounded.Folder,
    "repo" to Icons.Rounded.AccountTree,
    "rocket" to Icons.Rounded.RocketLaunch,
    "beaker" to Icons.Rounded.Science,
    "flame" to Icons.Rounded.LocalFireDepartment,
    "star-full" to Icons.Rounded.Star,
    "heart" to Icons.Rounded.Favorite,
    "zap" to Icons.Rounded.Bolt,
    "target" to Icons.Rounded.GpsFixed,
    "lightbulb" to Icons.Rounded.Lightbulb,
    "tools" to Icons.Rounded.Build,
    "device-desktop" to Icons.Rounded.DesktopWindows,
    "device-mobile" to Icons.Rounded.Smartphone,
    "terminal" to Icons.Rounded.Terminal,
    "dashboard" to Icons.Rounded.Dashboard,
    "globe" to Icons.Rounded.Public,
    "broadcast" to Icons.Rounded.Podcasts,
    "cloud" to Icons.Rounded.Cloud,
    "database" to Icons.Rounded.Storage,
    "package" to Icons.Rounded.Inventory2,
    "book" to Icons.Rounded.MenuBook,
    "organization" to Icons.Rounded.CorporateFare,
    "bug" to Icons.Rounded.BugReport,
    "shield" to Icons.Rounded.Shield,
    "key" to Icons.Rounded.Key,
    "gift" to Icons.Rounded.CardGiftcard,
    "telescope" to Icons.Rounded.TravelExplore,
    "home" to Icons.Rounded.Home,
)

/** The icons Edit project offers, in Hermes' own names and Hermes' own order (`PROJECT_ICONS`), so both pickers list the same set. */
internal val projectIconChoices: List<String> = projectIconGlyphs.keys.toList()

/**
 * What an icon is called: Hermes stores it as one id ("star-full"), which TalkBack read out in English in every language, so the words
 * of the id are the label the catalogs translate (Root review, 15 Dec).
 */
internal fun projectIconName(icon: String): String = icon.replace('-', ' ').replaceFirstChar { it.uppercase() }

/**
 * The twelve colours Hermes' own picker offers (`PROFILE_SWATCHES`, `apps/desktop/src/lib/profile-color.ts:58`: `hsl(i*30 68% 58%)`,
 * drawn by `project-appearance.tsx`). Beacon drew eight of its own values, so a colour picked on the computer never showed as chosen
 * on the phone and back (Root review, 15 Dec).
 */
internal val projectColorChoices: List<String> = (0 until 12).map { index -> "hsl(${index * 30} 68% 58%)" }

/**
 * What each of [projectColorChoices] is called, in the picker's order; the hue a person sees, one word each, so TalkBack never reads
 * thirty-six unlabelled radio buttons. Hermes' own swatches carry no name at all (`ColorSwatches` falls back to the CSS value).
 */
internal val projectColorNames: List<String> = listOf(
    "Red", "Orange", "Yellow", "Lime", "Green", "Mint", "Teal", "Sky", "Blue", "Violet", "Purple", "Pink",
)

/** The word the colour at [index] is called, wrapping, so a picker item always has a name. */
internal fun projectColorName(index: Int): String = projectColorNames[index.mod(projectColorNames.size)]

/** The project's stored icon name, else the gold folder every project had before it had one. */
internal fun projectGlyph(project: JSONObject?): ImageVector {
    val icon = project?.string("icon").orEmpty().trim().lowercase()
    return projectIconGlyphs[icon] ?: Icons.Rounded.Folder
}

/**
 * A CSS colour as Hermes' picker writes it (`#rgb`, `#rrggbb`, `hsl(h s% l%)`) as an ARGB value, or null when it is nothing Beacon
 * can draw. Pure arithmetic, so a JVM test reads the same numbers the phone draws.
 */
internal fun projectColorArgb(value: String): Int? {
    val text = value.trim().lowercase()
    if (text.startsWith("#")) {
        val hex = text.removePrefix("#")
        val digits = if (hex.length == 3) hex.map { "$it$it" }.joinToString("") else hex
        if (digits.length != 6 || digits.any { it !in "0123456789abcdef" }) return null
        return (0xFF000000L or digits.toLong(16)).toInt()
    }
    if (text.startsWith("hsl(") && text.endsWith(")")) {
        val parts = text.removePrefix("hsl(").removeSuffix(")").replace(',', ' ').replace("%", "").trim()
            .split(Regex("\\s+")).filter(String::isNotEmpty)
        if (parts.size < 3) return null
        val hue = parts[0].removeSuffix("deg").toFloatOrNull() ?: return null
        val saturation = (parts[1].toFloatOrNull() ?: return null) / 100f
        val lightness = (parts[2].toFloatOrNull() ?: return null) / 100f
        val colour = colorOfHsl(((hue % 360f) + 360f) % 360f, saturation.coerceIn(0f, 1f), lightness.coerceIn(0f, 1f))
        val alpha = (colour.alpha * 255).toInt().coerceIn(0, 255)
        val red = (colour.red * 255).toInt().coerceIn(0, 255)
        val green = (colour.green * 255).toInt().coerceIn(0, 255)
        val blue = (colour.blue * 255).toInt().coerceIn(0, 255)
        return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
    }
    return null
}

/** The project's colour, or null when it stored none (or one Beacon cannot read). */
internal fun projectColor(project: JSONObject?): Color? = projectColorArgb(project?.string("color").orEmpty())?.let { Color(it) }

/** The 6 dp dot after a project's name; nothing when the project left its colour unset. */
@Composable
internal fun ProjectColorDot(colour: Color?, modifier: Modifier = Modifier) {
    if (colour == null) return
    Box(modifier.padding(start = 8.dp).size(6.dp).clip(CircleShape).background(colour).testTag("project-colour-dot"))
}

/** A project's tile: the glyph it chose, in the accent on the quiet tile. */
@Composable
internal fun ProjectIconTile(project: JSONObject?, modifier: Modifier = Modifier, size: Dp = SettingsKit.TileSize) {
    SettingsIconTile(projectGlyph(project), modifier.testTag("project-icon"), size = size)
}

/**
 * Edit project's appearance (row 369): Hermes' own icons as a glyph grid and its twelve colours as dots, each one named, because a
 * grid of unlabelled radio buttons says "radio button, not checked" thirty-six times. An icon is named in words (`projectIconName`),
 * never by the id Hermes stores; a colour is named by its hue.
 */
@Composable
internal fun ProjectAppearancePicker(icon: String, color: String, onIcon: (String) -> Unit, onColor: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(uiText("Icon"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            projectIconChoices.forEach { choice ->
                val chosen = icon == choice
                val name = uiText(projectIconName(choice))
                Box(
                    Modifier.size(44.dp).clip(RoundedCornerShape(BeaconCorners.Field)).background(if (chosen) MaterialTheme.colorScheme.primaryContainer else Color.Transparent)
                        .selectable(chosen, role = Role.RadioButton) { onIcon(if (chosen) "" else choice) }
                        .semantics { contentDescription = name }
                        .testTag("project-edit-icon:$choice"),
                    contentAlignment = Alignment.Center,
                ) { Icon(projectIconGlyphs.getValue(choice), null, Modifier.size(22.dp), tint = if (chosen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
        Text(uiText("Colour"), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            projectColorChoices.forEachIndexed { index, choice ->
                val chosen = color == choice
                val dot = projectColorArgb(choice)?.let { Color(it) } ?: MaterialTheme.colorScheme.onSurfaceVariant
                val name = uiText(projectColorName(index))
                Box(
                    Modifier.size(44.dp).clip(CircleShape).selectable(chosen, role = Role.RadioButton) { onColor(if (chosen) "" else choice) }
                        .semantics { contentDescription = name }.testTag("project-edit-colour:$choice"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (chosen) Box(Modifier.size(32.dp).clip(CircleShape).border(2.dp, dot, CircleShape))
                    Box(Modifier.size(18.dp).clip(CircleShape).background(dot))
                }
            }
        }
    }
}
