package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.rows
import dev.hermes.android.core.shallowCopy
import dev.hermes.android.core.string
import dev.hermes.android.keepPhoneOnly
import dev.hermes.android.push.combinedChatCopy
import dev.hermes.android.historyStopsInsideATurn
import dev.hermes.android.savedSendRow
import dev.hermes.android.confirmedEmptyHistory
import dev.hermes.android.sameChatProjection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * chat-live 435 (PLAN 186): the newest rows of a chat, merged by row id into the copy this phone already holds, so a chat whose turn ended while the
 * owner was in another chat or another signed-in profile is current before it is opened. A page that does not overlap the copy is a gap:
 * [mergedNewestRows] answers null and [writeNewestChatCopy] reads the whole chat instead.
 *
 * The JVM view model cannot be built in this project (no Robolectric: `theFirstFrameReadsTheScopeThatSignedIn` in `data/AccountCacheBoundaryTest`
 * records that), so the decision lives in these pure functions and the tests drive them directly.
 */
internal const val CHAT_COPY_ROW_WINDOW = 30
internal const val CHAT_COPY_READ_MAX_BYTES = 4 * 1024 * 1024

/** Hermes' completion (`observers.completion`) and its failed turn: the notices that say a chat's turn is over. */
internal val turnEndKinds = setOf("completion", "failure")

/** The notices whose chat holds new rows: an ended turn, a schedule's post, and the watcher's notice for a chat changed on another surface. */
internal val chatCopyEventKinds = turnEndKinds + setOf("task_result", "chat_changed")

/** One chat whose rows a signal moved, under the profile that owns them, whether the signal says its turn ended, and whether a [first] copy is wanted: a schedule's post stands in its bubble. */
internal data class ChatCopyTarget(val profile: String, val session: String, val ended: Boolean = false, val first: Boolean = false)

/**
 * The scope a notice's chat copy lives under: the profile that owns the chat, not the one this phone happens to be signed in to. The owner reads across
 * profiles, and the copy written while they were in another one is the copy their open paints.
 */
internal fun chatCopyScope(owner: Scope, target: ChatCopyTarget): Scope = owner.copy(profile = target.profile, session = target.session)

/** The chats a page of Hermes' notices names, in page order, one per chat; anything else in the page is an approval, a call or a test. */
internal fun chatCopyTargets(events: List<JSONObject>, fallbackProfile: String = ""): List<ChatCopyTarget> = events.asSequence()
    .mapNotNull { event ->
        val kind = event.string("kind")
        if (kind !in chatCopyEventKinds) return@mapNotNull null
        val session = event.string("session_id").ifBlank { event.string("conversation_id") }
        val profile = event.string("profile").ifBlank { fallbackProfile }
        ChatCopyTarget(profile, session, ended = kind in turnEndKinds, first = kind == "task_result").takeIf { profile.isNotBlank() && session.matches(chatSessionPattern) }
    }
    .fold(mutableListOf<ChatCopyTarget>()) { named, target ->
        val at = named.indexOfFirst { it.profile == target.profile && it.session == target.session }
        if (at < 0) named += target else named[at] = combinedChatCopy(named[at], target)
        named
    }

private val chatSessionPattern = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}")

/** Whether [value] can be a chat id Hermes named, in a notice or on a push's route. */
internal fun validChatSession(value: String): Boolean = value.matches(chatSessionPattern)

/** The chat's own object inside a saved copy: Hermes' legacy `/api/session` answer wraps it, a canonical projection does not. */
internal fun chatCopyBody(copy: JSONObject): JSONObject = copy.optJSONObject("session") ?: copy

private fun chatRowId(row: JSONObject): String =
    historyMessageUid(row).takeIf(String::isNotBlank)?.let { "uid:$it" }
        ?: row.string("row_id", row.string("_row_id", row.string("id")))

/**
 * The copy with the rows this page adds, or null when the page cannot be placed against it and the whole chat must be read. The page is Hermes' newest
 * [window] rows in chronological order; the copy is what this phone holds. Rows the copy already has are kept once, by row id, and the result stays
 * bounded by the copy's own history limit so a long chat does not grow on every refresh.
 */
