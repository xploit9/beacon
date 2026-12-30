package dev.hermes.android.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import dev.hermes.android.core.*
import dev.hermes.android.Message
import dev.hermes.android.bareStatusLine
import dev.hermes.android.completionResult
import dev.hermes.android.headline
import dev.hermes.android.phoneStatusLine
import dev.hermes.android.splitSchedulePost
import dev.hermes.android.ui.isMessengerSource
import dev.hermes.android.scheduleOutcomeKind
import dev.hermes.android.ui.channelPost
import dev.hermes.android.ui.clearsGoal
import dev.hermes.android.ui.namedIn
import dev.hermes.android.ui.rowIsChat
import dev.hermes.android.ui.sharedMessengerChat
import dev.hermes.android.ui.showsHermesText
import dev.hermes.android.ui.splitAttachedMedia
import dev.hermes.android.ui.toolStatusLine
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/** One uploaded file's contribution to a turn; a parallel send merges these in pick order. */
private class StagedAttachment(val ref: String? = null, val canonical: JSONObject? = null, val staged: JSONObject? = null,
                                val receipt: JSONObject, val queuedPath: String? = null)

/** The characters Hermes turns into spaces before it searches (hermes_state_search._FTS5_SPECIAL_CHARS, outside a quoted phrase). */
private const val HERMES_SEARCH_SPECIAL = "+{}():\"^@/#&|~[]<>,;!?\$=\\'"

private val searchSpace = Regex("[\\s\\p{Z}]+")

private fun foldSearchSpace(text: String): String = searchSpace.replace(text, " ").trim()

private fun markedSearchMatch(text: SearchText, marks: List<String>): Boolean {
    if (marks.isEmpty()) return false
    val folded = foldSearchSpace(text.folded)
    return marks.any { mark -> foldSearchText(mark).let { it.isNotEmpty() && foldedIndexOf(folded, it) >= 0 } }
}

private fun snippetMayContainLoopMarker(snippet: String): Boolean =
    snippet.contains("LOOP", ignoreCase = true) && snippet.replace(">>>", "").replace("<<<", "").contains("LOOP_COMPLETE", ignoreCase = true)

private fun searchSnippetExcerpt(text: String): String =
    foldSearchSpace(text.replace(">>>", "").replace("<<<", ""))
        .removePrefix("...").removePrefix("\u2026").removeSuffix("...").removeSuffix("\u2026").trim()

/** Hermes' own fallback switch wording (agent/fallback_notice.py) when an older gateway sends no `kind`. */
private val fallbackStatusLine = Regex("model fallback|provider fallback|switched to fallback|switching to fallback", RegexOption.IGNORE_CASE)

/** The terms Hermes asks for, with quoted phrases kept together and negative terms left out. */
internal fun historySearchTerms(query: String): List<String> {
    var negated = false
    val terms = mutableListOf<String>()
    for (token in Regex("\"[^\"]*\"|\\S+").findAll(query.trim()).map { it.value }) {
        when {
            token == "AND" || token == "OR" -> Unit
            token == "NOT" -> negated = true
            negated -> negated = false
            token.length > 1 && token.startsWith('"') && token.endsWith('"') ->
                HistoryWhitespace.replace(token.trim('"').trim(), " ").takeIf(String::isNotEmpty)?.let(terms::add)
            else -> token.map { if (it in HERMES_SEARCH_SPECIAL) ' ' else it }.joinToString("").split(' ').forEach { part -> part.trimEnd('*').takeIf(String::isNotEmpty)?.let(terms::add) }
        }
    }
    return terms
}

/** A search History handed over keeps the rows with all its words, as Hermes' search does; any word only when no row holds them all. */
internal fun <T> preferAllWords(handedOver: Boolean, rows: (every: Boolean) -> List<T>): List<T> =
    if (handedOver) rows(true).ifEmpty { rows(false) } else rows(false)

/** "high" for an assistant chat whose profile default is slower than that, else null (keep the default). */
internal fun assistantEffortCap(current: String): String? = if (HermesReasoningLevels.indexOf(current) > HermesReasoningLevels.indexOf("high")) "high" else null

/** The precondition Hermes requires on a sidebar PATCH, from its `mutation-snapshot` (as its web client sends it). */
internal fun pinMutationIdentity(snapshot: JSONObject, requestId: String): JSONObject {
    val revision = snapshot.opt("runtime_revision"); val generation = snapshot.opt("runtime_generation")
    require(snapshot.opt("exists") == true && revision is Number && revision.toLong() >= 0 && generation is Number && generation.toLong() >= 0) {
        "This chat changed. Refresh and try again."
    }
    return JSONObject().put("request_id", requestId).put("expected_revision", revision.toLong()).put("expected_generation", generation.toLong())
}

// Projects existing Compose contracts onto native operations; never proxies the WebUI.
/** The normal end of a followed turn: it unwinds the event callback and is not a failure of the connection. */
internal class NativeTurnEnded : Exception()
internal val nativeApprovalModes = listOf("manual", "smart", "off")
/** Row 459: the chat commands the phone answers by opening the profile setting they change (by setting id), never sent to Hermes. */
internal val chatCommandSettings = mapOf("personality" to "personality", "tools" to "open-tools", "voice" to "auto-speech", "busy" to "busy-input-mode")
/** Hermes' display commands change the terminal's look, never the phone's. */
private val computerDisplayCommands = setOf("skin", "statusbar", "sb", "indicator")
internal fun chatCommandProfileNotice(name: String): String =
    if (name.removePrefix("/").lowercase() in computerDisplayCommands) "On your computer" else "Change this for all chats in Settings."
/** A command the phone hides from its list, typed by hand: terminal-only display words say where they work; every other hidden built-in keeps the old line. */
internal fun chatCommandHiddenNotice(draft: String): String =
    if (draft.removePrefix("/").takeWhile { !it.isWhitespace() }.lowercase() in computerDisplayCommands) "On your computer" else "This command works only on a computer."
/** Session detail keeps SQLite 0/1 flags; session lists expose booleans. */
internal fun nativeSessionFlag(row: JSONObject, key: String): Boolean = row.optBoolean(key) || (row.opt(key) as? Number)?.toDouble() == 1.0
/** The same flag, or null when the row does not carry it at all (so a caller can keep a better-known value). */
internal fun nativeSessionFlagOrNull(row: JSONObject?, key: String): Boolean? =
    row?.takeIf { it.has(key) }?.let { nativeSessionFlag(it, key) }
/** True when Hermes' live counters hold no tokens (a runtime that was recycled), so its zeros say nothing about the chat. */
/** A2: the runtime a ring read may count on a Hermes without session authority (the turn's stream this phone followed); where to count, not what is read. */
internal const val USAGE_RUNTIME_KEY = "runtime_session_id"

internal fun liveUsageIsEmpty(live: JSONObject): Boolean =
    listOf("input", "input_tokens", "output", "output_tokens").all { (live.opt(it) as? Number)?.toLong().let { n -> n == null || n == 0L } }

/**
 * The live usage with the stored row's token totals (Hermes' `input_tokens`, `output_tokens`, cache and reasoning columns) when the row has any.
 * A recycled runtime also leaves its other counters at zero under the live names, so the totals Hermes stores fill those in as well: its prompt is
 * the input plus the cache it read (agent/turn_usage.py keeps `input_tokens` = prompt - cache read), its completion is the output, and it counted
 * every call (R3-F2).
 */
internal fun usageWithStoredTotals(live: JSONObject, row: JSONObject): JSONObject {
    fun stored(key: String) = (row.opt(key) as? Number)?.toLong() ?: 0L
    if (stored("input_tokens") + stored("output_tokens") <= 0L) return live
    return live.copy().apply {
        for (zero in listOf("prompt", "completion", "input", "output", "reasoning")) remove(zero)
        for (key in listOf("input_tokens", "output_tokens", "cache_read_tokens", "cache_write_tokens", "reasoning_tokens")) if (row.has(key)) put(key, stored(key))
        put("prompt_tokens", stored("input_tokens") + stored("cache_read_tokens") + stored("cache_write_tokens"))
        put("completion_tokens", stored("output_tokens"))
        if (row.has("api_call_count")) put("api_calls", stored("api_call_count"))
    }
}

/** When the read that answered a chat's page began ([System.nanoTime]), by the answer itself: kept out of its JSON, which is compared and saved. */
internal val pageReadStarts: MutableMap<JSONObject, Long> = java.util.Collections.synchronizedMap(java.util.WeakHashMap())
/** The read behind the chat on screen once [page] is drawn: Hermes' page brings its own, or none; a saved copy drawn over it (the chat's copy after each turn)
 *  keeps the last one, which [NativeGateway.position] weighs against every later change. */
internal fun pageReadAfter(held: Pair<Scope, Long>?, scope: Scope, page: JSONObject, fromHermes: Boolean): Pair<Scope, Long>? =
    if (fromHermes) pageReadStarts[page]?.let { scope to it } else held
internal fun nativeHistoryStamp(row: JSONObject): List<String>? =
    if (row.opt("message_count") !is Number || row.opt("last_active") !is Number) null else
        listOf("message_count", "last_active", "title", "model", "provider", "model_config", "cwd", "hidden", "archived", "ended_at")
            .map { row.opt(it)?.toString().orEmpty() }
internal fun nativeHistoryNeedsRefresh(observed: List<String>?, stamp: List<String>?): Boolean =
    observed == null || stamp == null || stamp != observed
internal fun displayedNativeHistoryStamp(projection: JSONObject): List<String>? =
    projection.optJSONArray("_history_metadata_stamp")?.strings()?.takeIf { it.size == 10 }

internal fun nativeReplayNumber(value: Any?): Long? = when (value) {
    is Int -> value.toLong()
    is Long -> value
    is Number -> value.toLong().takeIf { it.toDouble() == value.toDouble() }
    else -> null
}

/** Canonical replay suppresses a truncated response; find its retained suffix without resubmitting. */
internal suspend fun nativeRetainedReplay(epoch: String, fetch: suspend (Long) -> JSONObject): Pair<Long, JSONObject>? {
    fun latest(reply: JSONObject, after: Long): Long? {
        val value = nativeReplayNumber(reply.opt("latest_seq")) ?: return null
        return value.takeIf { epoch.isNotBlank() && reply.string("epoch") == epoch && reply.opt("truncated") is Boolean &&
            (reply.opt("truncated") == true || reply.opt("snapshot_required") != true) && it >= after }
    }
    val first = fetch(0)
    val upper = latest(first, 0) ?: return null
    if (first.opt("truncated") == false) return 0L to first
    if (upper == 0L) return null
    // The native ring retains at most 512 events, so the eviction boundary lies in this window.
    var low = maxOf(0L, upper - 512L)
    var high = upper
    if (low > 0) {
        val earliest = fetch(low)
        if ((latest(earliest, low) ?: return null) < upper) return null
        if (earliest.opt("truncated") == false) return low to earliest
    }
    low++
    while (low < high) {
        val mid = low + (high - low) / 2
        val probe = fetch(mid)
        if ((latest(probe, mid) ?: return null) < upper) return null
        if (probe.opt("truncated") == true) low = mid + 1 else high = mid
    }
    val retained = fetch(low)
    if ((latest(retained, low) ?: return null) < upper || retained.opt("truncated") != false) return null
    return low to retained
}

/**
 * The side answers (`btw.complete`) the chat's own event ring still holds: Hermes stores them nowhere else, and keeps the ring after the reply
 * ends (gateway/session_viewer_close.py). Null when the ring could not be read whole. Only a Hermes with session authority names the ring's epoch
 * in its resume and asks for it back; the other names it in the read itself.
 */
internal suspend fun BeaconClient.retainedSideAnswers(stored: String): List<JSONObject>? = retainedEvents(stored, "btw.complete")
/** What the events of one [type] in that ring said. */
internal suspend fun BeaconClient.retainedEvents(stored: String, type: String): List<JSONObject>? {
    val runtime = nativeSession(stored, lazy = true, omitMessages = true).runtimeSessionId
    val lease = nativeTurnLease(stored, runtime)
    val known = nativeSessionSnapshot().string("replay_epoch")
    suspend fun since(after: Long) = nativeTurnRpc(lease, "session.events.since", json("session_id" to runtime, "last_seen" to after)
        .apply { if (lease.authority) put("replay_epoch", known) })
    val first = since(0)
    val (_, replay) = nativeRetainedReplay(known.ifBlank { first.string("epoch") }) { after -> if (after == 0L) first else since(after) } ?: return null
    return replay.rows("events").filter { it.string("type") == type }.mapNotNull { it.optJSONObject("payload") }
}

/** A retained completion can identify one input even when earlier replay events have expired. */
internal fun nativeCompletedTurn(replay: JSONObject, runtime: String, epoch: String, receipt: JSONObject, submission: String, after: Long, requireComplete: Boolean = true): JSONObject? {    val admission = receipt.string("admission_id")
    if (runtime.isBlank() || epoch.isBlank() || admission.isBlank() || submission.isBlank() ||
        receipt.string("status") != "terminal" || receipt.string("outcome") != "completed" ||
        receipt.has("input_id") && receipt.opt("input_id") != submission ||
        replay.opt("truncated") != false || replay.opt("snapshot_required") == true || replay.string("epoch") != epoch) return null
    val array = replay.optJSONArray("events") ?: return null
    val events = replay.rows("events")
    val latest = nativeReplayNumber(replay.opt("latest_seq")) ?: return null
    if (after < 0 || latest < after || latest - after != events.size.toLong() || events.size != array.length() ||
        events.withIndex().any { (index, event) -> nativeReplayNumber(event.opt("seq")) != after + index + 1 ||
            event.string("session_id") != runtime || event.has("replay_epoch") && event.string("replay_epoch") != epoch }) return null
    val event = events.filter {
        it.string("type") == "message.complete" && it.optJSONObject("payload")?.string("admission_id") == admission
    }.singleOrNull() ?: return null
    if (event.has("admission_id") && event.opt("admission_id") != admission) return null
    for (key in listOf("authority_epoch", "execution_generation")) {
        val fromReceipt = receipt.opt(key); val fromEvent = event.opt(key)
        if (fromReceipt != null && fromReceipt != JSONObject.NULL || fromEvent != null && fromEvent != JSONObject.NULL) {
            val expected = nativeReplayNumber(fromReceipt) ?: return null
            if (nativeReplayNumber(fromEvent) != expected) return null
        }
    }
    val payload = event.optJSONObject("payload") ?: return null
    if (payload.string("status") in setOf("error", "failed", "failure", "interrupted", "cancelled", "canceled", "rejected") ||
        payload.string("outcome").let { it.isNotBlank() && it != "completed" } ||
        payload.string("error").isNotBlank() || payload.string("failure_reason").isNotBlank()) return null
    return payload.optJSONObject("persisted_turn")?.takeIf { (!requireComplete || it.opt("complete") == true) && it.string("submission_id") == submission }
}

/**
 * The terminal settlement result carries the committed row addresses of this admission
 * (`persisted_turn`). Those rows are durable in the session transcript even after the runtime's
 * event ring that once carried `message.complete` is gone, so a completed receipt can still be
 * proven by exact row identity. The caller's submission is the same admission it asked about; it
 * is added here as the submission identity and never inferred from message content.
 */
internal fun nativeSettledTurn(receipt: JSONObject, submission: String): JSONObject? {
    if (receipt.string("status") != "terminal" || receipt.string("outcome") != "completed" || submission.isBlank()) return null
    if (receipt.has("input_id") && receipt.opt("input_id") != submission) return null
    val turn = receipt.optJSONObject("result")?.optJSONObject("persisted_turn") ?: return null
    if (turn.opt("complete") != true) return null
    val user = nativeReplayNumber(turn.opt("user_row_id")) ?: return null
    val final = nativeReplayNumber(turn.opt("final_assistant_row_id")) ?: return null
    // A missing or non-array row list is a malformed settlement, not proof: fail closed so the caller can
    // still fall back to a retained message.complete event instead of throwing here.
    val rowIds = turn.optJSONArray("row_ids") ?: return null
    val userIds = turn.optJSONArray("user_row_ids") ?: return null
    val rows = (0 until rowIds.length()).mapNotNull { index -> nativeReplayNumber(rowIds.opt(index)) }
    val users = (0 until userIds.length()).mapNotNull { index -> nativeReplayNumber(userIds.opt(index)) }
    if (user <= 0 || final <= 0 || final == user || rows.size != rowIds.length() ||
        users.size != userIds.length() || users != listOf(user) ||
        rows.distinct().size != rows.size || user !in rows || final !in rows) return null
    val existing = turn.string("submission_id")
    if (existing.isNotBlank() && existing != submission) return null
    return turn.copy().put("submission_id", submission)
}

/**
 * A completed single-user turn with `complete=false` still lists every committed user row when Hermes has committed the full
 * list. That proves the input row only; full-turn consumers keep [nativeSettledTurn]'s complete gate.
 */
internal fun nativeSettledInput(receipt: JSONObject, submission: String): JSONObject? {
    if (receipt.string("status") != "terminal" || receipt.string("outcome") != "completed" || submission.isBlank()) return null
    if (receipt.has("input_id") && receipt.opt("input_id") != submission) return null
    val turn = receipt.optJSONObject("result")?.optJSONObject("persisted_turn") ?: return null
    val user = nativeReplayNumber(turn.opt("user_row_id"))?.takeIf { it > 0 } ?: return null
    val userIds = turn.optJSONArray("user_row_ids") ?: return null
    val rowIds = turn.optJSONArray("row_ids") ?: return null
    val users = (0 until userIds.length()).mapNotNull { index -> nativeReplayNumber(userIds.opt(index))?.takeIf { it > 0 } }
    val rows = (0 until rowIds.length()).mapNotNull { index -> nativeReplayNumber(rowIds.opt(index))?.takeIf { it > 0 } }
    if (users.size != userIds.length() || rows.size != rowIds.length() || users != listOf(user) ||
        rows.distinct().size != rows.size || user !in rows) return null
    val existing = turn.string("submission_id")
    if (existing.isNotBlank() && existing != submission) return null
    return turn.copy().put("submission_id", submission)
}

/**
 * A steered turn: Hermes never calls it `complete` (it holds more than one user row), but its `persisted_turn` still lists every committed user row
 * in order (the prompt, then each steer) and names the final reply. That is enough to show the reply once and to pair each steer bubble with its row.
 * Anything short of a fully listed, committed, distinct set of rows is not proof.
 */
internal fun nativeSteeredTurn(turn: JSONObject, submission: String): JSONObject? {
    if (submission.isBlank() || turn.has("submission_id") && turn.string("submission_id") != submission) return null
    fun ids(key: String): List<Long>? {
        val array = turn.optJSONArray(key) ?: return null
        return (0 until array.length()).map { nativeReplayNumber(array.opt(it))?.takeIf { id -> id > 0 } ?: return null }
    }
    val user = nativeReplayNumber(turn.opt("user_row_id"))?.takeIf { it > 0 } ?: return null
    val final = nativeReplayNumber(turn.opt("final_assistant_row_id"))?.takeIf { it > 0 } ?: return null
    val users = ids("user_row_ids") ?: return null
    val rows = ids("row_ids") ?: return null
    if (users.size < 2 || users.first() != user || users.distinct().size != users.size || rows.distinct().size != rows.size ||
        !rows.containsAll(users) || final !in rows || final in users) return null
    return turn.copy().put("submission_id", submission)
}

internal fun storedSessionSettings(snapshot: JSONObject): JSONObject {
    val raw = snapshot.opt("model_config")
    val config = (raw as? JSONObject) ?: (raw as? String)?.takeIf(String::isNotBlank)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
    return snapshot.copy().apply {
        if (has("hidden") || has("archived")) put("archived", nativeSessionFlag(snapshot, "archived") || nativeSessionFlag(snapshot, "hidden"))
        if (has("hidden")) put("hidden", nativeSessionFlag(snapshot, "hidden"))
        if (string("model").isBlank()) config.string("model").takeIf(String::isNotBlank)?.let { put("model", it) }
        if (string("model_provider").isBlank()) config.string("provider").takeIf(String::isNotBlank)?.let { put("model_provider", it) }
        if (string("reasoning_effort").isBlank()) config.optJSONObject("reasoning_config")?.let { reasoning ->
            put("reasoning_effort", if (reasoning.opt("enabled") == false) "none" else reasoning.string("effort", "medium"))
        }
    }
}
/**
 * True when a chat's saved row holds a setting Hermes keeps per chat and a new chat does not start with: "Never ask" (`yolo_mode`, hermes_state_sessions.set_session_yolo, restored on
 * resume) or a Fast mode (`service_tier` other than normal, written to the row by tui_gateway/agent_factory._persist_live_session_runtime after config.set fast; both keys are in
 * tui_gateway/methods_config_set._SESSION_SCOPED_KEYS). A config that cannot be read is not a fresh chat.
 */
internal fun chatKeepsApprovalOrSpeed(session: JSONObject): Boolean {
    val raw = session.opt("model_config")
    val config = when {
        raw is JSONObject -> raw
        raw is String && raw.isNotBlank() -> try { JSONObject(raw) } catch (_: org.json.JSONException) { return true }
        else -> return false
    }
    return config.optBoolean("yolo_mode") || config.string("service_tier").trim().lowercase() !in setOf("", "normal", "default", "standard", "off", "none")
}
private val storedSessionId = Regex("[A-Za-z0-9_.:-]{1,256}")
/** The session sources Hermes runs as classic-CLI turns (gateway/session_policy.SURFACES to "cli", and kanban). */
private val CLI_SURFACES = setOf("cli", "tool", "oneshot", "kanban")
// Stock dashboard bounds: /api/sessions pages reject limit > 100; Beacon keeps its 200-row drawer window.
private const val SESSION_PAGE_LIMIT = 100
internal const val SESSION_INDEX_WINDOW = 200
/** The most chats Hermes' session authority answers in one `session.list`. */
private const val GATEWAY_LIST_LIMIT = 200
/** How many hidden chats Archived asks about before it shows them and looks whether they are enough. */
private const val HIDDEN_CHAT_PART = 50
/** A Hermes platform name (telegram, api_server, …); anything else is not sent as a source filter. */
private val sourceName = Regex("[a-z][a-z0-9_]{0,39}")
internal fun hiddenSourceNames(hidden: String): List<String> = hidden.split(',').map { it.trim().lowercase() }.filter { it.matches(sourceName) }
/** A page of the drawer's list in Hermes' own words (web_routers/sessions.py:291). Any other word it ignores, and lists its newest 20 chats, empty ones too. */
internal fun sessionListPage(profile: String, archived: Boolean, threads: Boolean, hidden: List<String>, order: String, limit: Int = SESSION_PAGE_LIMIT, offset: Int = 0): Map<String, String> =
    mapOf("profile" to profile, "archived" to if (archived) "only" else "exclude", "order" to if (order == "created") "created" else "recent", "min_messages" to if (threads) "0" else "1", "limit" to "$limit", "offset" to "$offset",
        if (threads) "sources" to THREAD_SOURCES.joinToString(",") else "exclude_sources" to (listOf("cron") + hidden).distinct().joinToString(","))
// /api/sessions/{id}/messages allows limit <= 500; passive browsing reads one newest window.
private const val HISTORY_WINDOW = 500
private const val MAX_COMPRESSION_CHAIN = 512

/** A compressed-chat descendant answer is valid only for the requested chain and the caller's id rules. */
internal fun validDescendantChain(chain: JSONObject, requested: String, resolved: String, validId: (String) -> Boolean): Boolean {
    val ids = (chain.opt("path") as? JSONArray)?.let { path -> (0 until path.length()).map { path.opt(it) as? String ?: "" } }.orEmpty()
    return chain.string("requested_session_id") == requested && chain.string("session_id") == resolved && chain.opt("changed") == true &&
        ids.size in 2..MAX_COMPRESSION_CHAIN && ids.first() == requested && ids.last() == resolved && ids.all(validId) && ids.distinct().size == ids.size
}
private const val OPTIONAL_VOICE_HISTORY_TIMEOUT_MS = 1_500L

