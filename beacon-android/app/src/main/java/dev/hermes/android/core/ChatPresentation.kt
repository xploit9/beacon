package dev.hermes.android.core

import dev.hermes.android.completionResult
import org.json.JSONObject
import org.json.JSONArray

// Timestamp normalization follows Hermes Relay's FlexibleTimestampSerializer and
// ChatHandler history projection (MIT; see licenses/Hermes-Relay-MIT.txt). Missing/invalid times stay unknown.
internal fun recordedMessageTime(value: Any?): Long {
    val raw = when (value) {
        is Number -> value.toString()
        is String -> value.trim()
        else -> return 0L
    }
    val numeric = raw.toDoubleOrNull()
    if (numeric != null) {
        val millis = if (numeric < 100_000_000_000.0) numeric * 1000.0 else numeric
        return if (millis.isFinite() && millis > 0 && millis < Long.MAX_VALUE.toDouble()) millis.toLong() else 0L
    }
    return runCatching { java.time.Instant.parse(raw).toEpochMilli() }.getOrNull()?.takeIf { it > 0 } ?: 0L
}

/**
 * The millis an ISO stamp Hermes wrote stands for. Hermes' own records (skills' `.usage.json`, the curator's
 * `.curator_state`) are written by `datetime.now(UTC).isoformat()`, which ends in `+00:00` and not the `Z` `Instant.parse`
 * demands, so both forms are read. Anything else is 0, never "now": a page that cannot read a stamp shows no age rather
 * than an age it invented.
 */
internal fun hermesStampMillis(value: String?): Long {
    val raw = value?.trim().orEmpty()
    if (raw.isEmpty()) return 0L
    val instant = runCatching { java.time.Instant.parse(raw) }.getOrNull()
        ?: runCatching { java.time.OffsetDateTime.parse(raw).toInstant() }.getOrNull()
    return instant?.toEpochMilli()?.takeIf { it > 0 } ?: 0L
}

data class ChatPresentation(val activity: Boolean, val text: String, val summary: String)

data class LiveAssistantBody(val text: String, val reasoning: String)
fun interimAssistantBody(text: String, reasoning: String, payload: JSONObject): LiveAssistantBody {
    val visible = payload.string("text", text)
    return LiveAssistantBody(if (payload.optBoolean("already_streamed")) text else visible,
        if (payload.optBoolean("reasoning_echo")) removeCurrentReasoningEcho(reasoning, visible) else reasoning)
}

private fun removeCurrentReasoningEcho(reasoning: String, echo: String): String {
    if (echo.isBlank()) return reasoning
    var r = reasoning.lastIndex
    var e = echo.lastIndex
    while (e >= 0) {
        while (e >= 0 && echo[e].isWhitespace()) e--
        while (r >= 0 && reasoning[r].isWhitespace()) r--
        if (e < 0) break
        if (r < 0 || reasoning[r] != echo[e]) return reasoning
        r--; e--
    }
    return reasoning.substring(0, r + 1).trimEnd()
}

private fun boundedBoundaryIds(ids: Iterable<String>): Set<String> = ids.filter { it.length in 1..512 }.takeLast(256).toSet()

data class LiveAssistantBoundary(val closed: Boolean = false, val toolIds: Set<String> = emptySet()) {
    fun after(event: String, payload: JSONObject = JSONObject()): LiveAssistantBoundary = when (event) {
        // Hermes' message.delta with text null is the reply segment boundary (tui_gateway/contracts/events.py): every viewer but the classic CLI ignores an empty chunk.
        "token" -> if (payload.string("text").isEmpty()) this else LiveAssistantBoundary()
        "reasoning" -> LiveAssistantBoundary()
        "interim_assistant" -> if (!payload.optBoolean("already_streamed") && payload.string("text").isNotBlank()) LiveAssistantBoundary(closed = true) else copy(closed = true)
        "tool" -> copy(closed = true, toolIds = boundedBoundaryIds(toolIds + toolIdentity(payload)))
        else -> this
    }
    fun saveInto(frame: JSONObject): JSONObject = frame.put("boundary_closed", closed).put("boundary_tool_ids", JSONArray(toolIds.toList()))
    companion object {
        fun from(frame: JSONObject): LiveAssistantBoundary {
            val closed = frame.optBoolean("boundary_closed")
            val values = frame.optJSONArray("boundary_tool_ids")
            val ids = if (values != null) (0 until values.length()).mapNotNull { values.opt(it) as? String }
                else if (closed) frame.rows("tools").map(::toolIdentity) else emptyList()
            return LiveAssistantBoundary(closed, boundedBoundaryIds(ids))
        }
    }
}

internal val toolResultRoles = setOf("tool", "function")

