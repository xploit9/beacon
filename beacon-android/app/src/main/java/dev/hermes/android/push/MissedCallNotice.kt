package dev.hermes.android.push

import dev.hermes.android.phone.joinDots

/**
 * The group every missed call joins (round 3, idea 410): two missed calls read as one line in the shade, and opening one opens the
 * group's own summary, which says how many were missed.
 */
internal const val MISSED_CALL_GROUP = "beacon-missed-calls"


/** The count over the missed calls: one untagged notification, beside the notices themselves. */
internal const val MISSED_CALL_SUMMARY_ID = 4508

/**
 * What a missed call says: who called and why. [reason] is the words the plugin's own call list carries for the call (its
 * `call_log.reason`: "Owner-requested check-up" for a check-up, "Missed scheduled callback: …" for a callback), already in the
 * words the rest of the app uses; blank when Hermes named no reason, and then the notice says only that the call was missed.
 */
internal data class MissedCallNotice(val title: String, val reason: String)

/**
 * The missed call [caller] made, with [reason] as the plugin listed it. [text] translates, so the title and the reason read in the
 * phone's own language; a caller Hermes did not name falls back to the assistant's own name, as every other call surface does.
 */
internal fun missedCallNotice(caller: String, assistant: String, reason: String?, text: (String) -> String = { it }): MissedCallNotice {
    val who = caller.trim().ifBlank { assistant }
    val words = dev.hermes.android.ui.callReasonWords(reason?.trim()?.takeIf(String::isNotBlank), text).orEmpty()
    return MissedCallNotice(joinDots(who, text("Missed call")), words)
}

/** The summary's title over the group: how many calls were missed, and one call is a missed call rather than a count. */
internal fun missedCallSummaryTitle(count: Int, text: (String) -> String = { it }): String =
    if (count <= 1) text("Missed call") else text("{0} missed calls").replace("{0}", count.toString())