/** The images a chat with session authority stages as images (image.attach_bytes); every other file goes through file.attach. */
private val canonicalImageSuffix = mapOf("image/png" to "png", "image/jpeg" to "jpg", "image/gif" to "gif", "image/webp" to "webp")
internal fun goesAsPicture(file: JSONObject): Boolean = file.string("mime") in canonicalImageSuffix
/** A chat with session authority takes this many pictures in one message (gateway/session_ingress_media.py, _ATTACHMENT_LIMIT); other files travel in its text. */
internal const val PICTURES_PER_MESSAGE = 10
/** How many more pictures fit beside [files]; below zero in a box that holds more by a share or by joined words. */
internal fun roomForPictures(files: List<JSONObject>): Int = PICTURES_PER_MESSAGE - files.count(::goesAsPicture)

private fun imageStagingName(name: String, mime: String): String {
    val suffix = canonicalImageSuffix[mime] ?: return name
    val extension = name.substringAfterLast('.', "").lowercase()
    if (name.lastIndexOf('.') > 0 && (extension == suffix || suffix == "jpg" && extension == "jpeg")) return name
    return "${name.substringBeforeLast('.').ifBlank { "Attachment" }}.$suffix"
}

internal fun exactHistoryNotFound(error: Throwable): Boolean =
    error is ApiFailure && !error.plugin && error.status == 404 && error.detail.equals("Session not found", ignoreCase = true)

internal class HistorySessionNotFound(failure: ApiFailure, val link: NativePairing.Link) :
    ApiFailure(failure.status, failure.message, failure.plugin)
/** The Beacon plugin relay's frame cap (canonical_transport.MAX_FRAME, 1.2.0 and later): a larger frame from the phone ends the socket. */
internal const val CANONICAL_RELAY_FRAME_BYTES = 8 * 1024 * 1024
/**
 * Whether one staging frame for this file fits the relay's cap, as Android's JSON writes it: base64 escapes each "/" as "\/", a name may take up to 6
 * bytes a character once escaped, and the envelope (method, ids, session, profile, the data URL's prefix) stays well under 1 KiB.
 */
/**
 * The phone's own cap on one file it sends in pieces (CHAT-121 follow-up 4). A file is read from its kept copy as it is sent, so the phone's heap holds
 * only a piece and OkHttp's queue whatever the size (measured on the emulator: see CHAT-121.md, follow-up 4); this caps the copy kept on the phone.
 */
internal const val PHONE_ATTACHMENT_MAX_BYTES = 256L * 1024 * 1024
/** The largest file one text frame of 8 MiB carries (a 1.2.0 plugin, or no pieces): its base64 with each "/" escaped, the envelope and the name. */
internal fun textFrameFileBytes(name: String, mime: String): Long = rawBytesForFrame(CANONICAL_RELAY_FRAME_BYTES.toLong() * 64 / 65, name, mime)
/** The largest file of [mime] a chat with session authority sends on a connection with [limits]: the phone's cap, Hermes' own cap, one frame. */
internal fun attachmentLimitBytes(limits: AttachmentLimits, name: String, mime: String): Long =
    if (!limits.pieces) textFrameFileBytes(name, mime)
    else minOf(PHONE_ATTACHMENT_MAX_BYTES, (if (mime in canonicalImageSuffix) limits.imageBytes else limits.fileBytes) ?: Long.MAX_VALUE,
        rawBytesForFrame(limits.frameBytes, name, mime))
internal fun fitsCanonicalFrame(base64: String, name: String, mime: String): Boolean =
    base64.length.toLong() + base64.count { it == '/' } + name.length * 6L + mime.length * 2L + 1024 <= CANONICAL_RELAY_FRAME_BYTES
/**
 * Hermes' answer to file.attach that means it cannot take this file: no such method on the chat's authority (-32601), the owner's file.attach refusing
 * the file itself (4001 invalid_params or a fieldless permission_denied), or a Hermes before 5551a2c342 whose legacy sidecar never holds such a chat
 * (4001 "session not found"). A field-naming refusal means the session is not subscribed, not the file.
 */
internal fun hermesRefusesFile(error: ApiFailure): Boolean =
    error.status == -32601 || error.status == 4001 && (error.message in setOf("invalid_params", "session not found") ||
        error.message == "permission_denied" && error !is NativeRefusal)

/**
 * The create parameters for a new conversation, from the request body. Every other key of the body stays on the phone (the profile rides in the envelope, a `worktree`
 * flag or a previous chat means nothing to Hermes). `request_id` is the create's retry identity: Hermes derives the session from it and returns the session an earlier
 * create with the same id made (gateway/session_local.py:333-340), as its own desktop client relies on (apps/desktop/src/api/canonical-protocol.ts, prepareCreate).
 */
internal fun nativeCreateParams(d: JSONObject, canonical: Boolean = false): JSONObject {
    val params = JSONObject()
    for (key in setOf("title", "model")) if (d.has(key) && !d.isNull(key)) params.put(key, d.opt(key))
    d.string("model_provider").takeIf { it.isNotBlank() }?.let { params.put("provider", it) }
    val workspace = d.string("workspace").takeIf { it.isNotBlank() }
    workspace?.let { params.put("cwd", it) }
    if (workspace != null && d.string("project_id").isNotBlank()) params.put("cwd_explicit", true)
    if (canonical) d.string("project_id").takeIf(String::isNotBlank)?.let { params.put("project_id", it) }
    d.string("request_id").takeIf { it.isNotBlank() && it.length <= 256 }?.let { params.put("request_id", it) }
    if (d.optBoolean("thread")) params.put("source", BEACON_THREAD_SOURCE)
    if (d.optBoolean("ignore_rules")) params.put("ignore_rules", true)
    return params
}

/** Whether a canonical create was refused over [field]: `project_id` on an older Hermes (the folder fallback may run), `toolsets` over a name it does not take. */
internal fun createRefusedField(error: ApiFailure, field: String): Boolean {
    val named = buildList {
        (error as? NativeRefusal)?.field?.takeIf(String::isNotBlank)?.let(::add)
        error.data?.optJSONArray("fields")?.strings()?.let(::addAll)
    }
    return error.status == 4001 && error.message == "invalid_params" &&
        named.any { it == field || it.endsWith(".$field") } ||
        error.status == 4000 && error.message.orEmpty().startsWith("invalid params for session.create:") &&
        error.message.orEmpty().contains(field)
}

/**
 * When Beacon may close a turn Hermes lost across its restart. Hermes holds what waits behind such a turn until a person decides
 * (gateway-internals "neither replays the input nor lets the queued turns behind it run"; Desktop's Discard, /discard, the last viewer's close).
 * [WhenAlone]: only when nothing waits behind it, so closing starts nothing. [Never]: the phone holds a waiting message, so a read never closes.
 * [Decided]: the owner's own act (the Send of the restart line, Send on a waiting message, Delete).
 */
internal enum class LostTurnClose { WhenAlone, Never, Decided }

/** Hermes' lost turn holds this chat and something waits behind it: in Hermes' queue, or (said by the caller) on the phone. */
internal fun lostTurnWithWaiting(snapshot: JSONObject): Boolean =
    snapshot.rows("pending").any { it.string("status") == "unknown" } && snapshot.rows("pending").any { it.string("status") != "unknown" }

/** Hermes 1.1.0 restores a lost turn's clarify questions in its snapshot; [otherThan] ignores the one already answered. */
internal fun restoredQuestionOpen(snapshot: JSONObject, otherThan: String? = null): Boolean =
    snapshot.rows("prompts").any { it.string("kind") == "clarify" && it.opt("restored") == true && it.string("prompt_id") != otherThan }

/**
 * Hermes keeps a turn its previous run lost (it restarted or crashed mid-reply) as `unknown` and runs nothing queued behind it until the person
 * discards it (hermes_state_runtime.recover_session_inputs, claim_session_input). Its own clients ask the person: Desktop shows "Turn lost during
 * restart" with Discard, the dashboard chat Ctrl+X; both call prompt.resolve_unknown with the generation Hermes stamped on that row. Beacon closes
 * the turn the same way, as [mode] allows: Hermes ends it as interrupted with its "did not complete" note (or keeps the answer if the turn had
 * finished), never runs the lost message again, and starts the next queued one. An automatic look leaves a restored question for its answer.
 * Returns how many lost turns are closed now; one another client closed first (stale_generation) counts too, so the caller reads the chat again.
 */
internal suspend fun BeaconClient.closeLostTurns(lease: NativeTurnLease, snapshot: JSONObject, mode: LostTurnClose = LostTurnClose.WhenAlone): Int {
    if (!lease.authority || mode == LostTurnClose.Never || mode == LostTurnClose.WhenAlone &&
        (lostTurnWithWaiting(snapshot) || restoredQuestionOpen(snapshot))) return 0
    var closed = 0
    for (row in snapshot.rows("pending").filter { it.string("status") == "unknown" }) {
        val admission = row.string("admission_id")
        val generation = nativeReplayNumber(row.opt("execution_generation"))?.takeIf { it >= 0 }
        require(admission.isNotBlank() && generation != null) { LOST_REPLY_ERROR }
        val result = try {
            nativeTurnRpc(lease, "prompt.resolve_unknown", json("session_id" to lease.binding.runtimeSessionId, "admission_id" to admission, "execution_generation" to generation))
        } catch (e: ApiFailure) { if (e.detail == "stale_generation") { closed++; continue }; throw e }
        require(result.string("admission_id") == admission && result.string("status") == "terminal") { LOST_REPLY_ERROR }
        closed++
    }
    return closed
}

/**
 * Lets [sessionId]'s lost replies go the way Hermes' own Discard does, with no session resumed and no agent built (WEDGE-121 follow-up 4):
 * prompt.resolve_unknown with the admission and the generation Hermes stamped, on the profile's connection. Hermes ends each one interrupted
 * with its "did not complete" note and never requeues it; only a message already queued behind it would run
 * (gateway/session_authority.resolve_unknown). One another client let go first (stale_generation) counts as gone. True when every one is gone.
 */
internal suspend fun BeaconClient.discardLostTurns(sessionId: String, lost: List<LostAdmission>): Boolean {
    if (lost.isEmpty()) return false
    for (turn in lost) {
        val result = try {
            nativeRpc("prompt.resolve_unknown", json("session_id" to sessionId, "admission_id" to turn.admissionId, "execution_generation" to turn.generation))
        } catch (e: ApiFailure) { if (e.detail == "stale_generation") continue; throw e }
        require(result.string("admission_id") == turn.admissionId && result.string("status") == "terminal") { LOST_REPLY_ERROR }
    }
    return true
}

/**
 * One lazy resume of [id]: the runtime Hermes holds for it (the stream id) and that runtime's turn status; null when the answer is not about this conversation.
 * A turn Hermes lost across its restart is closed first as [close] allows ([closeLostTurns]), so the status is the chat's real one: idle, or the next
 * queued message running; "lost" while it still holds the chat (something waits behind it for the owner's decision).
 */
internal suspend fun BeaconClient.recoveredNativeSession(id: String, close: LostTurnClose = LostTurnClose.WhenAlone, onClosed: (() -> Unit)? = null,
    oneRead: Boolean = false): Pair<String, String?>? {
    if (!id.matches(storedSessionId)) return null
    // A resumed socket may bind a different runtime id than the stale ChatState stream id.
    // Lazy: a stored conversation resumes as usual; one Hermes no longer holds answers 4007 (legacy) or 4001 not_found (canonical) instead of a new ownerless row.
    // The bind's answer, when this call made it, is the snapshot. steer-129 part 5: [oneRead] (a reopened chat's look) leaves the messages out on every Hermes.
    val (binding, bound) = nativeSessionFresh(id, omitMessages = oneRead)
    if (binding.scope != scope || binding.storedSessionId != id) return null
    val lease = nativeTurnLease(id, binding.runtimeSessionId)
    val status = if (!lease.authority) nativeSessionStatus(id, binding.runtimeSessionId) else {
        // Canonical active_list omits internal task sources; the attached conversation's own snapshot is authoritative.
        fun checked(fresh: JSONObject) = fresh.also {
            require(nativeSessionBinding(scope, fresh) == binding) { "Conversation identity changed during recovery" }
            val profile = fresh.optJSONObject("info")?.opt("profile_name")
            require(profile == null || profile == JSONObject.NULL || profile == scope.profile) { "Conversation scope changed during recovery" }
        }
        suspend fun snapshot() = checked(nativeTurnRpc(lease, "session.resume", json("session_id" to binding.runtimeSessionId, "omit_messages" to true)))
        val fresh = (bound?.let(::checked) ?: snapshot()).let { first -> if (closeLostTurns(lease, first, close) > 0) { onClosed?.invoke(); snapshot() } else first }
        val pending = fresh.rows("pending")
        val running = fresh.opt("running")
        when {
            pending.any { it.string("status") == "unknown" } -> if (restoredQuestionOpen(fresh)) "question" else "lost"
            running == true -> if (fresh.rows("prompts").isEmpty()) "working" else "waiting"
            running == false && fresh.opt("queue_held") == true && pending.any { it.string("status") == "queued" } -> "held"
            running == false && pending.none { it.string("status") == "queued" || it.string("status") == "started" } -> "idle"
            running == false && fresh.opt("queue_held") == false && pending.any { it.string("status") == "queued" } -> "queued"
            else -> null
        }
    }
    return binding.runtimeSessionId to status
}

internal suspend fun BeaconClient.recoveredNativeSessionStatus(id: String, close: LostTurnClose = LostTurnClose.WhenAlone): String? = recoveredNativeSession(id, close)?.second

internal suspend fun BeaconClient.resumeNativeQueue(id: String, current: () -> Boolean): Boolean {
    val binding = nativeSession(id, lazy = true, omitMessages = true)
    val lease = nativeTurnLease(id, binding.runtimeSessionId)
    if (!current()) return false
    check(lease.authority)
    val result = nativeTurnRpc(lease, "prompt.resume_queue", json("session_id" to binding.runtimeSessionId))
    check(result.optJSONObject("ref")?.string("session_id") == binding.runtimeSessionId)
    return true
}

/**
 * What Hermes holds for [submission]: its receipt, with the runtime its stream runs under. The open chat's own settle asks this
 * (`BeaconViewModel.settleClosedAdmission`) and so does the phone's own send of a waiting row (`OutboxJob`), so one rule reads an admission for both.
 * Null when the answer names no runtime: a shape this build cannot settle.
 */
internal suspend fun BeaconClient.admissionReceipt(scope: Scope, submission: String, admission: String,
    completedProof: Boolean = false): Pair<JSONObject, String>? {
    require(this.scope == scope.copy(session = "")) { "The admission belongs to another conversation" }
    val result = get("/api/mobile/receipts/$submission", mapOf("session_id" to scope.session, "admission_id" to admission) +
        if (completedProof) mapOf("completed_proof" to "1") else emptyMap())
    val runtime = result.string("stream_id")
    return if (runtime.isBlank()) null else result to runtime
}

/**
 * Delete withdrew the messages waiting behind a lost turn (so none could start), then could not finish. Their words go back to the phone's queue
 * ([withdrawn]: admission id and text), and the owner is told in one line.
 */
internal class DeleteKeptWaiting(val withdrawn: List<Pair<String, String>>) : ApiFailure(409, DELETE_KEPT_WAITING_ERROR)

/** On a frame whose arrival is not its time. */
internal const val UNTIMED = "_untimed"
private const val THREAD_MARK_READ_MS = 60_000L
/** As long as the plugin itself takes for the answer. */
private const val PRIVATE_MARKS_TIMEOUT_MS = 8_000L
private const val MARKED_THREAD_FETCH_LIMIT = 40
/** When each account last asked the plugin for its marks (only a throttle; the answer joins [ThreadMarks] and [pluginPrivateChats]). */
internal val threadMarkReads = HashMap<String, Long>()
/** By account and profile: every chat the plugin has answered for, and whether it is a private one, also of another phone. Hermes' own list does not say it. */
internal val pluginPrivateChats = java.util.concurrent.ConcurrentHashMap<String, Map<String, Boolean>>()

/**
 * The plugin's marks: which chats are threads, and which of [ids] are private. A chat is private from its creation or never, so it asks once for each: at once, or, while a list is
 * [drawing], with the read of every minute. False while an answer is missing: nothing of these chats may be saved yet. A Hermes without the plugin (404) has no private chats.
 */
