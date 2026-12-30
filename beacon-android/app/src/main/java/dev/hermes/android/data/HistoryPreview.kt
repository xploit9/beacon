package dev.hermes.android.data

import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal const val HISTORY_TOOL_PREVIEW_CHARS = 2048
private const val HISTORY_READ_MAX_BYTES = 32 * 1024 * 1024

/** REST uses SQLite flags; native snapshots mark ancestor rows as archived. */
internal fun isArchivedHistoryRow(row: JSONObject): Boolean = row.optBoolean("archived") || nativeSessionFlag(row, "compacted")

internal fun isHiddenHistoryRow(row: JSONObject): Boolean = row.string("display_kind") == "hidden"

internal fun historyMessageUid(row: JSONObject): String = row.string("message_uid").takeUnless { isHiddenHistoryRow(row) }.orEmpty()

internal fun isCompactionSummary(row: JSONObject): Boolean = isHiddenHistoryRow(row) &&
    (nativeSessionFlag(row, "_compressed_summary") || row.string("content").trimStart().startsWith("[CONTEXT COMPACTION"))

// Resume can carry the unprojected summary; DISPLAY marks a pure summary hidden and exposes a carrier's real words separately.
internal fun isLiveTurnHistoryRow(row: JSONObject): Boolean = !isArchivedHistoryRow(row) && !isCompactionSummary(row) &&
    !(nativeSessionFlag(row, "_compressed_summary") && !nativeSessionFlag(row, "_compressed_summary_has_user_turn") && !row.has("display_content"))

internal fun historyRowId(row: JSONObject): Long? {
    val value = row.opt("row_id") ?: row.opt("id")
    return nativeReplayNumber(value) ?: (value as? String)?.toLongOrNull()
}

/** Row 185: every history read bounds tool previews; an older Hermes refusing the parameter gets the old read once. */
internal suspend fun readHistoryMessagesPath(
    client: BeaconClient,
    path: String,
    query: Map<String, String>,
    maxBytes: Int = HISTORY_READ_MAX_BYTES,
): JSONObject {
    try {
        return client.nativeGet(path, query + mapOf("tool_preview_chars" to "$HISTORY_TOOL_PREVIEW_CHARS"), maxBytes = maxBytes)
    } catch (error: ApiFailure) {
        if (error.status != 400 && error.status != 422) throw error
    }
    return client.nativeGet(path, query, maxBytes = maxBytes)
}

internal suspend fun readHistoryMessages(
    client: BeaconClient,
    session: String,
    query: Map<String, String>,
    maxBytes: Int = HISTORY_READ_MAX_BYTES,
): JSONObject = readHistoryMessagesPath(client, "/api/sessions/$session/messages", query + ("include_compacted" to "true"), maxBytes)

internal fun historyNextCursor(page: JSONObject): String = page.optJSONObject("pagination")
    ?.takeIf { it.opt("has_more") == true }?.string("next_cursor").orEmpty()

internal fun historyPageKey(row: JSONObject): String = row.string("message_uid").takeIf(String::isNotBlank)?.let { "uid:$it" }
    ?: historyRowId(row)?.takeIf { it > 0 }?.toString().orEmpty()

internal fun historyWindowBoundary(window: JSONObject): String = window.optJSONArray("messages")?.optJSONObject(0)?.let(::historyPageKey).orEmpty()

private fun historyOwnedByProfile(row: JSONObject, profile: String): Boolean =
    row.string("profile").let { it.isBlank() || it == profile }

/**
 * Row 185: the whole content of one truncated tool result, for the card that shows or copies it; null when the answer is not
 * proven the same full row in the same profile-scoped conversation. The answer may name the requested chat id or its resolved
 * stored id, since a compression tip and its logical owner are both that open chat's identity.
 */
internal suspend fun readFullToolResult(
    client: BeaconClient,
    requested: String,
    resolved: String,
    scoped: Map<String, String>,
    row: JSONObject,
): String? {
    val profile = client.auth.profile
    if (!historyOwnedByProfile(row, profile) || row.string("role") !in setOf("tool", "function") || !row.optBoolean("content_truncated")) return null
    val preview = row.opt("content") as? String ?: return null
    val rowId = historyRowId(row)?.takeIf { it > 0L } ?: return null
    val answer = try {
        client.nativeGet("/api/sessions/$requested/messages/$rowId", scoped)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        if (error is NativeAuthExpiredException || error is LoopbackSessionRefreshFailed || error is CachedIdentityMismatch ||
            error is ApiFailure && error.status == 401) throw error
        return null
    }
    return withContext(Dispatchers.Default) {
        val full = answer.optJSONObject("message") ?: answer.optJSONObject("data") ?: return@withContext null
        val content = full.opt("content") as? String ?: return@withContext null
        val contentBytes = content.toByteArray(Charsets.UTF_8).size.toLong()
        val contentChars = content.codePointCount(0, content.length).toLong()
        fun countsMatch(source: JSONObject): Boolean {
            val chars = source.opt("content_chars")
            val bytes = source.opt("content_bytes")
            return (chars == null || chars is Number && chars.toLong() == contentChars) &&
                (bytes == null || bytes is Number && bytes.toLong() == contentBytes)
        }
        val conversation = setOf(requested, resolved)
        if (answer.string("session_id") !in conversation || !historyOwnedByProfile(answer, profile) || !historyOwnedByProfile(full, profile) ||
            full.has("session_id") && full.string("session_id") !in conversation || historyRowId(full) != rowId ||
            full.string("role") != row.string("role") || full.string("tool_name") != row.string("tool_name") ||
            full.string("tool_call_id") != row.string("tool_call_id") || full.optBoolean("content_truncated") ||
            content.length < preview.length || !countsMatch(row) || !countsMatch(full)) return@withContext null
        content
    }
}
