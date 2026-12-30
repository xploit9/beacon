package dev.hermes.android.data

import dev.hermes.android.core.copy
import dev.hermes.android.core.string
import org.json.JSONObject

/**
 * perf-be contract, 10 December 2026: one read for History across every profile, and an ETag on every answer.
 *
 * The route is additive: a plugin that predates it answers 404 and the app keeps its per-profile `/api/sessions`
 * reads, so nothing here is required for the drawer to work. What it buys is the row the audit ranked slowest: one
 * round trip instead of one per profile, and a 304 with no body when nothing changed.
 */
internal const val HISTORY_ALL_PATH = "/api/plugins/beacon/mobile/history"
internal const val HISTORY_ALL_LIMIT = "200"

/** What one single-call History answer means to the drawer. */
internal sealed interface HistoryAllRead {
    /** Every profile the plugin could read; [missing] is the profiles it refused, as a failed per-profile read would be. */
    class Rows(val rows: List<JSONObject>, val tag: String, val missing: List<String>, val profiles: List<String>, val counts: Map<String, Int> = emptyMap()) : HistoryAllRead
    /** 304: this view's rows are still exactly what Hermes would send, so the drawn rows stay and nothing is blanked. */
    data object Unchanged : HistoryAllRead
    /** No such route (older plugin), or an answer this app cannot use: the caller reads one profile at a time instead. */
    data object Unsupported : HistoryAllRead
}

/**
 * One answer, decided without a client: [status] and the raw [body], the [profiles] the caller asked for, and the
 * answer's own `ETag` [tag]. Rows keep the caller's profile order and carry their profile, so a single read's rows are
 * shaped exactly like the per-profile loop's and nothing downstream has to know which path answered. A caller that has
 * saved no catalogue yet asks with no profiles at all: the answer's own profile order is then the only order there is,
 * and [HistoryAllRead.Rows.profiles] reports the one it used.
 *
 * Only a clean 200 becomes [HistoryAllRead.Rows]. Everything else - a 404, a 500, a body that will not parse, a 200 with
 * no profiles object - is [HistoryAllRead.Unsupported], so the fallback is always the path the app had before this call.
 */
internal fun historyAllOutcome(status: Int, body: String, profiles: List<String>, tag: String): HistoryAllRead {
    if (status == 304) return HistoryAllRead.Unchanged
    if (status != 200) return HistoryAllRead.Unsupported
    val answer = runCatching { JSONObject(body) }.getOrNull() ?: return HistoryAllRead.Unsupported
    val listed = answer.optJSONObject("profiles") ?: return HistoryAllRead.Unsupported
    val order = profiles.ifEmpty { listed.keys().asSequence().toList() }
    val counts = linkedMapOf<String, Int>()
    val rows = buildList {
        for (name in order) {
            val sessions = listed.optJSONObject(name)?.optJSONArray("sessions") ?: continue
            val repeated = counts.put(name, sessions.length()) != null
            for (index in 0 until sessions.length()) {
                val row = sessions.optJSONObject(index) ?: continue
                // Only a repeated profile can hand the same newly parsed row out twice.
                add((if (repeated) row.copy() else row).put("profile", name))
            }
        }
    }
    val missing = answer.optJSONArray("missing")?.let { array -> List(array.length()) { array.optString(it) } }.orEmpty()
        .map(String::trim).filter { it.isNotBlank() && (profiles.isEmpty() || it in profiles) }
    return HistoryAllRead.Rows(rows, tag.ifBlank { answer.string("etag") }, missing, order, counts)
}

/**
 * Whether the drawer draws this row: a chat holding at least one message, or a thread channel that has not been posted
 * in yet (the drawer lists empty threads), from a source the caller has not hidden.
 */
internal fun historyDraws(row: JSONObject, hiddenSources: Set<String>): Boolean {
    val source = row.string("source").trim().lowercase(java.util.Locale.ROOT)
    return source !in hiddenSources && (row.optInt("message_count") > 0 || source in THREAD_SOURCES)
}

/**
 * What the drawer can use from one single read's answer (Root, 10 Dec round 4c).
 *
 * The drawer's list is this caller's chats that hold a message, plus the empty threads, newest first - what the release
 * app has always read with `min_messages=1`. A profile's page the store cut short is complete, so the rows the drawer
 * hides in it are simply dropped. A profile's page that is full is the newest `limit` owned rows whatever they are: a
 * row the drawer hides inside it has pushed an older chat of that profile out of the window, so the answer is not the
 * drawer's list and the per-profile read must answer instead of drawing it.
 */
internal fun historyAllForDrawer(read: HistoryAllRead, limit: Int, hiddenSources: Set<String>): HistoryAllRead {
    if (read !is HistoryAllRead.Rows) return read
    // The route caps every profile on its own, so a profile that answered a full page was cut short: if one of its rows
    // is a row the drawer hides, an older chat of that profile sits outside the window and this answer is not the list.
    val cutShort = read.rows.groupBy { it.string("profile") }.any { (_, rows) ->
        rows.size >= limit && rows.any { !historyDraws(it, hiddenSources) }
    }
    if (cutShort) return HistoryAllRead.Unsupported
    return HistoryAllRead.Rows(read.rows.filter { historyDraws(it, hiddenSources) }, read.tag, read.missing, read.profiles, read.counts)
}
