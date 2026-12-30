package dev.hermes.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.shallowCopy
import dev.hermes.android.core.string
import dev.hermes.android.data.ScreenCache
import dev.hermes.android.updatedHistoryRows
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DecimalStyle
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale

/** 426: the chat calendar's record in the app's data, `{request, scope_key, archived, whole_at, sessions, read: {profile: [read back to (s), read at (ms)]}}`. */
internal const val HISTORY_CALENDAR_KEY = "history:calendar"
private const val CALENDAR_WEEKS = 13L

/** The 13 weeks ending with the one [today] is in, each from [firstDay]. */
internal fun historyCalendarWeeks(today: LocalDate, firstDay: DayOfWeek): List<List<LocalDate>> {
    val start = today.with(TemporalAdjusters.previousOrSame(firstDay)).minusWeeks(CALENDAR_WEEKS - 1)
    return (0 until CALENDAR_WEEKS).map { week -> (0L..6L).map { start.plusDays(week * 7 + it) } }
}

/** Where the calendar's reading starts (epoch seconds): the first of its days. */
internal fun historyCalendarSince(today: LocalDate, locale: Locale, zone: ZoneId = ZoneId.systemDefault()): Long =
    historyCalendarWeeks(today, WeekFields.of(locale).firstDayOfWeek).first().first().atStartOfDay(zone).toEpochSecond()

/** The days a chat is found on: the one it began and the one it was last used. */
internal fun historyRowDays(row: JSONObject, zone: ZoneId = ZoneId.systemDefault()): Set<LocalDate> =
    listOf("started_at", "last_active").mapNotNullTo(LinkedHashSet<LocalDate>()) { key ->
        plausibleMillis(row.optDouble(key, 0.0)).takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(zone).toLocalDate() }
    }

internal fun historyDayCounts(rows: List<JSONObject>, zone: ZoneId = ZoneId.systemDefault()): Map<LocalDate, Int> =
    rows.flatMap { historyRowDays(it, zone) }.groupingBy { it }.eachCount()

/** 0 for a day without chats, else 1 to 4 against the [busiest] day. */
internal fun historyDayShade(count: Int, busiest: Int): Int = if (count <= 0) 0 else ((count * 4 + busiest - 1) / busiest).coerceIn(1, 4)

private val shadeStrengths = listOf(0f, .2f, .4f, .7f, 1f)
internal fun historyShadeFill(shade: Int, primary: Color, sheet: Color): Color = primary.copy(alpha = shadeStrengths[shade]).compositeOver(sheet)
/** Black or white, whichever reads better: one of the two is above 4.5:1 on every colour, which no pair of theme colours is. */
internal fun historyShadeInk(fill: Color): Color = if (nativeContrast(Color.Black, fill) > nativeContrast(Color.White, fill)) Color.Black else Color.White

/**
 * The list's own rows first (they are the newest word on a chat), then the ones the calendar read past them, in the list's order. A chat Hermes
 * shortened since has a new id in the list, which names the one the calendar read.
 */
internal fun historyCalendarRows(loaded: List<JSONObject>, record: JSONObject?, order: HistoryOrder, currentProfile: String): List<JSONObject> {
    val earlier = HashSet<String>()
    for (row in loaded) {
        val profile = row.string("profile", currentProfile)
        earlier.add("$profile:${row.string("_lineage_root_id")}")
        val ids = row.optJSONArray("_lineage_ids") ?: continue
        for (index in 0 until ids.length()) earlier.add("$profile:${ids.optString(index)}")
    }
    return (loaded + record?.rows("sessions").orEmpty().filterNot { historyRowKey(it, currentProfile) in earlier }).distinctBy { historyRowKey(it, currentProfile) }
        .sortedByDescending { if (order == HistoryOrder.Created) it.optDouble("started_at", 0.0) else rowGroupingMillis(it).toDouble() }
}

/** Whether every chat of [day] is known, in each of [profiles]. A day that is not is never shown as one without chats. */
internal fun historyDayRead(day: LocalDate, record: JSONObject?, profiles: Collection<String>, today: LocalDate, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    val read = record?.optJSONObject("read") ?: return false
    return profiles.all { profile ->
        val entry = read.optJSONArray(historyProfileKey(profile)) ?: return false
        val readOn = Instant.ofEpochMilli(entry.optLong(1)).atZone(zone).toLocalDate()
        // The day of the read goes on after it: only today's is kept up by the list itself.
        day.atStartOfDay(zone).toEpochSecond() > entry.optDouble(0) && (day < readOn || day == readOn && day == today)
    }
}