internal fun mergedNewestRows(prior: JSONObject, page: JSONObject, window: Int = CHAT_COPY_ROW_WINDOW): JSONObject? {
    val before = chatCopyBody(prior)
    val oldRows = before.rows("messages")
    if (page.optJSONArray("messages")?.length() == 0) return prior.copy().also {
        chatCopyBody(it).put("messages", JSONArray()).put("message_count", 0).apply { remove("history_truncated"); remove("_history_next_cursor") }
    }
    val nextRows = page.rows("messages")
    if (nextRows.isEmpty()) return null
    val complete = page.optJSONObject("pagination")?.opt("has_more") == false
    val oldKeys = oldRows.map(::chatRowId)
    val nextKeys = nextRows.map(::chatRowId)
    val start = if (complete) 0 else oldKeys.indexOf(nextKeys.first())
    if (!complete) {
        if (start < 0 || nextKeys.any(String::isBlank)) return null
        val overlap = oldKeys.drop(start)
        if (nextKeys.take(overlap.size) != overlap) return null
        // An older answer without DISPLAY metadata must still prove that it is an ordinary ascending page.
        if (page.optJSONObject("pagination")?.has("has_more") != true && nextRows.none { it.has("active") } &&
            nextRows.mapNotNull(::historyRowId).zipWithNext().any { (a, b) -> a >= b }) return null
    }
    val oldByKey = oldRows.associateBy(::chatRowId)
    val combined = oldRows.take(start) + nextRows.map { row ->
        val old = oldByKey[chatRowId(row)]
        if (old == null || historyRowId(old) != historyRowId(row) || isArchivedHistoryRow(old) != isArchivedHistoryRow(row)) row
        else old.shallowCopy().apply { row.keys().forEach { put(it, row.opt(it)) } }
    }
    val limit = before.optInt("history_limit").takeIf { it > 0 } ?: maxOf(window, combined.size)
    val retained = combined.takeLast(limit)
    val cursor = when {
        retained.firstOrNull() === combined.firstOrNull() && start > 0 -> before.string("_history_next_cursor")
        retained.firstOrNull()?.let(::chatRowId) == nextKeys.first() -> historyNextCursor(page)
        else -> ""
    }
    val merged = before.copy().put("messages", JSONArray(retained)).put("_history_next_cursor", cursor)
        .put("history_truncated", !complete && (before.optBoolean("history_truncated") || start == 0) || combined.size > limit)
    if (complete) merged.put("message_count", nextRows.count { !isArchivedHistoryRow(it) })
    else if (combined.none(::isArchivedHistoryRow)) merged.put("message_count", maxOf(before.optInt("message_count"), page.optInt("message_count"), combined.size))
    return if (prior.optJSONObject("session") == null) merged else prior.copy().put("session", merged)
}

/**
 * The copy after a notice said its turn ended: a stream it still names is one nothing follows, so its next open would attach a dead turn and wait on it.
 * The rows are untouched; only the claim to be running goes.
 */
internal fun endedChatCopy(copy: JSONObject): JSONObject = copy.copy().also { ended ->
    chatCopyBody(ended).put("active_stream_id", "").put("running", false)
}

/**
 * Whether the chat's rows, read after a turn ended, show a newer turn at work. No small answer of Hermes names a running turn, but its rows do: an
 * ended turn closes on an assistant row, a failed one too (agent/turn_failure_copy.py), so rows that stop inside a turn belong to the next one.
 * That turn's own row can still be on its way: then [record], the turn this phone follows, names a send the rows do not hold.
 */
internal fun newerTurnRuns(rows: List<JSONObject>, record: JSONObject?): Boolean {
    val submission = record?.string("submission_id").orEmpty()
    return historyStopsInsideATurn(rows) || submission.isNotBlank() && savedSendRow(rows, submission, "", record?.string("user_row_id").orEmpty()) == null
}

/** The copy this phone holds for a chat, and where a newer one goes: the app's own cache, or a test's map. */
internal interface ChatCopyStore {
    suspend fun held(scope: Scope): JSONObject?
    suspend fun write(scope: Scope, copy: JSONObject, prior: JSONObject?): Boolean
}

