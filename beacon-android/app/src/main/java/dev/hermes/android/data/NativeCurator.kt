package dev.hermes.android.data

import dev.hermes.android.core.hermesStampMillis
import dev.hermes.android.core.string
import org.json.JSONObject

/**
 * Hermes' background tidy-up, as its own `/api/curator` reports it (hermes_cli/web_routers/status.py:854, idea 377): when it
 * last ran, how often it runs and whether it is paused. That route sends no stale or archived count, so this record carries
 * none: the page counts the skills it already holds (tools/skill_usage.py:35's own `state`). The next run is not a field
 * Hermes sends either: it runs when the last run is older than its interval (agent/curator.py:171), so that moment is the sum
 * of the two numbers it does send.
 */
data class NativeCurator(
    val enabled: Boolean = true, val paused: Boolean = false, val intervalHours: Int = 0,
    val lastRunAt: String = "",
    /** 377: when this report was read, if the last read failed and it is the kept one; 0 for a current report. */
    val savedAt: Long = 0,
) {
    val lastRunMillis: Long get() = hermesStampMillis(lastRunAt)
    val nextRunMillis: Long
        get() = if (lastRunMillis > 0 && intervalHours > 0) lastRunMillis + intervalHours * 3_600_000L else 0L
}

/**
 * 377: the report in a cached record, or null when the record holds only a failed read. Parsing that one would fill in the
 * defaults, and the card would say "Never" about a report nobody read. Hermes always sends `enabled`.
 */
fun curatorReport(record: JSONObject?, offline: Boolean = false): NativeCurator? = record?.takeIf { it.has("enabled") }?.let {
    // Offline no read runs to fail, so the kept report is dated without one.
    parseCurator(it).copy(savedAt = if (offline || it.has("_error")) it.optLong("_cached_at") else 0L)
}

/** Hermes' own figures; a value it did not send stays 0/null-like so the card shows no number rather than a made-up one. */
fun parseCurator(response: JSONObject): NativeCurator = NativeCurator(
    enabled = response.opt("enabled") as? Boolean ?: true,
    paused = response.opt("paused") as? Boolean ?: false,
    intervalHours = response.optInt("interval_hours").coerceIn(0, 8760),
    lastRunAt = response.string("last_run_at"),
)
