package dev.hermes.android.data

import android.content.Context
import android.content.SharedPreferences
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.string
import dev.hermes.android.ui.BACKGROUND_ACTIVITY_KIND
import dev.hermes.android.ui.CALL_HISTORY_KEY
import dev.hermes.android.ui.rowIsChat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

internal const val CACHE_LEASE_PATH = "/api/plugins/beacon/mobile/cache/lease"
internal const val CACHE_LEASE_PREF_PREFIX = "cache-lease:"
internal const val PRIVATE_CHATS_PREF_PREFIX = "private-chats:"
private const val PRIVATE_CHAT_BINDING = "private-chats"
private const val CACHE_LEASE_RENEW_AHEAD_MS = 29L * 24 * 60 * 60 * 1000

/** The plugin key and expiry in epoch milliseconds for one linked phone. The key is never written to logs or error text. */
data class CacheLease(val pluginKey: String, val issuedAt: Long, val expiresAt: Long) {
    fun isExpired(now: Long): Boolean = expiresAt <= now
    override fun toString() = "CacheLease(pluginKey=<redacted>, issuedAt=$issuedAt, expiresAt=$expiresAt)"
}

internal data class CacheLeaseRecord(val scope: Scope, val lease: CacheLease)

private fun validCacheLeaseKey(value: String): Boolean = value.isNotBlank() && value.length <= 256 && value.all { it in '!'..'~' }

private fun validLeaseTimes(issued: Long, expires: Long): Boolean = issued >= 0L && expires > 0L && expires >= issued

internal fun cacheLeaseOf(answer: JSONObject): CacheLease? {
    val key = answer.optString("lease")
    val issuedSeconds = answer.optLong("issued_at", -1L)
    val expiresSeconds = answer.optLong("expires_at", -1L)
    if (!validCacheLeaseKey(key) || !validLeaseTimes(issuedSeconds, expiresSeconds) ||
        issuedSeconds > Long.MAX_VALUE / 1_000L || expiresSeconds > Long.MAX_VALUE / 1_000L) return null
    return CacheLease(key, issuedSeconds * 1_000L, expiresSeconds * 1_000L)
}

private fun cacheLeaseJson(scope: Scope, lease: CacheLease): JSONObject = JSONObject()
    .put("origin", scope.origin).put("owner", scope.owner).put("provider", scope.nativeProvider)
    .put("lease", lease.pluginKey).put("issued_at_ms", lease.issuedAt).put("expires_at_ms", lease.expiresAt)

private fun storedCacheLeaseOf(answer: JSONObject): CacheLease? {
    val key = answer.optString("lease")
    val issued = answer.optLong("issued_at_ms", -1L)
    val expires = answer.optLong("expires_at_ms", -1L)
    if (!validCacheLeaseKey(key) || !validLeaseTimes(issued, expires)) return null
    return CacheLease(key, issued, expires)
}

/** Runs [action] only while [account] is the sign-in saved on this phone, under the store's own lock. */
internal fun AuthStore.whileSignedIn(account: Scope, action: () -> Unit) {
    val saved = read(account.origin)
    if (saved.scope().sameAccount(account)) withCurrentSignIn(account.origin, saved.signInAdmission, action)
}

/**
 * The cache lease and the private-chat index use the same private preferences and keystore cipher as AuthStore.
 * Everything except preference keys is encrypted and bound to the account's own key as AAD.
 */