/** The app's copies: the projection cache, under the scope the chat belongs to. */
internal fun chatCopyStore(cache: ProjectionCache): ChatCopyStore = object : ChatCopyStore {
    override suspend fun held(scope: Scope): JSONObject? =
        cache.read(scope, "session")?.let { raw -> withContext(Dispatchers.Default) { runCatching { JSONObject(raw) }.getOrNull() } }
    override suspend fun write(scope: Scope, copy: JSONObject, prior: JSONObject?): Boolean {
        val fresh = chatCopyBody(copy)
        val submission = fresh.string("_display_submission_id")
        val before = prior?.let(::chatCopyBody)
        val undone = before?.takeIf { confirmedEmptyHistory(fresh) && sameChatProjection(it, fresh) }
            ?.rows("messages")?.takeIf { it.isNotEmpty() }
        val expected = prior?.toString()
        return cache.writeSession(scope, beforeWrite = {
            if (submission.isNotBlank() && cache.displayEnded(scope, submission)) return@writeSession false
            if ((submission.isNotBlank() || undone != null) && read(scope, "session") != expected) return@writeSession false
            if (undone != null) retireUndoneBox(scope, undone)
            true
        }) { copy.toString() }
    }
}

/** Hermes' answers for one chat: its newest rows, and the whole chat when those cannot be placed against the copy. */
internal interface ChatCopySource {
    suspend fun newestRows(): JSONObject?
    suspend fun wholeChat(): JSONObject?
}

/** A chat's own answers from a client already bound to [profile]; an answer for another chat or profile is no answer at all. */
internal fun chatCopySource(client: BeaconClient, profile: String, session: String): ChatCopySource = object : ChatCopySource {
    override suspend fun newestRows(): JSONObject? = try {
        val page = readHistoryMessages(client, session, mapOf(
            "profile" to profile, "order" to "latest", "limit" to "$CHAT_COPY_ROW_WINDOW", "offset" to "0", "inline_images" to "false",
        ), maxBytes = CHAT_COPY_READ_MAX_BYTES)
        page.takeIf {
            it.string("session_id") == session && it.string("profile").let { answered -> answered.isBlank() || answered == profile } &&
                it.optJSONArray("messages") != null
        }
    } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }

    override suspend fun wholeChat(): JSONObject? = try {
        val response = client.get("/api/session", mapOf("session_id" to session))
        val fresh = response.optJSONObject("session") ?: response
        response.takeIf { fresh.string("session_id") == session && fresh.string("profile").let { answered -> answered.isBlank() || answered == profile } && fresh.optJSONArray("messages") != null }
    } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; null }
}

/** One chat's reads go one after the other: an older answer that comes late never replaces what a later notice brought. */
private val copyTurns = List(16) { Mutex() }

/**
 * A chat's copy brought up to date from Hermes (PLAN 186): the newest rows merged by row id into what this phone already holds, the whole chat when the page
 * does not touch it (a gap), and the running claim cleared when the notice says the turn ended. Null when this phone holds no copy of the chat — a chat
 * never opened here has nothing to go stale — when Hermes cannot answer for it, or when the cache refuses it. With [first] a chat this phone holds no copy of, or only the list's
 * preview of, is read whole and saved. [stillRuns] looks at the rows just read: a newer turn at work keeps its claim.
 */
internal suspend fun writeNewestChatCopy(store: ChatCopyStore, source: ChatCopySource, scope: Scope, ended: Boolean, first: Boolean = false,
    stillRuns: (List<JSONObject>) -> Boolean = { false }): JSONObject? = copyTurns[scope.key.hashCode().mod(copyTurns.size)].withLock {
    val held = store.held(scope)
    val prior = held?.takeUnless { first && chatCopyBody(it).optBoolean("_preview_window") }
    if (prior == null && !first) return@withLock null
    val merged = prior?.let { held -> source.newestRows()?.let { mergedNewestRows(held, it) } }
        ?: source.wholeChat()?.let { whole -> prior?.let { keepPhoneOnly(it, whole) } ?: whole } ?: return@withLock null
    val copy = if (ended && !stillRuns(chatCopyBody(merged).rows("messages"))) endedChatCopy(merged) else merged
    copy.takeIf { store.write(scope, it, held) }
}
