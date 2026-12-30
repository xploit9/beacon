package dev.hermes.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import kotlinx.coroutines.delay

internal fun BackgroundActivitySummary.unavailableStatus(): String? =
    if (available) null else if (checking) "Checking" else "Can't check now"

internal fun String?.forUnconfirmed(item: BackgroundActivityItem): String? =
    takeIf { item.running || item.status == "Status unknown" }

/** One parent turn's live background work, helpers first and process cards after them. */
@Composable
internal fun TurnBackgroundStatus(items: List<BackgroundActivityItem>, onOpenFile: ((String) -> Unit)? = null, onOpenProcess: (() -> Unit)? = null, unavailable: String? = null) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        val helpers = items.filter { it.id.startsWith("agent:") }
        if (helpers.isNotEmpty()) TurnHelperStatus(helpers, unavailable, onOpenFile)
        items.filter { it.id.startsWith("process:") }.forEach { TurnProcessStatus(it, onOpenProcess, unavailable) }
    }
}

/** "Done · 12 steps · 2 files"; [text] translates. A count of zero says nothing, and one is singular. */
internal fun helperDoneLine(steps: Int, files: Int, text: (String) -> String = { it }): String {
    fun counted(count: Int, one: String, many: String) =
        if (count == 1) text(one) else if (count > 1) text(many).replace("{0}", count.toString()) else null
    return listOfNotNull(text("Done"), counted(steps, "1 step", "{0} steps"), counted(files, "1 file", "{0} files")).joinToString(" \u00b7 ")
}

/** What a running helper does now and for how long; only this line is redrawn as the seconds pass. */
@Composable
private fun HelperNow(item: BackgroundActivityItem, unavailable: String?) {
    val seconds by rememberRunningSeconds(item.startedAtSeconds, running = unavailable == null)
    val now = if (unavailable != null) uiText(unavailable) else uiText("now: {0}").replace("{0}", uiText(backgroundHelperAction(item.lastTool)))
    HelperLine(listOfNotNull(now, seconds?.let(::formatCallDuration)).joinToString(" \u00b7 "))
}

@Composable
private fun HelperLine(text: String) = Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

/**
 * Whole seconds since [startedAtSeconds], moving while [running] and the screen is in front, and holding its last value when that
 * stops. The wall clock says where the run stands; the frame clock, which a test can drive, moves it on from there.
 */
@Composable
internal fun rememberRunningSeconds(startedAtSeconds: Long?, running: Boolean): State<Long?> {
    fun sinceStart() = startedAtSeconds?.let { (System.currentTimeMillis() / 1000 - it).coerceAtLeast(0) }
    val seconds = remember(startedAtSeconds) { mutableStateOf(if (running) sinceStart() else null) }
    // Not repeatOnLifecycle: it moves the wait to the real main dispatcher, where a test's clock cannot reach it.
    val screen by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    if (startedAtSeconds != null && running && !LocalCovered.current && screen.isAtLeast(Lifecycle.State.RESUMED)) LaunchedEffect(startedAtSeconds) {
        val base = sinceStart() ?: return@LaunchedEffect
        val from = withFrameNanos { it }
        while (true) {
            withFrameNanos { seconds.value = base + (it - from) / 1_000_000_000 }
            delay(1_000)
        }
    }
    return seconds
}

/** The caller supplies only helpers belonging to this turn; parent ids describe helper nesting. */
@Composable
internal fun TurnHelperStatus(helpers: List<BackgroundActivityItem>, unavailable: String? = null, onOpenFile: ((String) -> Unit)? = null) {
    val rows = helpers.filter { it.id.startsWith("agent:") }.distinctBy { it.id }
    val ids = rows.map { it.id.removePrefix("agent:") }.toSet()
    val visited = mutableSetOf<String>()
    @Composable fun branch(item: BackgroundActivityItem, depth: Int) {
        if (!visited.add(item.id)) return
        Row(Modifier.fillMaxWidth().padding(start = (depth.coerceAtMost(4) * 12).dp, top = 4.dp).testTag("turn-helper:${item.id}")) {
            Text(uiText("Helper task"), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Column {
                Text(item.title.ifBlank { uiText("Helper task") }, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val unknown = unavailable.forUnconfirmed(item)
                if (item.status == "Running") HelperNow(item, unknown)
                else if (unknown != null) HelperLine(uiText(unknown))
                else HelperLine(if (item.status == "Completed") helperDoneLine(item.steps, item.filesWritten.size, uiTextLookup())
                    else uiText(if (item.running) backgroundHelperAction(item.lastTool) else item.status))
                if (onOpenFile != null) item.filesWritten.forEach { path ->
                    TextButton(onClick = { onOpenFile(path) }, modifier = Modifier.testTag("turn-helper-file:$path")) {
                        Text(path.substringAfterLast('/').substringAfterLast('\\'), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
        rows.filter { it.parentId == item.id.removePrefix("agent:") }.forEach { branch(it, depth + 1) }
    }
    Column(Modifier.testTag("turn-helpers")) {
        rows.filter { it.parentId !in ids }.forEach { branch(it, 0) }
        rows.filter { it.id !in visited }.forEach { branch(it, 0) }
    }
}
