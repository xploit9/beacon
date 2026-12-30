package dev.hermes.android.voice

import org.json.JSONObject

/** One hand-off to Hermes in a call (round 3, idea 400): the chat button's badge while it runs and after it ends. */
data class CallHandoff(
    val requestId: String,
    val toolName: String,
    val status: String,
    val callback: Boolean = false,
    val at: Long = 0L,
    val jobId: String = "",
) {
    internal var flown = false
    val running: Boolean get() = status !in terminalStatuses

    companion object {
        private val terminalStatuses = setOf("completed", "failed", "denied", "expired", "cancelled", "uncertain", "not_sent", "terminal", "done")

        /** A hand-off's own event; every other tool receipt returns null and stays a call tool chip. */
        fun from(value: JSONObject, now: Long = System.currentTimeMillis()): CallHandoff? {
            val name = value.optString("tool_name")
            if (name != "hermes_work" && name != "hermes_follow") return null
            val id = value.optString("request_id")
            if (!id.matches(Regex("[A-Za-z0-9_-]{1,160}"))) return null
            val status = value.optString("status").takeIf { it.isNotBlank() } ?: return null
            val callback = value.optBoolean("callback") || value.optString("callback_consent") == "requested"
            // Hermes' own job id, the one its callback answer names: the badge follows that answer, not a guess (review 2).
            val jobId = value.optString("job_id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,160}")) }.orEmpty()
            return CallHandoff(id, name, status, callback, now, jobId)
        }
    }
}

/** The newest state of a hand-off replaces the earlier one; its call-back choice stays once asked for. */
internal fun mergeCallHandoff(current: List<CallHandoff>, next: CallHandoff): List<CallHandoff> {
    val previous = current.firstOrNull { it.requestId == next.requestId }
    val merged = next.copy(callback = next.callback || previous?.callback == true, jobId = next.jobId.ifBlank { previous?.jobId.orEmpty() })
    merged.flown = previous?.flown == true
    return (current.filterNot { it.requestId == next.requestId } + merged).takeLast(8)
}

/**
 * The status a finished hand-off's badge wears: only a real success says Done, a failure passes its own word through, and any
 * other status says nothing at all — a job this call cannot read is not a job that finished (review Should 4a).
 */
internal fun handoffResultStatus(status: String): String? = when (status) {
    "completed", "done" -> "completed"
    "failed", "cancelled", "denied", "expired", "uncertain", "not_sent" -> status
    else -> null
}

/**
 * A call back the owner just chose marks the jobs Hermes said it subscribed — the ids from its own answer, never the newest
 * running hand-off — and only those (review 2). A job Hermes marked after it finished wears the mark on its result, as it does
 * in Hermes; a job it did not name keeps the answer it had.
 */
internal fun List<CallHandoff>.markCallBack(jobIds: Collection<String>): List<CallHandoff> {
    val jobs = jobIds.filter { it.isNotBlank() }.toSet()
    if (jobs.isEmpty()) return this
    return map { if (it.jobId in jobs) it.copy(callback = true).also { copy -> copy.flown = it.flown } else it }
}

internal enum class CallHandoffBadgeKind { Running, Done, Failed, Callback }
internal data class CallHandoffBadge(val count: Int, val kind: CallHandoffBadgeKind, val requestId: String, val chip: Boolean, val status: String = "")

/** The badge the chat button wears at [now]: a running job's count and its 3 s notice, or the 4 s result mark. */
internal fun callHandoffBadge(
    handoffs: List<CallHandoff>,
    now: Long,
    chipMillis: Long = 3_000L,
    doneMillis: Long = 4_000L,
): CallHandoffBadge? {
    val running = handoffs.filter { it.running }
    if (running.isNotEmpty()) {
        val latest = running.last()
        return CallHandoffBadge(running.size, CallHandoffBadgeKind.Running, latest.requestId, now - latest.at in 0..chipMillis)
    }
    val last = handoffs.lastOrNull() ?: return null
    if (now - last.at !in 0..doneMillis) return null
    // Work Hermes never took rings back with nothing; only a real success wears the check.
    val kind = when {
        last.callback && last.status != "not_sent" -> CallHandoffBadgeKind.Callback
        handoffResultStatus(last.status) == "completed" -> CallHandoffBadgeKind.Done
        else -> CallHandoffBadgeKind.Failed
    }
    return CallHandoffBadge(0, kind, last.requestId, false, last.status)
}
