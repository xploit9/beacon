package dev.hermes.android.ui

import androidx.compose.runtime.Composable
import dev.hermes.android.agentphone.rowText
import dev.hermes.android.data.AgentPhoneActivity
import dev.hermes.android.phone.PhoneActivityEntry
import dev.hermes.android.phone.PhoneActivityFilter
import java.time.ZoneId

/*
 * 157: Today on your phone is one timeline of what Hermes did through Beacon: requests this phone ran (the private phone activity
 * log) and what the agent did on its own phone (the plugin's activity log). The merge and ordering are pure so they run on the JVM.
 */

internal enum class TodaySource { Phone, AgentPhone }

internal data class TodayEntry(
    val at: Long, val source: TodaySource,
    val phone: PhoneActivityEntry? = null, val agent: AgentPhoneActivity? = null,
)

/** Newest first; equal stamps keep phone rows in their own order, then agent-phone rows by descending seq, so the order is stable. */
internal fun mergeTodayOnPhone(phone: List<PhoneActivityEntry>, agent: List<AgentPhoneActivity>): List<TodayEntry> =
    (phone.map { TodayEntry(it.at, TodaySource.Phone, phone = it) } +
        agent.map { TodayEntry(it.atMillis, TodaySource.AgentPhone, agent = it) }).sortedWith(
        compareByDescending<TodayEntry> { it.at }
            .thenBy { it.source.ordinal }
            .thenByDescending { it.agent?.seq ?: 0L }
    )

/**
 * The agent-phone rows that pass [filter], in the order given. Type, Result and Asked by are phone-only filters, so any of
 * them hides agent rows; the search matches every typed word in the localized row text the owner sees.
 */
internal fun filterAgentActivity(rows: List<AgentPhoneActivity>, filter: PhoneActivityFilter, text: (AgentPhoneActivity) -> String): List<AgentPhoneActivity> {
    if (filter.capability != null || filter.result != null || filter.origin != null) return emptyList()
    val words = filter.query.lowercase().split(Regex("\\s+")).filter(String::isNotEmpty)
    if (words.isEmpty()) return rows
    return rows.filter { row -> text(row).lowercase().let { line -> words.all { it in line } } }
}

@Composable internal fun TodayRow(
    entry: TodayEntry, zone: ZoneId, now: Long, undoBusy: Set<PhoneActivityEntry>, undoErrors: Map<PhoneActivityEntry, String>,
    onOpen: (PhoneActivityEntry) -> Unit, onUndo: (PhoneActivityEntry) -> Unit,
) {
    when (entry.source) {
        TodaySource.Phone -> entry.phone?.let { item ->
            val key = phoneActivityRowKey(item)
            PhoneActivityRow(item, zone, now, onOpen = { onOpen(item) }, onUndo = { onUndo(item) },
                undoPending = key in undoBusy, undoError = undoErrors[key].orEmpty())
        }
        TodaySource.AgentPhone -> entry.agent?.let { row ->
            val (title, value) = rowText(row, zone)
            SettingsValueRow(title, value = value, valueMaxLines = 2, testTag = "today-on-phone-agent:" + row.seq)
        }
    }
}
