package dev.hermes.android.core

import dev.hermes.android.ui.rowActivityMillis
import org.json.JSONObject

/**
 * Every chat's row, not only the open one: while Beacon is in front one list read keeps the drawer current. The read is the same
 * account/profile-scoped `/api/sessions` the drawer itself uses, never one request or socket per chat.
 */
internal const val QUIET_INDEX_INTERVAL_MS = 10_000L
internal const val QUIET_INDEX_BACKOFF_MAX_MS = 60_000L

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
