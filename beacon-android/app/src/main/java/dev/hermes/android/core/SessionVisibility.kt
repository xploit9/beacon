package dev.hermes.android.core

import org.json.JSONObject

fun sessionRowId(row: JSONObject): String = row.string("session_id", row.string("id"))
/** A row without a profile (an older cached index) belongs to [profile], so it matches its refreshed, profile-tagged copy. */
fun sessionRowKey(row: JSONObject, profile: String = ""): String = "${row.string("profile", profile)}:${sessionRowId(row)}"

/** Only rows from this exact view can fill in for a profile that did not answer. */
internal fun List<JSONObject>.withUnreadableProfiles(previous: List<JSONObject>, unreadable: List<String>, profile: String): List<JSONObject> {
    if (unreadable.isEmpty() || previous.isEmpty()) return this
    return (this + previous.filter { it.string("profile", profile) in unreadable }).distinctBy { sessionRowKey(it, profile) }
}

fun visibleSessionRows(rows: List<JSONObject>, confirmed: List<JSONObject>, query: String, archived: Boolean, profile: String = ""): List<JSONObject> {
    if (archived || query.isNotBlank()) return rows
    // Beacon's own row of a chat in which nothing waits.
    val shown = confirmed.filterNot { it.optBoolean("wordless") }
    val ids = shown.map { sessionRowKey(it, profile) }.toSet()
    return shown + rows.filterNot { sessionRowKey(it, profile) in ids }
}

fun sessionIndexCurrent(request: Long, latest: Long, revision: Long, currentRevision: Long): Boolean = request == latest && revision == currentRevision

/** A blank query can paint its own saved rows; a search keeps its separate result list. */
fun listRowsPaintable(query: String): Boolean = query.isBlank()

/** Chat rows archived on this phone, shown under Archived and kept out of All. */
internal fun withArchivedRows(rows: List<JSONObject>, records: Collection<Pair<Scope, JSONObject>>, scope: Scope, profiles: List<String>, query: String, archived: Boolean): List<JSONObject> {
    val mine = records.filter { (owner, _) -> owner.copy(profile = scope.profile) == scope.copy(session = "") && owner.profile in profiles }.map { it.second }
    if (mine.isEmpty()) return rows
    val keys = mine.map { sessionRowKey(it) }.toSet()
    if (!archived) return rows.mapNotNull { row -> if (sessionRowKey(row, scope.profile) !in keys) row else if (query.isBlank()) null else row.copy().put("archived", true) }
    val listed = rows.map { sessionRowKey(it, scope.profile) }.toSet()
    return mine.filter { sessionRowKey(it) !in listed && (query.isBlank() || it.string("title").contains(query.trim(), ignoreCase = true)) }.map { it.copy() } + rows
}
