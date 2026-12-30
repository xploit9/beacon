package dev.hermes.android.data

import dev.hermes.android.phone.joinDots

import dev.hermes.android.core.historyRowContent
import dev.hermes.android.core.isSteeringText
import dev.hermes.android.core.json
import dev.hermes.android.core.messageContentText
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import dev.hermes.android.Message
import dev.hermes.android.completionResult
import org.json.JSONArray
import org.json.JSONObject

/** Row 239: one emoji reaction on a message, from display_metadata.reactions or message.react's answer. */
data class MessageReaction(val emoji: String, val author: String = "user", val atMs: Long = 0L)

internal val REACTION_EMOJIS = listOf("👍", "❤️", "😂", "😮", "😢", "🙏")

internal fun messageReactions(metadata: JSONObject?): List<MessageReaction> {
    val rows = metadata?.optJSONArray("reactions") ?: return emptyList()
    val out = ArrayList<MessageReaction>(rows.length())
    for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: continue
        val emoji = row.optString("emoji").trim()
        if (emoji.isEmpty() || emoji.length > 16) continue
        val at = (row.optDouble("at", 0.0) * 1000).toLong().coerceAtLeast(0L)
        out += MessageReaction(emoji, row.optString("author").ifBlank { "user" }, at)
    }
    return out
}

internal fun reactionRowId(row: JSONObject?): Long {
    if (row == null) return 0L
    return row.string("row_id", row.string("_row_id", row.string("id"))).toLongOrNull()?.takeIf { it > 0 } ?: 0L
}

internal fun reactionParams(sessionId: String, rowId: Long, emoji: String): JSONObject =
    json("session_id" to sessionId, "row_id" to rowId, "emoji" to emoji, "author" to "user")

/** Row 238: the checkpoints Hermes reports for this chat (rollback.list). */
internal data class RollbackCheckpoint(val hash: String, val message: String, val timestamp: String)

/** Row 238: `undo_hint` is Hermes' own line for the undone span (agent/checkpoints/undo_hint.py): the files it changed. */
internal data class RollbackState(val checkpoints: List<RollbackCheckpoint> = emptyList(), val hintedFiles: List<String> = emptyList())

internal data class RollbackDiff(val stat: String, val diff: String) {
    val empty: Boolean get() = stat.isEmpty() && diff.isEmpty()
}

/** Row 238: the turn an Undo took back — the span start and the rewound row Hermes bounds it with. */
internal data class RollbackUndoTarget(val sinceSeconds: Double, val rowId: Long)

/**
 * Row 238: `rollback.restore`'s answer; null [restoredFiles] means Hermes did not account for individual files.
 * [unconfirmed]: the files may be back already, and Hermes' answer does not say so.
 */
internal data class RollbackRestoreResult(
    val success: Boolean = false,
    val restoredFiles: List<String>? = null,
    val keptFiles: List<String> = emptyList(),
    val error: String = "",
    val historyRemoved: Int = 0,
    val unconfirmed: Boolean = false,
) {
    val complete: Boolean get() = success && !unconfirmed && keptFiles.isEmpty() && !restoredFiles.isNullOrEmpty()
}

internal const val ROLLBACK_FILES_CHANGED = "Files changed. Review them again."
internal const val ROLLBACK_POINTS_CHANGED = "These restore points changed. Close and open this again."

internal fun rollbackState(response: JSONObject): RollbackState {
    if (!response.optBoolean("enabled")) return RollbackState()
    val rows = response.optJSONArray("checkpoints")
    val out = ArrayList<RollbackCheckpoint>()
    if (rows != null) for (i in 0 until rows.length()) {
        val row = rows.optJSONObject(i) ?: continue
        val hash = row.optString("hash").trim()
        if (hash.isEmpty()) continue
        out += RollbackCheckpoint(hash, row.optString("message").trim(), row.optString("timestamp").trim())
    }
    return RollbackState(out, response.optJSONObject("undo_hint")?.files().orEmpty())
}

