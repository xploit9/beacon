package dev.hermes.android

import dev.hermes.android.core.string
import dev.hermes.android.core.historyRowContent
import dev.hermes.android.core.messageContentText
import dev.hermes.android.core.recordedMessageTime
import org.json.JSONArray
import org.json.JSONObject

/**
 * One learning line a chat earned (Hermes' review wording), kept by the plugin so it survives the
 * gateway's in-memory replay ring. [at] is the PC clock in milliseconds, the same clock as the
 * stored message times, so a line can be drawn under the reply that was last before it.
 */
data class LearningNote(
    val id: String,
    val text: String,
    val at: Long,
    val kind: String = "",
    /** Hermes' own facts for this line (skill, action, kept text, pending id or plugin directive). */
    val detail: JSONObject = JSONObject(),
) {
    internal val outcomeKind = when {
        kind != "approval-receipt" -> ""
        detail.has("outcome_kind") -> detail.string("outcome_kind")
        else -> scheduleOutcomeKind(detail.string("outcome"))
    }

    // A decoded note carries its detail as a new JSON object; its words, not its identity, make two notes the same.
    override fun equals(other: Any?): Boolean = other is LearningNote && id == other.id && text == other.text && at == other.at &&
        kind == other.kind && detail.toString() == other.detail.toString()

    override fun hashCode(): Int = listOf(id, text, at, kind, detail.toString()).hashCode()
}

internal const val LEARNING_NOTES_KIND = "learning-notes"
internal const val LEARNING_ROW_PREFIX = "learning:"
internal const val LEARNING_NOTES_MAX = 80
private val learningNoteId = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}")
private const val LEARNING_NOTE_TEXT = 500
/** A side answer is the answer itself, not a notification line: it keeps the room a reply needs before the row is cut. */
private const val SIDE_ANSWER_TEXT = 4000

private fun noteRoom(kind: String): Int = if (kind == "btw" || kind == "background") SIDE_ANSWER_TEXT else LEARNING_NOTE_TEXT
/** A note keeps its room and says when it was cut; clipping an already clipped note changes nothing. */
private fun noteText(text: String, kind: String): String {
    val clean = text.trim()
    val room = noteRoom(kind)
    return if (clean.length <= room) clean else clean.take(room - 1).trimEnd() + "…"
}

/** One plugin note row (``{id, text, at, kind}``, ``at`` in seconds) as a kept note, or null when unusable. */
internal fun learningNote(row: JSONObject): LearningNote? {
    val id = row.string("id").trim()
    val kind = row.string("kind").take(16)
    val text = noteText(row.string("text"), kind)
    if (!learningNoteId.matches(id) || text.isBlank()) return null
    val raw = row.opt("at") as? Number ?: return null
    val seconds = raw.toDouble()
    if (!seconds.isFinite() || seconds <= 0) return null
    val at = if (seconds >= 100_000_000_000.0) seconds.toLong() else (seconds * 1000.0).toLong()
    if (at <= 0) return null
    val detail = row.optJSONObject("detail") ?: JSONObject()
    if (kind == "approval-receipt" && detail.string("outcome").length > MAX_SCHEDULE_OUTCOME)
        detail.keepOutcome(detail.string("outcome"))
    return LearningNote(id, text, at, kind, detail)
}

/** The owner's words stay the heading: Hermes' live background frame carries no question, so the receipt it answers keeps it. */
private fun LearningNote.withQuestionFrom(kept: LearningNote): LearningNote {
    if (detail.string("question").isNotBlank()) return this
    val asked = kept.detail.string("question").trim()
    return if (asked.isBlank()) this else copy(detail = JSONObject(detail.toString()).put("question", asked))
}

/** How far a side answer came: waiting, ended with nothing to show, answered. Every other note is simply there. */
private fun LearningNote.progress(): Int = when { isWaitingReceipt(this) -> 0; detail.optBoolean("failed") -> 1; else -> 2 }

