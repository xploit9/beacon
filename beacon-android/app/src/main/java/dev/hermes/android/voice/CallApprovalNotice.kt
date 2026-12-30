package dev.hermes.android.voice

/**
 * What a call's approval notice says (round 3, idea 420): the action and the service it belongs to as the title, then up to three
 * short lines of what it will do. The tool's raw arguments never reach the shade: an approval on a lock screen is a glance, and JSON
 * is not a glance. [complete] is true only when the lines show the whole request, which is what the shade's Allow once needs.
 */
internal data class CallApprovalNotice(val title: String, val lines: List<String>, val complete: Boolean)

/** The longest one line of an approval notice shows before it ends with an ellipsis. */
internal const val CALL_APPROVAL_NOTICE_LINE_MAX = 96

/** The shade offers Allow once only when the whole request is one line this short: a heads-up shows one line. */
internal const val SHADE_ALLOW_MAX = 40

/** How many lines an approval notice carries: three short ones, and no more. */
internal const val CALL_APPROVAL_NOTICE_LINES = 3

/**
 * The title and lines of [approval]'s notice. The details come from the same summary its card draws, and the title is that summary's
 * one title, so the notice, the app card and the overlay can never name the action or its service differently.
 */
internal fun callApprovalNotice(approval: CallToolApproval, text: (String) -> String = { it }): CallApprovalNotice {
    val summary = callToolApprovalSummary(approval)
    val parts = buildList {
        summary.target.takeIf(String::isNotBlank)?.let { add(approvalLine("", it)) }
        summary.fields.forEach { (key, value) -> add(approvalLine(if (key.isBlank()) "" else text(key), value)) }
        summary.preview.takeIf(String::isNotBlank)?.let { add(approvalLine("", it)) }
    }
    val lines = parts.map { if (it.length <= CALL_APPROVAL_NOTICE_LINE_MAX) it else it.take(CALL_APPROVAL_NOTICE_LINE_MAX - 1) + "…" }
        .distinct().take(CALL_APPROVAL_NOTICE_LINES)
    // Nothing is left out: every part of the summary is on the notice, each shown whole, and there is something to read at all.
    val complete = summary.allArgumentsShown && parts.isNotEmpty() && parts.size == lines.size &&
        parts.none { it.length > CALL_APPROVAL_NOTICE_LINE_MAX }
    return CallApprovalNotice(summary.title(text), lines, complete)
}

/**
 * Whether the shade may offer Allow once at all: only when the whole request fits one line of at most [SHADE_ALLOW_MAX] characters
 * (a heads-up shows one line), it is shown whole, and it does not open another app (that step belongs on the call screen).
 * Otherwise the notice offers Review request, which opens the request in the app.
 */
internal fun mayAllowFromTheShade(notice: CallApprovalNotice, needsScreen: Boolean): Boolean =
    notice.complete && !needsScreen && notice.lines.size == 1 &&
        // The two bidi isolates around a value are invisible; only the characters the owner reads count.
        notice.lines[0].count { it != '\u2068' && it != '\u2069' } <= SHADE_ALLOW_MAX