private fun JSONObject.files(): List<String> = optJSONArray("files")?.strings()?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()

/** Row 238: both bounds or neither: Hermes trusts undo_since alone, so a lone field would name the wrong span. */
internal fun rollbackListParams(sessionId: String, undo: RollbackUndoTarget? = null): JSONObject = json("session_id" to sessionId).apply {
    if (undo != null && undo.sinceSeconds.isFinite() && undo.sinceSeconds > 0.0 && undo.rowId > 0L) {
        put("undo_since", undo.sinceSeconds)
        put("undo_message_id", undo.rowId)
    }
}

/** Row 238: the rewind receipt's own target (session.mutate rewind's target_message, the row Hermes deactivated). */
internal fun rollbackUndoFromAnswer(answer: JSONObject?): RollbackUndoTarget? {
    val target = answer?.optJSONObject("target_message") ?: return null
    val rowId = target.string("id").toLongOrNull()?.takeIf { it > 0 } ?: return null
    return rollbackEpochSeconds(target.opt("timestamp"))?.let { RollbackUndoTarget(it, rowId) }
}

/** Row 238: epoch seconds from a numeric millisecond/second value or an ISO stamp with a phone offset. */
internal fun rollbackEpochSeconds(value: Any?): Double? {
    if (value == null || value === JSONObject.NULL || value is Boolean) return null
    val raw = (value as? Number)?.toString() ?: (value as? String)?.trim() ?: return null
    if (raw.isEmpty()) return null
    raw.toDoubleOrNull()?.let { numeric ->
        if (!numeric.isFinite() || numeric <= 0.0) return null
        val seconds = if (numeric < 100_000_000_000.0) numeric else numeric / 1000.0
        return seconds.takeIf { it.isFinite() && it > 0.0 }
    }
    return runCatching { java.time.OffsetDateTime.parse(raw).toInstant().toEpochMilli() }.getOrNull()?.takeIf { it > 0L }?.let { it / 1000.0 }
}

/** Row 238: the phone clock's epoch millis for a checkpoint date; 0 when Hermes' stamp cannot be read. */
internal fun rollbackTimestampMillis(value: Any?): Long = Math.round((rollbackEpochSeconds(value) ?: 0.0) * 1000)

private const val ROLLBACK_SUMMARY_DELIMITER = "[END OF PRIOR CONTEXT — COMPACTION SUMMARY BELOW]"
private const val ROLLBACK_PRIOR_CONTEXT_HEADER = "[PRIOR CONTEXT — for reference only; not a new message]"

private fun beginsRollbackSummary(value: String): Boolean {
    val head = value.trimStart()
    return head.startsWith("[CONTEXT COMPACTION — REFERENCE ONLY]") || head.startsWith("[CONTEXT COMPACTION - REFERENCE ONLY]") ||
        head.startsWith("[CONTEXT SUMMARY]:")
}

private fun JSONObject.rollbackContentText(): String {
    val content = if (has("content") && !isNull("content")) opt("content") else historyRowContent(this)
    return messageContentText(optString("role"), content)
}

private fun JSONObject.isRollbackSummary(): Boolean {
    if (optBoolean("_compressed_summary")) return true
    if (optJSONObject("display_metadata")?.optBoolean("_compressed_summary") == true) return true
    val text = rollbackContentText().trimStart()
    if (beginsRollbackSummary(text)) return true
    // Hermes also writes merged carriers: the prior tail comes before the summary, behind this delimiter.
    return text.contains(ROLLBACK_SUMMARY_DELIMITER) && beginsRollbackSummary(text.substringAfter(ROLLBACK_SUMMARY_DELIMITER))
}