/** Kept notes by id, oldest first; a re-fetch replaces the earlier copy unless the phone already decided it or it knows less than the kept one. */
internal fun mergeLearningNotes(current: List<LearningNote>, incoming: List<LearningNote>): List<LearningNote> {
    if (incoming.isEmpty()) return current
    return scheduleOutcomesTaken(byIdNotes(current, incoming))
}

private fun byIdNotes(current: List<LearningNote>, incoming: List<LearningNote>): List<LearningNote> {
    val byId = LinkedHashMap<String, LearningNote>(current.size + incoming.size)
    current.forEach { byId[it.id] = it }
    incoming.forEach { n ->
        val kept = byId[n.id]
        byId[n.id] = when {
            kept == null -> n
            noteDecision(kept).isNotBlank() -> kept
            kept.kind == "approval-receipt" && kept.detail.string("outcome").isNotBlank() && n.detail.string("outcome").isBlank() -> kept
            n.progress() < kept.progress() -> kept.withQuestionFrom(n)
            else -> n.withQuestionFrom(kept)
        }
    }
    return byId.values.sortedWith(compareBy({ it.at }, { it.id })).takeLast(LEARNING_NOTES_MAX)
}

internal fun encodeLearningNotes(notes: List<LearningNote>): String = JSONArray().apply {
    notes.forEach { note ->
        put(JSONObject().put("id", note.id).put("text", note.text).put("at", note.at).put("kind", note.kind)
            .apply { if (note.detail.length() > 0) put("detail", JSONObject(note.detail.toString()).apply { remove("decision_pending") }) })
    }
}.toString()

internal fun decodeLearningNotes(raw: String?): List<LearningNote> {
    if (raw.isNullOrBlank()) return emptyList()
    val array = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
    val notes = (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::learningNote) }
    return mergeLearningNotes(emptyList(), notes)
}

internal fun learningRow(note: LearningNote): Message =
    Message(id = LEARNING_ROW_PREFIX + note.id, role = "system", text = note.text, recordedAt = note.at, displayKind = "learning", learning = listOf(note))

/** The kinds that keep their own row: a plugin card, a receipt, a side answer, a switch, a compaction. */
private val ownLearningRowKinds = setOf("plugin", "approval-receipt", "btw", "background", "compaction", "fallback")

/** Whether a note belongs in the Learned card: its own kind, or an undecided cached line Hermes wrote as a learning notice. */
internal fun isLearnedCardNote(note: LearningNote): Boolean =
    note.kind in setOf("memory", "skill", "user", "profile", "learning", "review") ||
        (note.kind !in ownLearningRowKinds && learningNoticeLine(note.text) != null)

private val skillLinePattern = Regex("Skill '(.+?)' (created|rewritten|patched|written|removed|deleted)\\b")
private fun skillLineMatch(text: String): MatchResult? = skillLinePattern.find(text)

/** Hermes' own skill facts, from the plugin detail or, for a 1.2.10 cached plain line, from its words. */
internal fun learnedSkillName(note: LearningNote): String = note.detail.string("name").take(200).ifBlank {
    skillLineMatch(note.text)?.groupValues?.get(1)?.take(200).orEmpty()
}
internal fun learnedSkillAction(note: LearningNote): String = note.detail.string("action").lowercase().ifBlank {
    when (skillLineMatch(note.text)?.groupValues?.get(2)?.lowercase()) {
        "created" -> "create"
        "rewritten" -> "edit"
        "patched" -> "patch"
        "written" -> "write_file"
        "removed" -> "remove_file"
        "deleted" -> "delete"
        else -> ""
    }
}

/** Every note of the same skill belongs to one row however the notes interleave; any other note, and a change that waits for Apply, keeps its own. */
internal fun groupLearnedNotes(notes: List<LearningNote>): List<List<LearningNote>> =
    notes.sortedWith(compareBy({ it.at }, { it.id })).groupBy { note ->
        learnedSkillName(note).lowercase().takeIf { it.isNotBlank() && waitingChange(note) == null } ?: note
    }.values.toList()

/** Hermes' printed learning line never draws beside the Learned card that already holds it; other warnings stay. */
internal fun transcriptStatusLine(status: String, hasLearnedCard: Boolean): String =
    if (hasLearnedCard && dev.hermes.android.learningNoticeLine(status) != null) "" else status

