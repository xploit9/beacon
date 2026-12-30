package dev.hermes.android.data

import dev.hermes.android.core.string
import org.json.JSONObject
import java.text.BreakIterator
import java.text.Normalizer
import java.text.StringCharacterIterator
import java.util.Locale

/** Row 148: the plugin's message search. A plugin without it answers 404 and History keeps the chats Hermes' own search lists. */
internal const val MESSAGE_SEARCH_PATH = "/api/plugins/beacon/mobile/search-messages"
internal const val MESSAGE_SEARCH_LIMIT = 30

/** One message that holds the words: row [id] of the stored session [session], in the chat History opens as [chat]. */
internal data class MessageHit(
    val profile: String, val session: String, val id: Long, val chat: String, val role: String,
    /** Hermes' cut of the row, the found words between `>>>` and `<<<`; for an owner's row, only words the owner can see. */
    val snippet: String,
    val title: String, val at: Double, val source: String,
    /** Hermes' display kind: a scheduled post ("cron_delivery") is nobody's own words, and [sender] is then its schedule. */
    val kind: String = "",
    /** Who wrote it in a messenger chat several people share; blank is the owner, or the assistant. */
    val sender: String = "",
    val titleSource: String = source,
    val failure: ScheduleFailure? = null,
)

private const val HistoryPreviewLimit = 200
internal val HistoryWhitespace = Regex("\\s+")
/** Accents and the Hebrew and Arabic vowel signs. The marks of other scripts are letters of their own there: Japanese ka is not ga. */
private val searchMarks = Regex("[\\u0300-\\u036F\\u0591-\\u05C7\\u0610-\\u061A\\u064B-\\u065F\\u0670\\u06D6-\\u06ED]+")
internal fun historyMarkedWords(snippet: String): List<String> = buildList {
    var start = snippet.indexOf(">>>")
    while (start >= 0) {
        val end = snippet.indexOf("<<<", start + 3)
        if (end < 0) break
        val word = HistoryWhitespace.replace(snippet.substring(start + 3, end), " ").trim()
        if (word.isNotEmpty()) add(word)
        start = snippet.indexOf(">>>", end + 3)
    }
}

internal fun foldSearchText(text: String): String =
    searchMarks.replace(Normalizer.normalize(text, Normalizer.Form.NFD), "").lowercase(Locale.ROOT).uppercase(Locale.ROOT)

/** Where [needle] stands in [folded] text. A kana with its voiced mark is a letter of its own, so か is not found in が. */
internal fun foldedIndexOf(folded: String, needle: String, from: Int = 0): Int {
    var at = folded.indexOf(needle, from)
    while (at >= 0 && folded.getOrNull(at + needle.length).let { it == '\u3099' || it == '\u309A' }) at = folded.indexOf(needle, at + 1)
    return at
}

internal class SearchQuery(query: String, private val history: Boolean = false) {
    private val source = if (history) historySearchTerms(query) else listOf(query)
    private val needles = foldSearchText(source.joinToString(if (history) "\n" else "")).let { folded ->
        (if (history) folded.split('\n') else listOf(folded)).distinct()
    }
    private val spaces = history && needles.any { ' ' in it }

    fun matches(text: SearchText, every: Boolean = false): Boolean {
        if (source.isEmpty()) return true
        val folded = if (spaces) text.flattened else text.folded
        fun found(needle: String) = needle.isNotEmpty() && foldedIndexOf(folded, needle) >= 0
        return if (every) needles.all(::found) else needles.any(::found)
    }

    fun ranges(text: SearchText): List<IntRange> =
        text.ranges(needles, spaces).distinct().sortedBy { it.first }

    fun excerpt(text: SearchText): String {
        val folded = if (spaces) text.flattened else text.folded
        val first = needles.asSequence().filter(String::isNotEmpty)
            .minOfOrNull { foldedIndexOf(folded, it).takeIf { at -> at >= 0 } ?: Int.MAX_VALUE }
        return cutAround(text.original, first?.takeIf { it != Int.MAX_VALUE }?.let { text.originalOffset(it, spaces) } ?: 0, before = 60)
    }
}

internal class SearchText(val original: String) {
    val folded by lazy(LazyThreadSafetyMode.NONE) { foldSearchText(original) }
    val flattened by lazy(LazyThreadSafetyMode.NONE) { HistoryWhitespace.replace(folded, " ") }
    private val ascii by lazy(LazyThreadSafetyMode.NONE) { original.all { it < '\u0080' } }
    private var offsets: IntArray? = null
    private var mappedSpaces = false