/** Hermes' split_user_originated_turn: a merged carrier keeps the live human prompt before its delimiter. */
private fun JSONObject.rollbackMergedPrior(): String? {
    val text = rollbackContentText().trimStart()
    if (!text.contains(ROLLBACK_SUMMARY_DELIMITER) || !beginsRollbackSummary(text.substringAfter(ROLLBACK_SUMMARY_DELIMITER))) return null
    var prior = text.substringBefore(ROLLBACK_SUMMARY_DELIMITER).trim()
    if (prior.startsWith(ROLLBACK_PRIOR_CONTEXT_HEADER)) prior = prior.removePrefix(ROLLBACK_PRIOR_CONTEXT_HEADER).trimStart()
    return prior.takeIf(String::isNotBlank)
}

private fun JSONObject.isRollbackUserTurn(): Boolean {
    if (optString("role") != "user") return false
    if (completionResult(this) != null) return false
    val kind = optString("display_kind").trim()
    val text = if (isRollbackSummary()) {
        if (kind.isNotEmpty() && kind != "hidden") return false
        rollbackMergedPrior() ?: return false
    } else {
        if (kind.isNotEmpty() && kind != "steer") return false
        rollbackContentText()
    }
    return text.isNotBlank() && !isSteeringText(text)
}

/** Row 238: Hermes' undo_hint.undo_span_start: the later of the undone message and every kept non-summary message. */
internal fun rollbackUndoStart(target: RollbackUndoTarget, keptRows: List<JSONObject>): RollbackUndoTarget {
    var start = target.sinceSeconds.takeIf { it.isFinite() && it > 0.0 } ?: return target
    keptRows.forEach { row ->
        if (!row.isRollbackSummary()) rollbackEpochSeconds(row.opt("timestamp"))?.let { start = maxOf(start, it) }
    }
    return RollbackUndoTarget(start, target.rowId)
}

/** Row 238: oldest restore point Hermes took since the span began (whole seconds), or null when none was taken. */
internal fun rollbackSelectCheckpoint(checkpoints: List<RollbackCheckpoint>, sinceSeconds: Double): RollbackCheckpoint? {
    if (!sinceSeconds.isFinite() || sinceSeconds <= 0.0) return null
    val cutoff = kotlin.math.floor(sinceSeconds)
    val valid = checkpoints.mapNotNull { row -> rollbackEpochSeconds(row.timestamp)?.let { row to kotlin.math.floor(it) } }
    return valid.lastOrNull { (_, epoch) -> epoch >= cutoff }?.first
}

/** Row 238: [point] in a list read again. Hermes gives every point a new id when it drops old ones; then only one with its time and reason is surely it. */
internal fun rollbackSamePoint(checkpoints: List<RollbackCheckpoint>, point: RollbackCheckpoint, allowRenumbering: Boolean): RollbackCheckpoint? =
    checkpoints.firstOrNull { it.hash == point.hash }
        ?: if (allowRenumbering) checkpoints.singleOrNull { it.copy(hash = point.hash) == point } else null

/** Row 238: Hermes' rollback_rewinds_newest_turn. It compares exact times and the list gives whole seconds, so the same second says shorter. */
internal fun rollbackShortensChat(checkpoint: RollbackCheckpoint, keptRows: List<JSONObject>): Boolean {
    val newest = keptRows.indexOfLast { it.isRollbackUserTurn() }
    if (newest < 0) return false
    val whenSeconds = rollbackEpochSeconds(checkpoint.timestamp) ?: return true
    val stamps = keptRows.subList(newest, keptRows.size).filterNot { it.isRollbackSummary() }.map { rollbackEpochSeconds(it.opt("timestamp")) }
    if (stamps.isEmpty() || stamps.any { it == null }) return true
    val newestStamp = stamps.filterNotNull().maxOrNull() ?: return true
    return newestStamp >= kotlin.math.floor(whenSeconds)
}

private val rollbackFileCountPattern = Regex("""(?i)\b(\d+)\s+files?\s+changed\b""")

/** Row 238: git's English shortstat line from the selected checkpoint's diff. */
internal fun rollbackFileCount(stat: String?): Int =
    stat?.let(rollbackFileCountPattern::find)?.groupValues?.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 } ?: 0

