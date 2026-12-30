package dev.hermes.android.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.hermes.android.Message

/** Each transcript key gets the day label of its message, carried forward from the existing day-start mapping. */
internal fun dayLabelsForTranscript(
    visible: List<IndexedValue<Message>>,
    dayStarts: Map<String, String>,
    keyFor: (Message) -> String,
): Map<String, String> {
    val labels = LinkedHashMap<String, String>()
    var day = ""
    for (entry in visible) {
        val message = entry.value
        day = dayStarts[message.id] ?: day
        if (day.isNotBlank()) labels[keyFor(message)] = day
    }
    return labels
}

@Composable
internal fun FloatingDatePill(label: String, modifier: Modifier = Modifier) {
    Surface(modifier, shape = RoundedCornerShape(999.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh, tonalElevation = 2.dp) {
        Text(
            uiText(label),
            Modifier.padding(horizontal = 12.dp, vertical = 4.dp).testTag("floating-date-pill"),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** One visible row as the floating day label reads it: the day it shows, its top against the list's viewport start, and
 *  how far its own day label reaches below that top (0 when it paints none). */
internal data class FloatingDayRow(val day: String, val offset: Int, val ownLabelBottom: Int = 0)

/**
 * The day to float over the transcript, or null while a day's own label stands where the floating one would stand: the
 * top row's own label still on the screen says the day already, and a later day's label passing under the floating one,
 * inside [zone], would put one label over the other.
 */
internal fun floatingDayLabel(rows: Iterable<FloatingDayRow>, zone: IntRange): String? {
    var day: String? = null
    for (row in rows) {
        if (day == null && row.day.isNotBlank()) {
            if (row.ownLabelBottom > 0 && row.offset + row.ownLabelBottom > 0) return null
            day = row.day
        }
        if (row.ownLabelBottom > 0 && row.offset + row.ownLabelBottom > zone.first && row.offset <= zone.last) return null
    }
    return day
}

/**
 * How far a row's own day label reaches below its top: [DateChip]'s 10 dp above its pill, then the pill's 4 dp, a line of
 * labelMedium and 4 dp; an [UnreadDivider] standing above it in the same row adds its 4 dp, a line of labelSmall and 6 dp.
 */
@Composable
internal fun floatingDayOwnLabelBottom(withDivider: Boolean = false): Int = with(LocalDensity.current) {
    val line = 16.sp.toDp()
    (10.dp + 4.dp + line + 4.dp + if (withDivider) 4.dp + line + 6.dp else 0.dp).roundToPx()
}

/** The band the floating label stands in under the list's top edge: its 8 dp inset and its own 4 dp + line + 4 dp pill. */
@Composable
internal fun floatingDayZone(): IntRange = with(LocalDensity.current) {
    val top = 8.dp.roundToPx()
    top..(top + (8.dp + 16.sp.toDp()).roundToPx())
}