private fun learnedRow(notes: List<LearningNote>): Message {
    val first = notes.first()
    return Message(
        id = LEARNING_ROW_PREFIX + first.id,
        role = "system",
        text = notes.joinToString("\n") { it.text },
        recordedAt = first.at,
        displayKind = "learning",
        learning = notes,
    )
}

/** One of the chat's own event lines: a fallback switch, a side answer, a plugin card, kept by the chat cache. */
internal fun chatNote(id: String, text: String, at: Long, kind: String): LearningNote? {
    val clean = noteText(text, kind.take(16))
    if (!learningNoteId.matches(id) || clean.isBlank() || at <= 0) return null
    return LearningNote(id, clean, at, kind.take(16))
}

/** A background run and a side question both answer by the task id Hermes returns, so both receipts live under it. */
private fun sideNoteId(kind: String, taskId: String): String? {
    val task = taskId.trim()
    if (task.isBlank() || task == "." || task == "..") return null
    return (kind + ":" + task).takeIf { learningNoteId.matches(it) }
}

/** After this time without an answer a side question's card says that none came back. */
internal const val SIDE_ANSWER_WAIT_MS = 600_000L
/** And this long the chat's event ring is still looked at for a late one. */
internal const val SIDE_ANSWER_LOOK_MS = 3_600_000L

/** True while a background run or a side question has only its local receipt; one that is also failed says so and still takes a late answer. */
internal fun isWaitingReceipt(note: LearningNote): Boolean = note.detail.optBoolean("pending")

/** The task ended, or can no longer answer: the receipt keeps the owner's words and stops saying it runs. */
internal fun endedReceipt(note: LearningNote): LearningNote =
    note.copy(detail = JSONObject(note.detail.toString()).put("pending", false).put("failed", true))

/** The owner put the row away. The note keeps the decision where it is saved, so no late frame, look or reopen draws it. */
internal fun putAwayNote(note: LearningNote): LearningNote =
    note.copy(detail = JSONObject(note.detail.toString()).put("decision", "dismissed").put("pending", false))

/**
 * ROW 523: what Hermes says became of the jobs on a turn-end card, in its own English words (locales/en.yaml display.notice.jobs_saved,
 * jobs_unregistered, jobs_left_out, jobs_none_saved, jobs_not_saved; tools/cronjob_turn_proposals.py::_tell_user). Hermes may speak another
 * language, so these five opens are the only ones read: any other words are shown as they came.
 */
private val scheduleOutcomeLines = listOf(
    "saved" to "Saved: ",
    "unregistered" to "Saved, but the scheduler has not accepted it yet (pause and resume it to retry): ",
    "left_out" to "Left out: ",
    "none_saved" to "Nothing was saved: ",
    "not_saved" to "Could not be saved (its first run passed, or it was refused): ",
)

/** One English outcome, "mixed" for several, or "" for another language. */
internal fun scheduleOutcomeKind(line: String): String {
    val text = line.trim()
    val (kind) = scheduleOutcomeLines.firstOrNull { (_, prefix) -> text.startsWith(prefix) } ?: return ""
    // _tell_user joins its parts with " · ": a line carrying more than one is Hermes' to say whole, not one card's short words. A job's own name may hold a dot.
    return if (scheduleOutcomeLines.any { (_, prefix) -> " · $prefix" in text }) "mixed" else kind
}

private const val MAX_SCHEDULE_OUTCOME = 32_768

private fun JSONObject.keepOutcome(text: String): JSONObject {
    if (text.length <= MAX_SCHEDULE_OUTCOME) return put("outcome", text)
    val half = (MAX_SCHEDULE_OUTCOME - 3) / 2
    val head = text.take(half).dropLastWhile(Char::isHighSurrogate)
    val tail = text.takeLast(half + 1).dropWhile(Char::isLowSurrogate)
    return put("outcome_kind", scheduleOutcomeKind(text)).put("outcome", "$head\n\u2026\n$tail")
}

private val quotedName = Regex("\"[^\"]+\"")