/** One reading of the calendar. A profile in [failed] keeps what [prior] knew of it. */
internal fun historyCalendarRecord(prior: JSONObject?, rows: List<JSONObject>, readTo: Map<String, Double>, failed: Collection<String>, at: Long): JSONObject {
    val kept = failed.mapTo(HashSet(), ::historyProfileKey)
    val read = JSONObject()
    readTo.forEach { (profile, to) -> read.put(historyProfileKey(profile), JSONArray(listOf(to, at))) }
    kept.forEach { read.put(it, prior?.optJSONObject("read")?.optJSONArray(it) ?: JSONArray(listOf(at / 1000.0, at))) }
    return json("sessions" to JSONArray(rows + prior?.rows("sessions").orEmpty().filter { historyProfileKey(it.string("profile")) in kept }), "read" to read, "whole_at" to if (failed.isEmpty()) at else 0L)
}

/** [record] while its reading goes on: the days back to [readTo] stand once they are in, and a day known from before stays known. */
internal fun historyCalendarPart(record: JSONObject, part: List<JSONObject>, readTo: Double?, profile: String, at: Long): JSONObject {
    val key = historyProfileKey(profile)
    val read = record.optJSONObject("read")?.shallowCopy() ?: JSONObject()
    if (readTo != null && (read.optJSONArray(key)?.optLong(1) ?: at) == at) read.put(key, JSONArray(listOf(readTo, at)))
    return historyCalendarWith(record, withListedPart(record.rows("sessions"), part, HistoryOrder.Recent, profile)).put("read", read)
}

/** Whether [record] was read whole less than a minute ago, on this same day: opening the calendar again asks nothing then. */
internal fun historyCalendarJustRead(record: JSONObject?, now: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
    val at = record?.optLong("whole_at") ?: return false
    fun day(millis: Long) = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
    return now - at in 0L until 60_000L && day(at) == day(now)
}

/** [record] with other rows; the rows themselves are shared, not copied. */
internal fun historyCalendarWith(record: JSONObject, rows: List<JSONObject>): JSONObject =
    JSONObject().apply { record.keys().forEach { put(it, record.opt(it)) }; put("sessions", JSONArray(rows)) }

/** The calendar's rows after a change to one chat, as the list's own rows change. [shown] comes back when Undo returns the chat to this view. */
internal fun historyCalendarAfter(record: JSONObject, id: String, path: String, body: JSONObject, result: JSONObject, profile: String, shown: JSONObject?): List<JSONObject> {
    val archived = record.optBoolean("archived")
    val rows = updatedHistoryRows(record.rows("sessions"), id, path, body, result, archived, "", profile)
    if (path != "/api/session/archive" || shown == null || body.optBoolean("archived") != archived || rows.any { sessionRowId(it) == id && it.string("profile", profile) == profile }) return rows
    return rows + shown.shallowCopy().put("archived", archived)
}

/** What History draws of a row, and what tells chats apart. */
private val savedRowFields = listOf("title", "preview", "profile", "source", "created_source", "message_count", "started_at", "last_active", "last_read_at", "archived", "pinned", "_lineage_root_id", "_lineage_ids", "_voice_chat")
internal fun savedHistoryRow(row: JSONObject): JSONObject =
    json("session_id" to sessionRowId(row)).apply { savedRowFields.forEach { if (row.has(it)) put(it, row.opt(it)) } }

/** The copy this phone saves: the newest rows that fit in [maxBytes], with the fields History draws, and how far back they still reach. */
internal fun historyCalendarCopy(record: JSONObject, maxBytes: Int = ScreenCache.MAX_ENTRY_BYTES - 8_192): JSONObject {
    fun time(row: JSONObject) = rowGroupingMillis(row) / 1000.0
    val rows = record.rows("sessions").sortedByDescending(::time)
    var bytes = 0
    val kept = rows.asSequence().map(::savedHistoryRow).takeWhile { bytes += it.toString().toByteArray().size + 1; bytes <= maxBytes }.toList()
    val dropped = rows.getOrNull(kept.size) ?: return historyCalendarWith(record, kept)
    val read = JSONObject()
    record.optJSONObject("read")?.let { all -> all.keys().forEach { key ->
        val entry = all.getJSONArray(key)
        read.put(key, JSONArray(listOf(maxOf(entry.optDouble(0), time(dropped)), entry.optLong(1))))
    } }
    return historyCalendarWith(record, kept).put("read", read)
}

internal fun LocalDate.inWords(pattern: String, locale: Locale): String =
    DateTimeFormatter.ofPattern(pattern, locale).withDecimalStyle(DecimalStyle.of(locale)).format(this)

