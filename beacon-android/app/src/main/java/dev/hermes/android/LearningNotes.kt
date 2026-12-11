package dev.hermes.android

import dev.hermes.android.core.string
import org.json.JSONArray
import org.json.JSONObject

/**
 * One learning line a chat earned (Hermes' review wording), kept by the plugin so it survives the
 * gateway's in-memory replay ring. [at] is the PC clock in milliseconds, the same clock as the
 * stored message times, so a line can be drawn under the reply that was last before it.
 */
data class LearningNote(val id: String, val text: String, val at: Long, val kind: String = "")

internal const val LEARNING_NOTES_KIND = "learning-notes"
internal const val LEARNING_ROW_PREFIX = "learning:"
internal const val LEARNING_NOTES_MAX = 80
private val learningNoteId = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}")
private const val LEARNING_NOTE_TEXT = 500

/** One plugin note row (``{id, text, at, kind}``, ``at`` in seconds) as a kept note, or null when unusable. */
internal fun learningNote(row: JSONObject): LearningNote? {
    val id = row.string("id").trim()
    val text = row.string("text").trim().take(500)
    if (!learningNoteId.matches(id) || text.isBlank()) return null
    val raw = row.opt("at") as? Number ?: return null
    val seconds = raw.toDouble()
    if (!seconds.isFinite() || seconds <= 0) return null
    val at = if (seconds >= 100_000_000_000.0) seconds.toLong() else (seconds * 1000.0).toLong()
    if (at <= 0) return null
    return LearningNote(id, text, at, row.string("kind").take(16))
}

/** Kept notes by id, oldest first; a repeated id replaces the earlier copy, as a re-fetch does. */
internal fun mergeLearningNotes(current: List<LearningNote>, incoming: List<LearningNote>): List<LearningNote> {
    if (incoming.isEmpty()) return current
    val byId = LinkedHashMap<String, LearningNote>(current.size + incoming.size)
    current.forEach { byId[it.id] = it }
    incoming.forEach { byId[it.id] = it }
    return byId.values.sortedWith(compareBy({ it.at }, { it.id })).takeLast(LEARNING_NOTES_MAX)
}

internal fun encodeLearningNotes(notes: List<LearningNote>): String = JSONArray().apply {
    notes.forEach { note -> put(JSONObject().put("id", note.id).put("text", note.text).put("at", note.at).put("kind", note.kind)) }
}.toString()

internal fun decodeLearningNotes(raw: String?): List<LearningNote> {
    if (raw.isNullOrBlank()) return emptyList()
    val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    val notes = (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::keptLearningNote) }
    return mergeLearningNotes(emptyList(), notes)
}

/** A saved copy stores ``at`` in milliseconds; accept seconds too, as an older row might. */
private fun keptLearningNote(row: JSONObject): LearningNote? {
    val id = row.string("id").trim()
    val text = row.string("text").trim().take(500)
    if (!learningNoteId.matches(id) || text.isBlank()) return null
    val raw = (row.opt("at") as? Number)?.toDouble() ?: return null
    if (!raw.isFinite() || raw <= 0) return null
    val at = if (raw < 100_000_000_000.0) (raw * 1000.0).toLong() else raw.toLong()
    return LearningNote(id, text, at, row.string("kind").take(16))
}

internal fun learningRow(note: LearningNote): Message =
    Message(id = LEARNING_ROW_PREFIX + note.id, role = "system", text = note.text, recordedAt = note.at, displayKind = "learning")

/** One of the chat's own event lines: a fallback switch, a side answer, a plugin card, kept by the chat cache. */
internal fun chatNote(id: String, text: String, at: Long, kind: String): LearningNote? {
    val clean = text.trim().take(LEARNING_NOTE_TEXT)
    if (!learningNoteId.matches(id) || clean.isBlank() || at <= 0) return null
    return LearningNote(id, clean, at, kind.take(16))
}

/** A stable id for a line whose event carries no identity of its own. */
internal fun noteId(prefix: String, at: Long, text: String): String =
    prefix + ":" + at + ":" + Integer.toUnsignedString(text.hashCode(), 16)

/** The transcript line an event earns, in the words Hermes' own clients print; null for any other event. */
internal fun eventNote(event: String, payload: JSONObject, at: Long): LearningNote? {
    val text = payload.string("message", payload.string("text")).trim()
    if (text.isBlank()) return null
    return when (event) {
        "fallback_switch" -> chatNote(noteId("fallback", at, text), text, at, "fallback")
        "btw_complete" -> {
            val question = payload.string("question").trim()
            val task = payload.string("task_id").trim()
            val header = "[btw" + (if (question.isBlank()) "" else " \"" + question.take(200) + "\"") + (if (task.isBlank()) "" else " (" + task.take(80) + ")") + "]"
            chatNote(noteId("btw", at, header + text), "$header\n$text", at, "btw")
        }
        "background_complete" -> {
            val task = payload.string("task_id").trim()
            val header = if (task.isBlank()) "" else "[bg " + task.take(80) + "]\n"
            chatNote(noteId("background", at, header + text), header + text, at, "background")
        }
        "plugin_card" -> {
            val card = payload.string("card_id").trim()
            chatNote("plugin:" + (if (card.matches(learningNoteId)) card else "$at"), text, at, "plugin")
        }
        else -> null
    }
}

/**
 * The transcript with its kept learning lines under the reply they followed. A note goes after the
 * newest message written at or before its own time; a note with no such message (or no times at
 * all) trails the transcript. The message's own transcript index is kept for its actions; a
 * learning row carries -1.
 */
/**
 * Where a kept line goes: after the reply of the turn it was earned in, so it reads under the
 * answer even though Hermes records the review before it stores the finished row. A turn whose
 * reply is not stored yet (or a line outside any turn) keeps the time rule: after the newest
 * message written at or before the line.
 */
private fun learningAnchor(messages: List<Pair<Int, Message>>, at: Long): Int {
    val user = messages.indexOfLast { (_, message) -> message.role == "user" && message.recordedAt in 1..at }
    if (user >= 0) {
        var reply = -1
        var index = user + 1
        while (index < messages.size && messages[index].second.role != "user") {
            val message = messages[index].second
            if (message.role == "assistant" && !message.id.startsWith("call:") && !message.id.startsWith("alert:")) reply = index
            index++
        }
        if (reply >= 0) return reply
    }
    return messages.indexOfLast { (_, message) -> message.recordedAt in 1..at }
}

internal fun interleaveLearningNotes(messages: List<Pair<Int, Message>>, notes: List<LearningNote>): List<Pair<Int, Message>> {
    if (notes.isEmpty()) return messages
    if (messages.isEmpty()) return notes.sortedWith(compareBy({ it.at }, { it.id })).map { -1 to learningRow(it) }
    val ordered = notes.sortedWith(compareBy({ it.at }, { it.id }))
    val after = LinkedHashMap<String, MutableList<LearningNote>>()
    val tail = mutableListOf<LearningNote>()
    for (note in ordered) {
        val at = learningAnchor(messages, note.at)
        if (at < 0) tail += note else after.getOrPut(messages[at].second.id) { mutableListOf() } += note
    }
    val out = ArrayList<Pair<Int, Message>>(messages.size + notes.size)
    for (pair in messages) {
        out += pair
        after[pair.second.id]?.forEach { out += -1 to learningRow(it) }
    }
    tail.forEach { out += -1 to learningRow(it) }
    return out
}