/** Hermes quotes each job's name in every language, so a line tells only a card that names one of them; a card without a readable name takes any. */
private fun LearningNote.isToldBy(line: String): Boolean =
    quotedName.findAll(detail.string("target")).map { it.value }.toList().let { names -> names.isEmpty() || names.any { it in line } }

/** Recent frames may belong to the same turn; the phone can record the card receipt just after the outcome. */
private fun sameTurn(earlier: Long, at: Long): Boolean = at - earlier in -5_000..SIDE_ANSWER_WAIT_MS

private fun LearningNote.withOutcome(outcome: LearningNote): LearningNote = copy(detail = JSONObject(detail.toString())
    .put("outcome", outcome.detail.string("outcome")).put("outcome_kind", outcome.detail.opt("outcome_kind"))
    .put("outcome_at", outcome.at))

private fun LearningNote.openScheduleReceipt(): Boolean = kind == "approval-receipt" && detail.string("kind") == "schedule" &&
    detail.string("choice").isNotBlank() && detail.string("outcome").isBlank()

/** Match the outcome against this turn's answered card, leaving an unidentifiable outcome on its own line. */
internal fun scheduleOutcomeNotes(notes: List<LearningNote>, line: String, at: Long, turnStarted: Long = 0): List<LearningNote> {
    val text = line.trim()
    if (text.isBlank()) return notes
    val candidates = notes.filter { it.openScheduleReceipt() && it.at in turnStarted..at && sameTurn(it.at, at) && it.isToldBy(text) }
    val newest = candidates.maxOfOrNull { it.at } ?: turnStarted
    val detail = JSONObject().put("kind", "schedule").keepOutcome(text)
    if (notes.any {
        val toldAt = it.detail.optLong("outcome_at", it.at)
        toldAt >= newest && sameTurn(toldAt, at) && it.detail.string("outcome") == detail.string("outcome") &&
            (!detail.has("outcome_kind") || it.outcomeKind == detail.string("outcome_kind"))
    }) return notes
    val note = chatNote(noteId("schedule-outcome", at, text), text, at, "approval-receipt") ?: return notes
    val standalone = note.copy(detail = detail
        .put("turn_started", turnStarted).put("ambiguous", candidates.size > 1))
    val card = candidates.singleOrNull()
    return if (card != null) byIdNotes(notes, listOf(card.withOutcome(standalone)))
        else byIdNotes(notes, listOf(standalone))
}

/** A receipt delivered after the outcome can take it once, if no other card is eligible. */
internal fun scheduleReceiptNotes(notes: List<LearningNote>, receipt: LearningNote): List<LearningNote> {
    if (!receipt.openScheduleReceipt()) return listOf(receipt)
    val waiting = notes.filter { it.kind == "approval-receipt" && it.detail.string("kind") == "schedule" &&
        it.detail.string("choice").isBlank() && !it.detail.optBoolean("ambiguous") && noteDecision(it).isBlank() &&
        it.detail.string("outcome").isNotBlank() && receipt.at >= it.detail.optLong("turn_started") &&
        (it.detail.optLong("turn_started") > 0L && sameTurn(receipt.at, it.at) || it.at - receipt.at in -5_000..0) &&
        receipt.isToldBy(it.detail.string("outcome"))
    }.singleOrNull() ?: return listOf(receipt)
    if (notes.any { it.id != receipt.id && it.openScheduleReceipt() && it.at >= waiting.detail.optLong("turn_started") &&
            sameTurn(it.at, waiting.at) && it.isToldBy(waiting.detail.string("outcome")) }) return listOf(receipt)
    return listOf(putAwayNote(waiting), receipt.withOutcome(waiting))
}

private fun scheduleOutcomesTaken(notes: List<LearningNote>): List<LearningNote> {
    var kept = notes
    notes.filter { it.openScheduleReceipt() }.forEach { receipt ->
        val change = scheduleReceiptNotes(kept, receipt)
        if (change.size > 1) kept = byIdNotes(kept, change)
    }
    return kept
}