/**
 * 426: 13 weeks of History as shaded days, opened at today. [read] asks Hermes for the chats since a moment (epoch seconds) while the
 * sheet is open and answers false when a part did not come; a day [isRead] does not know keeps a dashed outline and takes no tap.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun HistoryCalendarSheet(
    counts: Map<LocalDate, Int>, chosen: LocalDate?, today: LocalDate, isRead: (LocalDate) -> Boolean,
    read: suspend (since: Long) -> Boolean, onPick: (LocalDate) -> Unit, onDismiss: () -> Unit,
) {
    val locale = uiLocale()
    val spokenDay = remember(locale) { platformBestPattern(locale, "dMMMM") ?: "d MMMM" }
    val weeks = remember(today, locale) { historyCalendarWeeks(today, WeekFields.of(locale).firstDayOfWeek) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt, today) {
        loading = true; failed = false
        failed = !read(historyCalendarSince(today, locale))
        loading = false
    }
    // The sheet is its own window: the app's text size and direction go in with it.
    val density = LocalDensity.current
    val direction = LocalLayoutDirection.current
    val busiest = remember(counts, weeks) { weeks.flatten().maxOf { counts[it] ?: 0 } }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), modifier = Modifier.testTag("history-calendar-sheet")) {
        DialogEscapeHandler(onDismiss)
        CompositionLocalProvider(LocalDensity provides density, LocalLayoutDirection provides direction) { Column(Modifier.widthIn(max = 460.dp).fillMaxWidth().align(Alignment.CenterHorizontally).padding(horizontal = 12.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(uiText("Chat calendar"), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                IconButton(onClick = onDismiss, modifier = Modifier.testTag("history-calendar-close")) { Icon(Icons.Rounded.Close, uiText("Close")) }
            }
            // The bar's space is always there, so the days never jump.
            Box(Modifier.fillMaxWidth().height(2.dp)) { if (loading) GoldThread(true, Modifier.fillMaxWidth(), testTag = "history-calendar-loading") }
            if (failed) ReadErrorRow("Couldn't load chats", { attempt++ })
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp).clearAndSetSemantics {}) {
                weeks.first().forEach { Text(it.dayOfWeek.getDisplayName(TextStyle.NARROW_STANDALONE, locale), Modifier.weight(1f), textAlign = TextAlign.Center, maxLines = 1, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
            // Opened at the end: this week.
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState(Int.MAX_VALUE)).padding(bottom = 24.dp).testTag("history-calendar-days")) {
                weeks.forEachIndexed { index, week ->
                    val month = week.firstOrNull { it.dayOfMonth == 1 && it <= today } ?: week.first().takeIf { index == 0 }
                    if (month != null) Text(month.inWords("LLLL", locale), Modifier.padding(start = 8.dp, top = 12.dp, bottom = 4.dp).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                    Row(Modifier.fillMaxWidth()) {
                        week.forEach { day ->
                            Box(Modifier.weight(1f).aspectRatio(1f)) {
                                if (day <= today) HistoryCalendarDay(day, counts[day] ?: 0, busiest, isRead(day), day == today, day == chosen, locale, spokenDay) { onPick(day) }
                            }
                        }
                    }
                }
            }
        } }
    }
}

@Composable private fun HistoryCalendarDay(day: LocalDate, count: Int, busiest: Int, read: Boolean, today: Boolean, chosen: Boolean, locale: Locale, spokenDay: String, onPick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(BeaconCorners.Field)
    val shade = if (read) historyDayShade(count, busiest) else 0
    val fill = historyShadeFill(shade, colors.primary, colors.surfaceContainerLow)
    val spoken = listOfNotNull(uiText("Today").takeIf { today }, day.inWords(spokenDay, locale),
        if (read) pluralTextLookup()("{n} chats", count) else uiText("Not loaded")).joinToString(", ")
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).clip(shape)
            .then(if (shade > 0) Modifier.clickable(role = Role.Button, onClick = onPick) else Modifier)
            .semantics(mergeDescendants = true) { contentDescription = spoken; if (chosen) selected = true }
            .testTag("history-day:$day")
            .padding(2.dp)
            .then(when {
                shade > 0 -> Modifier.background(fill, shape)
                read -> Modifier
                else -> Modifier.drawBehind {
                    val line = 1.dp.toPx()
                    drawRoundRect(colors.outline, cornerRadius = CornerRadius(BeaconCorners.Field.toPx()), style = Stroke(line, pathEffect = PathEffect.dashPathEffect(floatArrayOf(line * 4, line * 3))))
                }
            })
            .then(if (chosen) Modifier.border(3.dp, colors.onSurface, shape) else if (today) Modifier.border(1.5.dp, colors.onSurface, shape) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(day.inWords("d", locale), Modifier.clearAndSetSemantics {}, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelLarge,
            color = when { shade > 0 -> historyShadeInk(fill); read -> colors.onSurfaceVariant; else -> colors.onSurfaceVariant.copy(alpha = .6f) })
    }
}