fun messageContentText(role: String, content: Any?): String = when (content) {
    is String -> content
    is JSONArray -> content.objects().mapNotNull { it.string("text").takeIf(String::isNotEmpty) }.joinToString("\n")
    is JSONObject -> if (role in toolResultRoles) content.toString() else ""
    else -> ""
}.let { if (role == "assistant") withoutLoopMarker(it) else it }

fun chatPresentation(role: String, text: String, raw: JSONObject? = null, tools: List<JSONObject> = emptyList()): ChatPresentation {
    val activity = role in toolResultRoles
    return ChatPresentation(activity, text, when {
        activity -> raw?.string("name", raw.optJSONObject("function")?.string("name").orEmpty()).orEmpty().ifBlank { "Tool result" }
        tools.isNotEmpty() && text.isBlank() -> "Tool activity"
        else -> ""
    })
}

fun toolIdentity(tool: JSONObject): String = sequenceOf("tid", "id", "tool_call_id", "tool_id").map { tool.string(it) }.firstOrNull { it.isNotBlank() }.orEmpty()

fun mergeLiveTool(tools: List<JSONObject>, tool: JSONObject): List<JSONObject> {
    val id = toolIdentity(tool)
    if (id.isBlank()) return tools + tool
    val merged = tools.firstOrNull { toolIdentity(it) == id }?.copy() ?: JSONObject()
    tool.keys().forEach { merged.put(it, tool.opt(it)) }
    return tools.filterNot { toolIdentity(it) == id } + merged
}

fun historyToolIdentities(messages: List<JSONObject>): Set<String> = messages.flatMap { message ->
    message.rows("tool_calls").map(::toolIdentity) + message.string("tool_call_id")
}.filter(String::isNotBlank).toSet()

// A tool boundary is the server's message boundary; repeated prose is never identity.
fun historyOwnsLiveBoundary(messages: List<JSONObject>, tools: List<JSONObject>, boundaryClosed: Boolean, sealedToolIds: Set<String>? = null): Boolean {
    val history = historyToolIdentities(messages)
    return boundaryClosed && (sealedToolIds ?: tools.map(::toolIdentity).filter(String::isNotBlank).toSet()).any { it in history }
}


/** Hermes stores its own notes (a model switch, "continue now" after a message that named no action, the task list it kept when it shortened the chat) as user rows. */
fun isSteeringText(text: String): Boolean = text.trimStart().let {
    it.startsWith("[System:") ||
        // Hermes can join his next message to the task list's row, behind its last line: that row is his.
        // An older Hermes wrote no last line: what is no task there is his.
        it.startsWith("$TASK_LIST_HEAD\n") && it.substringAfter("\n[End of preserved task list]", it.lineSequence().drop(1).filterNot(taskLine::containsMatchIn).joinToString("")).isBlank()
}

/** A live message of the owner, as Hermes' own /undo counts them: a user row with a kind of its own is a note Hermes added, except a steer, which is a turn of his. A finished job's row begins a turn, so it is no [isSteeringText], but not one of his. */
internal fun isOwnMessageRow(row: JSONObject): Boolean = row.string("role") == "user" && !dev.hermes.android.data.isArchivedHistoryRow(row) &&
    row.string("display_kind") in setOf("", "steer") && completionResult(row) == null && messageContentText("user", historyRowContent(row)).let { !isSteeringText(it) && !it.trimStart().startsWith("[IMPORTANT: Background process ") }

/** Row 155: stands between an Ask Beacon question and the Settings state sent with it. */
const val ASK_BEACON_STATUS_HEAD = "\n\nBeacon status on this phone:\n"

/**
 * A saved question without Ask Beacon's state. The state ends at the next empty line: what Hermes merged into the row after it (two
 * unanswered messages become one) stays.
 */
internal fun withoutAskStatus(content: String): String {
    val at = content.indexOf(ASK_BEACON_STATUS_HEAD)
    if (at < 0) return content
    val end = content.indexOf("\n\n", at + ASK_BEACON_STATUS_HEAD.length)
    return content.substring(0, at) + if (end < 0) "" else withoutAskStatus(content.substring(end))
}

/** [content] with [status] in place of its first question's state, and no other; a blank [status] leaves it as it is. */
internal fun withAskStatus(content: String, status: String): String {
    val at = content.indexOf(ASK_BEACON_STATUS_HEAD)
    if (at < 0 || status.isBlank()) return content
    val end = content.indexOf("\n\n", at + ASK_BEACON_STATUS_HEAD.length)
    return content.substring(0, at) + ASK_BEACON_STATUS_HEAD + status + if (end < 0) "" else withoutAskStatus(content.substring(end))
}

/**
 * The saved content of a row, as the transcript reads it: an owner's row has no Ask Beacon state, and a prompt Hermes made from a
 * command reads as that command (row 510).
 */
