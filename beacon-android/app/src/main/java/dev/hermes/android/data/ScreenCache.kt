package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

internal const val PC_FILES_PATH = "/api/pc/files"
/** Hermes' detail for a folder path it does not have: the only 404 Files may walk up from. */
internal const val PC_FOLDER_NOT_FOUND = "Path not found"
/** The statuses Hermes itself refuses a folder with: not a folder (400), outside what it may open (403), no longer there (404). */
internal val PC_FOLDER_REFUSED = setOf(400, 403, 404)

internal fun JSONObject.hasPcFolder(): Boolean =
    (opt("path") as? String)?.isNotBlank() == true && optJSONArray("entries") != null

internal fun JSONObject.matchesPcFolder(scope: Scope?, directory: String): Boolean =
    scope != null && string("_scope_key") == scope.key && opt("_requested_path") == directory

/** The folder asked for is gone, so Files may move to its nearest parent: a 404 that says anything else (a Hermes without the route) is not that. */
internal fun JSONObject.pcFolderGone(): Boolean =
    optInt("_status") == 404 && string("_detail") == PC_FOLDER_NOT_FOUND

/** Reads whose last good answer is kept on the phone: configuration lists, never messages or secrets (MCP server configs can carry env secrets, so only a redacted copy is kept). The one per-chat read is the chat's project.
 *  Bot Mode also keeps its roster here with each group's newest line (140 characters), like a chat list's preview; the row is encrypted and cleared on sign-out. */
val screenReadPaths = setOf(
    "/api/profiles", "/api/tools/toolsets", "/api/commands/catalog", "/api/projects", "/api/projects/tree", "/api/plugins/beacon/mobile/voice-settings",
    "/api/crons", "/api/crons/all", "/api/crons/delivery-options", "/api/crons/history", "/api/plugins/beacon/mobile/tasks/capabilities", "/api/plugins/beacon/mobile/cron/suggestions",
    // Idea 236: the automations Hermes ships (its own catalogue), so Create schedule offers them before the read answers.
    "/api/cron/blueprints",
    PC_FILES_PATH, "/api/models", "/api/profile/approval-mode", "/api/plugins/beacon/mobile/history-retention",
    HERMES_SETTINGS_PATH,
    "/api/projects/for-session", "/api/plugins/kanban/boards",
    // The notification page's push status: sender and registered-phone counts, no tokens.
    "/api/plugins/beacon/mobile/notifications/status",
    // Settings trust batch 3: insights and learning reads keep their last good answer per profile.
    "/api/analytics/usage", "/api/analytics/models", "/api/learning/graph",
    // Idea 377: Hermes' tidy-up report, so a failed read keeps the last good one.
    "/api/curator",
    // Row 116: which chats are muted, so a chat's menu says it in its first frame.
    dev.hermes.android.ui.CHAT_MUTE_PATH,
)
// Query keys that name the screen; a chat, session or cursor makes a read live-only.
private val SCREEN_QUERY_KEYS = setOf("profile", "path", "job_id", "days", "limit")

// A chat's project is a small configuration answer (no messages), so it is the one read kept per chat.
internal const val CHAT_PROJECT_READ = "/api/projects/for-session"

/** MCP server configs can carry secrets in env, headers, args and url, so the list is kept on disk only as the redacted rows [redactMcpServers] builds. */
internal const val MCP_SERVERS_PATH = "/api/mcp/servers"
private val MCP_KEPT_FIELDS = listOf("name", "transport", "enabled", "source", "plugin")

/** An allowlist, not a strip: each row keeps its name, transport, enabled switch and who manages it (config or a plugin), and nothing else. Idempotent. */
internal fun redactMcpServers(value: JSONObject): JSONObject {
    val rows = value.optJSONArray("servers") ?: JSONArray()
    val kept = JSONArray()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val out = JSONObject()
        for (field in MCP_KEPT_FIELDS) when (val item = row.opt(field)) {
            is Boolean -> out.put(field, item)
            is String -> out.put(field, item.take(200))
        }
        if (out.optString("name").isNotBlank()) kept.put(out)
    }
    return JSONObject().put("servers", kept)
}

