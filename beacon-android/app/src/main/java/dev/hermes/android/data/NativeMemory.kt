package dev.hermes.android.data

import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import org.json.JSONObject

private val MemoryComment = Regex("<!--.*?(?:-->|$)", RegexOption.DOT_MATCHES_ALL)
private val MemorySeparator = Regex("(?m)^[ \\t]*§[ \\t]*(?:\\r)?\\n?")

private class MemoryParts(val segments: List<String>, val separators: List<String>) {
    val visibleIndices: List<Int> = segments.indices.filter { memoryPlain(segments[it]).isNotBlank() }
}

private fun memoryPlain(segment: String): String = segment.replace(MemoryComment, "").trim()

private fun memoryParts(content: String): MemoryParts {
    val comments = MemoryComment.findAll(content).map { it.range }.toList()
    val separators = MemorySeparator.findAll(content).filter { match ->
        comments.none { match.range.first in it }
    }.toList()
    val segments = ArrayList<String>(separators.size + 1)
    val separatorText = ArrayList<String>(separators.size)
    var from = 0
    for (separator in separators) {
        segments += content.substring(from, separator.range.first)
        separatorText += separator.value
        from = separator.range.last + 1
    }
    segments += content.substring(from)
    return MemoryParts(segments, separatorText)
}

private fun memoryDocument(segments: List<String>, separators: List<String>): String = buildString {
    segments.forEachIndexed { index, segment ->
        append(segment)
        if (index < separators.size) append(separators[index])
    }
}

/** The readable notes in one document, after comments are hidden and separators are removed. */
internal fun memoryEntries(content: String): List<String> {
    val parts = memoryParts(content)
    return parts.visibleIndices.map { memoryPlain(parts.segments[it]) }
}

/** The same notes as the file holds them, comments included: Hermes makes a note's digest from this text. */
internal fun storedMemoryEntries(content: String): List<String> = memoryParts(content).run { visibleIndices.map { segments[it] } }

private fun visibleSpan(segment: String): IntRange? {
    val positions = ArrayList<Int>()
    var index = 0
    while (index < segment.length) {
        if (segment.startsWith("<!--", index)) {
            val end = segment.indexOf("-->", index + 4)
            index = if (end < 0) segment.length else end + 3
        } else {
            positions += index
            index++
        }
    }
    val first = positions.indexOfFirst { !segment[it].isWhitespace() }
    val last = positions.indexOfLast { !segment[it].isWhitespace() }
    return if (first < 0 || last < first) null else positions[first]..positions[last]
}

private fun replaceMemorySegment(segment: String, replacement: String): String? {
    val span = visibleSpan(segment) ?: return null
    val before = segment.substring(0, span.first)
    val after = segment.substring(span.last + 1)
    val comments = MemoryComment.findAll(segment.substring(span.first, span.last + 1)).joinToString("") { it.value }
    return before + comments + replacement + after
}

private fun replaceableMemoryNote(replacement: String): String? {
    val clean = replacement.trim()
    if (clean.isEmpty() || MemorySeparator.containsMatchIn(clean) || clean.replace(MemoryComment, "").isBlank()) return null
    return clean
}

/** Replace one visible note, keeping the other notes, comments, whitespace and separator lines in place. */
fun memoryReplaceNote(content: String, index: Int, replacement: String): String? {
    val clean = replaceableMemoryNote(replacement) ?: return null
    val parts = memoryParts(content)
    val segmentIndex = parts.visibleIndices.getOrNull(index) ?: return null
    val updated = replaceMemorySegment(parts.segments[segmentIndex], clean) ?: return null
    val segments = parts.segments.toMutableList().also { it[segmentIndex] = updated }
    return memoryDocument(segments, parts.separators)
}

/** Delete one visible note and one neighbouring separator, keeping every other note byte-for-byte. */
fun memoryDeleteNote(content: String, index: Int): String? {
    val parts = memoryParts(content)
    val segmentIndex = parts.visibleIndices.getOrNull(index) ?: return null
    val segments = parts.segments.toMutableList()
    val separators = parts.separators.toMutableList()
    segments.removeAt(segmentIndex)
    when {
        segmentIndex < separators.size -> separators.removeAt(segmentIndex)
        segmentIndex > 0 -> separators.removeAt(segmentIndex - 1)
    }
    val result = memoryDocument(segments, separators)
    return result.takeIf { memoryParts(it).visibleIndices.isNotEmpty() }.orEmpty()
}

/**
 * 378: the note digests this phone has already shown, by document target, read from the cache it keeps them in. No entry means
 * never shown; an empty set means shown with no notes.
 */
fun memorySeenFrom(documents: List<NativeMemoryDocument>, stored: JSONObject?): Map<String, Set<String>> =
    documents.mapNotNull { document -> stored?.optJSONArray(document.target)?.let { document.target to it.strings().toSet() } }.toMap()

data class NativeMemoryDocument(val target: String, val content: String, val revision: String, val enabled: Boolean, val limit: Int) {
    val title get() = if (target == "memory") "Agent notes" else "About you"
    fun saveBody(draft: String) = JSONObject().put("target", target).put("content", draft).put("revision", revision)
}

data class NativeMemoryState(
    val scope: String,
    val provider: String = "",
    val providerReady: Boolean = true,
    val documents: List<NativeMemoryDocument> = emptyList(),
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: String = "",
    val message: String = "",
    val editing: String = "",
    val draft: String = "",
    /** 378: the note digests this phone has already shown; no entry means never shown, an empty set means shown with no notes. */
    val seen: Map<String, Set<String>> = emptyMap(),
) {
    val activeLabel get() = provider.ifBlank { "Built-in profile memory" }
    companion object {
        fun parse(scope: String, status: JSONObject, notes: JSONObject): NativeMemoryState {
            val active = status.string("active").takeUnless { it in listOf("", "builtin", "none", "disabled", "off") }.orEmpty()
            val providers = status.optJSONArray("providers")
            val selected = (0 until (providers?.length() ?: 0)).mapNotNull { providers?.optJSONObject(it) }.firstOrNull { it.string("name") == active }
            val rows = notes.optJSONArray("documents")
            val documents = (0 until (rows?.length() ?: 0)).mapNotNull { rows?.optJSONObject(it) }.filter { it.string("target") in listOf("memory", "user") }.map {
                NativeMemoryDocument(it.getString("target"), it.getString("content"), it.getString("revision"), it.getBoolean("enabled"), it.getInt("limit"))
            }
            val reported = selected?.string("status").orEmpty()
            val ready = if (reported.isNotBlank()) reported == "ready" else selected?.optBoolean("available") == true && selected.optBoolean("configured")
            return NativeMemoryState(scope, active, active.isBlank() || ready, documents)
        }
    }
}