internal class CacheLeaseStore internal constructor(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Boolean,
    private val keys: () -> Set<String>,
    private val encrypt: (ByteArray, String) -> ByteArray,
    private val decrypt: (ByteArray, String) -> ByteArray,
    private val whileSignedIn: (Scope, () -> Unit) -> Unit = { _, save -> save() },
) {
    constructor(context: Context, cipher: AppCipher, auth: AuthStore) : this(privacyPrefs(context), cipher, auth)

    private constructor(privatePrefs: SharedPreferences, cipher: AppCipher, auth: AuthStore) : this(
        read = { privatePrefs.getString(it, null) },
        write = { key, value ->
            privatePrefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()
        },
        keys = { privatePrefs.all.keys.toSet() },
        encrypt = { value, binding -> cipher.encrypt(value, binding) },
        decrypt = { value, binding -> cipher.decrypt(value, binding) },
        whileSignedIn = auth::whileSignedIn,
    )

    private fun account(scope: Scope): Scope = scope.copy(profile = "", session = "")
    private fun key(account: Scope): String = account.copy(profile = "", session = "").key
    private fun prefKey(account: Scope): String = CACHE_LEASE_PREF_PREFIX + key(account)
    private fun sealed(scope: Scope, lease: CacheLease): String {
        val account = account(scope)
        val binding = key(account)
        return Base64.getEncoder().encodeToString(encrypt(cacheLeaseJson(account, lease).toString().toByteArray(Charsets.UTF_8), binding))
    }
    private fun open(binding: String, raw: String): CacheLeaseRecord? {
        val decoded = runCatching {
            JSONObject(String(decrypt(Base64.getMimeDecoder().decode(raw), binding), Charsets.UTF_8))
        }.getOrNull() ?: return null
        val origin = decoded.optString("origin")
        val owner = decoded.optString("owner")
        val provider = decoded.optString("provider")
        val lease = storedCacheLeaseOf(decoded) ?: return null
        val scope = Scope(origin, owner, "", "", provider)
        if (key(scope) != binding) return null
        return CacheLeaseRecord(scope, lease)
    }
    fun load(scope: Scope): CacheLease? {
        val account = account(scope)
        val raw = read(prefKey(account)) ?: return null
        val record = open(key(account), raw) ?: return null
        return record.lease.takeIf { record.scope.sameAccount(account) }
    }
    fun loadAll(): List<CacheLeaseRecord> = keys().asSequence()
        .filter { it.startsWith(CACHE_LEASE_PREF_PREFIX) }
        .mapNotNull { pref -> read(pref)?.let { open(pref.removePrefix(CACHE_LEASE_PREF_PREFIX), it) } }
        .toList()
    /** Refused once the account has left this phone: a sign-out while Hermes was asked leaves no lease behind. */
    fun save(scope: Scope, lease: CacheLease): Boolean {
        val account = account(scope)
        var saved = false
        return runCatching { whileSignedIn(account) { saved = write(prefKey(account), sealed(account, lease)) }; saved }.getOrDefault(false)
    }
    fun remove(scope: Scope): Boolean {
        val account = account(scope)
        return runCatching { write(prefKey(account), null) }.getOrDefault(false)
    }
}

/**
 * One device-wide lease per signed-in account. Missing leases are acquired opportunistically and never wipe an
 * upgraded phone's cache; an expired lease is renewed before anything is deleted, and deletion is account-scoped.
 */