internal const val CHAT_APPROVAL_PATH = "/api/approval/mode"
/** Per-chat reads: each family keeps only the newest [ScreenCache.CHAT_PROJECT_ENTRIES], so opening chats never pushes other screens out. */
private val CHAT_FAMILIES = listOf(CHAT_PROJECT_READ, "$CHAT_APPROVAL_PATH&", "/api/model/current&", "/api/reasoning&", "/api/mobile/beacon/reasoning&", "/api/projects/detail&", "/api/session/usage&")
/** These keys serve multiple requests and must be looked up by their full identity at the point of use. */
internal val exactScreenKeys = setOf("picker:approvals", "profile-defaults", "picker:model-current", "picker:reasoning", "history-filter")

fun screenReadCacheable(path: String, query: Map<String, String>, profile: String): Boolean {
    if ((query["profile"] ?: profile) != profile) return false
    return when (path) {
        CHAT_APPROVAL_PATH -> !query["session_id"].isNullOrBlank() && query.keys.all { it in setOf("profile", "session_id", "passive") }
        PROFILE_DEFAULTS_PATH -> query.keys.all { it == "profile" || it == "session_id" }
        "/api/session/usage", "/api/model/current" -> !query["session_id"].isNullOrBlank() && query.keys.all { it == "profile" || it == "session_id" }
        "/api/reasoning", "/api/mobile/beacon/reasoning" -> !query["session_id"].isNullOrBlank() &&
            query.keys.all { it in setOf("profile", "session_id", "model", "provider") }
        "/api/projects/detail" -> !query["id"].isNullOrBlank() && query.keys.all { it == "profile" || it == "id" }
        HERMES_SETTINGS_PATH -> profile.isNotBlank() && query.keys.all { it == "profile" }
        else -> (path in screenReadPaths || path == MCP_SERVERS_PATH || path in projectedSettingsTrustReads) &&
            query.keys.all { it in SCREEN_QUERY_KEYS || it == "chat" && path == CHAT_PROJECT_READ }
    }
}

/** The answer's identity inside one profile: the profile is the scope, so it is not part of the request. */
fun screenRequest(path: String, query: Map<String, String>): String =
    if (path in setOf("/api/reasoning", "/api/mobile/beacon/reasoning"))
        path + "&" + JSONArray(listOf(query["session_id"], query["model"], query["provider"])).toString()
    else path + query.filterKeys { it != "profile" && !(path == CHAT_APPROVAL_PATH && it == "passive") && !(path == PROFILE_DEFAULTS_PATH && it == "session_id") }
        .toSortedMap().entries.joinToString("") { "&${it.key}=${it.value}" }

internal fun historyFilterRequest(query: String, archived: Boolean, threads: Boolean, hidden: String, order: String, allProfiles: Boolean = false): String =
    "/api/sessions&filter=" + dev.hermes.android.core.sha256(JSONArray(listOf(query, archived, threads, hidden, order, allProfiles)).toString().toByteArray())

/** 426: the chat calendar's saved rows. Its own family, so a write to one chat does not drop them (the change is made in them instead). */
internal const val HISTORY_CALENDAR_PATH = "/api/history-calendar"
internal fun historyCalendarRequest(archived: Boolean, threads: Boolean, hidden: String, allProfiles: Boolean): String =
    "$HISTORY_CALENDAR_PATH&filter=" + dev.hermes.android.core.sha256(JSONArray(listOf(archived, threads, hidden, allProfiles)).toString().toByteArray())

/** A matching explicit profile and an omitted profile name the same read; JSON prevents path/query collisions. */
internal fun screenReadIdentity(scope: Scope, path: String, query: Map<String, String>, generation: Int): String =
    JSONArray(listOf(scope.key, generation, path, JSONArray(query.filterNot { it.key == "profile" && it.value == scope.profile }
        .toSortedMap().map { (key, value) -> JSONArray(listOf(key, value)) }))).toString()

internal fun screenDisplayFresh(path: String, at: Long, now: Long, invalidatedAt: Long = 0L): Boolean =
    startupReadFresh(at, now, invalidatedAt) && (path != "/api/approval/mode" || now - at < 10_000L)

/** A saved answer is trusted while it is fresh even when this run has loaded nothing yet (loadedAt 0): a phone restarted a moment ago
 *  must not re-read Tools, MCP or Commands just to show the copy it saved. A newer in-run answer under another key never lets an older copy pass. */
