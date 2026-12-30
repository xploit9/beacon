package dev.hermes.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import dev.hermes.android.core.string
import dev.hermes.android.tasks.ScheduleWhenWords
import dev.hermes.android.tasks.scheduleNextRun
import dev.hermes.android.tasks.scheduleNextRunAt
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import org.json.JSONObject

/** The soonest next run of an active job posting into this thread, optionally after [after]; null when no job has one. */
internal fun threadNextRunInstant(threadId: String, jobs: List<JSONObject>, after: Instant? = null): Instant? =
    threadJobs(jobs, threadId)
        .asSequence()
        .filter { it.string("state") != "error" }
        .mapNotNull { scheduleInstant(scheduleNextRunAt(it)) }
        .filter { after == null || it.isAfter(after) }
        .minOrNull()

/** The soonest active job posting into this thread, rendered in the phone's own time zone. */
internal fun threadNextRunTime(
    threadId: String, jobs: List<JSONObject>,
    now: Instant = Instant.now(), is24Hour: Boolean = true, locale: Locale,
    zone: ZoneId = ZoneId.systemDefault(),
    words: ScheduleWhenWords,
    best: (Locale, String) -> String? = ::platformBestPattern,
): String {
    val next = threadNextRunInstant(threadId, jobs, after = now) ?: return ""
    return scheduleNextRun(next.toString(), "", words, now, zone, is24Hour, locale, best)
}

@Composable
internal fun ThreadNextRunBadge(time: String, modifier: Modifier = Modifier) {
    if (time.isBlank()) return
    Text(
        uiText("Next {0}").replace("{0}", time), modifier,
        style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.primary,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}