internal class CacheLeaseManager(
    private val store: CacheLeaseStore,
    private val wipe: suspend (Scope) -> Unit,
    private val renew: suspend (Scope, CacheLease?) -> CacheLease?,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retryDelayMs: Long = 30_000L,
    private val launchRenewal: (suspend () -> Unit) -> Unit = { renewal ->
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { renewal() }
    },
) {
    /** One lock for each account: an account that waits for Hermes holds up only its own saved reads. */
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val rejected = ConcurrentHashMap.newKeySet<String>()
    private val nextAttempt = ConcurrentHashMap<String, Long>()
    private val renewing = ConcurrentHashMap.newKeySet<String>()
    private val loadedKeys = ConcurrentHashMap.newKeySet<String>()
    private val cachedLeases = ConcurrentHashMap<String, CacheLease>()
    private fun account(scope: Scope): Scope = scope.copy(profile = "", session = "")

    private suspend fun <T> locked(scope: Scope, block: suspend () -> T): T = locks.computeIfAbsent(account(scope).key) { Mutex() }.withLock { block() }

    fun allows(scope: Scope): Boolean = account(scope).key !in rejected

    private suspend fun ensureLocked(scope: Scope): Boolean {
        val acc = account(scope)
        val key = acc.key
        val now = clock()
        if (key !in loadedKeys) {
            store.load(acc)?.let { cachedLeases[key] = it }
            loadedKeys.add(key)
        }
        val lease = cachedLeases[key]
        if (lease == null || !lease.isExpired(now)) {
            if (lease != null) rejected.remove(key)
            // Every saved read of this account waits for this lock, so only an expired lease may ask Hermes while holding it.
            scheduleRenewal(acc, lease, now)
            return key !in rejected
        }
        // Refused a moment ago and the wipe failed: nothing is read, and Hermes is not asked again for every read.
        if (key in rejected && (nextAttempt[key] ?: 0L) > now) return false
        val renewed = try { renew(acc, lease) } catch (e: CancellationException) { throw e } catch (_: Throwable) { null }
        if (renewed != null && !renewed.isExpired(now) && store.save(acc, renewed)) {
            rejected.remove(key)
            nextAttempt.remove(key)
            cachedLeases[key] = renewed
            return true
        }
        nextAttempt[key] = now + retryDelayMs
        rejected.add(key)
        wipe(acc)
        // What is left is his own words and a few last lines and notices: refused, a chat opened now would show an empty box, and its next save would replace them.
        rejected.remove(key)
        // Only after the wipe: if the app closes before that, the next start still finds the expired lease and wipes then.
        store.remove(acc)
        cachedLeases.remove(key)
        return true
    }

    private fun scheduleRenewal(acc: Scope, lease: CacheLease?, now: Long) {
        val key = acc.key
        if ((lease != null && lease.expiresAt - now >= CACHE_LEASE_RENEW_AHEAD_MS) || key in renewing || (nextAttempt[key] ?: 0L) > now) return
        nextAttempt[key] = now + retryDelayMs
        renewing.add(key)
        try {
            launchRenewal { renewEarly(acc, lease) }
        } catch (_: Throwable) {
            renewing.remove(key)
            nextAttempt[key] = now + retryDelayMs
        }
    }

    private suspend fun renewEarly(acc: Scope, expected: CacheLease?) {
        val key = acc.key
        var wait = retryDelayMs
        try {
            val renewed = try { renew(acc, expected) } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                // The plugin has no leases: only its update changes that.
                if (e is ApiFailure && e.status == 404) wait = 60 * 60_000L
                null
            }
            locked(acc) {
                if (cachedLeases[key] == expected) {
                    val now = clock()
                    if (renewed != null && !renewed.isExpired(now) && store.save(acc, renewed)) {
                        cachedLeases[key] = renewed
                        rejected.remove(key)
                        nextAttempt.remove(key)
                    } else {
                        nextAttempt[key] = now + wait
                    }
                }
            }
        } finally {
            // Also after a cancelled request, or this account would not ask again until the app restarts.
            renewing.remove(key)
        }
    }

    suspend fun ensureUsable(scope: Scope): Boolean = locked(scope) { ensureLocked(scope) }

    /** At the start the account in use comes first, then the others one after the other. */
    suspend fun reconcileStartup(active: Scope?) {
        active?.let { ensureUsable(it) }
        store.loadAll().forEach { ensureUsable(it.scope) }
    }
}

internal fun validPrivateChatId(id: String): Boolean = id.isNotBlank() && id.length <= 256 && id.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "_.:-" }

private fun privateChatScope(scope: Scope): Scope = scope.copy(session = "")

/**
 * An encrypted per-account set of chat ids the phone must never cache. The ids are not content; keeping them avoids
 * caching a private chat again when its server list is redrawn after a restart.
 */