internal fun savedCopyFresh(loadedAt: Long, cachedAt: Long, path: String, now: Long, invalidatedAt: Long = 0L): Boolean =
    (loadedAt == 0L || loadedAt == cachedAt) && screenDisplayFresh(path, cachedAt, now, invalidatedAt)

data class ScreenReadVersion(val account: Int, val family: Long)

/** A write to /api/crons/create touches every cached /api/crons… read; a plural noun and its singular share a family. */
internal fun readFamily(path: String): String {
    // A chat's usage is its own family: renaming, pinning or archiving a chat leaves every chat's saved context ring alone.
    if (path.startsWith("/api/session/usage")) return "session/usage"
    val parts = path.removePrefix("/api/").substringBefore('&').split('/')
    return if (parts.firstOrNull() == "plugins" && parts.size > 3) parts.take(4).joinToString("/") else parts.first().removeSuffix("s")
}

private val SECRET_KEY = Regex("(?i)(^|[_-])(token|secret|password|passwd|cookie|authorization|bearer|csrf)$|api[_-]?key|pairing")

/** Belt and braces beside the path allowlist: a payload holding a credential-shaped key with a text value is never written to disk (a flag such as `has_api_key: true` is not a credential). */
internal fun hasSecretKey(value: Any?, depth: Int = 0): Boolean = when {
    depth > 12 -> true
    value is JSONObject -> value.keys().asSequence().any { name ->
        val inner = value.opt(name)
        SECRET_KEY.containsMatchIn(name) && inner is String && inner.isNotBlank() || hasSecretKey(inner, depth + 1)
    }
    value is JSONArray -> (0 until value.length()).any { hasSecretKey(value.opt(it), depth + 1) }
    else -> false
}

/**
 * Last good answers of screen reads, one encrypted row per account (origin, owner, provider) so sign-out drops every profile at once.
 * Each entry belongs to one profile, is bounded in size, and the oldest are evicted first. Live data stays authoritative: every
 * storage failure is swallowed. shortcut: the row is rewritten whole after a short quiet period; split it per profile if the budget grows.
 */