/** The local receipt row Hermes' acceptance lets the chat show at once, keyed by the task it will answer; [kind] is background or btw. */
internal fun receiptNote(kind: String, taskId: String, question: String, at: Long): LearningNote? {
    val task = taskId.trim()
    val id = sideNoteId(kind, task) ?: return null
    val clean = question.trim()
    if (clean.isBlank()) return null
    return chatNote(id, clean, at, kind)?.copy(detail = JSONObject()
        .put("task_id", task).put("question", clean.take(200)).put("pending", true))
}

/** The final assistant row of Hermes' own `bg_...` session, in the `/api/sessions/{id}/messages` wire shape. */
internal fun backgroundAnswerNote(page: JSONObject, taskId: String, profile: String, at: Long): LearningNote? {
    val task = taskId.trim()
    if (sideNoteId("background", task) == null || page.string("session_id").trim() != task) return null
    val owner = page.string("profile").trim()
    if (owner.isNotBlank() && owner != profile) return null
    val messages = page.optJSONArray("messages") ?: return null
    for (index in messages.length() - 1 downTo 0) {
        val row = messages.optJSONObject(index) ?: continue
        if (row.string("role") != "assistant" || row.string("display_kind") == "hidden") continue
        if ((row.optJSONArray("tool_calls")?.length() ?: 0) > 0) continue
        val text = messageContentText("assistant", historyRowContent(row)).trim()
        if (text.isBlank()) continue
        return eventNote("background_complete", JSONObject().put("message", text).put("task_id", task),
            recordedMessageTime(row.opt("timestamp")).takeIf { it > 0 } ?: at)
    }
    return null
}

/** A stored plugin card keeps its renderer descriptor in `display_metadata.plugin_card`. */
internal fun pluginNoteFromHistory(row: JSONObject, text: String, at: Long): LearningNote? {
    if (row.string("display_kind") != "plugin_card") return null
    val card = row.optJSONObject("display_metadata")?.optJSONObject("plugin_card") ?: return null
    val cardId = card.string("card_id")
    val note = chatNote("plugin:" + (if (cardId.matches(learningNoteId)) cardId else at.toString()), text, at, "plugin") ?: return null
    return note.copy(detail = pluginCardDetail(card, cardId, card.optJSONObject("directive")))
}

private fun pluginCardDetail(card: JSONObject, cardId: String, directive: JSONObject?): JSONObject = JSONObject().apply {
    card.string("plugin_id").takeIf(String::isNotBlank)?.let { put("plugin_id", it.take(128)) }
    cardId.takeIf(String::isNotBlank)?.let { put("card_id", it.take(64)) }
    directive?.string("name")?.takeIf(String::isNotBlank)?.let { put("directive", it.take(64)) }
    directive?.optJSONObject("attrs")?.let { put("attrs", JSONObject(it.toString().take(2048))) }
}

/** A stable id for a line whose event carries no identity of its own. */
internal fun noteId(prefix: String, at: Long, text: String): String =
    prefix + ":" + at + ":" + Integer.toUnsignedString(text.hashCode(), 16)

/**
 * CHAT-N2: a reply the session store did not take says so in one of two places: `unsaved` holds the storage cause as a string
 * (tui_gateway/prompt_turn.py:1060-1065, agent/turn_finalizer.py:125-137), or the settlement frame that waits for space names
 * `failure_reason` `disk_full` (gateway/session_settlement_recovery.py:126-136). Nothing else means "not saved": Hermes reuses `warning`
 * for restarts, shutdowns, automation and history notes, and its own sentence carries paths and commands in English only.
 */
internal fun unsavedReplyLine(payload: JSONObject): String {
    val cause = payload.opt("unsaved")
    return if (payload.string("failure_reason") == "disk_full" || cause is String && cause.isNotBlank()) "This reply was not saved." else ""
}

/** Whether the turn this `done` ends is in Hermes' history. A turn that failed for saving says it in its failure, without `unsaved` (turn_finalizer._stamp_unsaved). */
internal fun turnSaved(payload: JSONObject): Boolean =
    unsavedReplyLine(payload).isBlank() && !payload.string("failure_reason").startsWith("session_persistence_failed")