/**
 * Row 238: Hermes' restore answer including what was kept. Its own sentences name full paths, ids and git commands, so only the one about
 * nested repositories is shown. "Restore failed" comes after it began to change files (agent/checkpoints/manager.py): some may be back.
 */
internal fun rollbackRestoreResult(response: JSONObject): RollbackRestoreResult {
    val restored = when {
        !response.has("restored_files") || response.isNull("restored_files") -> null
        else -> response.optJSONArray("restored_files")?.strings()?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
    }
    val kept = listOf("skipped_user_edits", "skipped_oversize", "failed_deletes").flatMap { key ->
        response.optJSONArray(key)?.strings()?.map(String::trim)?.filter(String::isNotEmpty).orEmpty()
    }.distinct()
    val error = response.optString("error").trim()
    return RollbackRestoreResult(
        success = response.optBoolean("success"),
        restoredFiles = restored,
        keptFiles = kept,
        error = error.takeIf { it.startsWith("Checkpoint contains nested git repositories") }.orEmpty(),
        historyRemoved = response.optInt("history_removed", 0).coerceAtLeast(0),
        unconfirmed = error.startsWith("Restore failed"),
    )
}

internal fun rollbackPointParams(sessionId: String, hash: String): JSONObject = json("session_id" to sessionId, "hash" to hash)

/** Hermes can send two empty strings for an unchanged tree or a failed diff read. */
internal fun rollbackDiffState(response: JSONObject?): RollbackDiff? {
    response ?: return null
    val stat = response.opt("stat") as? String ?: return null
    val diff = response.opt("diff") as? String ?: return null
    return RollbackDiff(stat, diff).takeIf { it.empty || stat.isNotBlank() || diff.isNotBlank() }
}

/** Row 292: llm.oneshot with this session's model; its answer is shown in three lines and never touches the transcript. */
internal const val CATCH_UP_CONTEXT_LIMIT = 8_000
internal const val CATCH_UP_FALLBACK_MESSAGES = 6
internal const val CATCH_UP_INSTRUCTIONS = "Summarize where this conversation stands in exactly three short plain lines, each on its own line and at most sixteen words. Use only the conversation text in input. No preamble and no bullets."

internal fun catchUpEnabled(settings: JSONObject?): Boolean = settings?.optBoolean("catch_me_up", false) == true

internal fun catchUpContext(messages: List<Message>, unreadAnchorId: String? = null, key: (Message) -> String = { it.id }, limit: Int = CATCH_UP_CONTEXT_LIMIT): String {
    fun usable(message: Message) = message.role in setOf("user", "assistant") && !message.automatic && message.displayKind !in setOf("learning", "hidden", "failed_turn") &&
        message.completion == null && !message.id.startsWith("call:") && !message.id.startsWith("alert:") && !message.id.startsWith("queued:") && message.text.isNotBlank()
    val anchor = unreadAnchorId?.let { id -> messages.indexOfFirst { key(it) == id }.takeIf { it >= 0 } }
    val fallback = messages.filter(::usable).takeLast(CATCH_UP_FALLBACK_MESSAGES)
    val scoped = if (anchor != null) messages.drop(anchor).filter(::usable).ifEmpty { fallback } else fallback
    val chunks = scoped.map { (if (it.role == "user") it.sender.ifBlank { "User" } + ": " else "Assistant: ") + it.text.trim() }
    val kept = ArrayDeque<String>()
    var used = 0
    val max = limit.coerceAtLeast(1)
    for (chunk in chunks.asReversed()) {
        val sep = if (kept.isEmpty()) 0 else 2
        if (used + sep + chunk.length <= max) {
            kept.addFirst(chunk)
            used += sep + chunk.length
            continue
        }
        val room = max - used - sep
        if (room > 0) kept.addFirst(chunk.takeLast(room).trimStart())
        break
    }
    return kept.joinToString("\n\n").take(max)
}