    private inline fun positions(spaces: Boolean, visit: (Int, Int, Int) -> Boolean) {
        var source = 0
        var dest = 0
        var inSpace = false
        while (source < original.length) {
            val char = original[source]
            val next = source + Character.charCount(original.codePointAt(source))
            val space = spaces && char in " \t\n\u000B\u000C\r"
            val width = if (space && inSpace) 0 else if (char < '\u0080') 1 else foldSearchText(original.substring(source, next)).length
            if (!visit(source, dest, dest + width)) break
            dest += width
            source = next
            if (width > 0) inSpace = space
        }
    }

    fun originalOffset(offset: Int, spaces: Boolean): Int {
        if (ascii && (!spaces || folded == flattened)) return offset
        var result = original.length
        positions(spaces) { source, _, end ->
            if (offset >= end) true else { result = source; false }
        }
        return result
    }

    /** Matches use original UTF-16 offsets, including any combining marks on the last letter. */
    fun ranges(needles: List<String>, spaces: Boolean = false): List<IntRange> {
        if (needles.isEmpty()) return emptyList()
        val haystack = if (spaces) flattened else folded
        return buildList {
            for (needle in needles) {
                if (needle.isEmpty()) continue
                var at = foldedIndexOf(haystack, needle)
                if (at < 0) continue
                val mapped = !ascii || spaces && folded != flattened
                if (mapped && (offsets == null || mappedSpaces != spaces)) {
                    offsets = IntArray(haystack.length + 1).also { map ->
                        positions(spaces) { source, start, end -> map.fill(source, start, end); true }
                        map[haystack.length] = original.length
                    }
                    mappedSpaces = spaces
                }
                val map = if (mapped) offsets else null
                while (at >= 0) {
                    var end = at + needle.length
                    if (map != null) while (end < haystack.length && map[end] == map[end - 1]) end++
                    add((map?.get(at) ?: at) until (map?.get(end) ?: end))
                    at = foldedIndexOf(haystack, needle, end)
                }
            }
        }
    }
}

internal fun boundedHistorySnippet(snippet: String): String {
    if (snippet.length <= HistoryPreviewLimit) return snippet
    val match = snippet.indexOf(">>>").coerceAtLeast(0)
    val excerpt = cutAround(snippet, match, before = 60, marked = true)
    return if (excerpt.endsWith('…') && excerpt.lastIndexOf(">>>") > excerpt.lastIndexOf("<<<"))
        excerpt.dropLast(1) + "<<<…" else excerpt
}

/** Keep a small window around the match, preferring nearby whitespace to a character boundary. */
internal fun cutAround(words: String, at: Int, before: Int, marked: Boolean = false): String {
    if (words.isEmpty()) return words
    val match = at.coerceIn(0, words.lastIndex)
    val lead = (match - before).coerceAtLeast(0)
    val start = if (lead == 0) 0 else {
        val afterSpace = ((lead + 1)..match).firstOrNull { words[it - 1].isWhitespace() }
            ?: (match downTo (match - 12).coerceAtLeast(1)).firstOrNull { words[it - 1].isWhitespace() }
        afterSpace ?: historyCharacterBoundary(words, lead)
    }
    val limit = (start + HistoryPreviewLimit).coerceAtMost(words.length)
    var end = if (limit == words.length) limit else {
        val floor = maxOf(match + 1, limit - 32)
        (limit downTo floor).firstOrNull { words[it].isWhitespace() || words[it - 1].isWhitespace() }
            ?: historyCharacterBoundary(words, limit)
    }
    if (marked && end < words.length) {
        end = ((end - 2).coerceAtLeast(start) until end)
            .firstOrNull { words.startsWith("<<<", it) || words.startsWith(">>>", it) } ?: end
    }
    return (if (start > 0) "…" else "") + words.substring(start, end).trim() + (if (end < words.length) "…" else "")
}

private fun historyCharacterBoundary(words: String, offset: Int): Int {
    val windowStart = (offset - 32).coerceAtLeast(0)
    val windowEnd = (offset + 32).coerceAtMost(words.length)
    val breaks = BreakIterator.getCharacterInstance(Locale.ROOT)
    breaks.setText(StringCharacterIterator(words, windowStart, windowEnd, windowStart))
    return if (breaks.isBoundary(offset)) offset else breaks.preceding(offset)
}
