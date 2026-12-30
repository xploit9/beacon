package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.tasks.ScheduleFormat
import dev.hermes.android.tasks.comingRuns
import org.json.JSONObject
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

internal const val RibbonLaneLimit = 4
private val RibbonDot = 10.dp

/** One run on a lane: a dot with its [outcome], or a ring while it is still to come. */
internal data class TodayMark(val time: Instant, val fraction: Float, val outcome: RunTick? = null)

internal data class TodayLane(val id: String, val title: String, val past: List<TodayMark>, val coming: List<TodayMark>)

private val worstFirst = listOf(RunTick.Failed, RunTick.Running, RunTick.Skipped, RunTick.Ok)

/** Hermes' run rows carry their start in epoch seconds. */
internal fun ribbonRunTime(run: JSONObject): Instant? =
    run.optDouble("started_at").takeIf { it > 0.0 && it < 1e11 }?.let { Instant.ofEpochMilli((it * 1000).toLong()) }

/** Elapsed share of the phone's real local day, so the repeated hour of a 25-hour day never moves the needle back. */
internal fun todayFraction(time: Instant, zone: ZoneId): Float {
    val day = time.atZone(zone).toLocalDate()
    val start = day.atStartOfDay(zone).toInstant()
    val length = Duration.between(start, day.plusDays(1).atStartOfDay(zone).toInstant()).toMillis()
    return (Duration.between(start, time).toMillis().toDouble() / length).toFloat()
}

/** Today's lanes: the next coming run first, then the jobs that are done for today, latest first. */
internal fun todayLanes(
    jobs: List<JSONObject>, now: Instant, zone: ZoneId, hermesZone: String, title: (JSONObject) -> String, history: (String) -> JSONObject?,
): List<TodayLane> {
    val today = now.atZone(zone).toLocalDate()
    val midnight = today.plusDays(1).atStartOfDay(zone).toInstant()
    return jobs.mapNotNull { job ->
        val id = job.string("id")
        val live = job.optJSONObject("live_execution")?.let { scheduleInstant(it.string("started_at").ifBlank { it.string("claimed_at") }) }
        val runs = history(id)?.rows("runs").orEmpty().mapNotNull { run -> ribbonRunTime(run)?.let { it to scheduleRunTick(run) } }
        val past = (runs + listOfNotNull(live?.let { it to RunTick.Running })).filter { it.first.atZone(zone).toLocalDate() == today }
            .sortedBy { it.first }.map { (at, outcome) -> TodayMark(at, todayFraction(at, zone), outcome) }
        val coming = comingRuns(job, now, midnight, hermesZone).map { TodayMark(it, todayFraction(it, zone)) }
        if (past.isEmpty() && coming.isEmpty()) null else TodayLane(id, title(job), past, coming)
    }.sortedWith(compareBy<TodayLane> { it.coming.firstOrNull()?.time ?: Instant.MAX }.thenByDescending { it.past.lastOrNull()?.time ?: Instant.MIN }.thenBy { it.id })
}

/** Marks closer than one dot ([gap]) are one mark, with the worst outcome among them. */
internal fun mergeTodayMarks(marks: List<TodayMark>, gap: Float): List<TodayMark> =
    marks.fold(mutableListOf<TodayMark>()) { kept, mark ->
        val last = kept.lastOrNull()
        if (last == null || mark.fraction - last.fraction >= gap) kept += mark
        else kept[kept.lastIndex] = last.copy(outcome = listOfNotNull(last.outcome, mark.outcome).minByOrNull(worstFirst::indexOf))
        kept
    }

@Composable
internal fun ScheduleTodayRibbon(lanes: List<TodayLane>, now: Instant, zone: ZoneId, format: ScheduleFormat, onJump: (String) -> Unit) {
    if (lanes.isEmpty()) return
    var expanded by rememberSaveable { mutableStateOf(false) }
    val inks = rememberRunTickInks()
    val primary = MaterialTheme.colorScheme.primary
    val ran = uiText("Ran {0}")
    val next = uiText("Next: {0}")
    val words = mapOf(RunTick.Ok to uiText("Completed"), RunTick.Failed to uiText("Failed"), RunTick.Skipped to uiText("Skipped"), RunTick.Running to uiText("Running"))
    fun clock(at: Instant) = at.atZone(zone).let { format.clock(it.hour, it.minute) }
    Glass(Modifier.fillMaxWidth().testTag("schedule-today-ribbon")) {
        Column(Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(uiText("Today"), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                if (lanes.size > RibbonLaneLimit) IconButton({ expanded = !expanded }, Modifier.testTag("schedule-ribbon-fold")) {
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, uiText(if (expanded) "Collapse" else "Expand"))
                }
            }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // The day is half a dot shorter at both ends, so a mark at 00:00 or 23:59 is still inside its lane.
                val day = maxWidth - RibbonDot
                val gap = RibbonDot / day
                Column(Modifier.testTag("schedule-ribbon-lanes")) {
                    lanes.take(if (expanded) lanes.size else RibbonLaneLimit).forEach { lane ->
                        val last = lane.past.lastOrNull()
                        val spoken = listOfNotNull(lane.title, last?.let { ran.replace("{0}", clock(it.time)) }, last?.outcome?.let(words::getValue),
                            lane.coming.firstOrNull()?.let { next.replace("{0}", clock(it.time)) }).joinToString(", ")
                        Column(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("schedule-ribbon-lane:${lane.id}").semantics { contentDescription = spoken }
                                .clickable(role = Role.Button) { onJump(lane.id) },
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Text(lane.title, Modifier.clearAndSetSemantics { testTag = "schedule-ribbon-name:${lane.id}" }, style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Box(Modifier.fillMaxWidth().height(20.dp), contentAlignment = Alignment.CenterStart) {
                                HorizontalDivider(thickness = 2.dp, color = MaterialTheme.colorScheme.outlineVariant)
                                mergeTodayMarks(lane.past, gap).forEachIndexed { index, mark ->
                                    val outcome = mark.outcome ?: RunTick.Ok
                                    Box(Modifier.offset(x = day * mark.fraction).size(RibbonDot).testTag("schedule-ribbon-dot:${lane.id}:$index")
                                        .background(inks.getValue(outcome), if (outcome == RunTick.Failed) CutCornerShape(50) else CircleShape))
                                }
                                mergeTodayMarks(lane.coming, gap).forEachIndexed { index, mark ->
                                    Box(Modifier.offset(x = day * mark.fraction).size(RibbonDot).testTag("schedule-ribbon-ring:${lane.id}:$index").border(2.dp, primary, CircleShape))
                                }
                                Box(Modifier.offset(x = day * todayFraction(now, zone) + RibbonDot / 2 - 1.dp).width(2.dp).fillMaxHeight()
                                    .testTag("schedule-ribbon-now:${lane.id}").background(primary))
                            }
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(format.clock(0, 0), style = MaterialTheme.typography.labelSmall)
                Text(format.clock(23, 59), style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}