internal class PrivateChats internal constructor(
    private val read: (String) -> String?,
    private val write: (String, String?) -> Boolean,
    private val encryptText: (String, String) -> String,
    private val decryptText: (String, String) -> String,
    private val io: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
) {
    constructor(context: Context, cipher: AppCipher) : this(privacyPrefs(context), cipher)

    private constructor(privatePrefs: SharedPreferences, cipher: AppCipher) : this(
        read = { privatePrefs.getString(it, null) },
        write = { key, value ->
            privatePrefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()
        },
        encryptText = { value, binding -> Base64.getEncoder().encodeToString(cipher.encrypt(value.toByteArray(Charsets.UTF_8), binding)) },
        decryptText = { value, binding -> String(cipher.decrypt(Base64.getMimeDecoder().decode(value), binding), Charsets.UTF_8) },
    )

    private val cache = ConcurrentHashMap<String, Set<String>>()
    private val lock = Mutex()
    /** Takes what was kept of a chat as an ordinary one off the phone. */
    var purge: suspend (Scope) -> Unit = {}
    /** Where a profile's list is kept. One this start cannot read stays, and what is learned now goes beside it: a later start that can read it has both. */
    private fun prefKeys(profile: Scope): Sequence<String> = generateSequence(PRIVATE_CHATS_PREF_PREFIX + profile.key) { "$it+" }
    private fun binding(profile: Scope): String = PRIVATE_CHAT_BINDING + ":" + profile.key
    private fun opened(profile: Scope, raw: String): Set<String>? = runCatching {
        val array = JSONArray(decryptText(raw, binding(profile)))
        (0 until array.length()).map { array.optString(it) }.filter(::validPrivateChatId).toSet()
    }.getOrNull()
    /** The first question about a profile reads its list, whoever asks: a list not read yet is never "not private". */
    private fun known(profile: Scope): Set<String> = cache.computeIfAbsent(profile.key) {
        prefKeys(profile).map { read(it) }.takeWhile { it != null }.flatMap { opened(profile, it.orEmpty()).orEmpty() }.toSet()
    }
    private fun save(profile: Scope, ids: Set<String>): Boolean =
        write(prefKeys(profile).first { key -> read(key).let { it == null || opened(profile, it) != null } }, encryptText(JSONArray(ids.sorted()).toString(), binding(profile)))
    suspend fun load(scope: Scope): Set<String> = cache[privateChatScope(scope).key] ?: withContext(io) { ids(scope) }
    /** Row 467: the chats private under [old] are private under [new] too, before a word of them is there. They stay named under [old], where an app killed before the move looks. */
    suspend fun rename(old: Scope, new: Scope) = lock.withLock {
        withContext(io) {
            pluginPrivateChats[old.key]?.let { told -> pluginPrivateChats.merge(new.key, told) { earlier, moved -> earlier + moved } }
            val kept = known(new)
            val ids = kept + known(old)
            if (ids != kept) {
                check(save(new, ids)) { "Couldn't save on this phone." }
                cache[new.key] = ids
            }
        }
    }
    fun ids(scope: Scope): Set<String> = known(privateChatScope(scope))
    fun isPrivate(scope: Scope): Boolean = scope.session.isNotBlank() && scope.session in ids(scope)
    /**
     * The listed chats this phone has yet to mark: those the plugin knows as private (another phone made them, or this one before its data was cleared), and those
     * that go on from a private one. Hermes lists a chat it shortened under its newest id and names the earlier ones beside it.
     */
    suspend fun continued(scope: Scope, rows: List<JSONObject>): List<Scope> =
        rows.groupBy { it.string("profile").ifBlank { scope.profile } }.flatMap { (name, listed) ->
            val profile = scope.copy(profile = name, session = "")
            val ids = load(profile)
            val told = pluginPrivateChats[profile.key].orEmpty()
            listed.filter { row -> val id = sessionRowId(row); id !in ids && (row.isPrivateChatProjection() || told[id] == true || ids.any { rowIsChat(row, it) }) }
                .map { profile.session(sessionRowId(it)) }
        }
    /**
     * From here on nothing of the chat is saved, and what was goes. Leaving the page does not cut this short. The mark is saved last: when Android ends the app in between,
     * the next list finds the chat without one and does it all again.
     */
    suspend fun mark(scope: Scope): Boolean {
        val id = scope.session
        if (!validPrivateChatId(id)) return false
        val profile = privateChatScope(scope)
        return withContext(NonCancellable + io) { lock.withLock {
            val current = known(profile)
            if (id in current) return@withLock true
            val next = current + id
            cache[profile.key] = next
            purge(scope)
            save(profile, next)
        } }
    }
}