internal fun catchUpRequest(sessionId: String, input: String): JSONObject =
    json("session_id" to sessionId, "instructions" to CATCH_UP_INSTRUCTIONS, "input" to input, "max_tokens" to 220, "temperature" to 0.2)

internal fun catchUpLines(text: String, limit: Int = 3): List<String> = text.lineSequence()
    .map { line -> line.trim().trimStart('-', '*', '•').trim() }
    .filter { it.isNotEmpty() }
    .take(limit)
    .map { line -> if (line.length > 160) line.take(159).trimEnd() + "…" else line }
    .toList()

/** Row 294: one step of a failed turn in the owner's language, and when it was; Share redacts ids and hostnames. [model]: the step that names the model, whose name can look like an id. */
internal data class TimelineStep(val label: String, val detail: String, val time: String = "", val model: Boolean = false)

private const val TIMELINE_SENT_LIMIT = 200

/** Row 294: what was sent, what was tried and what stopped it. Hermes keeps no count of its own retries on the row, so none is shown. */
internal fun failureTimeline(sent: String, sentAtMs: Long, surface: JSONObject?, tools: List<String>, reason: String, stoppedAtMs: Long, translate: (String) -> String, clock: (Long) -> String): List<TimelineStep> = buildList {
    fun time(at: Long) = if (at > 0) clock(at) else ""
    val words = sent.trim()
    if (words.isNotEmpty()) add(TimelineStep(translate("You sent"), if (words.length > TIMELINE_SENT_LIMIT) words.take(TIMELINE_SENT_LIMIT).trimEnd() + "…" else words, time(sentAtMs)))
    // A model's id can carry its maker or a folder in front of its name.
    val model = listOf(surface?.string("provider_label").orEmpty(), surface?.string("model").orEmpty().substringAfterLast('/').substringAfterLast('\\'))
        .filter(String::isNotBlank).joinDots()
    if (model.isNotEmpty()) add(TimelineStep(translate("Model"), model, model = true))
    if (tools.isNotEmpty()) add(TimelineStep(translate("Steps"), tools.distinct().joinToString(", ")))
    add(TimelineStep(translate("Why it stopped"), reason.ifBlank { translate(APP_OPERATION_ERROR) }, time(stoppedAtMs)))
}

internal fun failureShareText(steps: List<TimelineStep>): String = steps.joinToString("\n") { step ->
    redactShareText(step.label + (if (step.time.isBlank()) "" else " (" + step.time + ")") + ": " + step.detail, longTokens = !step.model)
}

private val redactUrl = Regex("""(?i)(?:https?|wss?)://[^/\s?#]+""")
private val redactUuid = Regex("""(?i)\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b""")
private val redactKeyedId = Regex("""(?i)\b(session_id|row_id|admission_id|submission_id|request_id|chat_id|profile_id|token|id)=([A-Za-z0-9._:-]{3,})""")
private val redactLongHex = Regex("""(?i)\b[0-9a-f]{12,}\b""")
private val redactLongToken = Regex("""\b(?=[A-Za-z0-9_-]{16,}\b)(?=[A-Za-z0-9_-]*[0-9])[A-Za-z0-9_-]{16,}\b""")
private val redactLongNumber = Regex("""\b[0-9]{8,}\b""")
private val redactIp = Regex("""\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}\b""")
private val redactHost = Regex("""(?i)\b(?:[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\.)+[a-z]{2,63}\b""")

internal fun redactShareText(text: String, longTokens: Boolean = true): String {
    var out = redactUrl.replace(text, "<url>")
    out = redactUuid.replace(out, "<id>")
    out = redactKeyedId.replace(out) { it.groupValues[1] + "=<id>" }
    out = redactLongHex.replace(out, "<id>")
    if (longTokens) out = redactLongToken.replace(out, "<id>")
    out = redactLongNumber.replace(out, "<id>")
    out = redactIp.replace(out, "<host>")
    out = redactHost.replace(out, "<host>")
    return out
}

