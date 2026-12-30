package dev.hermes.android.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import org.json.JSONObject
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.ChronoUnit

internal enum class HistoryDaySection(val label: String) {
    Today("Today"), Yesterday("Yesterday"), ThisWeek("This week"), Earlier("Earlier")
}

internal data class HistoryDayGroup(val section: HistoryDaySection, val rows: List<JSONObject>)

private val HistoryRowFade = tween<Float>(BeaconMotion.Quick, easing = FastOutSlowInEasing)
private val HistoryRowMove = tween<IntOffset>(BeaconMotion.Standard, easing = FastOutSlowInEasing)

internal fun LazyItemScope.historyRowMotion(enabled: Boolean): Modifier =
    if (enabled) Modifier.animateItem(fadeInSpec = HistoryRowFade, placementSpec = HistoryRowMove, fadeOutSpec = HistoryRowFade) else Modifier

internal fun historyDaySectionsShown(order: HistoryOrder): Boolean = order == HistoryOrder.Recent

internal fun historyDaySection(epochMillis: Long, nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): HistoryDaySection {
    if (epochMillis <= 0L) return HistoryDaySection.Earlier
    val day = Instant.ofEpochMilli(epochMillis).atZone(zone).toLocalDate()
    val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    val days = ChronoUnit.DAYS.between(day, today)
    return when {
        days <= 0L -> HistoryDaySection.Today
        days == 1L -> HistoryDaySection.Yesterday
        days in 2L..6L -> HistoryDaySection.ThisWeek
        else -> HistoryDaySection.Earlier
    }
}

internal fun historyDayGroups(
    rows: List<JSONObject>,
    order: HistoryOrder,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): List<HistoryDayGroup> {
    if (!historyDaySectionsShown(order)) return emptyList()
    val grouped = rows.groupBy { historyDaySection(rowGroupingMillis(it), nowMillis, zone) }
    return HistoryDaySection.entries.mapNotNull { section -> grouped[section]?.takeIf(List<JSONObject>::isNotEmpty)?.let { HistoryDayGroup(section, it) } }
}

@Composable internal fun HistoryHeading(label: String, tag: String) {
    Text(uiText(label), Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag(tag).semantics { heading() },
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

internal fun LazyListScope.historyDayItems(
    groups: List<HistoryDayGroup>,
    keyOf: (JSONObject) -> String,
    motionEnabled: Boolean,
    rowContent: @Composable (JSONObject) -> Unit,
) {
    groups.forEach { group ->
        item(key = "history-day:${group.section.name}", contentType = "history-day") { HistoryHeading(group.section.label, "history-day:${group.section.name.lowercase()}") }
        items(group.rows, key = { "session:${keyOf(it)}" }, contentType = { "session" }) {
            Box(historyRowMotion(motionEnabled)) { rowContent(it) }
        }
    }
}
