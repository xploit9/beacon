package dev.hermes.android.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.FilterList
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

internal enum class HistoryFilterChipKind { Day, Archived, AllProfiles, Sort, Source }

internal data class HistoryFilterChip(val kind: HistoryFilterChipKind, val label: String, val source: String = "")

private val HistoryFilterChip.tag: String
    get() = when (kind) {
        HistoryFilterChipKind.Day -> "day"
        HistoryFilterChipKind.Archived -> "archived"
        HistoryFilterChipKind.AllProfiles -> "all-profiles"
        HistoryFilterChipKind.Sort -> "sort"
        HistoryFilterChipKind.Source -> "source:" + source
    }

internal fun historyFilterChips(allProfiles: Boolean, archived: Boolean, order: HistoryOrder, hidden: Set<String> = emptySet()): List<HistoryFilterChip> = buildList {
    if (archived) add(HistoryFilterChip(HistoryFilterChipKind.Archived, "Archived"))
    if (allProfiles) add(HistoryFilterChip(HistoryFilterChipKind.AllProfiles, "All profiles"))
    if (order != HistoryOrder.Recent) add(HistoryFilterChip(HistoryFilterChipKind.Sort, order.label))
    hidden.sortedBy { historySourceLabel(it).lowercase(java.util.Locale.ROOT) }.forEach { source ->
        add(HistoryFilterChip(HistoryFilterChipKind.Source, historySourceLabel(source), source))
    }
}

internal fun historyFilterTint(filtered: Boolean, filteredColor: Color, normalColor: Color): Color =
    if (filtered) filteredColor else normalColor

@Composable internal fun HistoryFilterIcon(filtered: Boolean, modifier: Modifier = Modifier) {
    Icon(Icons.Rounded.FilterList, uiText("History filters"), modifier = modifier,
        tint = historyFilterTint(filtered, MaterialTheme.colorScheme.primary, LocalContentColor.current))
}

@Composable internal fun HistoryFilterChips(chips: List<HistoryFilterChip>, modifier: Modifier = Modifier, onRemove: (HistoryFilterChip) -> Unit) {
    if (chips.isEmpty()) return
    // Row 479: chips that all fit have nothing to scroll, so a sideways swipe that starts on them belongs to the drawer.
    val scroll = rememberScrollState()
    Row(modifier.horizontalScroll(scroll, enabled = scroll.canScrollForward || scroll.canScrollBackward).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        chips.forEach { chip ->
            InputChip(selected = true, onClick = { onRemove(chip) }, label = { Text(uiText(chip.label)) },
                trailingIcon = { Icon(Icons.Rounded.Close, uiText("Remove filter")) }, modifier = Modifier.testTag("history-filter-chip:${chip.tag}"))
        }
    }
}
