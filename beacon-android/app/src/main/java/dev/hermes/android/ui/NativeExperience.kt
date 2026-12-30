package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import dev.hermes.android.voice.CallTranscript
import dev.hermes.android.voice.orderCallTranscriptLines

/** The native adapter is closed: identity alone never enables a retired WebUI action. */
internal fun nativeConversationAction(action: String): Boolean = action in setOf(
    "New conversation", "Rename", "Pin", "Archive", "Branch", "Model & provider", "Reasoning", "Toolsets", "Compress context", "Undo last turn", "Usage", "Delete conversation"
)

/** Column widths in dp: the widest line ([measure] gives its width in dp) plus padding, kept within 100-280. */
internal fun tableColumnWidths(rows: List<List<String>>, measure: (String) -> Int = { it.length * 7 }): List<Int> =
    (0 until (rows.maxOfOrNull { it.size } ?: 0)).map { column ->
        (rows.take(200).maxOfOrNull { row -> row.getOrNull(column).orEmpty().lineSequence().maxOfOrNull(measure) ?: 0 }?.plus(24) ?: 100).coerceIn(100, 280)
    }

/** Wrap the widest column to fit only when it has room for its words. Otherwise the table scrolls. */
internal fun tableFitWidths(widths: List<Int>, available: Int, canFitColumn: (column: Int, width: Int) -> Boolean = { _, _ -> true }): List<Int> {
    val widest = widths.indices.maxByOrNull { widths[it] } ?: return widths
    val room = available - (widths.sum() - widths[widest])
    return if (widths.sum() > available && room >= 100 && canFitColumn(widest, room)) widths.toMutableList().also { it[widest] = room } else widths
}

internal fun slashMatches(name: String, description: String, draft: String): Boolean =
    draft.startsWith('/') && draft.none(Char::isWhitespace) &&
        (name.removePrefix("/").startsWith(draft.removePrefix("/"), true) || draft.removePrefix("/").length >= 3 && description.contains(draft.removePrefix("/"), true))

internal fun nativeSlashName(draft: String, names: List<String>): String? {
    if (!draft.startsWith('/')) return null
    val name = draft.takeWhile { !it.isWhitespace() }.removePrefix("/")
    return names.firstOrNull { it.removePrefix("/").equals(name, true) }?.removePrefix("/")
}

internal fun nativeSlashArgument(draft: String): String = draft.dropWhile { !it.isWhitespace() }.trimStart()

internal data class CallTranscriptGroup(val callId: String, val lines: List<CallTranscript>)

internal fun callTranscriptCallId(eventId: String): String? = eventId.substringBefore(':').takeIf { it.isNotBlank() && it != eventId }

internal fun groupCallTranscriptEvents(lines: List<CallTranscript>): List<CallTranscriptGroup> = lines.mapNotNull { line ->
    callTranscriptCallId(line.eventId)?.let { it to line }
}.groupBy({ it.first }, { it.second }).map { (callId, events) ->
    CallTranscriptGroup(callId, orderCallTranscriptLines(events))
}

/** The words the call card's title is built from; it shows them through [callTranscriptCardTitle]'s `localize`, so the translation test reads them from here. */
internal val CallTitleStrings = listOf("Call", "{0} min")

/**
 * "Call · 3 min · 9:14 · Gemini": [localize] translates the fixed words ("Call", "{0} min"); [time] is already in the phone's clock and provider names stay as they
 * are. Another [head] is a call that did not happen ("Call failed"): it says its length and who it was with only when it ran a while before it ended.
 */
internal inline fun callTranscriptCardTitle(durationSeconds: Long?, provider: String?, time: String? = null, head: String = "Call", localize: (String) -> String = { it }): String = buildList {
    add(localize(head))
    val ran = head == "Call" || (durationSeconds ?: 0L) >= SHORT_ATTEMPT_SECONDS
    durationSeconds?.takeIf { ran && it > 0 }?.let { add(localize("{0} min").replace("{0}", "${((it + 30) / 60).coerceAtLeast(1)}")) }
    time?.let(::add)
    provider?.takeIf { ran && it.isNotBlank() }?.let {
        add(when (it.lowercase()) { "openai" -> "OpenAI"; "grok" -> "Grok"; "gemini" -> "Gemini"; else -> it.replaceFirstChar { char -> char.titlecase() } })
    }
}.joinDots()
