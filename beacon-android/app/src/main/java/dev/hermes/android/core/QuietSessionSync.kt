package dev.hermes.android.core
import dev.hermes.android.data.AppPreferences
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.ui.rowActivityMillis
import org.json.JSONArray
import org.json.JSONObject

internal fun savedHistoryIndex(rows: List<JSONObject>, hidden: String, order: String): String =
    json("sessions" to JSONArray(rows), "hidden_sources" to hidden, "order" to order).toString()

internal fun JSONObject?.answersHistory(preferences: AppPreferences) = this != null && optJSONArray("sessions") != null &&
    optString("hidden_sources") == preferences.historyHiddenSources.sorted().joinToString(",") && optString("order", "recent") == preferences.historyOrder

/**
 * Every chat's row, not only the open one: while Beacon is in front one list read keeps the drawer current. The read is the same
 * account/profile-scoped `/api/sessions` the drawer itself uses, never one request or socket per chat.
 */
internal const val QUIET_INDEX_INTERVAL_MS = 10_000L
internal const val QUIET_INDEX_BACKOFF_MAX_MS = 60_000L

/**
 * One conditional list read for a tick (188): the tag Hermes last answered this profile's list with goes back as `If-None-Match`, so an
 * unchanged drawer costs a 304 with no body instead of two to four full reads per profile. Null is that 304, and the rows on screen stand.
 * What changed is read as the drawer reads it, from that same first page. A tag answers only the question it came with; the caller keeps [tags] once the rows are on screen.
 * shortcut: a 304 is about the drawer's first page. A change in rows 101-200, an empty thread or a plugin mark alone shows at the drawer's next own read; ask for those too when that is too late.
 */
internal suspend fun quietSessionList(c: BeaconClient, key: String, query: Map<String, String>, tags: MutableMap<String, String>, completeness: (Boolean) -> Unit = {}): List<JSONObject>? {
    val asked = "$key $query"
    val list = c.get("/api/sessions", query + ("if_none_match" to tags[asked].orEmpty()))
    if (list.optBoolean("_not_modified")) return null
    completeness(list.optBoolean("complete"))
    list.string("_etag").takeIf(String::isNotBlank)?.let { tags[asked] = it }
    return list.rows("sessions")
}

/**
 * A tick belongs to the plain chat list only, and never to a call: a search, the archived view and threads each have their own rows and
 * filters, and a read of the full list would swap them under the owner; a call owns the phone's connection (the owner's live report is a
 * degraded link during a Beacon call), so the tick waits until it ends.
 */
internal fun quietIndexDue(foreground: Boolean, signedIn: Boolean, listOpen: Boolean, query: String, archived: Boolean, threads: Boolean, callActive: Boolean): Boolean =
    foreground && signedIn && !callActive && !(listOpen && (query.isNotBlank() || archived || threads))

/** Failed ticks wait longer, up to a minute; a successful tick waits the normal interval again. Nothing is shown for either. */
internal fun quietIndexWait(failures: Int): Long =
    (QUIET_INDEX_INTERVAL_MS shl failures.coerceIn(0, 3)).coerceAtMost(QUIET_INDEX_BACKOFF_MAX_MS)

/** A listed count that caught up, or a later server update, supersedes the local confirmation. */
internal fun acknowledgeListedSessions(scope: Scope, server: List<JSONObject>, confirmed: MutableMap<String, JSONObject>) {
    for (row in server) {
        val rowScope = scope.copy(profile = row.string("profile", scope.profile))
        val key = "${rowScope.key}:${sessionRowId(row)}"
        val local = confirmed[key] ?: continue
        if (row.optInt("message_count") >= local.optInt("message_count") || rowActivityMillis(row) > rowActivityMillis(local))
            confirmed.remove(key)
    }
}

/** Only outstanding sends and creates can override the fresh list. Previously displayed rows carry no such authority. */
internal fun quietSessionRows(server: List<JSONObject>, confirmed: MutableMap<String, JSONObject>, scope: Scope): List<JSONObject> {
    acknowledgeListedSessions(scope, server, confirmed)
    val prefix = "${scope.key}:"
    val outstanding = confirmed.filterKeys { it.startsWith(prefix) }.values.associateBy(::sessionRowId)
    val rows = server.map { row -> outstanding[sessionRowId(row)] ?: row }
    val listed = server.mapTo(mutableSetOf(), ::sessionRowId)
    return visibleSessionRows(rows, outstanding.filterKeys { it !in listed }.values.toList(), "", false, scope.profile)
}

/** The tick changed nothing: the drawer keeps the exact rows it has, so nothing recomposes and no scroll or selection moves. */
internal fun sameSessionRows(before: List<JSONObject>, after: List<JSONObject>): Boolean =
    before.size == after.size && before.indices.all { before[it].toString() == after[it].toString() }