/** Row 231: a picture Hermes made or looked at, read through its /api/fs/download; a refused path renders nothing. */
private val screenshotSummary = Regex("""\(shareable screenshot saved to\s+((?:[A-Za-z]:[/\\]|/)[^\r\n)]*?\.(?:png|jpe?g))\)""", RegexOption.IGNORE_CASE)
// A file on the Hermes computer only: a network path (\\host, //host) would make Hermes reach out to a stranger's server.
private val absoluteImage = Regex("""^(?:[A-Za-z]:[/\\]|/)(?![/\\])[^\u0000\r\n]{1,500}\.(?:png|jpe?g|gif|webp|bmp)$""", RegexOption.IGNORE_CASE)

internal fun validScreenshotPath(raw: String): String? {
    val path = raw.trim().trim('\u0060', '"', '\'')
    if (!absoluteImage.matches(path)) return null
    if (path.split('/', '\\').any { it == ".." }) return null
    return path
}

private fun screenshotInNode(node: Any?, depth: Int = 0): String? {
    if (node == null || depth > 8) return null
    return when (node) {
        is JSONObject -> {
            validScreenshotPath(node.optString("image_path")) ?: validScreenshotPath(node.optString("screenshot_path")) ?: listOf("meta", "content", "text", "text_summary", "summary").firstNotNullOfOrNull { key ->
                if (!node.has(key)) null else screenshotInNode(node.opt(key), depth + 1)
            }
        }
        is JSONArray -> (0 until node.length()).firstNotNullOfOrNull { i -> screenshotInNode(node.opt(i), depth + 1) }
        is String -> {
            val s = node.trim()
            val nested = if (s.startsWith("{") || s.startsWith("[")) runCatching { if (s.startsWith("{")) JSONObject(s) else JSONArray(s) }.getOrNull() else null
            if (nested != null) screenshotInNode(nested, depth + 1) else screenshotSummary.find(s)?.let { validScreenshotPath(it.groupValues[1]) }
        }
        else -> null
    }
}

/** Most results name no picture, and a long one is slow to parse on the main thread. */
private fun namesScreenshot(text: String): Boolean = "image_path" in text || "screenshot_path" in text || text.contains("(shareable screenshot saved to", ignoreCase = true)

internal fun browserScreenshotPath(content: String): String? {
    if (!namesScreenshot(content)) return null
    val text = content.trim()
    if (text.startsWith("{") || text.startsWith("[")) {
        val parsed = runCatching { if (text.startsWith("{")) JSONObject(text) else JSONArray(text) }.getOrNull()
        screenshotInNode(parsed)?.let { return it }
    }
    val match = screenshotSummary.find(text) ?: return null
    return validScreenshotPath(match.groupValues[1])
}

/** Row 231: the picture one tool call made or looked at, by Hermes' own rule (agent/terminal_image.py tool_image_path): named fields only, and nothing for a failed call. */
internal fun toolPicturePath(name: String, args: JSONObject?, result: String): String? {
    if (name != "vision_analyze" && name != "image_generate" && !namesScreenshot(result)) return null
    val answer = result.trim().takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
    if (answer != null && (answer.opt("success") == false || answer.string("error").isNotBlank())) return null
    return when (name) {
        "vision_analyze" -> validScreenshotPath(args?.string("image_url").orEmpty())
        "image_generate" -> validScreenshotPath(answer?.string("image").orEmpty())
        else -> null
    } ?: browserScreenshotPath(result)
}

/** Row 213 follow-up: Hermes' reset epoch ms on this phone's clock, given ServerClock.offsetMillis (Hermes minus phone). */
internal fun sendAtOnPhoneClock(resetsAtMs: Long, offsetMillis: Long): Long = resetsAtMs - offsetMillis

/** Whether a queued row is the Send at for this reset: the clock offset is re-learned on every answer, so allow a minute of drift. */
internal fun sendAtSameReset(queuedMs: Long, phoneMs: Long): Boolean = kotlin.math.abs(queuedMs - phoneMs) <= 60_000L