/** The line beside a reply Hermes could not save, under the chat's own notes row; the reply's words are its identity, so a replay draws it once. */
internal fun unsavedReplyNote(payload: JSONObject, at: Long): LearningNote? {
    val line = unsavedReplyLine(payload)
    if (line.isBlank()) return null
    // A full disk also earns the sentence this app already has for it, in the owner's language, beside the plain one.
    val disk = payload.opt("unsaved") == "disk" || payload.string("failure_reason") == "disk_full"
    return chatNote(noteId("unsaved", 0, payload.string("text")), line, at, "unsaved")?.let { note -> if (disk) note.copy(detail = JSONObject().put("disk", true)) else note }
}

/** CHAT-N2: the notes without the line that said a reply was not saved: the chat's next turn that saved makes it untrue. */
internal fun withoutUnsavedNotes(notes: List<LearningNote>): List<LearningNote> = notes.filterNot { it.kind == "unsaved" }

/** The transcript line an event earns, in the words Hermes' own clients print; null for any other event. */
internal fun eventNote(event: String, payload: JSONObject, at: Long): LearningNote? {
    val text = payload.string("message", payload.string("text")).trim()
    if (text.isBlank()) return null
    return when (event) {
        "fallback_switch" -> chatNote(noteId("fallback", at, text), text, at, "fallback")
        "compaction" -> chatNote(noteId("compaction", at, text), text, at, "compaction")
        "btw_complete", "background_complete" -> {
            val kind = if (event == "btw_complete") "btw" else "background"
            val task = payload.string("task_id").trim()
            chatNote(sideNoteId(kind, task) ?: noteId(kind, at, task + payload.string("question") + text), text, at, kind)?.let { note ->
                note.copy(detail = JSONObject().put("question", payload.string("question").trim().take(200)).apply {
                    if (task.isNotBlank()) put("task_id", task.take(245))
                    // Hermes' refusal is the failed state in the owner's language, never the raw exception.
                    if (text.startsWith("error: ")) put("failed", true)
                })
            }
        }
        "plugin_card" -> {
            val card = payload.string("card_id").trim()
            chatNote("plugin:" + (if (card.matches(learningNoteId)) card else "$at"), text, at, "plugin")?.let { note ->
                note.copy(detail = pluginCardDetail(payload, card, payload.optJSONObject("directive")))
            }
        }
        else -> null
    }
}