internal suspend fun readPluginMarks(c: BeaconClient, ids: Collection<String>, drawing: Boolean = false): Boolean {
    val now = System.currentTimeMillis()
    val account = c.scope.copy(session = "").key
    fun unanswered() = ids.filter { it !in pluginPrivateChats[account].orEmpty() }
    val asked = unanswered()
    val due = synchronized(threadMarkReads) {
        (!drawing && asked.isNotEmpty() || now - (threadMarkReads[account] ?: 0L) >= THREAD_MARK_READ_MS).also { if (it) threadMarkReads[account] = now }
    }
    if (due) try {
        // Optional, like the voice archive: any failure, including the plugin's own 401, only leaves this phone's marks.
        val listed = kotlinx.coroutines.withTimeoutOrNull(if (drawing) OPTIONAL_VOICE_HISTORY_TIMEOUT_MS else PRIVATE_MARKS_TIMEOUT_MS) {
            c.detached().nativeGet("/api/plugins/beacon/mobile/threads", mapOf("profile" to c.auth.profile, "ids" to asked.joinToString(",")), persistAuth = false)
        }
        if (listed == null) synchronized(threadMarkReads) { threadMarkReads.remove(account) }
        else {
            ThreadMarks.add(c.scope, *listed.rows("threads").map { it.string("id") }.filter { it.matches(storedSessionId) }.toTypedArray())
            // An older plugin does not know. Nothing is remembered of that, so the next list asks the updated one.
            if (asked.isNotEmpty() && !listed.has("private")) return true
            // null: Hermes' store could not tell the plugin.
            listed.optJSONArray("private")?.let { own ->
                pluginPrivateChats.merge(account, asked.associateWith { false } + List(own.length(), own::opt).filterIsInstance<String>().associateWith { true }) { old, new -> old + new }
            }
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) {  // an older plugin or a busy one: ask again with the next list
        synchronized(threadMarkReads) { threadMarkReads.remove(account) }
        if (e is ApiFailure && e.status == 404) return true
    }
    return unanswered().isEmpty()
}

/** The profiles of [rows] whose plugin has not answered for their chats. All are asked at the same time: a plugin that is silent for each of them holds the list up once. */
internal suspend fun silentPluginProfiles(c: BeaconClient, rows: List<JSONObject>): Set<String> = coroutineScope {
    rows.groupBy { it.string("profile").ifBlank { c.scope.profile } }.map { (profile, listed) ->
        async { profile.takeUnless { readPluginMarks(if (profile == c.scope.profile) c else c.forAuthorizedProfile(profile), listed.map(::sessionRowId)) } }
    }.awaitAll().filterNotNull().toSet()
}

/** By account and profile: the toolsets a private chat is made with (see [privateToolsets]). */
private val privateToolsetLists = java.util.concurrent.ConcurrentHashMap<String, JSONArray>()

/**
 * What an ordinary new chat of this profile gets, without memory, chat search and skills, as the plugin names it: with only `ignore_rules` Hermes still remembers the chat.
 * The switch reads it [fresh] when it comes into view, so its tap waits for nothing. No list (offline, an older plugin) fails: a private chat is never made without one.
 */
internal suspend fun privateToolsets(c: BeaconClient, fresh: Boolean = false): JSONArray {
    val account = c.scope.copy(session = "").key
    if (!fresh) privateToolsetLists[account]?.let { return it }
    val listed = c.nativeGet("/api/plugins/beacon/mobile/private-toolsets").optJSONArray("toolsets") ?: throw IOException("Private chat toolsets are missing")
    return listed.also { privateToolsetLists[account] = it }
}

internal class PromptBindFailed(cause: Throwable) : NativeTurnNotSent("Couldn't open the chat. Your message is kept.", cause)

private val modelOptionsRead = Mutex()

internal class NativeOperations(private val c: BeaconClient, private val beforeSubmit: (suspend (Boolean, JSONArray) -> Unit)? = null) {
    suspend fun call(path: String, q: Map<String, String>, method: String, body: JSONObject?, maxBytes: Int): JSONObject {
        var keepCreatedSessionLive = false
        var failedSend = false
        c.nativeCalls.incrementAndGet()
        return try {
            dispatch(path, q, method, body, maxBytes).also { keepCreatedSessionLive = path == "/api/session/new" || path == "/api/beacon/open" }
        } catch (e: Throwable) {
            failedSend = path == "/api/chat/start"
            if (!failedSend || e !is IOException) throw e
            // An explicit stale-runtime refusal precedes admission. Resume the durable chat once on a fresh socket.
            val causes = generateSequence<Throwable>(e) { it.cause }.take(8).toList()
            val lostBind = e is PromptBindFailed && causes.drop(1).any { it is IOException && it !is ApiFailure }
            if (!lostBind && (causes.any { it.message == NATIVE_OUTCOME_UNKNOWN } || causes.none {
                it is ApiFailure && it.status == 4001 && it.detail == "session not found" ||
                    it is NativeTurnNotSent && it.message in setOf("Native conversation is not attached", "Native conversation changed before the request", "Native connection changed before the request")
            })) throw e
            val fresh = c.detached()
            try { NativeOperations(fresh, beforeSubmit).dispatch(path, q, method, body, maxBytes) }
            finally { fresh.closeNative() }
        } finally {
            // steer-129 part 5: the app's own socket stays open, and bound, while its chat is on screen: the queued message's send, the end's proof and
            // the prompt read reuse it, with no reconnect and no resume. A detached view's socket, or the app's own off screen, closes as before, but
            // the app's own never under another operation still running on it (the last one to end decides).
            val others = c.nativeCalls.decrementAndGet()
            val kept = c.ownsChatConnection && (others > 0 || !c.nativeOffScreen())
            // CHAT-121 follow-up 11: a send that failed on the chat's own client (not a detached one) leaves its connection as it is: it carries the
            // chat's other work, and a first prompt sent again needs the socket that created the chat (follow-up 10's cut lost the chat's socket here).
            if (!kept && !keepCreatedSessionLive && path !in setOf("/api/chat/steer", "/api/commands/exec") && !(failedSend && c.ownsChatConnection)) c.closeNative()
        }
    }
    /**
     * The chat's saved YOLO flag. Hermes persists it in the conversation's model_config (`yolo_mode`) and restores it on
     * resume (hermes_state_sessions.session_yolo_enabled), so it is the chat's state when a resume does not report one.
     * Null when the conversation has no saved row yet.
     */
    private suspend fun storedYolo(id: String): Boolean? = try {
        val config = c.nativeGet("/api/sessions/$id", mapOf("profile" to c.auth.profile)).opt("model_config")
        ((config as? JSONObject) ?: (config as? String)?.takeIf(String::isNotBlank)?.let(::JSONObject) ?: JSONObject()).optBoolean("yolo_mode")
    } catch (e: ApiFailure) { if (e.status == 404) null else throw e }
    /** The assistant chat answers everyday questions: start it at "high" when the profile default is slower; the owner can raise it per chat. */
    private suspend fun capAssistantEffort(runtimeSessionId: String): String? {
        return try {
            val current = c.nativeRpc("config.get", json("session_id" to runtimeSessionId, "key" to "reasoning")).string("value")
            assistantEffortCap(current)?.also { c.nativeRpc("config.set", json("session_id" to runtimeSessionId, "key" to "reasoning", "value" to it, "scope" to "session")) }
        } catch (error: CancellationException) { throw error } catch (_: Exception) { null } // the chat still opens at the profile default
    }
    /** Adapts Hermes Relay's session-scoped GatewayChatClient.setYolo wire contract. */
    private suspend fun setSessionYolo(target: NativeSessionBinding, enabled: Boolean) {
        val value = if (enabled) "1" else "0"
        val lease = c.nativeTurnLease(target.storedSessionId, target.runtimeSessionId)
        val params = json("session_id" to target.runtimeSessionId, "key" to "yolo", "value" to value).apply { if (!lease.authority) put("scope", "session") }
        val result = c.nativeTurnRpc(lease, "config.set", params)
        require(result.string("value") == value) { "Hermes did not confirm this chat's approval setting. Refresh before trying again." }
    }
    private suspend fun canonicalSnapshot(lease: NativeTurnLease, messages: Boolean = false): JSONObject {
        require(lease.authority) { "Native gateway authority changed. Refresh before continuing." }
        val b = lease.binding
        val snapshot = c.nativeTurnRpc(lease, "session.resume", json("session_id" to b.runtimeSessionId, "omit_messages" to !messages))
        require(nativeSessionBinding(c.scope, snapshot) == b) { "Conversation identity changed. Refresh before continuing." }
        snapshot.optJSONObject("info")?.let { info ->
            if (info.has("profile_name") && !info.isNull("profile_name")) require(info.opt("profile_name") == c.scope.profile) { "Conversation profile changed." }
        }
        if (messages) {
            val rows = snapshot.optJSONArray("messages") ?: error("Refresh the chat first.")
            require(snapshot.opt("messages_omitted") != true && nativeReplayNumber(snapshot.opt("message_count")) == rows.length().toLong() &&
                snapshot.rows("messages").size == rows.length()) { "Conversation history could not be confirmed." }
        }
        return snapshot
    }
    /** The last committed fences this socket knows; a stale one is safely corrected after Hermes' fenced refusal. */
    private fun cachedCanonicalSnapshot(lease: NativeTurnLease): JSONObject? {
        if (!lease.authority) return null
        val snapshot = c.nativeSessionSnapshot()
        if (snapshot.length() == 0) return null
        val revision = nativeReplayNumber(snapshot.opt("revision"))?.takeIf { it >= 0 } ?: return null
        val generation = nativeReplayNumber(snapshot.opt("execution_generation"))?.takeIf { it >= 0 } ?: return null
        if (nativeSessionBinding(c.scope, snapshot) != lease.binding) return null
        return snapshot.put("revision", revision).put("execution_generation", generation)
    }
    private fun fencedMutationRefusal(error: Throwable): Boolean = error is ApiFailure && error.detail in setOf("revision_conflict", "stale_generation")
    /** Hermes rides the current fences on a fenced refusal so the retry needs no re-read (`gateway/session_controls.py:1017`). */
    private fun refusalFences(error: ApiFailure): Pair<Long, Long>? {
        val data = error.data ?: return null
        val revision = nativeReplayNumber(data.opt("revision"))?.takeIf { it >= 0 } ?: return null
        val generation = nativeReplayNumber(data.opt("execution_generation"))?.takeIf { it >= 0 } ?: return null
        return revision to generation
    }
    private suspend fun canonicalMutation(lease: NativeTurnLease, operation: String, payload: JSONObject,
                                          requestId: String = java.util.UUID.randomUUID().toString()): JSONObject {
        var snapshot = cachedCanonicalSnapshot(lease) ?: canonicalSnapshot(lease)
        var attempt = 0
        var refusal: ApiFailure? = null
        while (true) {
            try {
                return canonicalMutation(lease, snapshot, operation, payload, requestId)
            } catch (error: ApiFailure) {
                if (!fencedMutationRefusal(error) || attempt == 1) throw error
                refusal = error
            }
            // A conflict commits nothing. Hermes' own fresh fences repair it without a read; without them a fresh snapshot does.
            snapshot = refusal?.let(::refusalFences)?.let { (revision, generation) ->
                snapshot.copy().apply { put("revision", revision); put("execution_generation", generation) }
            } ?: canonicalSnapshot(lease)
            attempt++
        }
    }
    private suspend fun canonicalMutation(lease: NativeTurnLease, snapshot: JSONObject, operation: String, payload: JSONObject,
                                          requestId: String = java.util.UUID.randomUUID().toString()): JSONObject {
        val revision = nativeReplayNumber(snapshot.opt("revision"))?.takeIf { it >= 0 }
        val generation = nativeReplayNumber(snapshot.opt("execution_generation"))?.takeIf { it >= 0 }
        require(lease.authority && nativeSessionBinding(c.scope, snapshot) == lease.binding && revision != null && generation != null) { "Conversation changed. Refresh before continuing." }
        val result = c.nativeTurnRpc(lease, "session.mutate", json("session_id" to lease.binding.runtimeSessionId,
            "request_id" to requestId, "expected_revision" to revision, "expected_generation" to generation,
            "operation" to operation, "payload" to payload))
        require(result.string("session_id") == lease.binding.runtimeSessionId && result.string("operation") == operation) { "Conversation change was not confirmed." }
        val status = result.string("status")
        when (status) {
            "confirmation_required" -> require(operation == "model" && result.opt("confirm_required") == true && result.string("confirm").isNotBlank() && result.string("confirm_message").isNotBlank()) { "Model confirmation was not supplied." }
            "noop", "preview" -> require(operation == "compress") { "Conversation change was not confirmed." }
            else -> {
                require(status.isBlank() || status == "deferred" && operation in setOf("model", "reasoning")) { "Conversation change was not confirmed." }
                require(nativeReplayNumber(result.opt("revision"))?.let { it >= revision } == true &&
                    nativeReplayNumber(result.opt("execution_generation"))?.let { it >= generation } == true) { "Conversation change was not confirmed." }
                c.nativeMutationApplied(lease, result)
            }
        }
        return result
    }
    internal suspend fun setNativeWorkspace(lease: NativeTurnLease, workspace: String, expectedCwd: String? = null,
        expectedRevision: Long? = null, expectedGeneration: Long? = null): JSONObject {
        if (!lease.authority) return c.nativeRpc("session.cwd.set", json("session_id" to lease.binding.runtimeSessionId, "cwd" to workspace))
        val payload = json("cwd" to workspace)
        val result = if (expectedCwd == null) canonicalMutation(lease, "workspace", payload) else {
            val snapshot = canonicalSnapshot(lease)
            require(sameNativeFolder(snapshot.optJSONObject("info")?.string("cwd").orEmpty(), expectedCwd) &&
                (expectedRevision == null || nativeReplayNumber(snapshot.opt("revision")) == expectedRevision) &&
                (expectedGeneration == null || nativeReplayNumber(snapshot.opt("execution_generation")) == expectedGeneration)) { "The chat moved again." }
            canonicalMutation(lease, snapshot, "workspace", payload)
        }
        require(result.string("cwd").isNotBlank()) { "Workspace change was not confirmed." }
        return result
    }
    /** Row 238: the folder Hermes restores this chat's files into, asked now: `info.cwd` and rollback.restore read the same policy. The older gateway never offers a restore here. */
    internal suspend fun restoreFolder(stored: String): String =
        canonicalSnapshot(c.nativeTurnLease(stored, c.nativeSession(stored, omitMessages = true).runtimeSessionId)).optJSONObject("info")?.string("cwd").orEmpty()
    /** The plugin's owner-only store write, the same flag `hermes sessions pin|unpin` sets. */
    private suspend fun legacyPin(sessionId: String, pinned: Boolean): JSONObject =
        c.nativeRequest(LEGACY_SESSION_PIN_PATH, "POST",
            json("session_id" to sessionId, "pinned" to pinned, "profile" to c.auth.profile)).also {
            require(it.string("session_id") == sessionId && it.opt("pinned") == pinned) { "Pin change was not confirmed. Refresh before trying again." }
        }
    /** What Hermes holds now: the first open prompt (null = none) and the ones behind it, oldest first. */
    private fun pendingPrompts(prompts: List<JSONObject>): JSONObject =
        json("pending" to prompts.firstOrNull(), "waiting" to JSONArray().apply { prompts.drop(1).forEach { put(it) } })

    private fun openPromptRequests(snapshot: JSONObject, kind: String, runtime: String) =
        snapshot.rows("open_requests").filter { it.string("method") == kind && it.string("id").isNotBlank() &&
            it.optJSONObject("params")?.string("session_id") == runtime }

    private fun listedPrompts(snapshot: JSONObject, kind: String, runtime: String): JSONObject {
        val key = "${kind}_id"
        // Hermes' restored question carries only the seconds left in its old deadline; count it down from when the phone receives it.
        val canonical = canonicalPrompts(snapshot, kind).map { row ->
            val seconds = if (row.opt("restored") == true && row.opt("remaining_s") is Number) row.optDouble("remaining_s").takeIf { it.isFinite() } else null
            val prompt = if (seconds != null) row.copy().put("timeout_s", seconds.coerceAtLeast(0.001)) else row
            prompt.copy().put(key, prompt.getString("prompt_id"))
        }
        val requests = openPromptRequests(snapshot, kind, runtime).mapNotNull { frame ->
            val params = frame.getJSONObject("params")
            val id = if (kind == "approval") params.string("request_id") else frame.string("id")
            id.takeIf(String::isNotBlank)?.let { params.copy().put(key, it).put("id", frame.get("id")).put("_wire_id", frame.get("id")) }
        }
        return pendingPrompts((canonical + requests).distinctBy { it.string(key) })
    }

    /** A card uses the session/generation on which Hermes asked it. Callers may share the stream
     * socket; this operation neither owns that socket nor waits on the client's page-read mutex. */
    internal suspend fun answerPrompt(kind: String, d: JSONObject, retry: Boolean = false, onBoundLink: Boolean = false): JSONObject {
        require(kind in setOf("clarify", "approval"))
        val session = d.getString("session_id")
        require(session.isNotBlank() && d.string("scope_key") == c.scope.session(session).key) { "Reopen this request in its original conversation." }
        val id = d.getString("${kind}_id")
        require(id.isNotBlank())
        val lease = if (onBoundLink) c.nativeTurnLease(session) else {
            val attached = c.nativeSession(session)
            c.nativeTurnLease(session, attached.runtimeSessionId)
        }
        val target = lease.binding
        val runtime = target.runtimeSessionId
        if (retry && (!lease.authority || d.has("_wire_id"))) {
            val outstanding = wireRequests(lease, kind) ?: return json("status" to "unconfirmed", "prompt_id" to id)
            val open = outstanding.singleOrNull { frame ->
                (if (kind == "approval") frame.getJSONObject("params").string("request_id") else frame.string("id")) == id
            } ?: return json("status" to "already_resolved", "prompt_id" to id)
            return verifyWireAnswer(lease, kind, id, lease.gateway.answerReplayedPrompt(lease, open, kind, id, d))
        }
        if (d.has("_wire_id") || !lease.authority) {
            try {
                val result = c.nativeAnswerServerRequest(kind, id, runtime, d)
                return verifyWireAnswer(lease, kind, id, result)
            } catch (missing: NativeRequestEnded) {
                if (!lease.authority) {
                    val fresh = c.nativeRpc("session.resume", json("session_id" to session, "omit_messages" to true, "close_on_disconnect" to false))
                    require(nativeSessionBinding(c.scope, fresh) == target) { "Conversation identity changed. Refresh before continuing." }
                    val open = openPromptRequests(fresh, kind, runtime).singleOrNull { it.string("id") == d.string("_wire_id") } ?: throw missing
                    return verifyWireAnswer(lease, kind, id, lease.gateway.answerReplayedPrompt(lease, open, kind, id, d))
                }
            }
        }
        val direct = d.string("prompt_id") == id && nativeReplayNumber(d.opt("execution_generation"))?.let { it >= 0 } == true
        val restored = kind == "clarify" && d.opt("_restored") == true
        val snapshot = if (direct && !restored) null else canonicalSnapshot(lease)
        val prompt = if (direct) d else snapshot?.let { canonicalPrompts(it, kind).singleOrNull { row -> row.string("prompt_id") == id } }
        if (prompt != null) {
            val params = json("session_id" to runtime, "prompt_id" to id, "execution_generation" to prompt.getLong("execution_generation"))
            if (kind == "approval") {
                require(d.opt("choice") is String && d.string("choice") in prompt.optJSONArray("choices")?.strings().orEmpty() && !d.optBoolean("all")) { "Choose an approval Hermes offered for this request." }
                params.put("choice", d.getString("choice"))
                val jobs = prompt.optJSONArray("jobs")?.objects().orEmpty()
                if (jobs.isNotEmpty() && d.getString("choice") != "deny") {
                    params.put("include", JSONArray(jobs.map { it.getInt("index") }))
                }
            } else {
                require(d.opt("response") is String) { "Answer this request before continuing." }
                params.put("answer", d.getString("response"))
            }
            val result = c.nativeTurnRpc(lease, "$kind.respond", params)
            require(result.string("prompt_id") == id && result.string("status") in setOf("resolved", "already_resolved")) { "The request response was not confirmed. Refresh before continuing." }
            if (restored && snapshot != null && restoredQuestionOpen(snapshot) && !restoredQuestionOpen(snapshot, otherThan = id)) {
                try {
                    c.closeLostTurns(lease, snapshot, LostTurnClose.Decided)
                    result.put("_lost_closed", true)
                } catch (e: CancellationException) { throw e } catch (_: Exception) { /* next open retries silently */ }
            }
            return result
        }
        return try {
            verifyWireAnswer(lease, kind, id, c.nativeAnswerServerRequest(kind, id, runtime, d))
        } catch (e: NativeRequestEnded) {
            val open = openPromptRequests(requireNotNull(snapshot), kind, runtime).singleOrNull { frame ->
                (if (kind == "approval") frame.getJSONObject("params").string("request_id") else frame.string("id")) == id
            }
            if (open == null) json("status" to if (snapshot.optJSONArray("open_requests") == null) "unconfirmed" else "ended", "prompt_id" to id)
            else verifyWireAnswer(lease, kind, id, lease.gateway.answerReplayedPrompt(lease, open, kind, id, d))
        }
    }

    private suspend fun wireRequests(lease: NativeTurnLease, kind: String): List<JSONObject>? {
        val runtime = lease.binding.runtimeSessionId
        val bound = c.nativeSessionSnapshot()
        val params = json("session_id" to runtime, "last_seen" to bound.optLong("last_sequence").coerceAtLeast(0))
        if (lease.authority && bound.string("replay_epoch").isNotBlank()) params.put("replay_epoch", bound.string("replay_epoch"))
        val snapshot = c.nativeTurnRpc(lease, "session.events.since", params)
        if (snapshot.optJSONArray("open_requests") == null) return null
        return openPromptRequests(snapshot, kind, runtime)
    }

    private suspend fun verifyWireAnswer(lease: NativeTurnLease, kind: String, id: String, sent: JSONObject): JSONObject {
        val outstanding = wireRequests(lease, kind) ?: return sent.put("status", "unconfirmed")
        if (outstanding.any {
                (if (kind == "approval") it.getJSONObject("params").string("request_id") else it.string("id")) == id
            }) throw java.io.IOException("Your answer didn't go. Try again.")
        return sent
    }
    private fun canonicalPrompts(snapshot: JSONObject, kind: String): List<JSONObject> {
        val array = snapshot.optJSONArray("prompts") ?: error("Refresh this chat first.")
        val rows = snapshot.rows("prompts")
        val generation = nativeReplayNumber(snapshot.opt("execution_generation"))?.takeIf { it >= 0 }
        val lost = snapshot.rows("pending").filter { it.string("status") == "unknown" }
            .mapNotNull { nativeReplayNumber(it.opt("execution_generation")) }.toSet()
        require(rows.size == array.length() && generation != null) { "Request status could not be confirmed." }
        return rows.filter { it.string("kind") == kind }.also { prompts ->
            require(prompts.all { prompt ->
                val restored = prompt.opt("restored") == true
                val promptGeneration = nativeReplayNumber(prompt.opt("execution_generation"))
                prompt.opt("prompt_id") is String && prompt.string("prompt_id").isNotBlank() &&
                    (promptGeneration == generation || restored && promptGeneration in lost)
            } && prompts.map { it.string("prompt_id") }.distinct().size == prompts.size) { "The active request changed. Refresh before answering." }
        }
    }
    private suspend fun dispatch(path: String, q: Map<String, String>, method: String, body: JSONObject?, maxBytes: Int): JSONObject {
        require(q["profile"] == null || q["profile"] == c.auth.profile) { "Native request belongs to another profile" }
        require(body?.has("profile") != true || body.string("profile") == c.auth.profile) { "Native request belongs to another profile" }
        if (path.startsWith("/api/crons")) return dev.hermes.android.tasks.NativeSchedules(c).call(path, q, method, body)
        val d = body ?: JSONObject(q)
        if (path == "/api/projects" || path.startsWith("/api/projects/")) return NativeProjects(c).call(path, method, d)
        fun sid() = d.string("session_id")
        suspend fun binding(): NativeSessionBinding { require(sid().isNotBlank()) { "Choose a native conversation first" }; return c.nativeSession(sid()) }
        when (path) {
            "/api/mobile/bootstrap" -> return c.bootstrap()
            "/api/commands", "/api/commands/catalog" -> {
                val shared = c.nativeSessionAuthority()
                val params = JSONObject()
                if (shared && sid().isNotBlank()) params.put("session_id", sid())
                val result = c.nativeRpc("commands.catalog", params)
                return json("commands" to nativeCatalogCommands(result, shared), "categories" to (result.optJSONArray("categories") ?: JSONArray()),
                    "available" to true, "warning" to result.string("warning"), "session_id" to params.string("session_id"), "shared" to shared)
            }
            "/api/commands/exec" -> {
                val name = d.getString("name").removePrefix("/").lowercase()
                val argument = d.string("argument").trim()
                require(!chatCommandChangesProfile(name, argument)) { chatCommandProfileNotice(name) }
                require(name != "yolo") { "Use Approvals next to the message box." }
                if (name == "model") {
                    val (model, provider) = chatModelChoice(argument)
                    return dispatch("/api/session/update", emptyMap(), "POST", json("session_id" to sid(), "model" to model, "model_provider" to provider), maxBytes).put("type", "local").put("output", "")
                }
                if (name == "fast") {
                    require(argument in setOf("normal", "fast", "auto", "cold", "ultrafast")) { "Use the chat's settings picker for this choice." }
                    val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                    val params = json("session_id" to b.runtimeSessionId, "key" to name, "value" to argument).apply { if (!lease.authority) put("scope", "session") }
                    val result = c.nativeTurnRpc(lease, "config.set", params)
                    require(result.string("value").isNotBlank()) { "The chat setting was not confirmed." }
                    return result.put("type", "local").put("output", "")
                }
                // Hermes' own clients run a typed command with slash.exec (apps/desktop .../use-prompt-actions/slash.ts:521, acp_adapter/gateway_commands.py:89), which a
                // shared gateway answers exactly as command.dispatch (gateway/session_controls.py:441-447). Without one, slash.exec would run a command Hermes' clients
                // run themselves (/new, /branch, /bg …, desktop slash.ts:649-1217) in a separate slash worker, not this chat (tui_gateway/methods_tools.py:1070-1098).
                val session = binding().runtimeSessionId
                val shared = try { c.nativeSessionAuthority() } catch (e: CancellationException) { throw e } catch (e: Exception) { false }
                if (shared && name == "goal" && clearsGoal(argument))
                    return c.nativeRpc("session.control", json("session_id" to session, "action" to "goal.clear"))
                return if (shared) c.nativeRpc("slash.exec", json("session_id" to session, "command" to listOf(name, argument).filter(String::isNotBlank).joinToString(" ")))
                else c.nativeRpc("command.dispatch", json("session_id" to session, "name" to name, "arg" to argument))
            }
            // What Hermes starts a new chat with in this profile, for the composer of a chat with no messages yet.
            "/api/profile/defaults" -> {
                val (models, reasoning) = coroutineScope {
                    val reasoning = async { c.nativeRpc("config.get", json("key" to "reasoning")) }
                    modelOptionsRead.withLock { c.nativeGet("/api/model/options", mapOf("profile" to c.auth.profile, "include_unconfigured" to "false")) } to reasoning.await()
                }
                require(models.opt("model") is String && reasoning.opt("value") is String && reasoning.string("value").isNotBlank()) { "Profile defaults are unavailable. Refresh and try again." }
                return json("profile" to c.auth.profile, "scope_key" to c.scope.key, "session_id" to sid(), "model" to models.string("model"), "reasoning_effort" to reasoning.string("value"))
            }
            "/api/profile/approval-mode" -> {
                require(method in setOf("GET", "POST")) { "Unsupported profile approval operation" }
                if (method == "POST") {
                    require(d.keys().asSequence().all { it in setOf("mode", "scope_key") } && d.string("scope_key") == c.scope.key && d.string("mode") in setOf("manual", "smart")) { "Choose Manual or Auto in this profile's Settings." }
                    val applied = c.nativeRpc("config.set", json("key" to "approvals.mode", "value" to d.getString("mode")))
                    require(applied.string("value") == d.string("mode")) { "Approval change was not confirmed. Refresh and try again." }
                }
                val result = c.nativeRpc("config.get", json("key" to "approvals.mode"))
                require(result.string("value") in nativeApprovalModes && (method == "GET" || result.string("value") == d.string("mode"))) { "Approval change was not confirmed. Refresh and try again." }
                return result.put("scope_key", c.scope.key)
            }
            "/api/profile/switch" -> {
                val name = d.getString("name")
                val profiles = c.nativeGet("/api/profiles").rows("profiles")
                require(profiles.any { it.string("name") == name }) { "Native profile does not exist" }
                c.bindProfile(name)
                return json("ok" to true, "profile" to name)
            }
            "/api/sessions", "/api/sessions/search" -> return sessionIndex(archived = q["include_archived"] == "1", query = q["q"].orEmpty(), threads = q["view"] == "threads", hidden = q["hidden_sources"].orEmpty(), order = q["order"].orEmpty(), since = q["since"]?.toLongOrNull(), pages = q["pages"]?.toIntOrNull() ?: 1, titlesOnly = q["titles_only"] == "1", ifNoneMatch = q["if_none_match"])
            "/api/sessions/bulk-delete" -> {
                // Row 237: Clean up History. Hermes' own route (web_routers/sessions.py:587): POST takes {ids, profile?},
                // at most 500 ids, and answers {ok, deleted, skipped_active}. Unknown ids are skipped; skipped_active rows stay listed.
                require(method == "POST") { "Bulk delete is a POST" }
                val ids = d.optJSONArray("ids") ?: throw IllegalArgumentException("Choose chats to clear")
                require(ids.length() in 1..500) { "Bulk delete takes between 1 and 500 ids" }
                val idList = (0 until ids.length()).map { ids.optString(it) }.filter(String::isNotBlank)
                require(idList.isNotEmpty() && idList.all { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}")) }) { "Choose chats to clear" }
                val payload = json("ids" to JSONArray(idList)).apply {
                    if (d.string("profile").isNotBlank()) put("profile", d.string("profile"))
                }
                return c.nativeRequest("/api/sessions/bulk-delete", "POST", payload).also {
                    require(it.optBoolean("ok") == true && it.opt("deleted") is Number) { "Clear was not confirmed. Refresh before trying again." }
                }
            }
            "/api/session/new", "/api/beacon/open" -> {
                val canonical = c.nativeSessionAuthority()
                val params = nativeCreateParams(d, canonical)
                if (!canonical && d.string("project_id").isNotBlank()) require(d.string("workspace").isNotBlank()) { "Link a computer folder first." }
                // A Hermes with session authority stores a chat only under its own surfaces (the thread source is refused), so a thread there is made as a
                // titled chat and marked as a thread on this phone and in the plugin; anywhere else it keeps its source as before.
                val markThread = params.string("source") == BEACON_THREAD_SOURCE && canonical
                if (markThread) params.remove("source")
                if (params.has("ignore_rules")) params.put("toolsets", privateToolsets(c))
                val b = try { c.nativeCreate(params) } catch (e: ApiFailure) {
                    if (params.has("project_id") && createRefusedField(e, "project_id")) {
                        require(d.string("workspace").isNotBlank()) { "Link a computer folder first." }
                        params.remove("project_id")
                        c.nativeCreate(params)
                    } else if (params.has("toolsets") && createRefusedField(e, "toolsets")) {
                        // A server or plugin went since the list was read. Once more with the list of now; a second refusal is no private chat.
                        c.nativeCreate(params.put("toolsets", privateToolsets(c, fresh = true)))
                    } else throw e
                }
                require(b.storedSessionId.isNotBlank()) { "Native session has no durable identity yet; submit the first prompt before saving selection" }
                if (params.has("project_id")) {
                    val row = c.nativeGet("/api/sessions/${b.storedSessionId}", mapOf("profile" to c.auth.profile))
                    require(sessionRowId(row) == b.storedSessionId && row.string("profile", c.auth.profile) == c.auth.profile &&
                        row.string("project_id") == params.string("project_id")) { "Couldn't confirm the folder. Try again." }
                }
                if (markThread) markAsThread(b.storedSessionId)
                val cappedEffort = if (path == "/api/beacon/open") capAssistantEffort(b.runtimeSessionId) else null
                return sessionProjection(c.nativeSessionSnapshot().put("messages", JSONArray()).put("acknowledged_shell", true), b).put("profile", c.auth.profile).apply {
                    // The composer shows the effort this chat really got.
                    cappedEffort?.let { put("reasoning_effort", it) }
                    // Hermes holds a create title until the first turn; show it (and the thread lane) from the start.
                    if (string("title").isBlank() && params.string("title").isNotBlank()) put("title", params.string("title"))
                    if (markThread || params.string("source") == BEACON_THREAD_SOURCE) put("source", BEACON_THREAD_SOURCE)
                }
            }
            "/api/session" -> {
                require(sid().matches(storedSessionId)) { "Choose a native conversation first" }
                return passiveHistory(sid()).also {
                    if (sid() in ThreadMarks.ids(c.scope)) it.put("source", BEACON_THREAD_SOURCE)
                }
            }
            "/api/chat/start", "/api/chat/steer" -> {
                require(path != "/api/chat/steer" || d.rows("attachments").isEmpty()) { "Guide accepts text only" }
                val steer = path == "/api/chat/steer"
                val lease = try {
                    // The reply collector has its own client and replay cursor. This socket needs only the binding.
                    require(sid().isNotBlank()) { "Choose a native conversation first" }
                    val b = if (steer) null else c.nativeSession(sid(), omitMessages = true)
                    c.nativeTurnLease(sid(), if (steer) d.string("runtime_session_id").takeIf(String::isNotBlank)
                        ?: throw NativeTurnNotSent("The running conversation is no longer available") else b?.runtimeSessionId)
                } catch (e: Throwable) {
                    if (e is CancellationException || e is NativeTurnNotSent) throw e
                    if (!steer) throw PromptBindFailed(e)
                    throw NativeTurnNotSent("Couldn't open the chat. Your message is kept.", e)
                }
                val bound = lease.binding
                if (bound.scope != c.scope || bound.storedSessionId != sid()) throw NativeTurnNotSent("Conversation identity changed")
                val refs = mutableListOf<String>()
                val receipts = JSONArray()
                val queuedPaths = mutableListOf<String>()
                val canonicalAttachments = JSONArray()
                val stagedPayload = JSONArray()
                var promptAttempted = false
                try {
                if (!steer && !lease.authority && d.optBoolean("queued_model_snapshot") && d.string("model").isNotBlank()) {
                    // steer-129 part 5: the app's own socket stays bound across requests, so its bind-time snapshot can predate a model change; it reads the chat afresh.
                    val current = if (c.ownsChatConnection) c.nativeTurnRpc(lease, "session.resume", json("session_id" to lease.binding.runtimeSessionId, "omit_messages" to true))
                        else c.nativeSessionSnapshot()
                    val info = current.optJSONObject("info") ?: JSONObject()
                    val model = info.string("model")
                    val provider = info.string("provider")
                    if (model != d.string("model") || d.string("model_provider").isNotBlank() && provider != d.string("model_provider"))
                        throw NativeTurnNotSent("The model changed. Pick this message's model to send it.")
                }
                // Every staging frame of a chat with session authority passes the Beacon plugin's relay (Hermes serves its staged upload route to its own
                // webapp only, hermes_cli/web_server_surface.py: browser_files). Connections that acknowledge pieces stream kept files and old inline
                // picks a piece at a time. Single-frame and legacy routes prepare their base64 here, after the queue claim.
                // CHATQA-121 follow-up 5: asked again under the same identity, the payload is the first one's: its staged attachments, never staged again.
                val resubmit = !steer && d.optBoolean("resubmit")
                if (resubmit) {
                    if (!lease.authority) throw NativeTurnNotSent("This Hermes is not asked again.")
                    val staged = d.optJSONArray("staged_attachments") ?: JSONArray()
                    if (staged.length() != d.rows("attachments").size) throw NativeTurnNotSent("This send's attachments are not saved.")
                    for (index in 0 until staged.length()) {
                        val part = staged.getJSONObject(index)
                        if (part.has("ref_text")) refs.add(part.getString("ref_text")) else canonicalAttachments.put(part)
                    }
                }
                // Chat join: a resubmit stages nothing, so there is no file to check either.
                val pieces = lease.authority && lease.attachLimits.pieces
                if (!resubmit && lease.authority && roomForPictures(d.rows("attachments")) < 0) throw AttachmentRefused("", TOO_MANY_PICTURES_LINE)
                val files = if (resubmit) emptyList() else withContext(Dispatchers.IO) {
                    d.rows("attachments").map { item ->
                        val name = item.string("name").ifBlank { "Attachment" }
                        val mime = item.string("mime")
                        val kept = ChatAttachmentStore.file(item, bound.scope.session(bound.storedSessionId))
                        if (item.optBoolean("staged_file") && kept == null) throw NativeTurnNotSent(KEPT_ATTACHMENT_MISSING)
                        val wireName = imageStagingName(name, mime)
                        val limit = if (lease.authority) attachmentLimitBytes(lease.attachLimits, wireName, mime) else textFrameFileBytes(name, mime)
                        fun tooLarge() = AttachmentRefused(name, ATTACHMENT_TOO_LARGE_LINE, limitMb = megabytes(limit))
                        val data = when {
                            kept == null -> item.string("staged_base64")
                            pieces -> {
                                if (kept.length() > limit) throw tooLarge()
                                ""
                            }
                            else -> {
                                val size = kept.length()
                                val maxEncoded = if (lease.authority) CANONICAL_RELAY_FRAME_BYTES else MAX_PROJECTION_BYTES
                                if (!item.has(INLINE_RECEIPT_BYTES) || base64Length(size) > maxEncoded) throw tooLarge()
                                try {
                                    val bytes = ByteArray(size.toInt())
                                    kept.inputStream().use { input ->
                                        if (readUpTo(input, bytes) != bytes.size || input.read() != -1) throw NativeTurnNotSent(KEPT_ATTACHMENT_MISSING)
                                    }
                                    java.util.Base64.getEncoder().encodeToString(bytes)
                                } catch (e: NativeTurnNotSent) { throw e }
                                catch (e: IOException) { throw NativeTurnNotSent(KEPT_ATTACHMENT_MISSING, e) }
                            }
                        }
                        if (lease.authority && (kept == null || !pieces) && !fitsCanonicalFrame(data, wireName, mime)) throw tooLarge()
                        Triple(item, kept, data)
                    }
                }
                suspend fun stageAttachment(attachment: JSONObject, kept: java.io.File?, data: String): StagedAttachment {
                    require(attachment.string("scope_key") == c.scope.session(bound.storedSessionId).key) { "Attachment belongs to another conversation" }
                    val mime = attachment.string("mime")
                    var ref: String? = null
                    var canonical: JSONObject? = null
                    var stagedPart: JSONObject? = null
                    var queued: String? = null
                    val receipt: JSONObject
                    if (lease.authority && mime in canonicalImageSuffix) {
                        val name = attachment.string("name").ifBlank { "Attachment" }
                        val filename = imageStagingName(name, mime)
                        val staged = try {
                            if (pieces) c.nativeTurnRpc(lease, "image.attach_bytes", json("session_id" to bound.runtimeSessionId,
                                "filename" to filename), InlineFile(kept, "content_base64", "", if (kept == null) data else null, progressKey = UploadProgressStore.key(attachment.string("scope_key"), attachment.string("id"))))
                            else c.nativeTurnRpc(lease, "image.attach_bytes", json("session_id" to bound.runtimeSessionId,
                                "content_base64" to data, "filename" to filename))
                        } catch (e: ApiFailure) {
                            if (e.status == -32601 || e.status == 4001 && e.message == "invalid_params")
                                throw AttachmentRefused(name, ATTACHMENT_REFUSED_LINE, e)
                            throw e
                        }
                        require(staged.optBoolean("attached") && staged.string("path").isNotBlank()) { "Native image staging was not confirmed" }
                        if (staged.string("mime") != mime) throw AttachmentRefused(name, ATTACHMENT_REFUSED_LINE)
                        canonical = json("path" to staged.string("path"), "mime" to staged.string("mime"))
                        stagedPart = canonical
                        receipt = staged
                    } else if (lease.authority) {
                        // Any other file is staged as Hermes' own Desktop does (gateway/session_ancillary.attach_file, since 5551a2c342): file.attach with
                        // the bytes, and its @file: reference travels in the text of the submit, as on a chat without session authority.
                        val name = attachment.string("name").ifBlank { "Attachment" }
                        val type = mime.ifBlank { "application/octet-stream" }
                        val staged = try {
                            if (pieces) c.nativeTurnRpc(lease, "file.attach", json("session_id" to bound.runtimeSessionId, "name" to name),
                                InlineFile(kept, "data_url", "data:$type;base64,", if (kept == null) data else null, progressKey = UploadProgressStore.key(attachment.string("scope_key"), attachment.string("id"))))
                            else c.nativeTurnRpc(lease, "file.attach", json("session_id" to bound.runtimeSessionId, "data_url" to "data:$type;base64,$data", "name" to name))
                        }
                        catch (e: ApiFailure) { if (hermesRefusesFile(e)) throw AttachmentRefused(name, ATTACHMENT_REFUSED_LINE, e) else throw e }
                        val stagedRef = staged.string("ref_text")
                        require(staged.optBoolean("attached") && stagedRef.startsWith("@file:") && stagedRef.length <= 2048 && stagedRef.none { it == '\n' || it == '\r' || it == '\u0000' }) { "Native file staging was not confirmed" }
                        ref = stagedRef
                        stagedPart = json("ref_text" to stagedRef)
                        receipt = staged
                    } else if (mime.startsWith("image/")) {
                        require(attachment.getString("id").matches(Regex("[a-fA-F0-9-]{36}")) && validUploadName(attachment.getString("name"))) { "This staged attachment has an invalid filename or identity. Rename it without quotes, slashes, dollar signs, percent signs or control characters, then attach it again." }
                        val uploadPath = workspacePath(bound.storedSessionId, ".beacon-attachments/${attachment.getString("id")}-${attachment.getString("name")}")
                        c.nativeRequest("/api/files/upload", "POST", json("path" to uploadPath, "data_url" to "data:$mime;base64,$data", "overwrite" to true))
                        queued = uploadPath
                        receipt = try {
                            c.nativeTurnRpc(lease, "image.attach", json("session_id" to bound.runtimeSessionId, "path" to "\"$uploadPath\""))
                        } catch (e: ApiFailure) {
                            if (e.status == 4016 && (e.detail.startsWith("unsupported image: ") || e.detail.startsWith("unsupported image extension: "))) {
                                throw AttachmentRefused(attachment.getString("name"), ATTACHMENT_REFUSED_LINE, e)
                            }
                            throw e
                        }
                    } else receipt = c.nativeTurnRpc(lease, "file.attach", json("session_id" to bound.runtimeSessionId, "data_url" to "data:$mime;base64,$data", "name" to attachment.string("name")))
                    require(receipt.optBoolean("attached")) { "Native attachment was not accepted" }
                    if (!lease.authority) receipt.string("path").takeIf { it.isNotBlank() && mime.startsWith("image/") }?.let { queued = it }
                    if (!lease.authority) receipt.string("ref_text").takeIf { it.isNotBlank() }?.let { ref = it }
                    return StagedAttachment(ref, canonical, stagedPart, receipt.copy().put("id", attachment.string("id")).put("name", attachment.string("name")).put("mime", mime), queued)
                }

                suspend fun stage(attachment: JSONObject, kept: java.io.File?, data: String): StagedAttachment =
                    trackUpload(UploadProgressStore.key(attachment.string("scope_key"), attachment.string("id"))) { stageAttachment(attachment, kept, data) }

                // A plugin that takes a message's files together gets its own number of slots; an older one keeps the one-at-a-time order.
                suspend fun stageFiles(): List<StagedAttachment> = if (files.size <= 1 || !lease.authority || lease.attachLimits.parallel <= 1) {
                    files.map { stage(it.first, it.second, it.third) }
                } else coroutineScope {
                    files.mapIndexed { index, file -> async { index to stage(file.first, file.second, file.third) } }.awaitAll()
                        .sortedBy { it.first }.map { it.second }
                }
                val staged = stoppableUpload(d.string("client_request_id")) { stageFiles() }
                // Receipts, references and staged parts keep the order the files were picked in whatever order they finished.
                for (part in staged) {
                    part.ref?.let(refs::add)
                    part.canonical?.let(canonicalAttachments::put)
                    part.staged?.let(stagedPayload::put)
                    receipts.put(part.receipt)
                    part.queuedPath?.let(queuedPaths::add)
                }
                val text = (listOf(d.string("message", d.string("text"))) + refs).joinToString("\n")
                val params = json("session_id" to bound.runtimeSessionId, "text" to text)
                if (!steer && d.optBoolean("queued_model_snapshot")) params.put("queued", true)
                if (!steer && lease.authority) {
                    val submission = d.string("client_request_id").takeIf(String::isNotBlank) ?: throw NativeTurnNotSent("A saved submission identity is required")
                    params.put("submission_id", submission)
                    d.string("goal_resume").takeIf(String::isNotEmpty)?.let { params.put("goal_resume", it) }
                    if (canonicalAttachments.length() > 0) params.put("attachments", canonicalAttachments)
                    if (d.optBoolean("queued_model_snapshot") && d.string("model").isNotBlank()) params.put("model_override", json("model" to d.string("model")).apply {
                        d.string("model_provider").takeIf(String::isNotBlank)?.let { put("provider", it) }
                    })
                }
                if (!steer) beforeSubmit?.invoke(lease.authority, stagedPayload)
                promptAttempted = true
                // steer-129 part 4 (delta3 MUST 3): the turn the chat showed at the steer's tap, as its frames named it.
                val intended = d.string("intended_admission_id").takeIf { steer && it.isNotBlank() }?.let { a -> (d.opt("intended_generation") as? Number)?.toLong()?.let { a to it } }
                // Read before the prompt goes out, with no request: the reply's first link starts there ([NativeGateway.position]).
                val from = if (steer || !lease.authority) "" else c.nativePosition(d.optLong("page_read_at"))
                val result = c.nativeTurnRpc(lease, if (steer) "session.steer" else "prompt.submit", params, intended = intended)
                val rowId = result.opt("user_row_id")
                require(rowId == null || rowId == JSONObject.NULL || rowId is Number && rowId.toLong() > 0) { "Native row identity is not confirmed" }
                if (steer) {
                    // A typed stop phrase is how a steer ends a speaking turn: Hermes answers `voice_stopped`, not a steer outcome, and
                    // sends no row (gateway/session_controls.py:1099-1188, gateway/session_busy_controls.py:350-355). The words were taken.
                    val stopped = result.optBoolean("voice_stopped")
                    require(stopped || result.string("status") in setOf("queued", "rejected")) { "The guidance outcome is unknown" }
                    if (!stopped) result.put("safe_to_queue", result.string("status") == "rejected" && (!lease.authority || result.opt("delivered") == false))
                } else if (lease.authority) {
                    require(result.optJSONObject("ref")?.string("session_id") == bound.runtimeSessionId && result.string("admission_id").isNotBlank() &&
                        result.string("status") in setOf("queued", "started", "unknown", "terminal")) { "Native admission identity is not confirmed" }
                } else require(result.string("status") in setOf("streaming", "queued")) { "Native prompt outcome is unknown" }
                return result.put("accepted", result.string("status") in setOf("streaming", "queued", "started", "terminal"))
                    .put("session_id", bound.storedSessionId).put("stream_id", bound.runtimeSessionId).put("attachment_receipts", receipts).put("replay_from", from)
                } catch (error: Throwable) {
                    if (!promptAttempted || error is NativeTurnNotSent || requestNeverSent(error)) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                        for (queuedPath in queuedPaths.distinct()) runCatching { c.nativeTurnRpc(lease, "image.detach", json("session_id" to bound.runtimeSessionId, "path" to queuedPath)) }
                    }
                    if (!promptAttempted && error !is CancellationException && error !is NativeTurnNotSent) throw NativeTurnNotSent("Not sent. Your draft is kept.", error)
                    // The older gateway answers 4001 (no such chat), 4002 (text) and 4010 (agent) before the reply gets the words (tui_gateway _correction_method).
                    if (steer && error is ApiFailure && ((!lease.authority && error.status in setOf(4001, 4002, 4010)) ||
                            (lease.authority && error.detail in setOf("unsupported_control", "execution_not_ready", "stale_generation"))))
                        throw NativeTurnNotSent("Couldn't change the reply. Your message is kept.", error)
                    // Follow-up 5: the answer was lost (the prompt may have reached Hermes): its staged attachments go with it, so asking again re-sends them unchanged.
                    if (!steer && lease.authority && promptAttempted && generateSequence(error) { it.cause }.take(8).any { it.message == NATIVE_OUTCOME_UNKNOWN })
                        throw NativeSubmitUnknown(stagedPayload, error)
                    throw error
                }
            }
            "/api/chat/cancel" -> {
                val runtime = d.string("stream_id").ifBlank { require(sid().isNotBlank()) { "Choose a native session before stopping" }; binding().runtimeSessionId }
                if (!c.nativeSessionAuthority()) return c.nativeRpc("session.interrupt", json("session_id" to runtime))
                val b = c.nativeSession(sid().ifBlank { runtime })
                val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                require(b.runtimeSessionId == runtime) { "The active reply changed. Refresh before stopping." }
                val snapshot = canonicalSnapshot(lease)
                // Row 494: a Stop meant for one message's reply never stops the next one under the same id.
                val meant = d.string("execution_generation")
                require(meant.isEmpty() || !snapshot.has("execution_generation") || nativeReplayNumber(snapshot.opt("execution_generation"))?.toString() == meant) { "The active reply changed. Refresh before stopping." }
                // Stop on a reply Hermes lost in a restart: nothing runs to interrupt. Alone, it is closed. With messages waiting behind it (in Hermes' queue,
                // or on the phone: `waiting`), Stop never starts the next one; the owner gets the restart line's choice instead.
                if (snapshot.opt("running") != true && snapshot.rows("pending").any { it.string("status") == "unknown" }) {
                    if (d.string("waiting") == "1" || lostTurnWithWaiting(snapshot)) return json("stopped" to "lost_waiting", "session_id" to b.storedSessionId)
                    if (c.closeLostTurns(lease, snapshot, LostTurnClose.Decided) > 0) return json("stopped" to "lost_turn", "session_id" to b.storedSessionId)
                }
                val generation = nativeReplayNumber(snapshot.opt("execution_generation"))?.takeIf { it >= 0 }
                require(snapshot.opt("running") == true && generation != null) { "The active reply could not be confirmed." }
                val result = c.nativeTurnRpc(lease, "session.interrupt", json("session_id" to runtime, "execution_generation" to generation, "hold_queue" to false))
                val ref = result.optJSONObject("ref")
                val profile = snapshot.optJSONObject("info")?.string("profile_id").orEmpty()
                require(ref?.string("session_id") == b.runtimeSessionId && (profile.isBlank() || ref?.string("profile_id") == profile) &&
                    nativeReplayNumber(result.opt("execution_generation")) == generation) { "Couldn't confirm the stop. Refresh and try again." }
                return result
            }
            "/api/approval/pending" -> {
                val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                if (lease.authority) return listedPrompts(canonicalSnapshot(lease), "approval", b.runtimeSessionId)
                val result = c.nativeRpc("approval.pending", json("session_id" to b.runtimeSessionId))
                return pendingPrompts(result.rows("approvals").map { it.copy().put("approval_id", it.string("request_id")) })
            }
            "/api/clarify/pending" -> {
                val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                if (lease.authority) return listedPrompts(canonicalSnapshot(lease), "clarify", b.runtimeSessionId)
                val result = c.nativeRpc("session.resume", json("session_id" to b.storedSessionId, "omit_messages" to true, "close_on_disconnect" to false))
                val requests = result.rows("open_requests")
                return pendingPrompts(requests.filter { it.string("method").contains("clarify") }.map { (it.optJSONObject("params") ?: it).copy().put("clarify_id", it.string("id")) })
            }
            "/api/approval/mode" -> {
                require(method in setOf("GET", "POST")) { "Unsupported approval setting operation" }
                require(sid().matches(storedSessionId)) { "Choose a conversation first" }
                if (method == "GET" && q["passive"] == "1") {
                    // A browsed chat has no runtime: show its own saved YOLO choice without resuming it. A bypass held only by
                    // another live runtime shows once this chat runs here (its live read replaces this one).
                    val profileMode = c.nativeRpc("config.get", json("key" to "approvals.mode")).string("value")
                    require(profileMode in nativeApprovalModes) { "Approvals are unavailable. Refresh and try again." }
                    val saved = storedYolo(sid()) == true
                    return json("value" to if (saved) "off" else profileMode, "profile_mode" to profileMode, "session_status_known" to true,
                        "session_bypass" to (saved && profileMode != "off"), "session_id" to sid(), "scope_key" to c.scope.key)
                }
                val yoloWrite = method == "POST"
                if (method == "POST") {
                    require(d.keys().asSequence().all { it in setOf("session_id", "yolo", "scope_key") } && d.opt("yolo") is Boolean) { "Choose Always ask or Don't ask for this chat." }
                    require(d.string("scope_key") == c.scope.session(sid()).key) { "Reopen Approvals in the original account and profile" }
                    val target = binding()
                    require(d.string("scope_key") == c.scope.session(target.storedSessionId).key) { "Refresh the chat first." }
                    if (d.getBoolean("yolo")) {
                        val profileMode = c.nativeRpc("config.get", json("key" to "approvals.mode")).string("value")
                        require(profileMode in nativeApprovalModes) { "Approvals are unavailable. Refresh and try again." }
                        require(profileMode != "off") { "Approvals are off for this profile." }
                    }
                    // Hermes reports a chat's YOLO state only from a built agent, and the check below needs it; a chat opened moments ago may still be
                    // building one. This scoped read starts the agent and waits for it; a failed build (5032) is left to the check below.
                    try { c.nativeRpc("approval.pending", json("session_id" to target.runtimeSessionId)) } catch (e: ApiFailure) { if (e.status != 5032) throw e }
                    // An unsent chat has no saved row, so Hermes would keep its YOLO only in memory: save it first (Beacon plugin, best
                    // effort) and the choice lands on the row and survives a restart. Saved chats never touch the plugin.
                    if (storedYolo(target.storedSessionId) == null) {
                        try { c.nativeRequest("/api/plugins/beacon/mobile/sessions/${target.storedSessionId}/reserve", "POST", JSONObject()) }
                        catch (e: ApiFailure) { if (!e.plugin) throw e }
                    }
                    setSessionYolo(target, d.getBoolean("yolo"))
                }
                val result = c.nativeRpc("config.get", json("key" to "approvals.mode"))
                require(result.string("value") in nativeApprovalModes) { "Approvals are unavailable. Refresh and try again." }
                // Lazy reads never construct an agent merely to paint the shield in a browsed conversation.
                val fresh = if (c.nativeSessionAuthority()) {
                    val target = c.nativeSession(sid(), lazy = true)
                    canonicalSnapshot(c.nativeTurnLease(target.storedSessionId, target.runtimeSessionId))
                } else c.nativeRpc("session.resume", json("session_id" to sid(), "lazy" to true, "omit_messages" to true))
                require(nativeSessionBinding(c.scope, fresh).storedSessionId == sid()) { "Approval status belongs to another conversation" }
                val reported = fresh.optJSONObject("info")?.opt("yolo") as? Boolean
                val savedBypass = if (reported == null) storedYolo(sid()) else null
                // Saved true proves a bypass. Saved false cannot rule out process-wide --yolo.
                val bypass = reported ?: savedBypass?.takeIf { it }
                val reportedMode = fresh.optJSONObject("info")?.string("approval_mode").orEmpty()
                val profileMode = if (result.string("value") == "off" || reportedMode == "off") "off" else reportedMode.takeIf { it in nativeApprovalModes } ?: result.getString("value")
                // Without a saved row Hermes cannot report the state back (its resume of an unsaved chat has no yolo). Turning YOLO on then
                // trusts config.set's confirmation; turning it off must be proven, so approvals are never shown active when they might not be.
                // shortcut: without the Beacon plugin an unsent chat's YOLO can be turned on but not off until its first message saves it; ask Hermes for a session read that reports yolo if this matters.
                if (yoloWrite && !(bypass == null && d.getBoolean("yolo"))) require(bypass == d.getBoolean("yolo")) { "Approvals could not be verified. Refresh before continuing." }
                val sessionBypass = if (bypass is Boolean) bypass == true && profileMode != "off" else JSONObject.NULL
                return result.put("profile_mode", profileMode).put("value", if (bypass == true || profileMode == "off") "off" else profileMode).put("session_status_known", bypass is Boolean).put("session_bypass", sessionBypass).put("session_id", sid()).put("scope_key", c.scope.key)
            }
            "/api/approval/respond", "/api/clarify/respond" ->
                return answerPrompt(if (path == "/api/approval/respond") "approval" else "clarify", d)
            "/api/session/branch" -> {
                val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                if (lease.authority) {
                    val snapshot = canonicalSnapshot(lease, messages = true)
                    val rows = snapshot.rows("messages")
                    fun rowId(row: JSONObject) = nativeReplayNumber(row.opt("row_id"))?.takeIf { it > 0 }
                    val boundary = when {
                        d.has("through_message_id") -> nativeReplayNumber(d.opt("through_message_id"))
                        d.has("branch_row_ids") -> {
                            val captured = d.optJSONArray("branch_row_ids") ?: error("Reopen the branch form.")
                            val count = nativeReplayNumber(d.opt("keep_count")) ?: error("Choose messages to keep.")
                            require(count in 1..captured.length().toLong()) { "An empty branch is unavailable in native Hermes." }
                            nativeReplayNumber(captured.opt((count - 1).toInt()))
                        }
                        d.has("keep_count") -> error("Reopen the branch action to identify the selected message.")
                        else -> null
                    }
                    if (d.has("through_message_id") || d.has("branch_row_ids")) require(boundary != null && boundary > 0) { "The selected message has no durable identity." }
                    val payload = JSONObject().apply { d.string("title").takeIf(String::isNotBlank)?.let { put("title", it) } }
                    if (boundary != null) {
                        val matches = rows.withIndex().filter { rowId(it.value) == boundary }
                        require(matches.size == 1 && !isArchivedHistoryRow(matches.single().value) &&
                            (d.string("selected_role").isBlank() || matches.single().value.string("role") == d.string("selected_role"))) { "The selected message changed. Reopen the branch action." }
                        payload.put("through_message_id", boundary)
                    }
                    val result = canonicalMutation(lease, snapshot, "branch", payload)
                    val child = result.string("branched_session_id")
                    require(child.matches(storedSessionId) && child != b.storedSessionId) { "Branch creation was not confirmed." }
                    val meta = c.nativeGet("/api/sessions/$child", mapOf("profile" to c.auth.profile))
                    require(meta.string("id", meta.string("session_id")) == child && ownedByProfile(meta)) { "Branch belongs to another conversation." }
                    return json("session" to meta.copy().put("session_id", child))
                }
                val result = c.nativeRpc("session.branch", json("session_id" to b.runtimeSessionId, "name" to d.string("title").ifBlank { null }, "count" to if (d.has("keep_count")) d.getInt("keep_count") else null))
                return sessionProjection(result, NativeSessionBinding(c.scope, result.getString("stored_session_id"), result.getString("session_id")))
            }
            "/api/session/pin" -> {
                require(method == "POST" && sid().matches(storedSessionId) && d.opt("pinned") is Boolean) { "Choose a conversation to pin" }
                val pinned = d.getBoolean("pinned")
                if (c.nativeSessionAuthority()) {
                    try {
                        val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                        val result = canonicalMutation(lease, canonicalSnapshot(lease), "sidebar", json("pinned" to pinned))
                        require(result.opt("pinned") == pinned) { "Pin change was not confirmed. Refresh before trying again." }
                        return result
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        // Canonical is always tried first: an adopted row must publish its own session.updated.
                        // Only a keyed legacy row is read-only history to the authority (session.resume ->
                        // adopt_legacy_session -> validate_legacy_row -> not_found). Hermes still exposes the
                        // pin flag itself; the plugin writes it through SessionDB, exactly `hermes sessions pin|unpin`.
                        if (!nativeSessionNotFound(e)) throw e
                    }
                    return legacyPin(sid(), pinned)
                }
                // Hermes' own PATCH reaches a running gateway itself (web_server_sessions._mutate_session_request); it accepts a sidebar change only with
                // its revision precondition and a fresh request id, as its own web client sends.
                val snapshot = c.nativeGet("/api/sessions/${sid()}/mutation-snapshot", mapOf("profile" to c.auth.profile))
                val identity = pinMutationIdentity(snapshot, java.util.UUID.randomUUID().toString())
                return c.nativeRequest("/api/sessions/${sid()}", "PATCH", identity.put("pinned", pinned).put("profile", c.auth.profile)).also {
                    require(it.opt("pinned") == pinned) { "Pin change was not confirmed. Refresh before trying again." }
                }
            }
            "/api/session/rename" -> {
                val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                val title = d.getString("title")
                if (!lease.authority) return c.nativeRpc("session.title", json("session_id" to b.runtimeSessionId, "title" to title))
                val result = canonicalMutation(lease, canonicalSnapshot(lease), "rename", json("title" to title))
                require(result.opt("title") is String && result.string("title").isNotBlank()) { "Rename was not confirmed. Refresh before trying again." }
                return result
            }
            "/api/session/unread" -> {
                require(method == "POST" && sid().matches(storedSessionId) && d.opt("unread") is Boolean) { "Choose a conversation to mark read or unread" }
                val unread = d.getBoolean("unread")
                if (c.nativeSessionAuthority()) {
                    try {
                        val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                        val result = canonicalMutation(lease, canonicalSnapshot(lease), "sidebar", json("unread" to unread))
                        require(result.opt("unread") == unread) { "Read-state change was not confirmed. Refresh before trying again." }
                        return result
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        if (!nativeSessionNotFound(e)) throw e
                    }
                }
                // Hermes' own PATCH reaches a running gateway itself; the unread flag writes the last_read_at watermark.
                val snapshot = c.nativeGet("/api/sessions/${sid()}/mutation-snapshot", mapOf("profile" to c.auth.profile))
                val identity = pinMutationIdentity(snapshot, java.util.UUID.randomUUID().toString())
                return c.nativeRequest("/api/sessions/${sid()}", "PATCH", identity.put("unread", unread).put("profile", c.auth.profile)).also {
                    require(it.opt("unread") == unread) { "Read-state change was not confirmed. Refresh before trying again." }
                }
            }
            "/api/session/archive" -> {
                require(sid().matches(storedSessionId) && d.opt("archived") is Boolean) { "Choose a conversation to archive" }
                val hidden = d.getBoolean("archived")
                if (c.nativeSessionAuthority()) {
                    val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                    val payload = json("hidden" to hidden).apply { if (!hidden) put("archived", false) }
                    val result = canonicalMutation(lease, canonicalSnapshot(lease), "sidebar", payload)
                    require(result.opt("hidden") == hidden && (hidden || result.opt("archived") == false)) { "Archive change was not confirmed. Refresh before trying again." }
                    return result
                }
                if (!hidden) {
                    val meta = c.nativeGet("/api/sessions/${sid()}", mapOf("profile" to c.auth.profile))
                    if (nativeSessionFlag(meta, "archived")) c.nativeRpc("session.archive", json("session_id" to sid(), "archived" to false)).also {
                        require(it.string("session_key") == sid() && it.opt("archived") == false) { "Unarchive was not confirmed. Try again." }
                    }
                }
                return c.nativeRpc("session.set_hidden", json("session_id" to sid(), "hidden" to hidden)).also {
                    require(it.string("session_key") == sid() && it.opt("hidden") == hidden) { "Archive change was not confirmed. Refresh before trying again." }
                }
            }
            "/api/session/delete" -> {
                val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                if (lease.authority) {
                    var snapshot = canonicalSnapshot(lease)
                    val held = snapshot.rows("pending")
                    // Messages wait while nothing runs: a task Hermes lost in its restart holds them. A lost reply can be closed; a lost background task
                    // only goes with Hermes' own reset, and Hermes refuses Delete until then (unknown_execution), so nothing is withdrawn for nothing.
                    if (snapshot.opt("running") == false) require(held.isEmpty() || held.any { it.string("status") == "unknown" }) { LOST_TASK_ERROR }
                    // A lost reply holds the chat, and Hermes refuses to delete it (unknown_execution). Nothing queued behind it can start while it is
                    // held, so withdraw those messages first (they go with the chat), then close the lost turn and read the chat again. If Delete then
                    // cannot finish, the withdrawn words go back to the phone's queue ([DeleteKeptWaiting]): a waiting message is never lost silently.
                    val withdrawn = mutableListOf<Pair<String, String>>()
                    try {
                        if (snapshot.opt("running") == false && held.any { it.string("status") == "unknown" }) {
                            for (row in held.filter { it.string("status") == "queued" }) {
                                val admission = row.string("admission_id")
                                val result = try { c.nativeTurnRpc(lease, "prompt.cancel", json("session_id" to b.runtimeSessionId, "admission_id" to admission)) }
                                catch (e: Throwable) {
                                    if (e is CancellationException) throw e
                                    // The answer was lost or refused: Hermes may still hold the message (then it stays there, and is not handed back
                                    // to be sent twice), or may have withdrawn it before the answer was lost (then it is handed back).
                                    val kept = try { canonicalSnapshot(lease).rows("pending").any { it.string("admission_id") == admission } }
                                        catch (r: Throwable) { if (r is CancellationException) throw r; false }
                                    if (!kept) withdrawn += admission to row.string("text")
                                    throw e
                                }
                                require(result.string("admission_id") == admission && result.string("status") == "terminal") { LOST_REPLY_ERROR }
                                withdrawn += admission to row.string("text")
                            }
                            if (c.closeLostTurns(lease, snapshot, LostTurnClose.Decided) > 0) snapshot = canonicalSnapshot(lease)
                        }
                        require(snapshot.opt("running") == false && snapshot.opt("pending") is JSONArray && snapshot.rows("pending").isEmpty()) { "Stop the reply before deleting this chat." }
                        val result = try { canonicalMutation(lease, snapshot, "delete", JSONObject()) }
                        catch (e: ApiFailure) { if (e.detail == "unknown_execution") throw ApiFailure(e.status, LOST_TASK_ERROR, e.plugin); throw e }
                        require(result.optJSONArray("deleted_ids")?.strings()?.contains(b.storedSessionId) == true) { "Deletion was not confirmed. Refresh before trying again." }
                        return result.put("deleted", b.storedSessionId)
                    } catch (e: Throwable) {
                        if (e is CancellationException || withdrawn.isEmpty()) throw e
                        throw DeleteKeptWaiting(withdrawn)
                    }
                }
                val fresh = c.nativeRpc("session.resume", json("session_id" to sid(), "omit_messages" to true, "close_on_disconnect" to false))
                val target = nativeSessionBinding(c.scope, fresh)
                require(target.storedSessionId == sid()) { "Conversation identity changed. Reopen before deleting." }
                require(fresh.opt("running") is Boolean) { "Refresh this chat to see if the reply is still running." }
                require(fresh.opt("running") == false && fresh.opt("inflight") in listOf(null, JSONObject.NULL) && fresh.opt("queued") in listOf(null, JSONObject.NULL)) { "Stop the reply before deleting this chat." }
                val closed = c.nativeRpc("session.close", json("session_id" to target.runtimeSessionId))
                require(closed.opt("closed") == true) { "Conversation close was not confirmed." }
                val deleted = try { c.nativeRpc("session.delete", json("session_id" to target.storedSessionId)) }
                catch (error: ApiFailure) {
                    if (!nativeSessionNotFound(error)) throw error
                    json("deleted" to target.storedSessionId)
                }
                return deleted.also {
                    require(it.string("deleted") == target.storedSessionId) { "Deletion was not confirmed. Refresh before trying again." }
                }
            }
            "/api/session/undo" -> {
                val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                val replacing = d.has("target_message_id") || d.has("expected_tail_row_id")
                val changed = "The chat changed. Try again."
                if (!lease.authority) {
                    require(!replacing) { changed }
                    return c.nativeRpc("session.undo", json("session_id" to b.runtimeSessionId))
                }
                val snapshot = canonicalSnapshot(lease, messages = true)
                val rows = snapshot.rows("messages")
                val liveRows = rows.filter(::isLiveTurnHistoryRow)
                val tail = liveRows.lastOrNull()?.let { nativeReplayNumber(it.opt("row_id")) }
                val shownTail = nativeReplayNumber(d.opt("shown_tail_row_id"))
                require(shownTail == null || shownTail == tail && snapshot.opt("running") != true) { changed }
                // Item 313: Edit on any live prompt names that row; a plain undo takes the newest one, but never one the phone has not shown.
                val target = if (replacing) liveRows.firstOrNull { it.string("role") == "user" &&
                    nativeReplayNumber(it.opt("row_id")) == nativeReplayNumber(d.opt("target_message_id")) }
                    else rows.lastOrNull(::isOwnMessageRow)
                val targetRow = target ?: error(if (replacing) changed else "There is no active turn to undo.")
                val id = nativeReplayNumber(targetRow.opt("row_id"))?.takeIf { it > 0 }
                    ?: error(if (replacing) changed else "The last turn has no durable identity.")
                require(rows.count { nativeReplayNumber(it.opt("row_id")) == id } == 1) {
                    if (replacing) changed else "The last turn has an ambiguous identity."
                }
                require(!d.has("shown_user_row_id") || nativeReplayNumber(d.opt("shown_user_row_id")) == id) { changed }
                var head: Long? = null
                if (replacing) {
                    require(tail != null && tail > 0 && nativeReplayNumber(d.opt("expected_tail_row_id")) == tail &&
                        nativeReplayNumber(d.opt("target_message_id")) == id && targetRow.string("display_kind").isBlank()) { changed }
                    val at = liveRows.indexOf(targetRow)
                    val before = liveRows.getOrNull(at - 1)
                    head = before?.let { row -> nativeReplayNumber(row.opt("row_id"))?.takeIf { prior -> prior > 0 && rows.count { nativeReplayNumber(it.opt("row_id")) == prior } == 1 } }
                    require(at == 0 || head != null) { REPLACE_DECLINED_ERROR }
                    // A full snapshot never omits live rows; an archived-only omission does not leave a hole in this prefix.
                    val prefix = if (d.has("expected_prefix_row_id")) nativeReplayNumber(d.opt("expected_prefix_row_id"))
                        else if (at == 0) null else dashboardRowBefore(b.storedSessionId, id)
                    require(prefix == head) { REPLACE_DECLINED_ERROR }
                }
                val result = try {
                    canonicalMutation(lease, snapshot, "rewind", json("target_message_id" to id))
                } catch (error: ApiFailure) {
                    if ((replacing || shownTail != null || d.has("shown_user_row_id")) && error.detail in setOf("revision_conflict", "stale_generation")) throw IllegalStateException(changed, error)
                    throw error
                }
                val message = result.optJSONObject("target_message")
                val removed = nativeReplayNumber(result.opt("rewound_count"))?.takeIf { it > 0 }
                require(message?.string("role") == "user" && nativeReplayNumber(message?.opt("id")) == id && removed != null) { "Undo was not confirmed. Refresh before trying again." }
                // Hermes' receipt names MAX live id (hermes_state_mutations._rewind new_head_id), which can be a scaffold row: it counts only for a row the rewind added after the target.
                if (replacing) result.put("head_row_id", (nativeReplayNumber(result.opt("new_head_id"))?.takeIf { it > id } ?: head) ?: JSONObject.NULL)
                else result.put("rollback_folder", snapshot.optJSONObject("info")?.string("cwd"))
                return result.put("removed", removed)
            }
            "/api/session/compress" -> {
                val b = binding(); val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                if (!lease.authority) return c.nativeRpc("session.compress", json("session_id" to b.runtimeSessionId, "focus_topic" to d.string("focus_topic")))
                val payload = JSONObject().apply { d.string("focus_topic").takeIf(String::isNotBlank)?.let { put("focus", it) } }
                val result = canonicalMutation(lease, canonicalSnapshot(lease), "compress", payload)
                if (result.string("status") == "noop") return result.put("status", "aborted")
                require(result.string("status").isBlank() && result.string("target_session_id").matches(storedSessionId) && nativeReplayNumber(result.opt("message_count"))?.let { it >= 0 } == true) { "Couldn't confirm the summary. Refresh and try again." }
                return result.put("status", "compressed")
            }
            "/api/session/usage" -> {
                // Hermes' session authority restores a retired chat for session.stats itself, by its first id (gateway/session_authority.authorize), so
                // reading the composer's ring never resumes, attaches or builds the chat. Without it (Hermes' stock socket, no plugin path) Hermes counts only a runtime
                // that is up, and reading a chat never resumes one (context-129 part 4, A2): the read asks the runtime this phone just followed
                // ([USAGE_RUNTIME_KEY], a turn's stream; Hermes keeps runtimes in one table, tui_gateway/session_registry._sess_nowait), else it has no
                // reading and the ring keeps the one it saved.
                require(sid().matches(storedSessionId)) { "Choose a conversation first" }
                val authority = c.nativeSessionAuthority()
                val runtime = d.string(USAGE_RUNTIME_KEY).takeIf { it.matches(storedSessionId) }
                val stored = sid()
                // A recycled runtime counts from zero, and an unread chat not at all; Hermes keeps the chat's real totals on its stored row (read with no resume).
                suspend fun withStoredTotals(live: JSONObject): JSONObject {
                    val row = try { c.nativeGet("/api/sessions/$stored", mapOf("profile" to c.auth.profile)) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                    return if (row != null) usageWithStoredTotals(live, row) else live
                }
                val unread = json("session_id" to stored, "unread" to true)
                if (!authority && runtime == null) return withStoredTotals(unread)
                val params = json("session_id" to if (authority) c.nativeWireId(stored) else runtime)
                suspend fun read(method: String) = c.nativeRpc(method, params.copy())
                // A runtime Hermes has let go since (reaped, or restarted) has no reading either.
                val live = try { read(if (authority) "session.stats" else "session.usage") }
                    catch (e: ApiFailure) { if (!authority && e.status !in setOf(401, 403)) return withStoredTotals(unread) else throw e }
                // The category split is Hermes' own session.context_breakdown; an older gateway without it still gets the plain figures.
                val breakdown = try {
                    read("session.context_breakdown")
                } catch (e: CancellationException) { throw e }
                catch (e: ApiFailure) { if (e.status == 401 || e.status == 403) throw e else null }
                catch (_: Exception) { null }
                val result = if (!liveUsageIsEmpty(live)) live else withStoredTotals(live)
                if (breakdown != null) {
                    // The breakdown carries the same occupancy the dashboard reads; fill what the live counters omitted.
                    for (key in listOf("context_used", "context_max")) {
                        (breakdown.opt(key) as? Number)?.toLong()?.takeIf { it > 0 }?.let { result.put(key, it) }
                    }
                    for (key in listOf("context_percent", "context_source", "context_estimated")) if (breakdown.has(key)) result.put(key, breakdown.opt(key))
                    breakdown.optString("model").takeIf(String::isNotBlank)?.let { result.put("model", it) }
                    result.put("context_breakdown", breakdown)
                }
                return result
            }
            "/api/session/update" -> {
                val b = binding()
                if (d.has("model")) {
                    val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                    if (lease.authority) {
                        val model = d.getString("model"); val provider = d.string("model_provider")
                        require(model.isNotBlank() && (!d.has("scope_key") || d.string("scope_key") == c.scope.session(b.storedSessionId).key)) { "Reopen the model picker in its original chat." }
                        val payload = json("model" to model).apply { if (provider.isNotBlank()) put("provider", provider) }
                        d.string("confirm").takeIf(String::isNotBlank)?.let { payload.put("confirm", it) }
                        val requestId = java.util.UUID.randomUUID().toString()
                        var result = canonicalMutation(lease, "model", payload, requestId)
                        if (result.string("status") == "confirmation_required") {
                            // The tap is the decision: resend the same mutation with Hermes' one-use token.
                            val token = result.string("confirm")
                            require(token.isNotBlank()) { THAT_MODEL_CHANGED }
                            payload.put("confirm", token)
                            result = canonicalMutation(lease, "model", payload, requestId)
                        }
                        if (result.string("status") == "confirmation_required") throw ApiFailure(409, THAT_MODEL_CHANGED)
                        require(result.opt("model") is String && result.string("model").isNotBlank()) { "Model change was not confirmed." }
                        // The receipt is the committed model and fences. The transcript is unchanged, so a full resume here
                        // only delayed a change Hermes had already confirmed.
                        val deferred = result.string("status") == "deferred"
                        return JSONObject().put("deferred", deferred).put("runtime_session_id", b.runtimeSessionId)
                            .put("stored_session_id", b.storedSessionId).apply {
                                if (!deferred) put("model", result.string("model")).put("provider", result.string("provider"))
                            }
                    }
                    // Hermes keeps a pick that names its provider only on a built agent; a chat still resuming would lose it when this socket closes.
                    // A live lazy runtime ignores eager_build, so this scoped read is what starts the agent and waits for it (as in awaitNativeVoiceAgent).
                    // A failed build (5032) is left to config.set, which repairs it.
                    try { c.nativeRpc("approval.pending", json("session_id" to b.runtimeSessionId)) } catch (e: ApiFailure) { if (e.status != 5032) throw e }
                    suspend fun write(confirmed: Boolean) = c.nativeRpc("config.set", json("session_id" to b.runtimeSessionId, "key" to "model",
                        "value" to (d.getString("model") + d.string("model_provider").takeIf { it.isNotBlank() }?.let { " --provider $it" }.orEmpty()),
                        "scope" to "session", "confirm_expensive_model" to confirmed))
                    var result = write(confirmed = false)
                    if (result.optBoolean("confirm_required")) result = write(confirmed = true)
                    require(!result.optBoolean("confirm_required")) { THAT_MODEL_CHANGED }
                    val fresh = c.nativeRpc("session.resume", json("session_id" to b.storedSessionId, "close_on_disconnect" to false, "omit_messages" to false))
                    val updated = nativeSessionBinding(c.scope, fresh)
                    require(updated.scope == b.scope && updated.storedSessionId == b.storedSessionId) { "Model change returned another conversation. Refresh before sending." }
                    val history = passiveHistory(updated.storedSessionId, fresh)
                    // REST owns saved image receipts and the chat's real session_key (the live one is the stored id); the confirmed live snapshot owns model and run state.
                    sessionProjection(fresh, updated).let { live -> live.keys().forEach { key -> if (key != "messages" && key != "session_key") history.put(key, live.opt(key)) } }
                    return json("session" to history, "deferred" to result.optBoolean("deferred"))
                }
                if (d.has("workspace")) {
                    val lease = c.nativeTurnLease(b.storedSessionId, b.runtimeSessionId)
                    return setNativeWorkspace(lease, d.getString("workspace"))
                }
                throw ApiFailure(501, "These conversation settings are unavailable in native Hermes")
            }
            "/api/reasoning", "/api/mobile/beacon/reasoning" -> {
                // An unknown level is not this chat's and a display preference is local: both are refused before the chat is bound, so a refused one sends nothing.
                if (method != "GET") require(!d.has("display") && d.string("effort") in HermesReasoningLevels) { "Choose a native reasoning effort; display preferences are local" }
                val target = binding()
                val params = json("session_id" to target.runtimeSessionId, "key" to "reasoning")
                if (method != "GET") {
                    val effort = d.string("effort")
                    val lease = c.nativeTurnLease(target.storedSessionId, target.runtimeSessionId)
                    if (lease.authority) {
                        val result = canonicalMutation(lease, "reasoning", json("effort" to effort))
                        require(result.string("effort") == effort) { "Reasoning change was not confirmed. Refresh before trying again." }
                        return json("value" to effort, "deferred" to (result.string("status") == "deferred"),
                            "runtime_session_id" to target.runtimeSessionId, "stored_session_id" to target.storedSessionId)
                    }
                    val result = c.nativeRpc("config.set", params.copy().put("value", effort).put("scope", "session"))
                    val effective = c.nativeRpc("config.get", params)
                    require(effective.string("value").isNotBlank() && effective.string("value") == result.string("value")) { "Reasoning change was not confirmed. Refresh before trying again." }
                    return effective
                }
                val result = c.nativeRpc("config.get", params)
                if (q["model"].orEmpty().isNotBlank()) {
                    val capabilities = c.nativeGet("/api/plugins/beacon/admin/model-capabilities", q.filterKeys { it in setOf("model", "provider") })
                    result.put("options", capabilities.optJSONArray("reasoning_options") ?: JSONArray())
                        .put("known", capabilities.optBoolean("reasoning_known"))
                        .put("reasoning_efforts_declared", (capabilities.opt("reasoning_efforts_declared") as? Boolean) ?: JSONObject.NULL)
                        .put("can_disable_reasoning", (capabilities.opt("can_disable_reasoning") as? Boolean) ?: JSONObject.NULL)
                }
                return result
            }
            "/api/models" -> {
                val result = modelOptionsRead.withLock { c.nativeGet("/api/model/options", q + mapOf("profile" to c.auth.profile, "include_unconfigured" to "false")) }
                return modelOptionsProjection(result)
            }
            // The live agent may report its provider under another name than the picker row's slug ("github-copilot" for the "copilot" row);
            // Hermes' session-scoped model.options marks the row it means. The picker asks only for a chat that already runs here, never for a browsed one.
            "/api/model/current" -> {
                require(method == "GET" && sid().matches(storedSessionId)) { "Choose a conversation first" }
                val b = binding()
                require(b.storedSessionId == sid()) { "Model status belongs to another conversation" }
                val options = c.nativeRpc("model.options", json("session_id" to b.runtimeSessionId))
                return json("session_id" to sid(), "scope_key" to c.scope.key, "provider" to options.string("provider"),
                    "provider_id" to options.rows("providers").firstOrNull { it.optBoolean("is_current") }?.string("slug").orEmpty())
            }
            "/api/skills" -> { require(method == "GET"); val result = c.nativeGet(path, q + ("profile" to c.auth.profile)); return result.put("skills", result.optJSONArray("items") ?: result.optJSONArray("skills") ?: JSONArray()) }
            "/api/skills/content", "/api/memory" -> { require(method == "GET"); return c.nativeGet(path, q + ("profile" to c.auth.profile)) }
            "/api/profiles" -> return c.nativeGet(path)
            "/api/toolsets" -> return c.nativeGet("/api/tools/toolsets", q + ("profile" to c.auth.profile), method, body, maxBytes)
            "/api/cron/jobs" -> return c.nativeGet(path, q + ("profile" to c.auth.profile), method, body)
            PC_FILES_PATH -> {
                require(method == "GET")
                val requested = d.string("path")
                val answer = try {
                    c.nativeGet("/api/files", requested.takeIf(String::isNotBlank)?.let { mapOf("path" to it) } ?: emptyMap())
                } catch (e: IllegalArgumentException) {
                    if (e.message?.contains("Server response exceeds the size limit") == true) throw ApiFailure(413, "Folder listing too large")
                    throw e
                }
                return answer.also { require(it.hasPcFolder()) { "Couldn't load this folder. Check your connection and try again." } }
                    .put("_requested_path", requested)
            }
            "/api/pc/file" -> { require(method == "GET"); return readTextFile(d.getString("path")) }
            "/api/pc/file/save" -> { require(method == "POST"); return saveTextFile(d) }
            "/api/pc/file/create" -> { require(method == "POST"); return c.nativeRequest("/api/plugins/beacon/mobile/files/create", "POST", d) }
            "/api/list" -> return c.nativeGet("/api/fs/list", mapOf("path" to workspacePath(sid(), d.string("path", ".")), "profile" to c.auth.profile))
            "/api/file" -> return readTextFile(workspacePath(sid(), d.getString("path")))
            "/api/file/create" -> return c.nativeRequest("/api/plugins/beacon/mobile/files/create", "POST", json("session_id" to sid(), "path" to workspacePath(sid(), d.getString("path")), "content" to d.string("content")))
            "/api/file/save" -> {
                val path = workspacePath(sid(), d.getString("path"))
                return saveTextFile(d.copy().put("path", path))
            }
        }
        if (path.startsWith("/api/mobile/receipts/")) {
            require(method == "GET") { "Receipt checks are read-only" }
            return submissionReceipt(d.string("session_id"), path.removePrefix("/api/mobile/receipts/"), d.string("admission_id"), d.string("completed_proof") == "1")
        }
        if (NativeOperationPolicy.direct(path, method)) return c.nativeGet(path, q + ("profile" to c.auth.profile), method, body, maxBytes)
        throw ApiFailure(501, "This operation is unavailable in native Hermes: ${path.removePrefix("/api/")}")
    }

    /** Resolve an uncertain send by native identity only; absence never authorizes another submission. */
    private suspend fun submissionReceipt(stored: String, input: String, knownAdmission: String, completedProof: Boolean): JSONObject {
        require(stored.matches(storedSessionId) && input.matches(storedSessionId)) { "Choose a message to check." }
        val b = c.nativeSession(stored, omitMessages = true)
        require(b.scope == c.scope && b.storedSessionId == stored) { "The admission belongs to another conversation" }
        val lease = c.nativeTurnLease(stored, b.runtimeSessionId)
        if (!lease.authority) throw ApiFailure(501, "Native Hermes has no prompt receipt lookup. Refresh conversation history before deciding whether to resend; your draft is retained.")
        val snapshot = c.nativeSessionSnapshot()
        fun profileId(info: JSONObject?): String? {
            if (info == null) return null
            if (info.has("profile_name") && !info.isNull("profile_name")) require(info.opt("profile_name") == c.scope.profile) { "The admission belongs to another conversation" }
            if (info.has("session_id") && !info.isNull("session_id")) require(info.opt("session_id") == b.runtimeSessionId) { "The admission belongs to another conversation" }
            if (!info.has("profile_id") || info.isNull("profile_id")) return null
            return (info.opt("profile_id") as? String)?.takeIf(String::isNotBlank) ?: error("The admission belongs to another conversation")
        }
        var info = snapshot.optJSONObject("info")
        val profile = profileId(info)
            ?: profileId(c.nativeTurnRpc(lease, "session.info", json("session_id" to b.runtimeSessionId)).also { info = it })
            ?: return json("status" to "unknown")
        var admission = knownAdmission
        if (admission.isBlank()) {
            val candidates = snapshot.rows("pending").toMutableList()
            if (candidates.none { it.string("input_id") == input }) {
                val replay = c.nativeTurnRpc(lease, "session.events.since", json("session_id" to b.runtimeSessionId, "last_seen" to 0).apply {
                    snapshot.string("replay_epoch").takeIf(String::isNotBlank)?.let { put("replay_epoch", it) }
                })
                replay.rows("events").filter { it.string("session_id") == b.runtimeSessionId && it.string("type") == "session.info" }
                    .forEach { candidates += it.optJSONObject("payload")?.rows("pending").orEmpty() }
            }
            val matches = candidates.filter { it.string("input_id") == input }
            matches.forEach { require(it.optJSONObject("ref")?.string("session_id") == b.runtimeSessionId && it.optJSONObject("ref")?.opt("profile_id") == profile) { "The admission belongs to another conversation" } }
            val ids = matches.map { it.string("admission_id") }.distinct()
            require(ids.size <= 1 && ids.none(String::isBlank)) { "The saved submission identity is ambiguous" }
            admission = ids.singleOrNull().orEmpty()
        }
        if (admission.isBlank()) return json("status" to "unknown")
        val receipt = c.nativeTurnRpc(lease, "prompt.receipt", json("session_id" to b.runtimeSessionId, "admission_id" to admission)
            .apply { if (completedProof) put("include_result", true) })
        val ref = receipt.optJSONObject("ref")
        require(receipt.string("admission_id") == admission && ref?.string("session_id") == b.runtimeSessionId && ref.opt("profile_id") == profile) { "The admission belongs to another conversation" }
        receipt.remove("_confirmed_persisted_turn")
        receipt.remove("_confirmed_persisted_input")
        val epoch = snapshot.string("replay_epoch")
        // The committed settlement rows outlive the runtime event ring; use them first, then fall
        // back to the retained message.complete event for older native versions without a stored result.
        val settled = if (completedProof) nativeSettledTurn(receipt, input) else null
        val storedTurn = receipt.optJSONObject("result")?.optJSONObject("persisted_turn")
        val completed = receipt.string("status") == "terminal" && receipt.string("outcome") == "completed" &&
            (!receipt.has("input_id") || receipt.opt("input_id") == input)
        val steered = if (completedProof && settled == null && completed) storedTurn?.let { nativeSteeredTurn(it, input) } else null
        val settledInput = if (completedProof && settled == null && steered == null) nativeSettledInput(receipt, input) else null
        // R3-F5: a steer that came after the turn's last tool step is left over when the turn ends. On a classic-CLI surface (every chat Beacon
        // creates: a canonical create without a source is "cli") Hermes hands it back here for the client to send as its own next turn
        // (gateway/session_cli_turn.take_cli_result_fields).
        receipt.optJSONObject("result")?.takeIf { completedProof }?.let { result ->
            if (info?.string("source").orEmpty() in CLI_SURFACES) receipt.put("pending_steer", result.opt("pending_steer") as? String ?: "")
        }
        receipt.remove("result")
        receipt.remove("usage")
        if (settled != null) {
            receipt.put("_confirmed_persisted_input", settled)
            receipt.put("_confirmed_persisted_turn", settled)
        } else if (steered != null) {
            receipt.put("_confirmed_persisted_input", steered)
            receipt.put("_confirmed_persisted_turn", steered)
        } else if (settledInput != null) {
            receipt.put("_confirmed_persisted_input", settledInput)
        } else if (completedProof && completed && epoch.isNotBlank()) {
            val retained = nativeRetainedReplay(epoch) { after ->
                c.nativeTurnRpc(lease, "session.events.since", json("session_id" to b.runtimeSessionId, "last_seen" to after, "replay_epoch" to epoch))
            }
            retained?.let { (after, replay) -> nativeCompletedTurn(replay, b.runtimeSessionId, epoch, receipt, input, after, requireComplete = false) }
                ?.let { proof ->
                    receipt.put("_confirmed_persisted_input", proof)
                    if (proof.opt("complete") == true) receipt.put("_confirmed_persisted_turn", proof)
                }
        }
        // A reply Hermes lost in a restart holds this message (or is it): the chat closes that turn ([closeLostTurns]) instead of waiting forever.
        if (receipt.string("status") == "unknown" || snapshot.rows("pending").any { it.string("status") == "unknown" }) receipt.put("lost_turn", true)
        return receipt.put("session_id", stored).put("stream_id", b.runtimeSessionId)
    }

    private suspend fun nativeTextFile(path: String): JSONObject =
        c.nativeGet("/api/fs/read-text", mapOf("path" to path, "profile" to c.auth.profile)).apply {
            require(opt("text") is String) { "Reopen this file before editing it." }
            put("content", if (optBoolean("binary")) "" else opt("text"))
            if (optBoolean("binary") || '\uFFFD' in string("text")) put("edit_blocked_reason", "This file can't be edited here.")
            else if (optBoolean("truncated")) put("edit_blocked_reason", "Only part of this file is shown. Download it to edit.")
        }

    private suspend fun readTextFile(path: String): JSONObject = try {
        c.nativeGet("/api/plugins/beacon/mobile/files/text", mapOf("path" to path))
    } catch (error: ApiFailure) {
        if (error.status != 404 && !(error.plugin && error.status == 401)) throw error
        nativeTextFile(path)
    }

    private suspend fun saveTextFile(fields: JSONObject): JSONObject {
        require(fields.opt("content") is String && fields.opt("expected_content") is String) { "Reopen this file before saving; its disk revision is required." }
        val text = fields.string("content")
        // The plugin keeps the disk's newlines and checks the exact bytes itself; the client checks only the normalized length.
        val normalized = text.replace("\r\n", "\n")
        require(normalized.toByteArray(Charsets.UTF_8).size <= 512 * 1024 && '\u0000' !in text) { "This file can't be edited on the phone. Your draft is kept." }
        try { return c.nativeRequest("/api/plugins/beacon/mobile/files/text", "POST", fields) }
        catch (error: ApiFailure) { if (error.status != 404 && !(error.plugin && error.status == 401)) throw error }
        // Stock Hermes writes platform newlines the client cannot see: assume each newline may become two bytes.
        require(normalized.toByteArray(Charsets.UTF_8).size.toLong() + normalized.count { it == '\n' } <= 512 * 1024) { "This file can't be edited on the phone. Your draft is kept." }
        val path = fields.getString("path")
        val latest = nativeTextFile(path)
        require('\uFFFD' !in latest.string("text") && '\uFFFD' !in fields.getString("expected_content")) { "This file can't be edited here." }
        require(!latest.optBoolean("truncated") && !latest.optBoolean("binary") && latest.string("text") == fields.getString("expected_content")) { "This file changed on the computer. Reopen it to save; your edits are kept." }
        // Stock Hermes chooses platform newlines; preserving disk formatting requires the optional plugin.
        // shortcut: stock write-text has no compare-and-write, so two devices saving in the same instant are last-writer-wins; use the plugin's revision-locked save if native Hermes adds a precondition.
        val result = c.nativeGet("/api/fs/write-text", mapOf("profile" to c.auth.profile), "POST", json("path" to path, "content" to text.replace("\r\n", "\n")))
        val actual = nativeTextFile(path)
        require(!actual.optBoolean("truncated") && !actual.optBoolean("binary") && '\uFFFD' !in actual.string("text")) { "Reopen or download this file to edit it again." }
        return result.put("content", actual.string("text")).put("byteSize", actual.optLong("byteSize")).put("path", actual.string("path", path))
    }

    /** The optional plugin's voice archive. Any failure, including its own 401, only leaves it unavailable. */
    private suspend fun voiceArchive(id: String): JSONObject? = try {
        // Only this local timeout yields null; an external cancellation still propagates below.
        kotlinx.coroutines.withTimeoutOrNull(OPTIONAL_VOICE_HISTORY_TIMEOUT_MS) {
            val probe = c.detached()
            try { probe.nativeGet("/api/plugins/beacon/mobile/sessions/$id/voice-history", mapOf("profile" to c.auth.profile), persistAuth = false) }
            finally { probe.closeNative() }
        }
    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
    catch (_: Exception) { null }

    internal suspend fun olderCaptions(id: String, from: Long, before: Long): Pair<List<dev.hermes.android.voice.CallTranscript>, Map<String, Long>>? {
        require(id.matches(storedSessionId))
        if (from !in 0 until before) return null
        val probe = c.detached()
        val archive = try {
            // He scrolled up to these: they take the time a page of text may take, not the first look's 1.5 s.
            probe.nativeCaptionWindow("/api/plugins/beacon/mobile/sessions/$id/voice-history", "$from:$before")
        } catch (error: ApiFailure) {
            if (error.pluginBehind) return null
            throw error
        } finally { probe.closeNative() }
        if (archive.length() == 0) return null // The successful answer did not honor the window.
        require(!archive.optBoolean("truncated") && archive.optJSONArray("events") != null)
        val lines = archivedVoiceTranscripts(c.scope.session(id), archive).filter { it.at in from until before }
        val durations = archive.rows("events").mapNotNull { row ->
            (row.opt("duration_s") as? Number)?.toLong()?.takeIf { it >= 0 }?.let { row.string("call_id") to it }
        }.toMap()
        return lines to durations
    }

    private fun withVoiceHistory(snapshot: JSONObject, id: String, archive: JSONObject?): JSONObject {
        require(id.matches(storedSessionId)) { "Invalid native stored session identity" }
        if (archive == null) unavailableVoiceHistory(snapshot) else try {
            val lines = archivedVoiceTranscripts(c.scope.session(id), archive)
            val cut = archive.optBoolean("truncated")
            snapshot.put("voice_transcripts", archive.optJSONArray("events") ?: JSONArray()).put("voice_transcripts_available", true).put("voice_transcripts_truncated", cut)
            if (cut) snapshot.put("_voice_transcripts_before", lines.asSequence().map { it.at }.filter { it > 0L }.minOrNull() ?: 0L)
        } catch (_: Exception) { unavailableVoiceHistory(snapshot) }
        return snapshot.put("profile", c.auth.profile)
    }
    private fun unavailableVoiceHistory(snapshot: JSONObject) = snapshot.put("voice_transcripts_available", false).put("voice_transcripts", JSONArray())

    private fun ownedByProfile(row: JSONObject) = row.string("profile").let { it.isBlank() || it == c.auth.profile }

    /**
     * The row Hermes' own page shows right before row [target]: the newest window, read as the chat's history is (order, limit, images), then the one row
     * before that window when the target opens a full window. Null when nothing is older; a target outside the window or a row without an id refuses.
     */
    private suspend fun dashboardRowBefore(session: String, target: Long): Long? {
        val query = mapOf("profile" to c.auth.profile, "order" to "latest", "inline_images" to "false")
        suspend fun read(limit: Int, offset: Int) = readHistoryMessagesPath(c, "/api/sessions/$session/messages", query + mapOf("limit" to "$limit", "offset" to "$offset"))
            .also { require(ownedByProfile(it)) { "Conversation scope changed" } }.rows("messages")
        fun id(row: JSONObject) = nativeReplayNumber(row.opt("id")) ?: nativeReplayNumber(row.opt("row_id"))
        val rows = read(HISTORY_WINDOW, 0)
        val at = rows.indexOfFirst { id(it) == target }
        require(at >= 0) { REPLACE_DECLINED_ERROR }
        var prior = rows.subList(0, at).lastOrNull(::isLiveTurnHistoryRow)
        if (prior == null && rows.size == HISTORY_WINDOW) {
            val edge = read(1, rows.size).singleOrNull()
            prior = edge?.takeIf(::isLiveTurnHistoryRow)
        }
        if (prior == null) return null
        return requireNotNull(id(prior)?.takeIf { it > 0 }) { REPLACE_DECLINED_ERROR }
    }

    /**
     * Stock dashboard conversation index, as Hermes Relay's DashboardApiClient.listSessions reads it (MIT; see
     * licenses/Hermes-Relay-MIT.txt): the newest [SESSION_INDEX_WINDOW] rows in profile-scoped pages of at most
     * [SESSION_PAGE_LIMIT], stopping at a short page. Search covers only titles and identities within that window.
     * With [since] (epoch seconds; the chat calendar, 426) it pages on, up to [pages], until the rows are older than that, and
     * `read_to` says how far back every chat is in the answer (0: all of them).
     */
    private suspend fun sessionIndex(archived: Boolean, query: String, threads: Boolean = false, hidden: String = "", order: String = "", since: Long? = null, pages: Int = 1, titlesOnly: Boolean = false, ifNoneMatch: String? = null): JSONObject {
        val span = if (since == null) SESSION_INDEX_WINDOW else pages * SESSION_PAGE_LIMIT
        var readTo = System.currentTimeMillis() / 1000.0
        // Filters run in Hermes, so the 200-row window holds only what the drawer shows.
        val hiddenSources = hiddenSourceNames(hidden)
        val rows = LinkedHashMap<String, JSONObject>()
        var offset = 0
        // The quiet tick's tag goes with the first page: a 304 ends the read there, and a new page is used, not asked for again.
        var etag = ""
        while (offset < span) {
            val limit = minOf(SESSION_PAGE_LIMIT, span - offset)
            val page = c.nativeGet("/api/sessions", sessionListPage(c.auth.profile, archived, threads, hiddenSources, order, limit, offset), ifNoneMatch = ifNoneMatch?.takeIf { offset == 0 })
            if (page.optBoolean("_not_modified")) return page
            if (offset == 0) etag = page.string("_etag")
            val items = listOf("sessions", "items", "data").firstNotNullOfOrNull { page.opt(it) as? JSONArray } ?: error("Hermes returned an unreadable conversation list")
            for (index in 0 until items.length()) {
                val row = items.opt(index) as? JSONObject ?: error("Hermes returned an unreadable conversation list")
                val id = row.string("id", row.string("session_id"))
                require(id.matches(storedSessionId)) { "Hermes returned a conversation without a valid identity" }
                require(ownedByProfile(row)) { "The conversation list belongs to another profile" }
                rows.putIfAbsent(id, row)
            }
            if (items.length() < limit) { readTo = 0.0; break }
            if (since != null) {
                // Hermes adds every old pin to each page, so a pin says nothing about how far back the page goes.
                (0 until items.length()).map(items::getJSONObject).filterNot { nativeSessionFlag(it, "pinned") }
                    .map { it.optDouble("last_active", 0.0) }.filter { it > 0 }.minOrNull()?.let { readTo = it }
                if (readTo < since) break
            }
            offset += limit
        }
        // A thread waiting for its first post is still a channel the owner has: list empty threads with the others.
        val mergedThreads = mutableSetOf<String>()
        if (!threads && !archived) {
            val empty = try {
                c.nativeGet("/api/sessions", sessionListPage(c.auth.profile, archived = false, threads = true, hiddenSources, order))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                // Only the empty threads wait for the next refresh; a sign-in that ended still ends here.
                if (e is NativeAuthExpiredException || e is LoopbackSessionRefreshFailed || e is CachedIdentityMismatch || e is ApiFailure && e.status == 401) throw e
                etag = "" // and the next tick asks again
                null
            }
            val items = listOf("sessions", "items", "data").firstNotNullOfOrNull { empty?.opt(it) as? JSONArray } ?: JSONArray()
            for (index in 0 until items.length()) {
                val row = items.opt(index) as? JSONObject ?: continue
                val id = row.string("id", row.string("session_id"))
                // Only an empty thread joins (an older Hermes may ignore the sources filter); empty plain chats stay out.
                if (!id.matches(storedSessionId) || !ownedByProfile(row) || row.optInt("message_count") > 0 ||
                    row.string("source").lowercase() !in THREAD_SOURCES) continue
                if (rows.putIfAbsent(id, row) == null) mergedThreads += id
            }
        }
        // The ids go in the address: the calendar's longer read asks here for the first ones only, and for the rest in parts of its own.
        readPluginMarks(c, if (since == null) rows.keys else rows.keys.take(SESSION_INDEX_WINDOW), drawing = true)
        // A chat marked as a thread (made where Hermes cannot store the thread source) reads as one; the lane and the empty ones are read by id.
        if (!archived) {
            val marked = ThreadMarks.ids(c.scope)
            if (marked.isNotEmpty()) {
                rows.forEach { (id, row) -> if (id in marked) row.put("source", BEACON_THREAD_SOURCE) }
                markedThreadRows(marked.filter { it !in rows }.takeLast(MARKED_THREAD_FETCH_LIMIT)).forEach { (id, row) ->
                    // A thread with messages is already in the main list's window; the lane lists every marked thread.
                    if (threads || row.optInt("message_count") == 0) { if (rows.putIfAbsent(id, row) == null) mergedThreads += id }
                }
            }
        }
        // REST has no include_hidden option. The gateway's lists are read-only and do not resume an agent.
        if (archived) {
            rows.entries.removeAll { !nativeSessionFlag(it.value, "archived") }
            val saved = c.savedArchived.filter { it.string("profile") == c.auth.profile }.associateBy(::sessionRowId)
            fun unchanged(candidate: JSONObject): JSONObject? = saved[sessionRowId(candidate)]?.takeIf { row ->
                candidate.optDouble("last_active_at") == row.optDouble("last_active") && candidate.optInt("message_count") == row.optInt("message_count")
            }?.copy()?.apply { remove("system_prompt"); remove("model_config") }?.put("hidden", true)?.put("title", candidate.string("title"))?.put("pinned", nativeSessionFlag(candidate, "pinned"))
            c.archivedPart?.invoke(rows.map { (id, row) -> listedRow(id, row) }, null)
            var closed = 0
            val authority = c.nativeSessionAuthority()
            fun inView(source: String) = if (threads) source in THREAD_SOURCES else source !in hiddenSources
            val last = hiddenChats(authority, span, query) { listed, stored, back ->
                // What the list says already is asked of no chat's own row. A voice-only chat has no messages, and always a title.
                val candidates = listed.filter {
                    val source = it.string("source").lowercase()
                    source != "cron" && !hiddenByHermes(it) && (source.isEmpty() || inView(source)) && (it.optInt("message_count", 1) > 0 || it.string("title").isNotBlank()) &&
                        (query.isBlank() || it.string("title").contains(query, true) || sessionRowId(it).contains(query, true))
                }
                val due = if (since == null) candidates else candidates.filterNot { it.optDouble("last_active_at") < since }
                // Newest activity first, except the open ones: past the calendar's first day the rest is older.
                var more = !stored || since == null || !(back < since)
                val page = mutableListOf<JSONObject>()
                for (part in due.chunked(HIDDEN_CHAT_PART)) {
                    val asked = coroutineScope {
                        val permits = Semaphore(6)
                        part.map { candidate -> async { unchanged(candidate) ?: permits.withPermit {
                            val id = sessionRowId(candidate)
                            require(id.matches(storedSessionId)) { "Conversation list is unavailable. Try again." }
                            // Verify the flag, including when the two bounded list windows moved during the read.
                            val row = try { c.nativeGet("/api/sessions/$id", mapOf("profile" to c.auth.profile)) }
                                catch (error: ApiFailure) { if (error.status == 404) return@withPermit null else throw error }
                            require(ownedByProfile(row) && row.string("id", row.string("session_id")) == id) { "Conversation list belongs to another profile" }
                            // As Hermes' own lists leave them out: with them the rows outgrow the copy the phone saves.
                            row.remove("system_prompt"); row.remove("model_config")
                            // A chat in segments: the list tells its newest one, its own row the first.
                            if (!candidate.isNull("last_active_at")) row.put("last_active", candidate.get("last_active_at")).put("message_count", candidate.optInt("message_count"))
                            row
                        } } }.awaitAll()
                    }
                    val hiddenRows = part.zip(asked).mapNotNull { (candidate, row) ->
                        val source = row?.string("source")?.lowercase() ?: return@mapNotNull null
                        if (nativeSessionFlag(row, "hidden") && (candidate.optInt("message_count", row.optInt("message_count")) > 0 || row.optBoolean("_voice_chat")) && inView(source)) sessionRowId(candidate) to row else null
                    }
                    rows += hiddenRows
                    if (stored) closed += hiddenRows.size
                    page += hiddenRows.map { (id, row) -> listedRow(id, row) }
                    // The list shows each part. The calendar counts all its days at each call, so it takes a whole page and how far back that goes.
                    if (since == null) { c.archivedPart?.invoke(page.toList(), null); page.clear() }
                    if (since == null && closed >= SESSION_INDEX_WINDOW || since != null && stored && asked.any { it != null && it.optDouble("last_active") < since }) { more = false; break }
                }
                if (since != null || due.isEmpty()) c.archivedPart?.invoke(page, if (stored && back > 0) maxOf(readTo, back) else null)
                more
            }
            // A full list may leave out older hidden chats. It comes newest activity first, so the calendar knows them back to its last row, whose time only the row's own read tells.
            if (since != null && !authority && last.size >= span) readTo = maxOf(readTo, last.asReversed().firstNotNullOfOrNull { row ->
                val own = try { c.nativeGet("/api/sessions/${sessionRowId(row)}", mapOf("profile" to c.auth.profile)) }
                    catch (error: ApiFailure) { if (error.status == 404) null else throw error }
                own?.optDouble("last_active", 0.0)?.takeIf { it > 0 }
            } ?: (System.currentTimeMillis() / 1000.0))
        } else rows.entries.removeAll { nativeSessionFlag(it.value, "hidden") || nativeSessionFlag(it.value, "archived") }
        val window = if (archived || mergedThreads.any(rows::containsKey)) rows.entries.sortedByDescending { (_, row) -> row.optDouble(if (order == "created") "started_at" else "last_active", row.optDouble("started_at", 0.0)) } else rows.entries.toList()
        // Hermes back-fills every pin onto a page, so a pinned chat stays past the window after a re-sort too.
        // The calendar's own pages already bound its reading: a cut here would take chats out of days it calls read.
        val listed = window.filterIndexed { index, entry -> since != null || index < span || nativeSessionFlag(entry.value, "pinned") }.filter { (id, row) -> query.isBlank() || row.string("title").contains(query, true) || id.contains(query, true) }
            .map { (id, row) -> id to row }
        // Words inside the messages find a chat too: Hermes' own search answers for the chats a title cannot.
        if (archived) c.archivedPart?.invoke(emptyList(), null)
        // The window ends at the newest chats; Hermes looks through the titles of all the others. Where it cannot, its search of the messages names some of them.
        val older = if (query.isBlank() || archived || readTo == 0.0) emptyList() else olderTitles(query, threads, hiddenSources)
        val named = listed + older.orEmpty().filter { (id, row) -> listed.none { (shownId, shown) ->
            shownId == id || rowIsChat(shown, id) || rowIsChat(row, shownId) } }
        val shown = named + (if (query.isBlank() || titlesOnly && older != null) emptyList() else sessionContentHits(query, archived, threads, hiddenSources, named.map { it.first }.toSet()))
        return json("sessions" to JSONArray(shown.map { (id, row) -> listedRow(id, row) }),
            "search_scope" to "Conversation titles and message text", "limit" to span, "complete" to (readTo == 0.0 && window.size <= span))
            .apply { if (since != null) put("read_to", readTo); if (ifNoneMatch != null) put("_etag", etag) }
    }

    /** Hermes writes the words small and its titles only in A to Z, so a word with another capital or small letter is found by its longest piece without one. */
    private fun storedWords(query: String): String =
        query.map { if (it > '\u007f' && (it.isUpperCase() || it.isLowerCase())) '\n' else it }.joinToString("").split('\n').maxBy { it.trim().length }.trim().take(200)

    /** The stored chats whose title holds [query], newest activity first; null when this Hermes cannot search them. */
    private suspend fun olderTitles(query: String, threads: Boolean, hiddenSources: List<String>): List<Pair<String, JSONObject>>? {
        val trimmed = query.trim()
        val literal = storedWords(trimmed)
        // Words without such a piece ("привет") are asked for without their first letter, the one a title writes large.
        // A single letter is kept whole: it still names an older title in a case the store cannot fold.
        val words = literal.ifEmpty { trimmed.lowercase().let { if (it.length <= 1) it else it.drop(1) }.take(200) }
        if (words.isBlank()) return emptyList()
        val variants = if (literal.isEmpty() && trimmed.length == 1 && trimmed[0].isLetter() && trimmed.lowercase() != trimmed.uppercase())
            listOf(trimmed.lowercase(), trimmed.uppercase()).distinct() else listOf(words)
        val rows = mutableListOf<JSONObject>()
        for (variant in variants) {
            rows += try { c.nativeRpc("session.list", json("profile" to c.auth.profile, "scope" to "stored", "query" to variant, "limit" to GATEWAY_LIST_LIMIT, "picker" to true)).rows("sessions") }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    if (e is NativeAuthExpiredException || e is LoopbackSessionRefreshFailed || e is CachedIdentityMismatch || e is ApiFailure && e.status == 401) throw e
                    return null
                }
        }
        return rows.filter { row ->
            val source = row.string("source").lowercase()
            sessionRowId(row).matches(storedSessionId) && row.string("title").contains(trimmed, true) &&
                if (threads) source in THREAD_SOURCES else source != "cron" && source !in hiddenSources && row.optInt("message_count") > 0
        }.distinctBy(::sessionRowId).map { sessionRowId(it) to it.put("last_active", it.optDouble("last_active_at", it.optDouble("started_at", 0.0))) }
            .sortedByDescending { it.second.optDouble("last_active") }
    }

    private fun listedRow(id: String, row: JSONObject): JSONObject = row.copy().withPromptLines().put("session_id", id).put("profile", c.auth.profile)
        .put("archived", nativeSessionFlag(row, "archived") || nativeSessionFlag(row, "hidden")).put("pinned", nativeSessionFlag(row, "pinned"))

    /** Each bot's own chat and a shared space's rooms: hidden by Hermes, not archived by the owner. */
    private fun hiddenByHermes(row: JSONObject) = row.string("title") == "Bot Chat" || row.string("source").lowercase() == "bot_room"

    /**
     * The hidden chats among Hermes' own lists, as each page comes: the chats open in it, by start, then the others (`stored`), newest activity first,
     * until [part] wants no more; `back` is when the page's last chat was used, where Hermes says it. The list with the hidden ones is read beside the one without: both keep one order, so a chat the first has shown by a
     * page and the second has not is hidden. The older gateway has one list, by activity, and refuses `scope`; its last answer comes back.
     * Hermes finds a search's words among the others itself; it takes them there alone.
     */
    private suspend fun hiddenChats(authority: Boolean, span: Int, query: String, part: suspend (listed: List<JSONObject>, stored: Boolean, back: Double) -> Boolean): List<JSONObject> {
        var picker = authority
        var words = storedWords(query)
        suspend fun page(hidden: Boolean, vararg more: Pair<String, Any?>): JSONObject {
            val params = json("profile" to c.auth.profile, "limit" to if (authority) GATEWAY_LIST_LIMIT else span, *more).apply {
                if (hidden) put("include_hidden", true)
                // The last activity.
                if (hidden && picker) put("picker", true)
                if (words.isNotEmpty() && has("scope")) put("query", words)
            }
            return try { c.nativeRpc("session.list", params) } catch (error: ApiFailure) {
                // An earlier Hermes with session authority refuses query, one before it picker too.
                if (error.status != 4001 || error.message != "invalid_params") throw error
                if (params.has("query")) words = "" else if (params.has("picker")) picker = false else throw error
                page(hidden, *more)
            }
        }
        val visible = HashSet<String>()
        suspend fun hiddenOf(all: List<JSONObject>, shown: List<JSONObject>, stored: Boolean): Boolean {
            shown.mapTo(visible, ::sessionRowId)
            return part(all.filter { sessionRowId(it) !in visible }.distinctBy(::sessionRowId), stored, all.lastOrNull()?.optDouble("last_active_at") ?: Double.NaN)
        }
        val (shown, all) = coroutineScope { listOf(false, true).map { async { page(it).rows("sessions") } }.awaitAll() }
        // A full list left some out; active_list has no limit and does not say which are hidden, so each one's own row does.
        val open = if (authority && all.size == GATEWAY_LIST_LIMIT) all + c.nativeRpc("session.active_list", json("profile" to c.auth.profile)).rows("sessions") else all
        if (!hiddenOf(open, shown, stored = !authority) || !authority) return all
        var cursors = listOf<String?>("", "") // "" is the first page, null none any more.
        do {
            val pages = coroutineScope { cursors.mapIndexed { index, cursor -> async { cursor?.let {
                page(index == 1, "scope" to "stored", *(if (it.isEmpty()) emptyArray() else arrayOf<Pair<String, Any?>>("cursor" to it)))
            } } }.awaitAll() }
            cursors = pages.map { page -> page?.string("next_cursor")?.ifEmpty { null } }
            val more = hiddenOf(pages[1]!!.rows("sessions"), pages[0]?.rows("sessions").orEmpty(), stored = true)
        } while (more && cursors[1] != null)
        return all
    }

    /** Remember a chat as a thread on this phone and in the plugin (for the owner's other phones and scheduled posts); without the plugin route this phone still lists it. */
    private suspend fun markAsThread(id: String) {
        ThreadMarks.add(c.scope, id)
        try { c.nativeRequest("/api/plugins/beacon/mobile/sessions/$id/thread", "POST", JSONObject()) }
        catch (e: CancellationException) { throw e } catch (_: Exception) { /* an older plugin: the mark on this phone is enough to list it */ }
    }

    /** The marked threads the index did not return (the thread source filter cannot match them), read by id; a chat Hermes no longer has loses its mark. */
    private suspend fun markedThreadRows(ids: List<String>): List<Pair<String, JSONObject>> = coroutineScope {
        val permits = Semaphore(6)
        ids.map { id -> async { permits.withPermit {
            try {
                val row = c.nativeGet("/api/sessions/$id", mapOf("profile" to c.auth.profile))
                if (row.string("id", row.string("session_id")) == id && ownedByProfile(row) && !nativeSessionFlag(row, "hidden") && !nativeSessionFlag(row, "archived"))
                    id to row.copy().put("session_id", id).put("source", BEACON_THREAD_SOURCE) else null
            } catch (e: Exception) {
                if (e is CancellationException || e is NativeAuthExpiredException || e is LoopbackSessionRefreshFailed || e is CachedIdentityMismatch || e is ApiFailure && e.status == 401) throw e
                if (e is ApiFailure && e.status == 404) ThreadMarks.remove(c.scope, id)
                null
            }
        } } }.awaitAll().filterNotNull()
    }

    /** One search read with History's own sources. */
    private suspend fun searchRead(path: String, query: String, threads: Boolean, hiddenSources: List<String>, more: Map<String, String>): JSONObject =
        c.nativeGet(path, mapOf("profile" to c.auth.profile, "q" to query.trim().take(200)) + more +
            if (threads) mapOf("sources" to THREAD_SOURCES.joinToString(",")) else mapOf("exclude_sources" to (listOf("cron") + hiddenSources).distinct().joinToString(",")))

    /** The chats whose message text matches [query], from Hermes' own search (the stock dashboard route); a search that fails only leaves the title matches. */
    private suspend fun sessionContentHits(query: String, archived: Boolean, threads: Boolean, hiddenSources: List<String>,
        alreadyListed: Set<String>): List<Pair<String, JSONObject>> {
        val page = try { searchRead("/api/sessions/search", query, threads, hiddenSources, mapOf("limit" to "30")) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is NativeAuthExpiredException || e is LoopbackSessionRefreshFailed || e is CachedIdentityMismatch || e is ApiFailure && e.status == 401) throw e
                return emptyList()
            }
        val queryWords = SearchQuery(query, history = true)
        val hits = page.rows("results").mapNotNull { row ->
            val id = row.string("session_id", row.string("id"))
            val source = row.string("source").lowercase()
            val role = row.string("role")
            // A chat the title search already lists is not read again for its message text.
            if (id in alreadyListed || !id.matches(storedSessionId) || !ownedByProfile(row) || source == "cron" ||
                role.isNotEmpty() && role != "user" && role != "assistant" && role != "tool" ||
                archived && (if (threads) source !in THREAD_SOURCES else source in hiddenSources) ||
                !archived && (nativeSessionFlag(row, "archived") || nativeSessionFlag(row, "hidden"))) null else id to row
        }
        // Hermes searches the stored text, which includes the notes it writes into a user row (a photo's description and file path). Only words the owner can see count.
        return coroutineScope {
            val permits = Semaphore(4)
            hits.map { (id, row) -> async(Dispatchers.Default) { permits.withPermit {
                val session = contentHitSession(id)
                val (snippet, cronDelivery, failure) = visibleContentHit(id, row, queryWords, session) ?: return@withPermit null
                val hidden = nativeSessionFlag(session, "hidden")
                if (archived && (if (hidden) hiddenByHermes(session) else !nativeSessionFlag(row, "archived"))) null
                else id to row.copy().put("hidden", hidden)
                    .put("snippet", snippet.takeIf { row.string("role") in setOf("user", "assistant", "tool") &&
                        it.isNotBlank() && queryWords.matches(SearchText(searchSnippetExcerpt(it))) })
                    .put("schedule_failure_line", failure?.let(::failureWords))
                    .put("schedule_failure_name", failure?.name?.take(300))
                    .apply { if (cronDelivery) put("display_kind", "cron_delivery") }
            } } }.awaitAll().filterNotNull()
        }
    }

    /**
     * Row 148: the words said in this profile's chats, message by message, from the plugin. An older plugin answers 404, a busy one 429.
     * [hiddenSources] and the two views are History's own.
     */
    internal suspend fun messageHits(query: String, hiddenSources: List<String> = emptyList(), threads: Boolean = false, archived: Boolean = false): List<MessageHit> {
        val queryWords = SearchQuery(query, history = true)
        val page = searchRead(MESSAGE_SEARCH_PATH, query, threads, hiddenSources, mapOf("limit" to "$MESSAGE_SEARCH_LIMIT") + if (archived) mapOf("archived" to "1") else emptyMap())
        return coroutineScope {
            val permits = Semaphore(4)
            page.rows("results").map { row ->
                async(Dispatchers.Default) {
                    val session = row.string("session_id")
                    val chat = row.string("chat_id", session)
                    val id = row.optLong("id")
                    if (id <= 0 || !session.matches(storedSessionId) || !chat.matches(storedSessionId)) return@async null
                    var snippet = row.string("snippet")
                    var sender = ""
                    val role = row.string("role")
                    var kind = row.string("kind")
                    var failure: ScheduleFailure? = null
                    if (role == "user") {
                        // A goal, loop or heartbeat turn of Hermes' own is no hit. Without the gateway's kind it can be a prompt a person sent again
                        // (Try again): only its row's metadata, which the plugin leaves out, tells. So does what he typed with a photo.
                        val saved = json("role" to "user", "content" to row.string("text"))
                        if (automaticPromptLabel(row.string("text")) != null || "\n[screenshot]\n" in row.string("text")) {
                            if (kind == "internal_notification") return@async null
                            val full = permits.withPermit { hitRow(session, id) } ?: return@async null
                            if (automaticRowLabel(full) != null) return@async null
                            saved.put("display_metadata", full.opt("display_metadata"))
                        }
                        // Hermes keeps its own notes inside an owner's row: only a hit in words the owner can see counts, and only those are shown.
                        val said = messageContentText("user", historyRowContent(saved))
                        val shown = Message("", role, splitAttachedMedia(said).text, displayKind = kind).namedIn(row.optJSONObject("messenger")?.let(::sharedMessengerChat) == true)
                        val mirror = if (kind.isEmpty() && isMessengerSource(row.string("source"))) splitSchedulePost(said, mirrored = true) else null
                        if (mirror != null) kind = "cron_delivery"
                        val post = mirror ?: channelPost(kind, role, shown.text)
                        val notice = post?.body ?: shown.text
                        failure = if (kind == "cron_delivery") scheduleFailure(notice, post?.job.orEmpty()) else null
                        sender = failure?.name ?: post?.job ?: shown.sender
                        val searchable = failure?.let { searchableFailureText(it) + "\n" + notice } ?: if (post != null) "$sender\n$notice" else notice
                        val candidate = SearchText(searchable)
                        if (!markedSearchMatch(candidate, historyMarkedWords(snippet)) && !queryWords.matches(candidate)) return@async null
                        val shownText = if (searchable == notice) candidate else SearchText(notice)
                        snippet = when {
                            failure != null -> notice
                            snippet.contains(">>>") && !showsHermesText(snippet) &&
                                foldSearchText(searchSnippetExcerpt(snippet)) in foldSearchSpace(shownText.folded) -> boundedHistorySnippet(snippet)
                            else -> queryWords.excerpt(shownText)
                        }
                    } else if (role == "assistant" && snippetMayContainLoopMarker(snippet)) {
                        val saved = permits.withPermit { hitRow(session, id, assistant = true) } ?: return@async null
                        val candidate = SearchText(messageContentText(role, historyRowContent(saved)))
                        if (!queryWords.matches(candidate)) return@async null
                        snippet = queryWords.excerpt(candidate)
                    } else {
                        snippet = if (snippet.contains(">>>")) boundedHistorySnippet(snippet) else queryWords.excerpt(SearchText(snippet))
                    }
                    MessageHit(c.auth.profile, session, id, chat, role, snippet, row.string("title"), row.optDouble("timestamp", 0.0), row.string("source").lowercase(), kind, sender,
                        titleSource = dev.hermes.android.ui.historyRowSource(row).lowercase(), failure = failure)
                }
            }.awaitAll().filterNotNull()
        }
    }

    /** One saved row read by its id, for a plugin hit that needs its display metadata; null when the row cannot be read. */
    private suspend fun hitRow(session: String, id: Long, assistant: Boolean = false): JSONObject? {
        val scoped = mapOf("profile" to c.auth.profile)
        val page = try {
            if (assistant) readHistoryMessagesPath(c, "/api/sessions/$session/messages/$id", scoped + ("inline_images" to "false"))
            else readHistoryMessagesPath(c, "/api/sessions/$session/messages/around", scoped + mapOf("row_id" to "$id", "limit" to "1"))
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            if (e is NativeAuthExpiredException || e is LoopbackSessionRefreshFailed || e is CachedIdentityMismatch || e is ApiFailure && e.status == 401) throw e
            return null
        }
        if (!ownedByProfile(page)) return null
        val row = if (assistant) page.optJSONObject("message") else page.rows("messages").firstOrNull()
        return row?.takeIf { historyRowId(it) == id }
    }

    /** The chat's own row: whether Hermes keeps it hidden (archived from a sidebar) and whether several people share it; unreadable reads as neither. */
    private suspend fun contentHitSession(id: String): JSONObject = try { c.nativeGet("/api/sessions/$id", mapOf("profile" to c.auth.profile)) }
        catch (e: Exception) {
            if (e is CancellationException || e is NativeAuthExpiredException || e is LoopbackSessionRefreshFailed || e is CachedIdentityMismatch || e is ApiFailure && e.status == 401) throw e
            JSONObject()
        }
    /** Use the snippet's visible row when available, or the newest visible match for a tool or older hit. */
    private suspend fun visibleContentHit(id: String, hit: JSONObject, query: SearchQuery, session: JSONObject): Triple<String, Boolean, ScheduleFailure?>? {
        val hitRole = hit.string("role")
        val snippet = hit.string("snippet")
        // The stock search cut has no message id; check stored assistant words as we do for a tool hit.
        val assistantHit = hitRole == "assistant" && snippetMayContainLoopMarker(snippet)
        if (hitRole != "user" && hitRole != "tool" && !assistantHit) return Triple(
            if (snippet.contains(">>>")) boundedHistorySnippet(snippet) else query.excerpt(SearchText(snippet)), false, null,
        )
        val shared = sharedMessengerChat(session)
        val messenger = isMessengerSource(session.string("source").ifBlank { hit.string("source") })
        val page = try { readHistoryMessages(c, id, mapOf("profile" to c.auth.profile, "order" to "latest", "limit" to "$HISTORY_WINDOW", "offset" to "0", "inline_images" to "false")) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (e is NativeAuthExpiredException || e is LoopbackSessionRefreshFailed || e is CachedIdentityMismatch || e is ApiFailure && e.status == 401) throw e
                return null
            }
        val toolHit = hitRole == "tool"
        if (toolHit && !ownedByProfile(page)) return null
        val excerpt = if (toolHit) "" else searchSnippetExcerpt(snippet)
        val foldedExcerpt = foldSearchText(excerpt)
        val namedSnippet = Message("", "user", snippet).namedIn(shared).text
        val visibleExcerpt = if (namedSnippet == snippet) foldedExcerpt else foldSearchText(searchSnippetExcerpt(namedSnippet))
        val marks = if (toolHit) emptyList() else historyMarkedWords(snippet)
        val safeSnippet = visibleExcerpt.isNotEmpty() && !showsHermesText(snippet)
        var newest: Triple<String, Boolean, ScheduleFailure?>? = null
        fun preview(text: String, cron: Boolean, failure: ScheduleFailure?) =
            Triple(if (failure != null) failureWords(failure) else query.excerpt(SearchText(text)), cron, failure)
        // Hermes pages from the newest end but returns the messages in chronological order.
        for (row in page.rows("messages").asReversed()) {
            val role = row.string("role")
            val kind = row.string("display_kind")
            if (kind == "hidden" || toolHit && !ownedByProfile(row)) continue
            if (role == "assistant" && (toolHit || assistantHit)) {
                val words = splitAttachedMedia(messageContentText(role, historyRowContent(row))).text
                val candidate = SearchText(words)
                if (words.isNotBlank() && !isSteeringText(words) && query.matches(candidate)) return Triple(query.excerpt(candidate), false, null)
                continue
            }
            if (assistantHit || role != "user" || automaticRowLabel(row) != null) continue
            val ownsSnippet = foldedExcerpt.isNotEmpty() && foldedExcerpt in foldSearchText(foldSearchSpace(messageContentText(role, savedRowContent(row))))
            if (!ownsSnippet && newest != null) continue

            // A finished background job's row is searched as its card reads, never in Hermes' own words around it.
            val completion = completionResult(row, messenger)
            val raw = if (completion == null) splitAttachedMedia(messageContentText("user", historyRowContent(row))).text else ""
            if (toolHit && isSteeringText(raw)) continue
            val post = if (completion == null) channelPost(kind, "user", raw) else null
            val cron = completion?.kind == "cron" || post != null
            val visible = if (completion != null) {
                if (cron) completion.report else completion.headline + "\n" + completion.report
            } else post?.body ?: Message("", "user", raw).namedIn(shared).text
            val failure = completion?.failure ?: post?.let { scheduleFailure(it.body, it.job) }
            val words = failure?.let { searchableFailureText(it) + "\n" + visible }
                ?: if (cron) (completion?.headline?.plus("\n") ?: post?.job?.plus("\n").orEmpty()) + visible else visible
            val candidate = SearchText(words)
            if (!(ownsSnippet && markedSearchMatch(candidate, marks)) && !query.matches(candidate)) continue
            val shownText = if (words == visible) candidate else SearchText(visible)

            if (ownsSnippet && failure == null && marks.isNotEmpty() && safeSnippet && visibleExcerpt in foldSearchSpace(shownText.folded))
                return Triple(boundedHistorySnippet(namedSnippet), cron, null)
            if (ownsSnippet || toolHit) return Triple(if (failure != null) failureWords(failure)
                else query.excerpt(shownText), cron, failure)
            newest = Triple(visible, cron, failure)
        }
        // A cron result can be older than the transcript page, and FTS can clip its delivery label in half.
        val notice = if (looksLikeScheduleNotice(excerpt)) excerpt else excerpt.substringAfter(']', "").trimStart()
        if (looksLikeScheduleNotice(notice)) {
            val kind = if (notice.startsWith('\u26D4')) ScheduleFailureKind.NotStart else ScheduleFailureKind.Finish
            val failure = scheduleFailure(notice) ?: ScheduleFailure(kind, "")
            return Triple(failureWords(failure), true, failure)
        }
        return newest?.let { (words, cron, failure) -> preview(words, cron, failure) }
    }

    /**
     * Read-only transcript: stock metadata plus the newest [HISTORY_WINDOW] messages (Relay getSessionMessages, LATEST).
     * Browsing creates no socket, resume or live identity. Model confirmation may supply an unprompted native shell
     * before its first saved row. The UI keeps the requested id; compression still requires a verified descendant chain.
     */
    internal suspend fun passiveHistory(requested: String, liveShell: JSONObject? = null): JSONObject {
        require(requested.matches(storedSessionId)) { "Invalid native stored session identity" }
        val scoped = mapOf("profile" to c.auth.profile)
        val window = scoped + mapOf("order" to "latest", "limit" to "$HISTORY_WINDOW", "offset" to "0", "inline_images" to "false")
        val link = NativePairing.capture(c.scope)
        val readAt = System.nanoTime()
        return coroutineScope {
            // The three reads leave together; the projection below still applies metadata, messages, then voice.
            val voice = async { voiceArchive(requested) }
            val metaRead = async {
                try { Result.success(c.nativeGet("/api/sessions/$requested", scoped)) }
                catch (e: CancellationException) { throw e }
                catch (e: Throwable) { Result.failure(e) }
            }
            // A live shell names a runtime the stored row may not have yet: its own messages are the transcript, so the page is read only
            // once metadata proves the row exists (the old order); a normal open reads it beside metadata.
            val pageRead = if (liveShell == null) async {
                try {
                    Result.success(readHistoryMessages(c, requested, window))
                } catch (e: CancellationException) { throw e }
                catch (e: Throwable) { Result.failure(e) }
            } else null
            val meta = try { metaRead.await().getOrThrow() } catch (error: ApiFailure) {
                val messages = liveShell?.optJSONArray("messages")
                // Native unpersisted resumes name stored_session_id; only runtime pivots may precede the first prompt.
                if (error.status != 404 || liveShell == null || liveShell.has("session_key") || liveShell.string("stored_session_id") != requested ||
                    messages == null || liveShell.opt("message_count") !is Number || liveShell.optDouble("message_count") != messages.length().toDouble() ||
                    messages.objects().size != messages.length() || messages.objects().any { it.string("display_kind") != "model_switch" } ||
                    liveShell.optBoolean("running") || liveShell.opt("inflight") !in listOf(null, JSONObject.NULL)) {
                    throw if (exactHistoryNotFound(error)) HistorySessionNotFound(error, link) else error
                }
                return@coroutineScope withVoiceHistory(sessionProjection(liveShell, nativeSessionBinding(c.scope, liveShell)), requested, voice.await())
            }
            require(meta.string("id", meta.string("session_id")) == requested && ownedByProfile(meta)) { "Conversation scope changed" }
            val page = pageRead?.await()?.getOrThrow() ?: readHistoryMessages(c, requested, window)
            require(ownedByProfile(page)) { "Conversation scope changed" }
            val resolved = page.string("session_id")
            require(resolved.matches(storedSessionId)) { "Hermes returned a conversation without a valid identity" }
            if (resolved != requested) requireDescendant(requested, resolved, scoped)
            val rows = historyPageRows(page)
            val pagination = page.optJSONObject("pagination")
            val projection = meta.copy().withPromptLines().apply { remove("id"); remove("runtime_session_id"); remove("active_stream_id"); if (has("provider")) put("model_provider", opt("provider")); if (has("cwd")) put("workspace", opt("cwd")) }
                .put("session_id", requested).put("stored_session_id", resolved).put("profile", c.auth.profile)
                .put("_history_metadata_stamp", nativeHistoryStamp(meta)?.let(::JSONArray))
                .put("messages", rows).put("history_limit", HISTORY_WINDOW)
                .put("history_truncated", pagination?.optBoolean("has_more", rows.length() >= HISTORY_WINDOW) ?: (rows.length() >= HISTORY_WINDOW))
                .put("_history_next_cursor", historyNextCursor(page))
            withVoiceHistory(storedSessionSettings(projection), requested, voice.await()).also { pageReadStarts[it] = readAt }
        }
    }

    internal suspend fun olderHistory(requested: String, resolved: String, cursor: String): Pair<List<JSONObject>, String> {
        require(requested.matches(storedSessionId) && cursor.isNotBlank())
        val page = readHistoryMessages(c, requested, mapOf("profile" to c.auth.profile, "order" to "latest", "limit" to "200", "inline_images" to "false", "before_cursor" to cursor))
        require(ownedByProfile(page) && page.string("session_id") == resolved) { "Conversation scope changed" }
        val pagination = requireNotNull(page.optJSONObject("pagination"))
        val next = historyNextCursor(page)
        val rows = historyPageRows(page).objects()
        require(rows.size <= 200 && pagination.opt("has_more") is Boolean && next != cursor &&
            (pagination.optBoolean("has_more") == next.isNotBlank()) && (rows.isNotEmpty() || next.isBlank()))
        return rows to next
    }

    private fun historyPageRows(page: JSONObject): JSONArray {
        val messages = page.opt("messages") as? JSONArray ?: page.opt("data") as? JSONArray
            ?: error("Hermes returned an unreadable conversation history")
        val rows = JSONArray()
        for (index in 0 until messages.length()) {
            val row = (messages.opt(index) as? JSONObject)?.copy() ?: error("Hermes returned an unreadable conversation history")
            // Dashboard rows carry the SQLite row id as numeric `id`; gateway rows name it `row_id` (Relay MessageItem.resolvedRowId).
            historyRowId(row)?.takeIf { it > 0L }?.let { row.put("row_id", it) }
            if (row.string("role") == "user") {
                val content = row.string("content")
                val paths = persistedImagePaths(content)
                val attachments = row.optJSONArray("attachments") ?: JSONArray()
                paths.filterNot { path -> attachments.objects().any { it.string("path") == path } }.forEach { path ->
                    attachments.put(json("path" to path, "name" to path.substringAfterLast('/').substringAfterLast('\\')))
                }
                // Saved inline bytes stay authoritative even if the original file changes or disappears.
                val images = Regex("(?m)^\\[image]$").findAll(content).toList()
                if (row.optLong("row_id") > 0) images.forEachIndexed { imageIndex, _ ->
                    val canonical = if (paths.size == images.size) attachments.objects().firstOrNull { it.string("path") == paths[imageIndex] && !it.has("history_image_index") } else null
                    (canonical ?: json("name" to "Image ${imageIndex + 1}").also(attachments::put))
                        .put("history_row_id", row.optLong("row_id")).put("history_image_index", imageIndex)
                }
                if (attachments.length() > 0) row.put("attachments", attachments)
            }
            rows.put(row)
        }
        return rows
    }

    internal suspend fun historyImage(requested: String, rowId: Long, imageIndex: Int): NativeMediaBytes {
        require(requested.matches(storedSessionId) && rowId > 0 && imageIndex in 0..499) { "Invalid historical image identity" }
        val scoped = mapOf("profile" to c.auth.profile)
        val page = try { readHistoryMessagesPath(c, "/api/sessions/$requested/messages/around", scoped + mapOf("row_id" to "$rowId", "limit" to "1")) }
        catch (error: ApiFailure) {
            if (error.status != 404) throw error
            // Around addresses current-session prompts; a compression ancestor can still be in the displayed newest window.
            val compact = readHistoryMessages(c, requested, scoped + mapOf("order" to "latest", "limit" to "$HISTORY_WINDOW", "inline_images" to "false"))
            require(ownedByProfile(compact)) { "Historical image belongs to another profile" }
            val rows = compact.rows("messages")
            val index = rows.indexOfFirst { it.optLong("id", it.optLong("row_id")) == rowId }
            require(index >= 0) { "This image is outside the loaded history window. Reopen the conversation." }
            readHistoryMessages(c, requested, scoped + mapOf("order" to "latest", "limit" to "1", "offset" to "${rows.size - index - 1}", "inline_images" to "true"))
        }
        require(ownedByProfile(page)) { "Historical image belongs to another profile" }
        val resolved = page.string("session_id")
        require(resolved.matches(storedSessionId)) { "Invalid historical conversation identity" }
        if (resolved != requested) requireDescendant(requested, resolved, scoped)
        val row = page.rows("messages").single()
        require(row.optLong("id", row.optLong("row_id")) == rowId && row.string("role") == "user") { "This image changed. Reopen it to see it." }
        val content = row.opt("content")
        val parts = (content as? JSONArray)?.objects() ?: listOfNotNull(content as? JSONObject)
        val part = parts.filter { it.string("type") in setOf("image_url", "input_image", "image") }.getOrNull(imageIndex) ?: error("Historical image is unavailable")
        val source = part.optJSONObject("image_url")?.string("url") ?: part.string("image_url")
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            val header = source.substringBefore(',').lowercase(java.util.Locale.ROOT)
            require(source.length <= 32 * 1024 * 1024 && source.contains(',') && header.matches(Regex("data:image/(?:png|jpg|jpeg|gif|webp|avif|svg\\+xml);base64"))) { "Historical image exceeds the native preview limit or has an unsupported MIME type" }
            NativeMediaBytes(java.util.Base64.getDecoder().decode(source.substringAfter(',')), header.removePrefix("data:").removeSuffix(";base64"))
        }
    }

    /** A different returned id is a compression descendant only if the native chain runs from [requested] to [resolved]. */
    private suspend fun requireDescendant(requested: String, resolved: String, scoped: Map<String, String>) {
        val chain = c.nativeGet("/api/sessions/$requested/latest-descendant", scoped)
        require(validDescendantChain(chain, requested, resolved) { it.matches(storedSessionId) } && ownedByProfile(chain)) {
            "Conversation history belongs to another conversation"
        }
    }
    internal suspend fun workspacePath(stored: String, path: String): String {
        if (path.startsWith('/') || path.matches(Regex("^[A-Za-z]:[/\\\\].*"))) return path
        require(stored.isNotBlank()) { "Choose a native conversation first" }
        c.nativeSession(stored)
        val result = c.nativeSessionSnapshot()
        val cwd = result.optJSONObject("info")?.string("cwd").orEmpty()
        require(cwd.isNotBlank()) { "Native conversation has no working directory" }
        return cwd.trimEnd('/', '\\') + "/" + path.removePrefix("./")
    }
    private fun sessionProjection(result: JSONObject, b: NativeSessionBinding): JSONObject {
        val o = (result.optJSONObject("info")?.copy() ?: JSONObject()).apply { result.keys().forEach { put(it, result.opt(it)) } }.withPromptLines().apply { if (has("provider")) put("model_provider", opt("provider")); if (has("cwd")) put("workspace", opt("cwd")) }.put("session_id", b.storedSessionId).put("stored_session_id", b.storedSessionId).put("runtime_session_id", b.runtimeSessionId).put("profile", b.scope.profile)
        // Agent construction/history hydration is not a turn; the first prompt must still send.
        if (result.optBoolean("running") || result.has("inflight") && !result.isNull("inflight") || result.string("status") in setOf("streaming", "running", "working", "waiting")) o.put("active_stream_id", b.runtimeSessionId)
        return o
    }
    suspend fun stream(path: String, q: Map<String, String>, lastId: String, onOpen: (suspend () -> Unit)? = null, callback: suspend (SseEvent) -> Unit) {
        try {
        val b = c.nativeSession(q["session_id"])
        val own = q["own_admission"].orEmpty()
        // The first link of the phone's own send asks for the replay once, so its first word comes one round trip sooner.
        if (path == "/api/chat/stream") c.nativeReplay(lastId, askOnce = own.isNotBlank(), sentAt = q["replay_from"].orEmpty()) else c.nativeReplay(beforePrompt = true)
        // The subscription is live (rules27): the caller learns the link works before any event comes, and a turn waiting on a card sends none.
        onOpen?.invoke()
        val statusLines = mutableSetOf<String>()
        var replyRuns = false
        val bound = c.nativeSessionSnapshot()
        val boundGeneration = nativeReplayNumber(bound.opt("execution_generation")).takeIf { bound.optBoolean("running") }
        c.nativeEvents { raw ->
            val params = raw.optJSONObject("params") ?: JSONObject()
            if (params.string("type") == "gateway.ready") return@nativeEvents
            val payload = (params.optJSONObject("payload") ?: params).shallowCopy().withPromptLines().put("session_id", b.storedSessionId)
            params.string("type").takeIf { it.startsWith("subagent.") || it in setOf("agent.terminal.output", "terminal.close") }?.let { payload.put("event", it) }
            payload.remove("_wire_id")
            if (raw.has("id") && raw.string("method") in setOf("approval", "clarify")) payload.put("_wire_id", raw.get("id"))
            payload.remove("_live_completion_ms")
            if (params.string("type") == "message.complete" && raw.has("_live_completion_ms"))
                payload.put("_live_completion_ms", raw.getLong("_live_completion_ms"))
            // Its arrival says nothing of when the model thought: it was missed, or the thought came whole after the response. On the first link of his own send that turn is heard from its start.
            val missed = if (own.isBlank()) raw.has(UNTIMED) else params.string("admission_id") != own
            if (missed && params.string("type") in setOf("reasoning.delta", "message.delta", "message.complete") || params.string("type") == "reasoning.available" ||
                raw.optString("method") == "reconciliation.required" && (own.isBlank() || params.has("gap"))) payload.put(UNTIMED, true)
            val promptId = if (params.has("payload")) payload.string("prompt_id") else ""
            // Hermes stamps each frame of the turn it runs with that turn's admission (session_events.publish, stamped at the claim in session_authority._stamp_claim).
            // The payload's own admission_id is not that stamp, so the stamp is kept under its own key.
            params.string("admission_id").takeIf(String::isNotBlank)?.let { payload.put("turn_admission_id", it) }
            // steer-129 part 4: and that turn's execution generation, so a steer can name the turn shown at its tap (delta3 MUST 3).
            val generation = (params.opt("execution_generation") as? Number)?.toLong()?.takeIf { it >= 0 }
            generation?.let { replyRuns = true; payload.put("turn_generation", it) }
            val authorityEpoch = params.opt("authority_epoch") as? Number
            authorityEpoch?.let { payload.put("turn_authority_epoch", it) }
            if (raw.has(UNTIMED)) payload.put("_replayed", true)
            // Resume can already name a newer running turn than the first frames after the saved cursor.
            val older = path == "/api/chat/stream" && generation != null && boundGeneration != null && authorityEpoch != null &&
                authorityEpoch.toLong() == bound.optLong("authority_epoch", -1) && generation < boundGeneration
            val members = bound.rows("pending").takeIf { params.string("type") == "message.start" && generation == boundGeneration }
                ?.filter { it.string("status") == "started" && nativeReplayNumber(it.opt("execution_generation")) == generation }
            if (!members.isNullOrEmpty()) payload.put("_turn_members", JSONArray(members.map { it.string("admission_id") }))
            if (older && params.string("type") != "message.complete") return@nativeEvents
            if (older) payload.put("_older_turn", true)
            val type = if (raw.optString("method") == "reconciliation.required") { params.optJSONObject("history")?.let { payload.put("session", sessionProjection(it, b)) }; if (path == "/api/session/stream") "session_updated" else "state_saved" } else when (params.string("type", raw.string("method"))) {
                "message.delta" -> "token"
                "reasoning.delta", "reasoning.available" -> "reasoning"
                // Hermes' thinking_callback: a spinner face, an empty clear or an explained wait, each replacing the last (gateway/local_viewer_events.py). A status line, not reasoning.
                "thinking.delta" -> "thinking"
                "message.interim" -> "interim_assistant"
                "error" -> "error"
                "message.start" -> "server_turn_started"
                "message.complete" -> if (path == "/api/session/stream") "session_updated"
                    // The end of a message that never started names its admission and no generation (session_authority._settle_cancelled): a running reply goes on.
                    else if (generation == null && params.string("admission_id").isNotBlank() && (replyRuns || c.nativeSessionSnapshot().optBoolean("running"))) "native_event"
                    else if (payload.string("status") == "error") { payload.put("message", payload.string("failure_reason", payload.string("error", "Native Hermes turn failed"))); "error" } else "done"
                "tool.start" -> "tool"
                "tool.complete" -> "tool_complete"
                // Named as the running tool is; the `tool_call` bridge has no tool to name until its arguments are whole.
                "tool.generating" -> payload.string("name").let { name ->
                    if (name.isBlank() || name == "tool_call") "native_event" else {
                        payload.put("message", toolStatusLine(payload))
                        "warning"
                    }
                }
                "tool.progress" -> if (payload.string("tool_id").isBlank()) "native_event" else "tool_progress"
                "subagent.spawn_requested", "subagent.start", "subagent.complete", "terminal.close" -> "background_activity_changed"
                "session.title" -> "title"
                "session.info" -> "session_info"
                // Hermes' own usage after each model call of the turn (gateway/session_usage.py usage_frame): the composer's ring reads it while the turn runs.
                "session.usage" -> "metering"
                "approval" -> "approval"
                "clarify" -> "clarify"
                "request.cancel" -> "request_cancel"
                // The canonical authority asks and withdraws its questions as events carrying the prompt (gateway/session_pending_controls.py), not as requests.
                "approval.request" -> if (promptId.isBlank()) "native_event" else "approval"
                "clarify.request" -> if (promptId.isBlank()) "native_event" else "clarify"
                "approval.settled", "clarify.settled" -> if (promptId.isBlank()) "native_event" else "request_cancel"
                // 164: Hermes' connect/install card and each of its target transitions.
                "connection.request" -> "connection.request"
                "connection.update" -> "connection.update"
                // A local-viewer review summary (gateway/session_refine.py, run_turn_runner.py) is a learning line, not a turn.
                "review.summary" -> {
                    val summary = payload.string("text")
                    if (summary.isBlank()) "native_event" else { payload.put("message", summary); "review_summary" }
                }
                "agent.print", "agent_print" -> {
                    val raw = payload.string("text").trim()
                    val text = bareStatusLine(raw)
                    when {
                        // ROW 523: the twin a gateway prints just before a schedule's outcome is the same news, so it is the same line, not a status.
                        scheduleOutcomeKind(raw).isNotBlank() -> { payload.put("message", raw); "schedule_outcome" }
                        text.isEmpty() || !statusLines.add(text) -> "native_event"
                        else -> { payload.put("message", text); "warning" }
                    }
                }
                "status.update" -> {
                    val text = payload.string("text")
                    if (text.isBlank()) "warning" else {
                        val outcome = payload.string("kind") == "schedule_outcome"
                        // ROW 523: what became of a schedule card is one of the chat's own lines, never a status line passing over it.
                        if (!outcome) statusLines += bareStatusLine(text)
                        payload.put("message", text)
                        when {
                            outcome -> "schedule_outcome"
                            // A fallback switch is the one status line a reopen must keep: the answer came from another model.
                            payload.string("kind") == "compacted" -> "compaction"
                            payload.string("kind") == "fallback" || fallbackStatusLine.containsMatchIn(text) -> "fallback_switch"
                            else -> { payload.put("message", phoneStatusLine(text)); "warning" }
                        }
                    }
                }
                // Hermes' side results and cards are lines of their own, not a warning over the chat.
                "btw.complete" -> if (payload.string("text").isBlank()) "native_event" else { payload.put("message", payload.string("text")); "btw_complete" }
                "background.complete" -> if (payload.string("text").isBlank()) "native_event" else { payload.put("message", payload.string("text")); "background_complete" }
                "plugin.card" -> if (payload.string("text").isBlank()) "native_event" else { payload.put("message", payload.string("text")); "plugin_card" }
                "notification.show" -> "notification"
                "notification.clear" -> "notification_clear"
                "reaction" -> if (payload.string("kind") == "vibe") "reaction" else "native_event"
                "session.control.update" -> "control"
                "todo.updated" -> "todo"
                else -> "native_event"
            }
            if (raw.has("id")) {
                payload.put("id", raw.opt("id")).put("approval_id", params.string("request_id", raw.string("id"))).put("clarify_id", raw.opt("id"))
            }
            // A canonical prompt is known by its id: the card is answered and withdrawn by it.
            if (promptId.isNotBlank() && type in setOf("approval", "clarify", "request_cancel")) {
                payload.put("id", promptId)
                if (type == "approval") payload.put("approval_id", promptId) else if (type == "clarify") payload.put("clarify_id", promptId)
            }
            payload.put("stream_id", b.runtimeSessionId)
            val epoch = params.string("replay_epoch")
            callback(SseEvent(type, payload.toString(), if (params.has("seq")) "${b.runtimeSessionId}:${if (epoch.isBlank()) "" else "$epoch:"}${params.optLong(JOINED_SEQ, params.optLong("seq"))}" else ""))
            if (path == "/api/chat/stream" && !older && type in setOf("done", "error")) throw NativeTurnEnded()
        } } catch (_: NativeTurnEnded) { } finally { c.closeNative() }
    }
}