fun historyRowContent(row: JSONObject): Any? {
    val content = savedRowContent(row)
    if (row.optString("role") != "user") return content
    automaticRowLabel(row)?.let { return it }
    return eachText(content) { shownUserText(withoutAskStatus(it)) }
}

/** [content] with [change] on its words. A turn sent with a photo is a list of parts, the prompt one of them. */
private fun eachText(content: Any?, change: (String) -> String): Any? {
    if (content is String) return change(content)
    if (content !is JSONArray) return content
    return JSONArray((0 until content.length()).map { at ->
        val part = content.opt(at) as? JSONObject
        val text = part?.opt("text") as? String
        val shown = text?.let(change)
        if (shown == text) content.opt(at) else part?.copy()?.put("text", shown)
    })
}

private const val TASK_LIST_HEAD = "[Your active task list was preserved across context compression]"
private val taskLine = Regex("^\\s*- \\[.\\] ")
/** The task list Hermes puts into his message when it shortens the chat, from its first line to its last, with the empty lines that join it on. */
private val keptTaskList = Regex("(\\n\\n)?^${Regex.escape(TASK_LIST_HEAD)}$(?:.*?^\\[End of preserved task list\\]$|(?:\\n[ \\t]*- \\[.\\] [^\\n]*)+)(\\n\\n)?", setOf(RegexOption.MULTILINE, RegexOption.DOT_MATCHES_ALL))

/** [historyRowContent] with a command's whole prompt and Ask Beacon's state: what Try again and Edit send from. A row that is only the task list keeps it ([isSteeringText]). */
internal fun savedRowContent(row: JSONObject): Any? = storedRowContent(row).let { content ->
    if (row.optString("role") != "user") content
    else eachText(content) { text ->
        if (TASK_LIST_HEAD !in text) text
        else keptTaskList.replace(text) { if (it.groupValues.drop(1).all(String::isNotEmpty)) "\n\n" else "" }.ifBlank { if (content is JSONArray && content.length() > 1) "" else text }
    }
}

private fun storedRowContent(row: JSONObject): Any? = withoutTurnContext(row, when {
    row.has("display_content") && !row.isNull("display_content") -> row.opt("display_content")
    row.has("display_text") && !row.isNull("display_text") -> row.opt("display_text")
    row.has("text") && !row.isNull("text") -> row.opt("text")
    else -> row.opt("content")
})

/** With a photo Hermes saves the turn's context (memory, a plugin's notes) behind his words in his own [row], and the words alone as its "typed_ask" (agent/turn_context.py): [stored] without that context. */
internal fun withoutTurnContext(row: JSONObject, stored: Any?): Any? {
    val typed = (row.optJSONObject("display_metadata")?.opt("typed_ask") as? String)?.takeIf { it.isNotBlank() && row.optString("role") == "user" } ?: return stored
    return when {
        stored is String && stored.startsWith(typed) -> typed
        stored is JSONArray -> JSONArray((0 until stored.length()).map(stored::opt).filter { ((it as? JSONObject)?.opt("text") as? String)?.let(typed::contains) != false })
        else -> stored
    }
}

/**
 * The rows of the turn the owner started: a steering note continues that turn instead of beginning another, so the messages before it still belong to it.
 * H1b P1-3: the owner's own steer row (display_kind "steer") continues it too, as [dev.hermes.android.ui.runningTurnMessageIds] reads it; otherwise the
 * tool rounds saved before the steer are not the turn's, and their replayed steps are drawn a second time in the live reply.
 */
fun runningTurnMessages(messages: List<JSONObject>): List<JSONObject> = messages.drop(messages.indexOfLast { row ->
    row.string("role") == "user" && row.string("display_kind") != "steer" && !isSteeringText(messageContentText("user", historyRowContent(row)))
}.coerceAtLeast(0))

/** The most sealed segments a turn keeps on screen and in its live frame. */
internal const val MAX_SEALED_SEGMENTS = 24

/** The sealed words in a live frame (the checkpoint a reselect or reconnect restores); a frame of an older build has none. */
fun sealedFromFrame(frame: JSONObject): List<String> = frame.optJSONArray("sealed")?.let { values ->
    (0 until values.length()).mapNotNull { (values.opt(it) as? String)?.takeIf(String::isNotBlank) }.takeLast(MAX_SEALED_SEGMENTS)
}.orEmpty()

/** The place in the turn of each sealed text [sealedFromFrame] returns, in the same order ("sealed_at" in the frame); 0 where a frame of an older build has none. */
fun sealedPlacesFromFrame(frame: JSONObject): List<Int> = frame.optJSONArray("sealed")?.let { values ->
    val places = frame.optJSONArray("sealed_at")
    (0 until values.length()).filter { (values.opt(it) as? String)?.isNotBlank() == true }.map { places?.optInt(it, 0) ?: 0 }.takeLast(MAX_SEALED_SEGMENTS)
}.orEmpty()
