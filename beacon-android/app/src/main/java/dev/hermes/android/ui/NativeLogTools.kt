package dev.hermes.android.ui

import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.VerticalAlignBottom
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.data.parseServerLogLine
import java.time.ZoneId

/** Hermes treats `level` as a minimum: choosing Warning keeps warnings, errors and critical lines. */
internal val serverLogLevelFilters = listOf("", "INFO", "WARNING", "ERROR")
internal const val LogFollowMillis = 1_500L

/** The text currently visible under the dialog's own hour filter, including folded traceback lines. Hermes already filtered the level. */
internal fun visibleLogLines(lines: List<String>, pickedHour: Int, now: Long, zone: ZoneId = ZoneId.systemDefault()): List<String> {
    val visible = mutableListOf<String>()
    var keep = false
    lines.forEach { line ->
        val entry = parseServerLogLine(line)
        if (entry != null) {
            keep = pickedHour < 0 || logHourIndex(entry, now, zone) == pickedHour
            if (keep) visible += line
        } else if (keep && line.isNotBlank()) visible += line
    }
    return visible
}

private fun logLevelLabel(level: String): String = when (level) {
    "INFO" -> "Info"
    "WARNING" -> "Warning"
    "ERROR" -> "Error"
    else -> "All"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun LogChipRow(tag: String, chips: @Composable () -> Unit) {
    if (logFiltersWrap(LocalDensity.current.fontScale)) {
        FlowRow(Modifier.testTag("$tag-wrap"), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { chips() }
    } else {
        val scroll = rememberScrollState()
        val pageGap = SettingsKit.PagePadding
        Box(Modifier.testTag("$tag-scroll").bleedHorizontally(pageGap).fillMaxWidth().chipRowEdgeFade(scroll).horizontalScroll(scroll)) {
            Row(Modifier.padding(horizontal = pageGap), horizontalArrangement = Arrangement.spacedBy(8.dp)) { chips() }
        }
    }
}

@Composable internal fun LogLevelChips(pickedLevel: String, onPick: (String) -> Unit) {
    LogChipRow("server-log-levels") {
        serverLogLevelFilters.forEach { level ->
            FilterChip(
                selected = pickedLevel == level,
                onClick = { onPick(level) },
                label = { Text(uiText(logLevelLabel(level))) },
                modifier = Modifier.heightIn(min = 48.dp).testTag("server-log-level:${level.ifBlank { "all" }.lowercase()}"),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable internal fun NativeLogActions(lines: List<String>, pickedHour: Int, follow: Boolean, onFollow: (Boolean) -> Unit) {
    val context = LocalContext.current
    val now = remember(lines) { System.currentTimeMillis() }
    val text = remember(lines, pickedHour, now) {
        visibleLogLines(lines, pickedHour, now).joinToString("\n")
    }
    val shareTitle = uiText("Share logs")
    val share = {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        runCatching { context.startActivity(Intent.createChooser(send, shareTitle)) }
        Unit
    }
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        TextButton(onClick = { writeClipboardText(context, "Hermes logs", text) }, enabled = text.isNotEmpty(), modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("server-log-copy")) {
            Icon(Icons.Rounded.ContentCopy, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(uiText("Copy"))
        }
        TextButton(onClick = share, enabled = text.isNotEmpty(), modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("server-log-share")) {
            Icon(Icons.Rounded.Share, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text(uiText("Share"))
        }
        FilterChip(
            selected = follow,
            onClick = { onFollow(!follow) },
            label = { Text(uiText("Follow")) },
            leadingIcon = { Icon(Icons.Rounded.VerticalAlignBottom, null, Modifier.size(18.dp)) },
            modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("server-log-follow"),
        )
    }
}