/** Read both current side answers and notes saved before task IDs were hidden. */
internal fun sideAnswer(note: LearningNote): Pair<String, String> {
    val question = note.detail.string("question").trim()
    val match = Regex("^\\[btw(?: \"(.*)\")?(?: \\([^\\n]*\\))?]\\r?\\n").find(note.text)
    val background = Regex("^\\[bg [^\\n]*]\\r?\\n").find(note.text)
    val header = match ?: background
    return (question.ifBlank { match?.groupValues?.get(1).orEmpty() }) to
        (if (header == null) note.text else note.text.substring(header.range.last + 1))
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
internal fun learningAnchor(messages: List<Pair<Int, Message>>, at: Long): Int {
    val (_, reply) = turnRows(messages, at)
    if (reply >= 0) return reply
    return messages.indexOfLast { (_, message) -> message.recordedAt in 1..at }
}

/** The asking row of the turn [at] belongs to, and its stored reply's index: -1 until that reply is in Hermes' history. */
private fun turnRows(messages: List<Pair<Int, Message>>, at: Long): Pair<Int, Int> {
    val user = messages.indexOfLast { (_, message) -> message.beginsTurn && message.recordedAt in 1..at }
    if (user < 0) return -1 to -1
    var reply = -1
    var index = user + 1
    while (index < messages.size && !messages[index].second.beginsTurn) {
        val message = messages[index].second
        if (message.role == "assistant" && !message.id.startsWith("call:") && !message.id.startsWith("alert:")) reply = index
        index++
    }
    return user to reply
}

/**
 * ROW 523: the reply of the newest turn [at] belongs to is not stored yet, so the chat still draws it as its live row and a line of that
 * turn stands under it, where it stays once the reply is stored. False for a line of an earlier turn, whose reply is already there.
 */
internal fun replyStillLive(messages: List<Pair<Int, Message>>, at: Long): Boolean {
    val (user, reply) = turnRows(messages, at)
    return user >= 0 && reply < 0 && messages.indexOfLast { (_, message) -> message.beginsTurn } == user
}

internal data class FallbackReply(val model: String, val reason: String)

/** Hermes' fallback notice names the selected model after "using" and keeps its reason in the same line. */
internal fun fallbackReply(note: LearningNote): FallbackReply? {
    if (note.kind != "fallback") return null
    val match = Regex("\\busing\\s+(\\S+)\\s+via\\s+\\S+", RegexOption.IGNORE_CASE).find(note.text) ?: return null
    return FallbackReply(match.groupValues[1], note.text)
}

internal fun fallbackReplies(messages: List<Pair<Int, Message>>, notes: List<LearningNote>): Map<String, FallbackReply> {
    val found = LinkedHashMap<String, FallbackReply>()
    notes.sortedBy { it.at }.forEach { note ->
        val fallback = fallbackReply(note) ?: return@forEach
        val anchor = learningAnchor(messages, note.at)
        val message = messages.getOrNull(anchor)?.second ?: return@forEach
        if (message.role == "assistant" && message.completion == null && !message.automatic && message.text.isNotBlank() && !message.id.startsWith("call:") && !message.id.startsWith("alert:")) found[message.id] = fallback
    }
    return found
}

internal fun notesWithSavedCompactions(notes: List<LearningNote>, saved: List<LearningNote>): List<LearningNote> =
    if (saved.isEmpty()) notes else notes.filterNot { it.kind == "compaction" } + saved

internal fun savedCompactionNotes(rows: List<JSONObject>): List<LearningNote> = rows.mapNotNull { row ->
    if (!dev.hermes.android.data.isCompactionSummary(row)) return@mapNotNull null
    val id = dev.hermes.android.data.historyRowId(row) ?: return@mapNotNull null
    val precedingArchive = rows.lastOrNull { candidate ->
        dev.hermes.android.data.isArchivedHistoryRow(candidate) && candidate.string("session_id") == row.string("session_id") &&
            (dev.hermes.android.data.historyRowId(candidate) ?: Long.MAX_VALUE) < id
    }
    val at = precedingArchive?.let { recordedMessageTime(it.opt("timestamp")) }?.takeIf { it > 0 }
        ?: recordedMessageTime(row.opt("timestamp"))
    LearningNote("compaction-$id", "Summarized above", at, "compaction")
}

internal fun interleaveLearningNotes(messages: List<Pair<Int, Message>>, notes: List<LearningNote>): List<Pair<Int, Message>> {
    if (notes.isEmpty()) return messages
    val ordered = notes.sortedWith(compareBy({ it.at }, { it.id }))
    val after = LinkedHashMap<String, MutableList<LearningNote>>()
    val tail = mutableListOf<LearningNote>()
    val before = mutableListOf<LearningNote>()
    for (note in ordered) {
        val at = if (note.kind == "compaction") messages.indexOfLast { it.second.recordedAt in 1..note.at } else learningAnchor(messages, note.at)
        if (at < 0 && note.kind == "compaction") before += note
        else if (at < 0) tail += note else after.getOrPut(messages[at].second.id) { mutableListOf() } += note
    }
    val out = ArrayList<Pair<Int, Message>>(messages.size + notes.size)
    before.forEach { out += -1 to learningRow(it) }
    fun emit(notesAt: List<LearningNote>) {
        // One Learned card per anchored turn, however learned and other kept lines interleave.
        val learned = notesAt.filter(::isLearnedCardNote)
        var placed = false
        notesAt.forEach { note ->
            if (isLearnedCardNote(note)) {
                if (!placed) { out += -1 to learnedRow(learned); placed = true }
            } else out += -1 to learningRow(note)
        }
    }
    for (pair in messages) {
        out += pair
        after[pair.second.id]?.let(::emit)
    }
    emit(tail)
    return out
}
