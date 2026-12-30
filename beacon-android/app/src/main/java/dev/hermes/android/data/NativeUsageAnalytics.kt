package dev.hermes.android.data

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

data class NativeUsageDay(val day: String, val tokens: Long)

data class NativeUsageAnalytics(
    val daily: List<NativeUsageDay>,
    val tokens: Long,
)

data class NativeUsageModel(
    val model: String,
    val provider: String,
    val tokens: Long,
)

data class HermesRecap(val sessions: Long, val tokens: Long, val daily: List<NativeUsageDay> = emptyList())

private fun JSONObject.long(key: String): Long = if (has(key) && !isNull(key)) optLong(key) else 0L

private fun parseUsageDays(response: JSONObject): List<NativeUsageDay> {
    val dailyRows = response.optJSONArray("daily")
    return (0 until (dailyRows?.length() ?: 0)).mapNotNull { index ->
        val row = dailyRows?.optJSONObject(index) ?: return@mapNotNull null
        val day = row.optString("day").takeIf(String::isNotBlank) ?: return@mapNotNull null
        NativeUsageDay(day, row.long("input_tokens") + row.long("output_tokens"))
    }
}

internal fun parseUsageAnalytics(response: JSONObject): NativeUsageAnalytics {
    val totals = response.getJSONObject("totals")
    val tokens = totals.long("total_input") + totals.long("total_output")
    return NativeUsageAnalytics(parseUsageDays(response), tokens)
}

/** The last [days] days, oldest first, ending today (or on Hermes' own day when its clock is ahead), after any older ones [daily] holds. An idle day is 0. */
internal fun usageSeries(daily: List<NativeUsageDay>, days: Int, today: LocalDate): List<NativeUsageDay> {
    val byDay = daily.associateBy { it.day }
    val end = (daily.mapNotNull { runCatching { LocalDate.parse(it.day) }.getOrNull() } + today).max()
    val filled = (days.coerceAtLeast(1) - 1 downTo 0).map { back ->
        val date = end.minusDays(back.toLong()).toString()
        val hermes = byDay[date]
        NativeUsageDay(hermes?.day ?: date, hermes?.tokens ?: 0L)
    }
    val shown = filled.mapTo(mutableSetOf()) { it.day }
    val extra = daily.filter { it.day !in shown }
    return (filled + extra).sortedWith(compareBy<NativeUsageDay> { day ->
        runCatching { LocalDate.parse(day.day) }.getOrNull() ?: LocalDate.MAX
    }.thenBy { it.day })
}

internal fun usageBarFraction(tokens: Long, peak: Long): Float =
    if (tokens <= 0L || peak <= 0L) 0f else (tokens.toFloat() / peak.toFloat()).coerceIn(0f, 1f)

internal fun parseUsageModels(response: JSONObject): List<NativeUsageModel> {
    val rows = response.optJSONArray("models")
    return (0 until (rows?.length() ?: 0)).mapNotNull { index ->
        val row = rows?.optJSONObject(index) ?: return@mapNotNull null
        val model = row.optString("model").takeIf(String::isNotBlank) ?: return@mapNotNull null
        NativeUsageModel(model, row.optString("provider"), row.long("input_tokens") + row.long("output_tokens"))
    }.sortedWith(compareByDescending<NativeUsageModel> { it.tokens }.thenBy { it.model })
}

internal fun parseHermesRecap(usage: JSONObject): HermesRecap? {
    val totals = usage.optJSONObject("totals") ?: return null
    return HermesRecap(
        sessions = totals.long("total_sessions"),
        tokens = totals.long("total_input") + totals.long("total_output"),
        daily = parseUsageDays(usage),
    )
}

/** The last [count] days' tokens of [usageSeries]. */
internal fun recentTokens(daily: List<NativeUsageDay>, count: Int, today: LocalDate): List<Long> =
    usageSeries(daily, count, today).takeLast(count).map { it.tokens }

internal fun busiestDay(daily: List<NativeUsageDay>): NativeUsageDay? = daily.filter { it.tokens > 0 }.maxByOrNull { it.tokens }

/** Hermes' version on the recap: the change since the card was last put away, else the version alone; null while unknown. */
internal fun recapVersion(last: String, current: String): String? = when {
    current.isBlank() -> null
    last.isBlank() || last == current -> current
    else -> "$last → $current"
}

internal fun recapMonthKey(nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    YearMonth.from(Instant.ofEpochMilli(nowMillis).atZone(zone)).toString()

internal fun recapShouldShow(recap: HermesRecap?, currentMonth: String, dismissedMonth: String): Boolean =
    recap != null && currentMonth.isNotBlank() && dismissedMonth != currentMonth