private fun privacyPrefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences("auth-private", Context.MODE_PRIVATE)

/** A private-chat create/session answer carries Hermes' frozen launch request. */
internal fun JSONObject.isPrivateChatProjection(): Boolean {
    val session = optJSONObject("session")
    fun privateIn(value: JSONObject?): Boolean = value != null && (value.optBoolean("ignore_rules") || value.optJSONObject("launch_request")?.optBoolean("ignore_rules") == true)
    return privateIn(this) || privateIn(session)
}

private fun sessionRowId(row: JSONObject): String = row.optString("session_id").ifBlank { row.optString("id") }

internal fun filterPrivateSessionRows(rows: JSONArray, ids: Set<String>, chatOf: (JSONObject) -> String = ::sessionRowId): Pair<JSONArray, Boolean> {
    if (ids.isEmpty()) return rows to false
    val kept = JSONArray()
    var changed = false
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index)
        if (row != null && chatOf(row) in ids) changed = true else kept.put(row ?: rows.opt(index))
    }
    return (if (changed) kept else rows) to changed
}

private fun JSONObject.withoutPrivateSessions(ids: Set<String>, rows: String = "sessions", chatOf: (JSONObject) -> String = ::sessionRowId): JSONObject {
    val (kept, changed) = filterPrivateSessionRows(optJSONArray(rows) ?: return this, ids, chatOf)
    return if (changed) copy().put(rows, kept) else this
}

/**
 * Remove private chats from the cached recent-list shapes at the storage boundary. A chat's own rows never pass this
 * function because the caller rejects them by scope first.
 */
internal fun sanitizePrivateProjection(kind: String, value: String, ids: Set<String>): String {
    if (ids.isEmpty()) return value
    return runCatching {
        when (kind) {
            "conversation-index", UNSENT_CHATS_KIND -> JSONObject(value).withoutPrivateSessions(ids).toString()
            "chat-glances" -> {
                val root = JSONObject(value)
                val rows = root.optJSONObject("rows") ?: return@runCatching value
                var changed = false
                for (id in ids) if (rows.has(id)) { rows.remove(id); changed = true }
                if (changed) root.toString() else value
            }
            RUNNING_TURNS_KIND, BACKGROUND_ACTIVITY_KIND -> {
                val root = JSONObject(value)
                var changed = false
                for (id in ids) if (root.has(id)) { root.remove(id); changed = true }
                if (changed) root.toString() else value
            }
            else -> value
        }
    }.getOrDefault(value)
}

private val screenChatQueryKeys = setOf("session_id", "chat", "id")

internal fun screenEntryUsesPrivateChat(key: String, request: String, ids: Set<String>): Boolean {
    if (ids.isEmpty()) return false
    if (key.substringAfterLast(':', "") in ids) return true
    return request.split('&').drop(1).any { part ->
        if (part.startsWith('[')) runCatching { JSONArray(part).optString(0) in ids }.getOrDefault(false)
        else {
            val name = part.substringBefore('=', "")
            name in screenChatQueryKeys && part.substringAfter('=', "") in ids
        }
    }
}

internal fun sanitizePrivateScreenValue(key: String, value: JSONObject, ids: Set<String>): JSONObject {
    if (ids.isEmpty()) return value
    return when (key) {
        "history-filter" -> value.withoutPrivateSessions(ids)
        CALL_HISTORY_KEY -> listOf("calls", "pending_callbacks").fold(value) { page, rows -> page.withoutPrivateSessions(ids, rows) { it.optString("conversation_id") } }
        dev.hermes.android.ui.CHAT_MUTES_KEY -> value.withoutPrivateSessions(ids, "mutes") { it.optString("conversation_id") }
        else -> value
    }
}