class ScreenCache(
    private val read: suspend (Scope) -> String?,
    private val write: suspend (Scope, String) -> Unit,
    private val drop: suspend (Scope) -> Unit,
    private val jobs: CoroutineScope,
    private val quietMs: Long = 1_000,
    private val clock: () -> Long = System::currentTimeMillis,
    private val beforeUse: suspend (Scope) -> Boolean = { true },
    private val allows: (Scope) -> Boolean = { true },
    private val privateChatIds: suspend (Scope) -> Set<String> = { emptySet() },
) {
    class Entry(val profile: String, val key: String, val request: String, val at: Long, val value: JSONObject, val bytes: Int) {
        val id get() = "$profile\u0000$key\u0000$request"
    }
    private val rows = HashMap<String, LinkedHashMap<String, Entry>>()
    private val privateByProfile = HashMap<String, Set<String>>()
    // Per account, bumped by clear(): what an open() or flush() took before a sign-out must not be installed or written after it.
    private val epochs = HashMap<String, Int>()
    private val flushes = HashMap<String, Job>()
    private val versions = HashMap<String, Long>()
    private class Flight(val scope: Scope, val result: Deferred<JSONObject>, var readers: Int = 0)
    private val flights = HashMap<String, Flight>()
    private val io = Mutex()
    private fun account(scope: Scope) = scope.copy(profile = "", session = "")
    private fun privateKey(scope: Scope) = account(scope).key + "\u0000" + scope.profile
    private fun epoch(account: Scope) = epochs[account.key] ?: 0
    private fun versionKey(scope: Scope, request: String) = "${scope.key}:${readFamily(request)}"
    private fun folderVersionKey(scope: Scope, request: String) = "${scope.key}:$request"
    internal fun readVersion(scope: Scope, request: String): ScreenReadVersion = synchronized(this) {
        val folder = if (request.substringBefore('&') == PC_FILES_PATH) versions[folderVersionKey(scope, request)] ?: 0L else 0L
        ScreenReadVersion(epoch(account(scope)), (versions[versionKey(scope, request)] ?: 0L) + folder)
    }
    internal fun readCurrent(scope: Scope, request: String, version: ScreenReadVersion): Boolean = readVersion(scope, request) == version

    /** One transport read per normalized scoped request. Cancelling one screen leaves other readers attached. */
    internal suspend fun fetch(scope: Scope, request: String, read: suspend () -> JSONObject): JSONObject {
        val id = "${scope.key}\u0000$request"
        val flight = synchronized(this) {
            flights.getOrPut(id) { Flight(scope, jobs.async(start = CoroutineStart.LAZY) { read() }) }.also { it.readers++ }
        }
        try { return JSONObject(flight.result.await().toString()) }
        finally {
            var cancel = false
            synchronized(this) {
                flight.readers--
                if (flight.readers == 0) {
                    if (flights[id] === flight) flights.remove(id)
                    cancel = true
                }
            }
            if (cancel) flight.result.cancel()
        }
    }

    /** Drops the account's answers in memory only; it takes no lock of the row, as the wipe can run inside a read of it. */
    internal fun forget(scope: Scope) = synchronized(this) {
        val account = account(scope)
        rows.remove(account.key)
        epochs[account.key] = epoch(account) + 1
    }

    /** Loads the account's row once; later calls are free and an unreadable row is the same as no row. A sign-out that lands first leaves the account closed. */
    suspend fun open(scope: Scope) {
        val account = account(scope)
        if (!beforeUse(scope) || !allows(scope)) {
            forget(scope)
            return
        }
        val currentPrivate = privateChatIds(scope.copy(session = ""))
        val startEpoch = synchronized(this) {
            if (account.key in rows) return@synchronized null
            epoch(account)
        }
        if (startEpoch == null) { synchronized(this) { privateByProfile[privateKey(scope)] = currentPrivate }; return }
        // Read under the row's lock, so clear() cannot drop the row between this read and the install below.
        val loaded = io.withLock { withContext(Dispatchers.Default) { try { read(account)?.let(::parse) } catch (e: CancellationException) { throw e } catch (_: Exception) { null } } }.orEmpty()
        val idsByProfile = loaded.map { it.profile }.distinct().associateWith { profile ->
            if (profile == scope.profile) currentPrivate else privateChatIds(scope.copy(profile = profile, session = ""))
        }
        var changed = false
        val sanitized = loaded.mapNotNull { entry ->
            val ids = idsByProfile[entry.profile].orEmpty()
            if (screenEntryUsesPrivateChat(entry.key, entry.request, ids)) { changed = true; return@mapNotNull null }
            val value = sanitizePrivateScreenValue(entry.key, entry.value, ids)
            if (value !== entry.value) {
                changed = true
                Entry(entry.profile, entry.key, entry.request, entry.at, value, value.toString().toByteArray().size)
            } else entry
        }
        synchronized(this) {
            if (epoch(account) != startEpoch) return
            for ((profile, ids) in idsByProfile) privateByProfile[privateKey(scope.copy(profile = profile, session = ""))] = ids
            rows.getOrPut(account.key) { LinkedHashMap<String, Entry>().also { map -> sanitized.forEach { map[it.id] = it }; trim(map) } }
        }
        if (changed) schedule(account)
    }
    fun latest(scope: Scope): List<Entry> = synchronized(this) {
        rows[account(scope).key]?.values.orEmpty().filter { it.profile == scope.profile }.groupBy { it.key }.values.mapNotNull { group -> group.maxByOrNull { it.at } }
    }
    fun exact(scope: Scope, key: String, request: String = ""): Entry? = synchronized(this) { rows[account(scope).key]?.get("${scope.profile}\u0000$key\u0000$request") }
    /** The first-frame composer values. The approval read belongs to one conversation. Defaults come from profile configuration. */
    internal fun composer(scope: Scope): Map<String, JSONObject> {
        val owner = scope.copy(session = "")
        val approval = exact(owner, "picker:approvals", screenRequest(CHAT_APPROVAL_PATH, mapOf("session_id" to scope.session)))
        val defaults = exact(owner, "profile-defaults", PROFILE_DEFAULTS_PATH)
        return buildMap {
            approval?.value?.takeIf { it.optString("scope_key") == owner.key && it.optString("session_id") == scope.session }?.let {
                put("picker:approvals", JSONObject(it.toString()).put("_stale", true))
            }
            defaults?.value?.takeIf { it.optString("scope_key") == owner.key && it.optString("profile") == scope.profile }?.let {
                put("profile-defaults", JSONObject(it.toString()).put("session_id", scope.session).put("_stale", true))
            }
        }
    }
    /** Two screens reading one resource under different keys share its newest answer. */
    fun sameRequest(scope: Scope, request: String): Entry? = synchronized(this) {
        rows[account(scope).key]?.values?.filter { it.profile == scope.profile && it.request == request }?.maxByOrNull { it.at }
    }
    /** The newest answer under [key] whose request starts with [prefix]: one chat's reads under whichever model it ran. */
    internal fun newest(scope: Scope, key: String, prefix: String): Entry? = synchronized(this) {
        rows[account(scope).key]?.values?.filter { it.profile == scope.profile && it.key == key && it.request.startsWith(prefix) }?.maxByOrNull { it.at }
    }
    suspend fun get(scope: Scope, key: String, request: String = ""): JSONObject? = exact(scope, key, request)?.value
    /** Like [put], for a read that finished later: a cleared account stays closed, so a late answer cannot bring it back. */
    fun set(scope: Scope, key: String, value: JSONObject, request: String = "") = put(scope, key, request, clock(), value)

    /** A payload that is too large or credential-shaped replaces nothing on disk and removes the older copy. */
    fun put(scope: Scope, key: String, request: String, at: Long, answer: JSONObject, version: ScreenReadVersion? = null) =
        prepare(scope, key, request, at, answer, version)()

    /** [put] in two steps: the write-outs and the parse happen here, on any thread; the returned step only stores the copy. */
    internal fun prepare(scope: Scope, key: String, request: String, at: Long, answer: JSONObject, version: ScreenReadVersion? = null): () -> Unit {
        if (request.substringBefore('&').startsWith("/api/providers/custom-endpoints")) return {}
        // Whatever the caller holds, the MCP list reaches the row only in its redacted form.
        val settingsAnswer = if (request.substringBefore('&') == HERMES_SETTINGS_PATH)
            NativeHermesSettings.project(answer, scope.profile) else null
        val invalidSettings = request.substringBefore('&') == HERMES_SETTINGS_PATH && settingsAnswer == null
        val value = when {
            invalidSettings -> JSONObject()
            settingsAnswer != null -> settingsAnswer
            request.startsWith(MCP_SERVERS_PATH) -> redactMcpServers(answer)
            request.startsWith("$CHAT_APPROVAL_PATH&") -> JSONObject().also { out ->
                for (field in listOf("profile_mode", "session_status_known", "session_bypass", "session_id", "scope_key", "value")) {
                    if (answer.has(field)) out.put(field, answer.opt(field))
                }
            }
            else -> settingsTrustCacheValue(request.substringBefore('&'), answer)
        }
        val ids = synchronized(this) { privateByProfile[privateKey(scope)].orEmpty() }
        if (!allows(scope) || screenEntryUsesPrivateChat(key, request, ids)) return {
            val account = account(scope)
            val removed = synchronized(this) { rows[account.key]?.remove("${scope.profile}\u0000$key\u0000$request") != null }
            if (removed) schedule(account)
        }
        val cleanValue = sanitizePrivateScreenValue(key, value, ids)
        val text = cleanValue.toString()
        val bytes = text.toByteArray().size
        val account = account(scope)
        val keep = !invalidSettings && bytes <= MAX_ENTRY_BYTES && !hasSecretKey(cleanValue)
        val id = "${scope.profile}\u0000$key\u0000$request"
        val parsed = if (keep) JSONObject(text) else null
        val before = synchronized(this) { rows[account.key]?.get(id)?.value }
        val same = keep && before?.toString() == text
        return store@{
            val unchanged = synchronized(this) {
                if (version != null && !readCurrent(scope, request, version)) return@store
                // A chat marked private since the text was made must not come back with it.
                if (privateByProfile[privateKey(scope)].orEmpty() != ids) return@store
                val map = rows[account.key] ?: return@store
                val unchanged = same && map[id]?.value === before
                map.remove(id)
                if (parsed != null) { map[id] = Entry(scope.profile, key, request, at, parsed, bytes); trim(map) }
                unchanged
            }
            // A re-read with the same answer only refreshes its time in memory; the saved row stays as it is.
            if (!unchanged) schedule(account)
        }
    }
    /** After a successful write to [path], the cached reads of the same family must not outlive it; the screen refreshes itself. */
    fun invalidate(scope: Scope, path: String, request: String? = null) {
        val family = readFamily(path)
        val account = account(scope)
        val changed = synchronized(this) {
            val key = versionKey(scope, path); versions[key] = (versions[key] ?: 0L) + 1L
            rows[account.key]?.values?.removeAll { it.profile == scope.profile && readFamily(it.request) == family && (request == null || it.request == request) } == true
        }
        if (changed) schedule(account)
    }

    /** A PC save changes a directory's entries. Leave reads for other directories in flight. */
    internal fun invalidatePcFolder(scope: Scope, directory: String, requestedPath: String) {
        val owner = account(scope)
        val changed = synchronized(this) {
            val listing = rows[owner.key]
            val known = listing?.values.orEmpty().filter {
                it.profile == scope.profile && it.request.substringBefore('&') == PC_FILES_PATH && it.value.string("path") == directory
            }
            val requests = known.mapTo(mutableSetOf()) { it.request }
            for (path in setOf(directory, requestedPath)) requests += screenRequest(PC_FILES_PATH, mapOf("path" to path))
            for (request in requests) {
                val key = folderVersionKey(scope, request)
                versions[key] = (versions[key] ?: 0L) + 1L
            }
            listing?.values?.removeAll { it.profile == scope.profile && it.request in requests } == true
        }
        if (changed) schedule(owner)
    }
    suspend fun remove(scope: Scope, key: String, request: String = "") {
        val account = account(scope)
        if (synchronized(this) { rows[account.key]?.remove("${scope.profile}\u0000$key\u0000$request") != null }) schedule(account)
    }
    /** Row 467: the renamed profile's answers stand under its new name. Those an earlier profile of that name left go. */
    internal suspend fun renameProfile(rename: ProfileRename) {
        val old = rename.old.profile
        val new = rename.new.profile
        open(rename.new)
        val account = account(rename.new)
        synchronized(this) {
            val map = rows[account.key] ?: return
            val moved = map.values.filter { it.profile != new }.map { entry ->
                // "settings:bot:work", "mcp-test:work:server"
                val key = entry.key.split(':').toMutableList()
                val named = key.drop(1).indexOf(old)
                if (named >= 0) key[named + 1] = new
                Entry(if (entry.profile == old) new else entry.profile, key.joinToString(":"), entry.request, entry.at, JSONObject(rename(entry.value.toString())), entry.bytes)
            }
            val since = if (rename.late) map.values.filter { it.profile == new } else emptyList()
            map.clear()
            (moved + since).forEach { map[it.id] = it }
        }
        schedule(account)
    }
    /** A chat became private: drop its screen entries and history rows now, including the loaded copy. */
    suspend fun removePrivateChat(profileScope: Scope, id: String) {
        val profile = profileScope.copy(session = "")
        val account = account(profile)
        val ids = synchronized(this) { (privateByProfile[privateKey(profile)].orEmpty() + id).also { privateByProfile[privateKey(profile)] = it } }
        var changed = false
        synchronized(this) {
            rows[account.key]?.let { map ->
                map.values.filter { it.profile == profile.profile && screenEntryUsesPrivateChat(it.key, it.request, setOf(id)) }
                    .forEach { map.remove(it.id); changed = true }
                map.values.filter { it.profile == profile.profile }.forEach { entry ->
                    val clean = sanitizePrivateScreenValue(entry.key, entry.value, setOf(id))
                    if (clean !== entry.value) {
                        map[entry.id] = Entry(entry.profile, entry.key, entry.request, entry.at, clean, clean.toString().toByteArray().size)
                        changed = true
                    }
                }
            }
        }
        if (changed) { schedule(account); flush(account) }
    }
    /** Sign-out, account change and device removal: the row and the in-memory copy go together; a pending flush cannot bring it back. */
    suspend fun clear(scope: Scope) = clear(scope, { remove -> remove(); true }, drop)
    internal suspend fun clear(removal: DeviceRemovalAuthority, dropCurrent: suspend (Scope) -> Unit) =
        clear(removal.scope, removal::ifCurrent, dropCurrent)
    internal suspend fun clear(scope: Scope, removeIfCurrent: (() -> Unit) -> Boolean, dropCurrent: suspend (Scope) -> Unit) {
        val account = account(scope)
        // One step under the row's lock: an open() either finished before it (and is removed here) or reads the empty store.
        io.withLock {
            var pendingFlush: Job? = null
            val pendingReads = ArrayList<Deferred<JSONObject>>()
            if (!removeIfCurrent {
                synchronized(this) {
                    rows.remove(account.key); epochs[account.key] = epoch(account) + 1; pendingFlush = flushes.remove(account.key)
                    flights.entries.removeAll { (_, flight) -> if (flight.scope.sameAccount(account)) { pendingReads.add(flight.result); true } else false }
                }
            }) return@withLock
            // Cancel outside AuthStore and the cache monitor; handlers may run immediately.
            pendingFlush?.cancel()
            pendingReads.forEach { it.cancel() }
            // The disk target rechecks inside its transaction; this call may suspend after re-admission.
            try { dropCurrent(account) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* the next open reads whatever remains */ }
        }
    }
    suspend fun flush(scope: Scope) {
        val account = account(scope)
        // Asked before the answers are taken: a lease that expired drops them, and the write must not bring them back.
        val usable = try { beforeUse(scope) } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
        if (!usable || !allows(scope)) return
        val (text, taken) = synchronized(this) { rows[account.key]?.values?.let(::encode) to epoch(account) }
        if (text == null) return
        io.withLock {
            if (synchronized(this) { epoch(account) != taken }) return
            try { write(account, text) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* live reads stay authoritative */ }
        }
    }
    private fun schedule(account: Scope) {
        synchronized(this) {
            if (flushes[account.key]?.isActive == true) return
            flushes[account.key] = jobs.launch(Dispatchers.Default) { delay(quietMs); synchronized(this@ScreenCache) { flushes.remove(account.key) }; flush(account) }
        }
    }
    private fun trim(map: LinkedHashMap<String, Entry>) {
        for (prefix in CHAT_FAMILIES) map.values.filter { it.request.startsWith(prefix) }.sortedByDescending { it.at }.drop(CHAT_PROJECT_ENTRIES).forEach { map.remove(it.id) }
        var total = map.values.sumOf { it.bytes }
        for (old in map.values.filter { it.key != VAULT_USAGE_KEY }.sortedBy { it.at }) {
            if (total <= MAX_ROW_BYTES && map.size <= MAX_ENTRIES) break
            map.remove(old.id); total -= old.bytes
        }
    }
    private fun encode(entries: Collection<Entry>): String =
        JSONObject().put("v", 1).put("e", JSONArray(entries.map { JSONObject().put("p", it.profile).put("k", it.key).put("r", it.request).put("a", it.at).put("d", it.value) })).toString()
    private fun parse(text: String): List<Entry> {
        val array = JSONObject(text).takeIf { it.optInt("v") == 1 }?.optJSONArray("e") ?: return emptyList()
        return (0 until array.length()).mapNotNull { index ->
            val row = array.optJSONObject(index) ?: return@mapNotNull null
            val raw = row.optJSONObject("d") ?: return@mapNotNull null
            val request = row.optString("r")
            val value = if (request.substringBefore('&') == HERMES_SETTINGS_PATH)
                NativeHermesSettings.project(raw, row.optString("p")) ?: return@mapNotNull null else raw
            val bytes = value.toString().toByteArray().size
            if (bytes > MAX_ENTRY_BYTES || hasSecretKey(value)) null else Entry(row.optString("p"), row.optString("k"), request, row.optLong("a"), value, bytes)
        }
    }
    companion object {
        const val MAX_ENTRY_BYTES = 512 * 1024
        const val MAX_ROW_BYTES = 4 * 1024 * 1024
        const val MAX_ENTRIES = 128
        const val CHAT_PROJECT_ENTRIES = 20
    }
}
