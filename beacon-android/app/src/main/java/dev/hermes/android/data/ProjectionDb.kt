package dev.hermes.android.data

import android.content.Context
import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import dev.hermes.android.BuildConfig
import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.voice.CALL_CAPTION_INDEX
import dev.hermes.android.glanceChatIds
import dev.hermes.android.inBox
import dev.hermes.android.ui.BACKGROUND_ACTIVITY_KIND
import dev.hermes.android.ui.GLANCE_PROFILES_KIND
import dev.hermes.android.ui.VOICE_NOTE_RETRIES_KIND
import dev.hermes.android.ui.decodeGlanceProfiles
import dev.hermes.android.ui.glanceProfilesJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

@Entity(tableName = "projections", indices = [Index("scope"), Index("updated"), Index("account")])
data class Projection(@PrimaryKey val key: String, val scope: String, val encrypted: ByteArray, val updated: Long, val protected: Boolean, val bytes: Long, val account: String = "")

data class ProjectionMetadata(val key: String, val scope: String, val updated: Long, val protected: Boolean, val bytes: Long, val encryptedSize: Long)

/** Where the app keeps the id of the Beacon chat for an account and profile; the chat opener writes it and the notification code reads it. */
internal const val BEACON_SESSION_CACHE_KIND = "beacon-session"
internal const val LEGACY_BEACON_SESSION_CACHE_KIND = "xara-session" // An older build's chat pointer: its chat must still be found, moved and wiped with the current one.
/** The chat's marker for a turn this phone started and has not settled; the profile's list of those chats is [RUNNING_TURNS_KIND]. */
internal const val RUNNING_TURN_KIND = "running-turn"
/** Which chats of one profile hold a pending send or a [RUNNING_TURN_KIND] marker, so a working push with only the opaque conversation ref can ask locally (308). */
internal const val RUNNING_TURNS_KIND = "running-turns"
/** The chat's saved receipt for a send that has not settled; a send still on its way counts as a phone turn the same way [RUNNING_TURN_KIND] does. */
private const val PENDING_SEND_KIND = "pending"
/**
 * Beacon's own rows of one profile's chats that Hermes does not list yet, as {"sessions": [...]}. Protected like the words they may lead to: "conversation-index" expires,
 * makes room and goes at every sign-out, for its titles are Hermes'. No row, no list.
 */
internal const val UNSENT_CHATS_KIND = "unsent-chats"
internal fun savedUnsentRows(raw: String?): List<JSONObject> = raw?.let { runCatching { JSONObject(it) }.getOrNull() }?.rows("sessions").orEmpty()
/** Beacon's own [row] of [chat] among them, null to take it out. */
internal suspend fun ProjectionCache.Edit.saveUnsentRow(chat: Scope, row: JSONObject?) {
    val owner = chat.copy(session = "")
    // One that cannot be read never keeps a box from being saved; the next row is written over it.
    val rows = savedUnsentRows(try { read(owner, UNSENT_CHATS_KIND) } catch (e: CancellationException) { throw e } catch (_: Exception) { null })
    val others = rows.filterNot { sessionRowId(it) == chat.session }
    if (row == null && others.size == rows.size) return
    if (row == null && others.isEmpty()) delete(owner, UNSENT_CHATS_KIND)
    else write(owner, UNSENT_CHATS_KIND, json("sessions" to JSONArray(listOfNotNull(row) + others)).toString(), protected = true)
}
private fun tracksRunningTurn(kind: String) = kind == RUNNING_TURN_KIND || kind == PENDING_SEND_KIND
/** What sending needs of a private chat: its box, its receipt and whether it waits in an outbox list. */
private val PRIVATE_BOX_KINDS = setOf("draft", PENDING_SEND_KIND, QUEUED_OUTBOX_KIND, OFFLINE_OUTBOX_KIND)
/** The saved rows that name chats of one profile, and its chat settings: an earlier profile's never show in the one renamed to its name. */
private val PROFILE_LIST_KINDS = listOf("chat-glances", QUEUED_OUTBOX_KIND, OFFLINE_OUTBOX_KIND, "thread-marks", "chat-notice-state", "chat-preferences", UNSENT_CHATS_KIND, "beacon-opening", "new-chat-attempt",
    "new-chat-shell", "selected-session", BEACON_SESSION_CACHE_KIND, LEGACY_BEACON_SESSION_CACHE_KIND)
private val BOX_KINDS = listOf("draft", "initial-draft")
/** The lists that name several chats; the other rows of a profile stand for one. */
private val CHAT_LIST_KINDS = PROFILE_LIST_KINDS.take(7) + RUNNING_TURNS_KIND + DELETED_HISTORY_KIND
/** Row 467: a profile's row [kind] that was written under both its names. A box keeps the words of both, a list the chats of both; of anything else the newer stands. */
private fun joinedRow(kind: String, older: String, newer: String): String {
    fun parsed(raw: String) = runCatching { org.json.JSONTokener(raw).nextValue() }.getOrNull()
    fun items(list: JSONArray) = (0 until list.length()).map(list::get)
    fun join(before: Any?, after: Any?): Any? = when {
        before is JSONArray && after is JSONArray -> JSONArray((items(before) + items(after)).associateBy { (it as? JSONObject)?.string("session_id")?.takeIf(String::isNotBlank) ?: it }.values.toList())
        before is JSONObject && after is JSONObject -> JSONObject(before.toString()).also { all -> after.keys().forEach { all.put(it, join(before.opt(it), after.get(it))) } }
        else -> after
    }
    return when (kind) {
        in BOX_KINDS -> Draft.decodeStored(newer).withOlder(Draft.decodeStored(older)).encode()
        in CHAT_LIST_KINDS -> join(parsed(older), parsed(newer)).takeIf { it is JSONArray || it is JSONObject }?.toString() ?: newer
        else -> newer
    }
}
/** Whether the profile's saved list names at least one chat with a send on its way or a running turn. */
internal fun runningTurnsIndexed(raw: String?): Boolean =
    raw?.let { runCatching { JSONObject(it).length() > 0 }.getOrDefault(false) } == true

/** Debug-only samples for the cache lock, the sign-in monitor and the cipher (read by the par-data probe). */
internal object DataLockTiming {
    private class Samples(private val capacity: Int = 20_000) {
        private val values = LongArray(capacity)
        private var count = 0
        private var next = 0
        fun add(value: Long) { values[next] = value; next = (next + 1) % capacity; if (count < capacity) count++ }
        fun reset() { count = 0; next = 0 }
        fun medianMs(): Double {
            if (count == 0) return 0.0
            val copy = LongArray(count).also { array -> values.copyInto(array, 0, 0, count) }.apply { sort() }
            return if (count % 2 == 1) copy[count / 2] / 1_000_000.0 else (copy[count / 2 - 1] + copy[count / 2]) / 2_000_000.0
        }
        fun maxMs(): Double = if (count == 0) 0.0 else (0 until count).maxOf { values[it] } / 1_000_000.0
        val size get() = count
    }
    private val cacheWait = Samples(); private val cacheHold = Samples()
    private val authWait = Samples(); private val authHold = Samples()
    private val encryptHold = Samples(); private val decryptHold = Samples()
    @Synchronized fun cache(waitNanos: Long, holdNanos: Long) { cacheWait.add(waitNanos); cacheHold.add(holdNanos) }
    @Synchronized fun auth(waitNanos: Long, holdNanos: Long) { authWait.add(waitNanos); authHold.add(holdNanos) }
    @Synchronized fun encrypt(nanos: Long) { encryptHold.add(nanos) }
    @Synchronized fun decrypt(nanos: Long) { decryptHold.add(nanos) }
    @Synchronized fun reset() { cacheWait.reset(); cacheHold.reset(); authWait.reset(); authHold.reset(); encryptHold.reset(); decryptHold.reset() }
    @Synchronized fun snapshot(): JSONObject = JSONObject()
        .put("cache", stats(cacheWait, cacheHold)).put("auth", stats(authWait, authHold))
        .put("encrypt", stats(null, encryptHold)).put("decrypt", stats(null, decryptHold))
    private fun stats(wait: Samples?, hold: Samples) = JSONObject()
        .put("n", hold.size).put("waitMedianMs", wait?.medianMs() ?: 0.0).put("waitMaxMs", wait?.maxMs() ?: 0.0)
        .put("holdMedianMs", hold.medianMs()).put("holdMaxMs", hold.maxMs())
}

@Dao interface ProjectionDao {
    @Query("SELECT `key`, scope, updated, protected, bytes, length(encrypted) AS encryptedSize FROM projections WHERE `key`=:key") suspend fun get(key: String): ProjectionMetadata?
    @Query("SELECT `key`, scope, updated, protected, bytes, length(encrypted) AS encryptedSize FROM projections WHERE scope=:scope") suspend fun of(scope: String): List<ProjectionMetadata>
    @Query("SELECT substr(encrypted, :start, :count) FROM projections WHERE `key`=:key") suspend fun encryptedChunk(key: String, start: Int, count: Int): ByteArray?
    @Query("SELECT EXISTS(SELECT 1 FROM projections WHERE `key`=:key AND encrypted=:encrypted)") suspend fun matchesEncrypted(key: String, encrypted: ByteArray): Boolean
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(row: Projection)
    @Query("DELETE FROM projections WHERE `key`=:key") suspend fun delete(key: String)
    @Query("DELETE FROM projections WHERE `key`=:key OR `key`=:legacyKey") fun deleteCurrent(key: String, legacyKey: String)
    @Query("DELETE FROM projections WHERE protected=0 AND updated<:before") suspend fun expire(before: Long)
    @Query("DELETE FROM projections WHERE scope=:scope AND protected=0") fun deleteUnprotectedOf(scope: String)
    @Query("DELETE FROM projections WHERE (account=:account OR account='') AND protected=0") fun deleteUnprotectedOfAccount(account: String)
    @Query("DELETE FROM projections WHERE scope=:scope") fun deleteAllOf(scope: String)
    @Query("SELECT COALESCE(SUM(length(encrypted)),0) FROM projections") suspend fun total(): Long
    @Query("SELECT `key`, scope, updated, protected, bytes, length(encrypted) AS encryptedSize FROM projections WHERE protected=0 ORDER BY updated ASC LIMIT 1") suspend fun oldest(): ProjectionMetadata?
}
@Database(entities = [Projection::class], version = 2, exportSchema = false)
abstract class ProjectionDb : RoomDatabase() { abstract fun rows(): ProjectionDao }

internal val PROJECTION_MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE projections ADD COLUMN account TEXT NOT NULL DEFAULT ''")
        db.execSQL("CREATE INDEX IF NOT EXISTS index_projections_account ON projections(account)")
    }
}

/** The guard [persistSessionProjection] applies to a chat-sized row, shared with the perf-g warm's own write so both admit the same values. */
internal fun projectionFits(value: String): Boolean {
    // A char is at most three UTF-8 bytes, so the cheap counts settle most values without the 16 MiB copy toByteArray() made; only a
    // string near the limit is counted exactly.
    val limit = (MAX_PROJECTION_BYTES - APP_CIPHER_OVERHEAD).toLong()
    if (value.length.toLong() + APP_CIPHER_OVERHEAD > MAX_PROJECTION_BYTES) return false
    return value.length.toLong() * 3 + APP_CIPHER_OVERHEAD <= MAX_PROJECTION_BYTES || utf8SizeAtMost(value, limit) >= 0
}

internal suspend fun persistSessionProjection(value: String, write: suspend (String) -> Unit) {
    // shortcut: oversized chats are not cached offline; upgrade by caching a trimmed projection.
    if (!projectionFits(value)) return
    try { write(value) } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Live history remains authoritative. */ }
}

/** Exact UTF-8 size without the whole-array copy toByteArray() makes; -1 as soon as it passes [limit]. */
private fun utf8SizeAtMost(value: String, limit: Long): Long {
    var bytes = 0L
    var index = 0
    while (index < value.length) {
        val c = value[index]
        bytes += when {
            c.code < 0x80 -> 1
            c.code < 0x800 -> 2
            Character.isHighSurrogate(c) && index + 1 < value.length && Character.isLowSurrogate(value[index + 1]) -> { index++; 4 }
            Character.isHighSurrogate(c) || Character.isLowSurrogate(c) -> 1 // the encoder writes a lone surrogate as one replacement byte
            else -> 3
        }
        if (bytes > limit) return -1
        index++
    }
    return bytes
}

class ProjectionCache internal constructor(
    private val db: ProjectionDb, private val cipher: AppCipher,
    private val beforeUse: suspend (Scope) -> Boolean = { true },
    private val allows: (Scope) -> Boolean = { true },
    private val privateChatIds: suspend (Scope) -> Set<String> = { emptySet() },
    private val transact: suspend (suspend () -> Any?) -> Any? = { block -> db.withTransaction { block() } },
) {
    constructor(
        context: Context, cipher: AppCipher,
        beforeUse: suspend (Scope) -> Boolean = { true },
        allows: (Scope) -> Boolean = { true },
        privateChatIds: suspend (Scope) -> Set<String> = { emptySet() },
    ) : this(Room.databaseBuilder(context, ProjectionDb::class.java, "hermes-projections.db").addMigrations(PROJECTION_MIGRATION_1_2).build(), cipher, beforeUse, allows, privateChatIds)
    internal val keptCallCaptions by lazy { dev.hermes.android.voice.KeptCallCaptions(this) }
    private val lock = Mutex()
    private suspend fun <T> locked(block: suspend () -> T): T {
        if (!BuildConfig.DEBUG) return lock.withLock { block() }
        val waitStart = System.nanoTime()
        return lock.withLock {
            val acquired = System.nanoTime()
            try { block() } finally { DataLockTiming.cache(acquired - waitStart, System.nanoTime() - acquired) }
        }
    }
    private fun key(scope: Scope, kind: String) = "${scope.key}:${kind.digest()}"
    private fun legacyKey(scope: Scope, kind: String) = "${scope.key}:$kind"
    private fun account(scope: Scope) = scope.copy(profile = "", session = "")
    private fun profile(scope: Scope) = scope.copy(session = "")
    private suspend fun privateIds(scope: Scope): Set<String> = privateChatIds(profile(scope))
    private suspend fun chatIsPrivate(scope: Scope): Boolean = scope.session.isNotBlank() && scope.session in privateIds(scope)
    private suspend fun cacheAllowed(scope: Scope): Boolean = beforeUse(scope) && allows(scope)
    /** The [PRIVATE_BOX_KINDS] of private chats, changed under [lock]. They live in this process only and are never written to the phone. */
    @Volatile private var privateBoxes: Map<Pair<Scope, String>, String> = emptyMap()
    private fun holdPrivate(scope: Scope, kind: String, value: String?) {
        if (kind in PRIVATE_BOX_KINDS) privateBoxes = if (value == null) privateBoxes - (scope to kind) else privateBoxes + (scope to kind to value)
    }
    /** The private chats of [owner] that wait in the outbox list [kind]; the list saved on the phone never names them. */
    internal fun privateOutbox(owner: Scope, kind: String): List<String> =
        privateBoxes.keys.filter { (chat, held) -> held == kind && profile(chat) == owner }.map { it.first.session }
    /** A creator stamp can restore a selection, never attribute unstamped private drafts in a shared session. */
    private suspend fun legacySelectionMatchesNativeCreator(client: BeaconClient, sessionId: String): Boolean = withContext(Dispatchers.IO) {
        require(sessionId.matches(Regex("[A-Za-z0-9_.:-]{1,256}")) && sessionId !in setOf(".", "..")) { "Invalid stored conversation identity" }
        val target = client.scope.session(sessionId)
        if (target.nativeProvider.isBlank() || target.owner.isBlank()) return@withContext false
        val identity = client.nativeGet("/api/auth/me", persistAuth = false)
        if (identity.optString("user_id") != target.owner || identity.optString("provider") != target.nativeProvider) throw CachedIdentityMismatch()
        if (client.scope.session(sessionId) != target) return@withContext false
        val metadata = client.nativeGet("/api/sessions/$sessionId", mapOf("profile" to target.profile), persistAuth = false)
        metadata.optString("id") == sessionId && metadata.optString("profile") == target.profile &&
            metadata.optString("user_id") == "${target.nativeProvider}:${target.owner}"
    }

    internal suspend fun authorizedLegacySelection(client: BeaconClient): String? {
        val legacy = client.scope.copy(nativeProvider = "")
        val id = withContext(Dispatchers.IO) { locked { db.withTransaction {
            val rows = db.rows()
            val row = rows.get(key(legacy, "selected-session")) ?: rows.get(legacyKey(legacy, "selected-session")) ?: return@withTransaction null
            require(row.scope == legacy.key) { "Checkpoint belongs to another scope; saved state was retained" }
            val encrypted = readProjectionBlob(row) { start, count -> rows.encryptedChunk(row.key, start, count) }
            // An unreadable legacy pointer names no chat this build can open; it is no selection, not an error.
            try { String(cipher.decrypt(encrypted, row.key), Charsets.UTF_8) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        } } } ?: return null
        return if (legacySelectionMatchesNativeCreator(client, id)) id else null
    }
    private val recent = RecentTranscripts()
    private val recentOwners = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** A test's own view of the kinds one [readMany] asked for; the app leaves it null. */
    @Volatile internal var readKindsForTest: ((Scope, List<String>) -> Unit)? = null
    /** Every saved chat copy, by scope, so an open chat bubble repaints when a reply lands without a view model. */
    internal val sessionWrites = MutableSharedFlow<Scope>(extraBufferCapacity = 16)
    /** The transcript of [scope] as this process last saved it, or null: drawn at once when its chat opens again. */
    fun recentSession(scope: Scope): String? = recent.get(scope.key)
    internal fun forgetRecentSession(scope: Scope) { recent.remove(scope.key) }
    /** The sign-out and device-removal clear delete the account's "screens" row; the transcripts and private boxes held in process memory go with it. */
    private fun forgetRecent(kind: String, scope: Scope) {
        if (kind == "screens") { recent.clear(); recentOwners.clear(); privateBoxes = privateBoxes.filterKeys { !it.first.sameAccount(scope) } } else if (kind == "session") { recent.remove(scope.key); recentOwners.remove(scope.key); sessionRemoved(scope) }
    }
    /** A copy still being encrypted is older than this removal and does not come back. */
    private fun sessionRemoved(scope: Scope) { savedTurns[key(scope, "session")] = saveTurns.incrementAndGet() }
    /** The order in which saves were asked for, and by row the one that stands on disk. */
    private val saveTurns = java.util.concurrent.atomic.AtomicLong()
    private val savedTurns = java.util.concurrent.ConcurrentHashMap<String, Long>()
    // Only in-flight renders and writers need this; the cache itself stores the released transcript.
    private val endedDisplays = object : LinkedHashMap<Pair<Scope, String>, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Scope, String>, Unit>) = size > 32
    }
    internal fun endDisplay(scope: Scope, submission: String) {
        if (submission.isNotBlank()) synchronized(endedDisplays) { endedDisplays[scope to submission] = Unit }
    }
    internal fun displayEnded(scope: Scope, submission: String): Boolean =
        submission.isNotBlank() && synchronized(endedDisplays) { scope to submission in endedDisplays }

    suspend fun writeSession(scope: Scope, value: String) { writeSession(scope, value = { value }) }

    internal suspend fun writeSession(scope: Scope, beforeWrite: suspend Edit.() -> Boolean = { true }, value: suspend () -> String): Boolean {
        val turn = saveTurns.incrementAndGet()
        if (!cacheAllowed(scope) || chatIsPrivate(scope)) { recent.remove(scope.key); recentOwners.remove(scope.key); return false }
        var stored = false
        persistSessionProjection(value()) { value ->
            val prepared = withContext(Dispatchers.IO) { prepareWrite(scope, "session", value, protected = false) }
            val rows = withContext(Dispatchers.IO) {
                val draft = read(scope, draftKind(scope))?.let(Draft::decodeStored)
                if (draft?.queued?.any(QueuedMessage::inBox) == true)
                    runCatching { queueProofRows(scope, JSONObject(value)) }.getOrDefault(emptyList())
                else emptyList()
            }
            stored = edit {
                // A later save can end its encryption first. Only one that is on disk counts: after a cancelled one this copy is still the newest.
                if ((savedTurns[scope.key] ?: 0L) > turn || !isWritable(scope) ||
                    (savedTurns[prepared.key] ?: 0L) > turn || !beforeWrite()) return@edit false
                write(scope, "session", prepared)
                if (rows.isNotEmpty()) reconcileWaitingBox(scope, rows)
                savedTurns[prepared.key] = turn
                recent.put(scope.key, value)
                recentOwners[scope.key] = account(scope).key
                true
            }
        }
        if (stored) sessionWrites.tryEmit(scope)
        return stored
    }
    suspend fun read(scope: Scope, kind: String): String? = readMany(scope, listOf(kind))[kind]

    // The stored keys are opaque; only the scoped protected rows can still tell us which drafts a missing board left.
    internal suspend fun missingBoardDrafts(scope: Scope, listed: Collection<String>, isDraft: (String) -> Boolean): Map<String, String> = withContext(Dispatchers.IO) {
        if (scope.session.isNotBlank() || !cacheAllowed(scope)) return@withContext emptyMap()
        val known = (listed.map { "kanban-draft:$it" } + PROFILE_LIST_KINDS + listOf(
            "initial-draft", "phone-editors", "alerts", RUNNING_TURNS_KIND, DELETED_HISTORY_KIND,
        )).flatMapTo(HashSet()) { kind -> listOf(key(scope, kind), legacyKey(scope, kind)) }
        @Suppress("UNCHECKED_CAST")
        transact {
            val rows = db.rows()
            buildMap {
                for (row in rows.of(scope.key)) {
                    if (!row.protected || row.key in known || !allows(scope)) continue
                    val value = readRow(rows, scope, row, row.key) ?: continue
                    if (isDraft(value)) put(row.key, value)
                }
            }
        } as Map<String, String>
    }
    /** When [kind] was last saved for [scope], from the row's metadata alone (nothing is decrypted); null when nothing is saved. */
    suspend fun updatedAt(scope: Scope, kind: String): Long? = withContext(Dispatchers.IO) {
        locked { db.rows().let { rows -> rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind)) }?.updated }
    }
    // shortcut: a marker saved before this index existed is not counted until the chat writes again, and cache eviction can leave a stale entry (one extra read); backfill if an upgrade must carry a live own turn.
    /** Whether any chat in [scope]'s profile has a send on its way or a turn this phone started and has not settled. */
    suspend fun hasRunningTurn(scope: Scope): Boolean = runningTurnsIndexed(read(scope.copy(session = ""), RUNNING_TURNS_KIND))
    /**
     * Row 505: while Hermes names another Beacon chat (second, the one saved here), the one with the owner's words in it (first) stays the app's, through a reconnect and at
     * the side button. By account and profile, in memory only: the app's next start takes the saved one.
     */
    internal val openBeaconChats = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()
    /** The Beacon chat the app is in, where [saved] is the one kept on disk. */
    internal fun openBeaconChat(scope: Scope, saved: String?): String? = openBeaconChats[scope.copy(session = "").key]?.takeIf { it.second == saved }?.first ?: saved
    /** Saves Hermes' Beacon chat [id]; [open], when given, stays the app's until its next start. */
    internal suspend fun saveBeaconChat(scope: Scope, id: String, open: String? = null) {
        if (open == null) openBeaconChats.remove(scope.key) else openBeaconChats[scope.key] = open to id
        write(scope, BEACON_SESSION_CACHE_KIND, id, protected = true)
    }
    /** The Beacon chat this phone keeps for [scope]'s account and profile, as the app wrote it when it opened or adopted it; null when none is saved or it cannot be read. */
    suspend fun beaconChat(scope: Scope): String? = try { openBeaconChat(scope, read(scope.copy(session = ""), BEACON_SESSION_CACHE_KIND))?.takeIf { it.isNotBlank() } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    private class CapturedProjection(val kind: String, val row: ProjectionMetadata, val encrypted: ByteArray)
    /** Reads every ciphertext in one transaction, then decrypts outside the cache lock (as [snapshot] does). */
    suspend fun readMany(scope: Scope, kinds: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        readKindsForTest?.invoke(scope, kinds)
        if (!cacheAllowed(scope)) return@withContext emptyMap()
        val private = privateIds(scope)
        if (scope.session.isNotBlank() && scope.session in private)
            return@withContext kinds.mapNotNull { kind -> privateBoxes[scope to kind]?.let { kind to it } }.toMap()
        val distinct = kinds.distinct()
        if (distinct.isEmpty()) return@withContext emptyMap()
        @Suppress("UNCHECKED_CAST")
        val captured = transact {
            val rows = db.rows()
            distinct.mapNotNull { kind ->
                val row = rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind)) ?: return@mapNotNull null
                if (!row.protected && row.updated < System.currentTimeMillis() - MAX_AGE) { rows.delete(row.key); return@mapNotNull null }
                require(row.scope == scope.key) { "Checkpoint belongs to another scope; saved state was retained" }
                CapturedProjection(kind, row, readProjectionBlob(row) { start, count -> rows.encryptedChunk(row.key, start, count) })
            }
        } as List<CapturedProjection>
        val values = LinkedHashMap<String, String>(captured.size)
        val retire = mutableListOf<CapturedProjection>()
        val migrate = mutableListOf<Pair<CapturedProjection, ByteArray>>()
        for (item in captured) {
            val clear = try { cipher.decrypt(item.encrypted, item.row.key) } catch (e: CancellationException) { throw e } catch (_: Exception) {
                if (!item.row.protected) retire += item
                null
            } ?: continue
            val target = key(scope, item.kind)
            if (item.row.key != target) migrate += item to cipher.encrypt(clear, target)
            values[item.kind] = String(clear, Charsets.UTF_8)
        }
        if (retire.isNotEmpty() || migrate.isNotEmpty()) locked { transact {
            val rows = db.rows()
            suspend fun unchanged(item: CapturedProjection) = rows.get(item.row.key) == item.row && rows.matchesEncrypted(item.row.key, item.encrypted)
            for (item in retire) if (unchanged(item)) rows.delete(item.row.key)
            for ((item, encrypted) in migrate) if (unchanged(item)) {
                rows.put(Projection(key(scope, item.kind), item.row.scope, encrypted, item.row.updated, item.row.protected, encrypted.size.toLong(), account(scope).key))
                rows.delete(item.row.key)
            }
        } }
        buildMap {
            for ((kind, value) in values) put(kind, sanitizePrivateProjection(kind, value, private))
        }
    }

    internal class Snapshot(val scope: Scope, val kind: String, val row: ProjectionMetadata?,
        val encrypted: ByteArray?, val value: String?)

    /** Read a consistent ciphertext snapshot, then decrypt outside the write transaction. */
    internal suspend fun snapshot(scope: Scope, kind: String): Snapshot = withContext(Dispatchers.IO) {
        if (!cacheAllowed(scope) || chatIsPrivate(scope)) return@withContext Snapshot(scope, kind, null, null, null)
        val captured = db.withTransaction {
            val rows = db.rows()
            val row = rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind)) ?: return@withTransaction null
            require(row.scope == scope.key) { "Checkpoint belongs to another scope; saved state was retained" }
            row to readProjectionBlob(row) { start, count -> rows.encryptedChunk(row.key, start, count) }
        } ?: return@withContext Snapshot(scope, kind, null, null, null)
        val (row, encrypted) = captured
        val value = if (!row.protected && row.updated < System.currentTimeMillis() - MAX_AGE) null else try {
            String(cipher.decrypt(encrypted, row.key), Charsets.UTF_8)
        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        Snapshot(scope, kind, row, encrypted, value)
    }

    internal fun prepareWrite(scope: Scope, kind: String, value: String, protected: Boolean): Projection {
        val id = key(scope, kind)
        val encrypted = cipher.encrypt(value.toByteArray(), id)
        require(encrypted.size <= MAX_PROJECTION_BYTES) { "Local checkpoint exceeds 16 MiB" }
        return Projection(id, scope.key, encrypted, 0L, protected, encrypted.size.toLong(), account(scope).key)
    }
    /** Read and change related encrypted checkpoints together, including across activity and overlay. */
    @Suppress("UNCHECKED_CAST")
    internal suspend fun <T> edit(block: suspend Edit.() -> T): T = withContext(Dispatchers.IO) {
        locked {
            val held = privateBoxes
            try { transact { Edit(db.rows()).block() } as T } catch (e: Throwable) { privateBoxes = held; throw e }
        }
    }

    internal inner class Edit(private val rows: ProjectionDao) {
        private suspend fun metadata(scope: Scope, kind: String): ProjectionMetadata? =
            rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind))

        internal suspend fun updateProtectedRow(scope: Scope, id: String, update: (String) -> String) {
            if (!allows(scope) || !id.startsWith("${scope.key}:")) return
            val row = rows.get(id)?.takeIf { it.protected && it.scope == scope.key } ?: return
            val next = update(readRow(rows, scope, row, id) ?: return)
            if (next.isBlank()) rows.delete(id) else {
                val encrypted = cipher.encrypt(next.toByteArray(), id)
                putProjection(Projection(id, scope.key, encrypted, 0L, true, encrypted.size.toLong(), account(scope).key))
            }
        }

        suspend fun contains(scope: Scope, kind: String): Boolean = metadata(scope, kind) != null
        suspend fun isPrivate(scope: Scope): Boolean = chatIsPrivate(scope)
        suspend fun isWritable(scope: Scope): Boolean = allows(scope) && !chatIsPrivate(scope)
        /** The private chats of [scope]'s profile, as a row of the whole account names them. */
        suspend fun privateKeys(scope: Scope): Set<String> = privateIds(scope).mapTo(HashSet()) { scope.session(it).key }

        suspend fun unchanged(snapshot: Snapshot): Boolean {
            val row = metadata(snapshot.scope, snapshot.kind)
            return row == snapshot.row && (row == null || rows.matchesEncrypted(row.key, checkNotNull(snapshot.encrypted)))
        }

        internal suspend fun readForRemoval(scope: Scope, kind: String, removal: DeviceRemovalAuthority): String? {
            require(scope.sameAccount(removal.scope)) { "Removal belongs to another account" }
            if (!removal.ifCurrent {}) return null
            val row = metadata(scope, kind) ?: return null
            return readRow(rows, scope, row, key(scope, kind)).takeIf { removal.ifCurrent {} }
        }

        suspend fun read(scope: Scope, kind: String, protectedOnly: Boolean = false): String? {
            // Inside an edit the cache lock is already held, so the lease check happens at the public entry points.
            if (!allows(scope)) return null
            if (chatIsPrivate(scope)) return privateBoxes[scope to kind]
            val id = key(scope, kind)
            val row = metadata(scope, kind) ?: return null
            if (protectedOnly && !row.protected) return null
            return readRow(rows, scope, row, id)?.let { sanitizePrivateProjection(kind, it, privateIds(scope)) }
        }

        suspend fun write(scope: Scope, kind: String, value: String, protected: Boolean = false, updated: Long = 0L) {
            if (!allows(scope)) return
            if (chatIsPrivate(scope)) return holdPrivate(scope, kind, value)
            val clean = sanitizePrivateProjection(kind, value, privateIds(scope))
            val prepared = prepareWrite(scope, kind, clean, protected)
            write(scope, kind, if (updated > 0L) prepared.copy(updated = updated) else prepared)
        }

        suspend fun write(scope: Scope, kind: String, prepared: Projection) {
            if (!allows(scope) || chatIsPrivate(scope)) return
            val id = key(scope, kind)
            require(prepared.key == id && prepared.scope == scope.key)
            rows.delete(legacyKey(scope, kind))
            putProjection(prepared)
            if (tracksRunningTurn(kind)) indexRunningTurn(scope)
        }

        private suspend fun putProjection(prepared: Projection) {
            require(prepared.bytes <= MAX_PROJECTION_BYTES) { "Local checkpoint exceeds 16 MiB" }
            val id = prepared.key
            rows.expire(System.currentTimeMillis() - MAX_AGE)
            var oldSize = rows.get(id)?.encryptedSize ?: 0
            var totalSize = rows.total()
            while (totalSize - oldSize + prepared.bytes > LIMIT) {
                val oldest = rows.oldest() ?: error("Phone storage for drafts is full. Send or clear a draft.")
                rows.delete(oldest.key)
                totalSize -= oldest.encryptedSize
                if (oldest.key == id) oldSize = 0
            }
            rows.put(prepared.copy(updated = prepared.updated.takeIf { it > 0L } ?: System.currentTimeMillis()))
        }

        suspend fun delete(scope: Scope, kind: String) {
            holdPrivate(scope, kind, null)
            if (kind == "session") sessionRemoved(scope)
            rows.delete(key(scope, kind))
            rows.delete(legacyKey(scope, kind))
            if (tracksRunningTurn(kind)) indexRunningTurn(scope)
        }

        /**
         * Row 467: [old]'s profile and its chats go to [new], with the account's rows that name them. [open] are chats only the running app knows. This one edit
         * takes his words, the marks, the lists and the [open] chats whole; [finishRename] brings the other saved copies.
         * Right after Hermes' yes, an earlier profile of the new name leaves its rows only where the renamed one has none, and none of its lists: that keeps words
         * nobody sent. A [late] move wipes nothing: see [joinedRow].
         */
        suspend fun renameProfile(old: Scope, new: Scope, open: Collection<String>, late: Boolean = false): ProfileRename {
            val account = account(old)
            fun parsed(raw: String?) = raw?.let { runCatching { JSONObject(it) }.getOrNull() }
            val captions = parsed(read(account, CALL_CAPTION_INDEX))
            val shared = listOf(VOICE_NOTE_RETRIES_KIND, BACKGROUND_ACTIVITY_KIND).mapNotNull { kind -> parsed(read(account, kind))?.let { kind to it } }
            suspend fun known(named: Scope) = privateIds(named) + savedChatIds(read(named, "conversation-index"), PROFILE_LIST_KINDS.takeLast(4).map { read(named, it) }) +
                savedChatIds(read(named, UNSENT_CHATS_KIND), emptyList()) + glanceChatIds(read(named, "chat-glances")) + outboxIds(read(named, QUEUED_OUTBOX_KIND)) + outboxIds(read(named, OFFLINE_OUTBOX_KIND)) + outboxIds(read(named, "thread-marks")) +
                decodeDeletedHistory(read(named, DELETED_HISTORY_KIND)).map { it.id } + parsed(read(named, RUNNING_TURNS_KIND))?.keys()?.asSequence().orEmpty() +
                shared.flatMap { (_, entries) -> entries.keys().asSequence().mapNotNull { entries.optJSONObject(it) }.filter { it.string("profile") == named.profile }.map { it.string("session") } }
            val calls = captions?.rows("calls").orEmpty().filter { it.string("profile") == old.profile }.map { it.string("session_id") }
            // A move that was cut short has brought the lists over already.
            val rename = ProfileRename(old, new, open + known(old) + calls + if (late) known(new) else emptySet<String>(), late)
            if (!late) PROFILE_LIST_KINDS.forEach { delete(new, it) }
            for ((from, to) in rename.scopes) {
                if (!late) { recent.remove(to.key); rows.deleteUnprotectedOf(to.key) }
                for (row in rows.of(from.key)) if (row.protected || from.session.isBlank() || from.session in open) moveRow(rename, from, to, row.key, late)
            }
            for ((kind, entries) in shared) {
                val moved = JSONObject()
                // The one that stands goes in last: its own after one an earlier profile of that name left, or what was written under the new name since.
                entries.keys().asSequence().sortedBy { (rename(it) != it) != late }.forEach { key -> entries.optJSONObject(key)?.let { moved.put(rename(key), JSONObject(rename(it.toString()))) } }
                write(account, kind, moved.toString(), protected = true)
            }
            if (calls.isNotEmpty()) write(account, CALL_CAPTION_INDEX, rename(captions.toString()), protected = true)
            // The old name stays beside the new one until [finishRename] is through, so an app killed before that goes on at its next connection.
            write(account, GLANCE_PROFILES_KIND, glanceProfilesJson(decodeGlanceProfiles(read(account, GLANCE_PROFILES_KIND)) + old.profile + new.profile), protected = true)
            val boxes = LinkedHashMap<Pair<Scope, String>, String>()
            for ((held, words) in privateBoxes.entries.sortedBy { (profile(it.key.first) == old) != late }) {
                val (place, said) = if (profile(held.first) == old) (held.first.copy(profile = new.profile) to held.second) to rename(words) else held to words
                boxes[place] = boxes[place]?.takeIf { late }?.let { joinedRow(held.second, it, said) } ?: said
            }
            privateBoxes = boxes
            return rename
        }

        suspend fun rowKeys(scope: Scope): List<String> = rows.of(scope.key).map { it.key }
        /** Row 467: brings one row along. With [joining] it meets the row [to] has by now: see [joinedRow]. */
        suspend fun moveRow(rename: ProfileRename, from: Scope, to: Scope, rowKey: String, joining: Boolean) {
            suspend fun clear(row: ProjectionMetadata): String? {
                val sealed = readProjectionBlob(row) { start, count -> rows.encryptedChunk(row.key, start, count) }
                return try { String(cipher.decrypt(sealed, row.key), Charsets.UTF_8) } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
            val row = rows.get(rowKey) ?: return
            // A row this build cannot read stays where the build that can will look for it.
            var words = rename(clear(row) ?: return)
            val id = to.key + rowKey.removePrefix(from.key)
            val there = if (joining) rows.get(id) else null
            if (there != null) {
                val held = clear(there) ?: return
                val kind = (BOX_KINDS + CHAT_LIST_KINDS).firstOrNull { key(to, it) == id }.orEmpty()
                words = if (there.updated < row.updated) joinedRow(kind, held, words) else joinedRow(kind, words, held)
            }
            recent.remove(from.key); recent.remove(to.key)
            val encrypted = cipher.encrypt(words.toByteArray(), id)
            rows.put(Projection(id, to.key, encrypted, maxOf(row.updated, there?.updated ?: 0L), row.protected || there?.protected == true, encrypted.size.toLong(), account(to).key))
            rows.delete(rowKey)
        }

        /** Keeps the profile's list of chats with a send on its way or a running turn in step with the chat's own rows. */
        internal suspend fun indexRunningTurn(scope: Scope) {
            if (scope.session.isBlank()) return
            val profile = scope.copy(session = "")
            val entries = read(profile, RUNNING_TURNS_KIND)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()
            if (contains(scope, PENDING_SEND_KIND) || contains(scope, RUNNING_TURN_KIND)) entries.put(scope.session, true)
            else entries.remove(scope.session)
            if (entries.length() == 0) delete(profile, RUNNING_TURNS_KIND) else write(profile, RUNNING_TURNS_KIND, entries.toString())
        }
    }
    /** [Edit.renameProfile] in one transaction: an app killed meanwhile finds all of it under the old name or all of it under the new one. [finishRename] comes after it. */
    internal suspend fun renameProfile(old: Scope, new: Scope, open: Collection<String> = emptyList(), late: Boolean = false): ProfileRename = edit {
        renameProfile(old, new, open, late || (old to new) in renames).also {
            renames.removeAll { it.first == new || it.second == old }
            renames += old to new
        }
    }
    /** What moved in this run, changed under [lock]: a reconnect can move everything before Hermes' answer to his own rename is in, and that second move wipes nothing. */
    private val renames = mutableSetOf<Pair<Scope, Scope>>()
    /** [gone] was deleted: a profile renamed to its name later is a new move, which wipes what it left. */
    internal suspend fun forgetRename(gone: Scope) = edit { renames.removeAll { it.second == gone } }
    /** Row 467: the saved copies of the chats, which Hermes has too, follow one at a time, so nothing else waits for all of them. */
    internal suspend fun finishRename(rename: ProfileRename) {
        for ((from, to) in rename.scopes) for (row in edit { rowKeys(from) }) edit { moveRow(rename, from, to, row, joining = true) }
        val account = account(rename.old)
        edit { read(account, GLANCE_PROFILES_KIND)?.let { write(account, GLANCE_PROFILES_KIND, glanceProfilesJson(decodeGlanceProfiles(it) - rename.old.profile), protected = true) } }
    }
    /** Reads one row inside the caller's transaction, dropping it if expired and moving it to [target] if stored elsewhere. */
    private suspend fun readRow(rows: ProjectionDao, scope: Scope, row: ProjectionMetadata, target: String): String? {
        if (!row.protected && row.updated < System.currentTimeMillis() - MAX_AGE) { rows.delete(row.key); return null }
        require(row.scope == scope.key) { "Checkpoint belongs to another scope; saved state was retained" }
        val encryptedValue = readProjectionBlob(row) { start, count -> rows.encryptedChunk(row.key, start, count) }
        // A row whose tag does not verify was not written under this process's key (a keystore reset, a restored backup, another build's key):
        // it is a cache miss, never an exception out of the caller's transaction. A protected row is the owner's own words or an unsent draft,
        // so it is kept for the build that can read it; only a disposable projection is dropped.
        val clear = try { cipher.decrypt(encryptedValue, row.key) } catch (e: CancellationException) { throw e } catch (_: Exception) {
            if (!row.protected) rows.delete(row.key)
            return null
        }
        if (row.key != target) {
            // Preserve checkpoints and their age while removing path/kind metadata from old keys.
            val encrypted = cipher.encrypt(clear, target)
            rows.put(Projection(target, row.scope, encrypted, row.updated, row.protected, encrypted.size.toLong(), account(scope).key))
            rows.delete(row.key)
        }
        return String(clear, Charsets.UTF_8)
    }
    suspend fun write(scope: Scope, kind: String, value: String, protected: Boolean = false) {
        val turn = saveTurns.incrementAndGet()
        if (!cacheAllowed(scope)) return
        if (chatIsPrivate(scope)) return edit { write(scope, kind, value) }
        // Under the lock an edit or a removal keeps its place; before the transaction no opening waits for the encryption.
        withContext(Dispatchers.IO) { locked {
            // Two saves can reach the lock the other way round: the one asked for last stays.
            if ((savedTurns[key(scope, kind)] ?: 0L) > turn || !protected && (savedTurns[scope.key] ?: 0L) > turn) return@locked
            val clean = sanitizePrivateProjection(kind, value, privateIds(scope))
            val prepared = prepareWrite(scope, kind, clean, protected)
            transact { Edit(db.rows()).write(scope, kind, prepared) }
            savedTurns[prepared.key] = turn
        } }
    }
    @Volatile internal var beforeDeleteForTest: (suspend (Scope, String) -> Unit)? = null
    suspend fun delete(scope: Scope, kind: String) { delete(scope, kind, null) }
    internal suspend fun deleteIfCurrent(scope: Scope, kind: String, removal: DeviceRemovalAuthority): Boolean = withContext(Dispatchers.IO) {
        require(scope.sameAccount(removal.scope)) { "Removal belongs to another account" }
        locked { forgetRecent(kind, scope); transact {
            // Room has acquired its transaction before AuthStore is held; the guarded DAO call cannot suspend.
            val cleared = removal.ifCurrent { db.rows().deleteCurrent(key(scope, kind), legacyKey(scope, kind)) }
            if (cleared) savedTurns[key(scope, kind)] = saveTurns.incrementAndGet()
            if (cleared && tracksRunningTurn(kind)) Edit(db.rows()).indexRunningTurn(scope)
            cleared
        } as Boolean }
    }
    /** Sign-out and device removal: every unprotected row of one scope, whatever its kind (a chat's saved transcript, its attachment notes, its read marks). Drafts and the other protected rows follow their own rules.
     *  With a profile go its [chats], and of each the [kinds] by name, in the same write: one write for each took ten seconds with a few hundred chats. */
    internal suspend fun deleteUnprotected(scope: Scope, removal: DeviceRemovalAuthority?, chats: Collection<String> = emptyList(), kinds: List<String> = emptyList()): Boolean = withContext(Dispatchers.IO) {
        require(scope.session.isBlank())
        if (removal != null) require(scope.sameAccount(removal.scope)) { "Removal belongs to another account" }
        // Chat join (rules21): the transcripts held in memory (CACHEFIX-B) go too, so a write that landed after the first sweep cannot draw again.
        locked { recent.clear(); recentOwners.clear(); transact {
            val gone = chats.map(scope::session)
            val sweep = {
                for (chat in gone) {
                    db.rows().deleteUnprotectedOf(chat.key)
                    for (kind in kinds) db.rows().deleteCurrent(key(chat, kind), legacyKey(chat, kind))
                }
                db.rows().deleteUnprotectedOf(scope.key)
            }
            val cleared = removal?.ifCurrent(sweep) ?: run { sweep(); true }
            // The number of the whole scope: no disposable row of it asked for before this comes back.
            if (cleared) savedTurns[scope.key] = saveTurns.incrementAndGet()
            if (cleared) for (chat in gone) {
                savedTurns[chat.key] = saveTurns.incrementAndGet(); sessionRemoved(chat)
                for (kind in kinds) savedTurns[key(chat, kind)] = saveTurns.incrementAndGet()
            }
            cleared
        } as Boolean }
    }
    suspend fun delete(scope: Scope, kind: String, expected: String?, commitIf: (() -> Boolean)? = null): Boolean {
        val turn = saveTurns.incrementAndGet()
        return withContext(Dispatchers.IO) {
        beforeDeleteForTest?.invoke(scope, kind)
        locked { privateBoxes[scope to kind]?.let { held ->
            val removes = (expected == null || held == expected) && commitIf?.invoke() != false
            if (removes) holdPrivate(scope, kind, null)
            removes
        } ?: (transact tx@{
        val rows = db.rows()
        if (expected != null) {
            val row = rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind)) ?: return@tx true
            require(row.scope == scope.key) { "Checkpoint belongs to another scope; saved state was retained" }
            val encrypted = readProjectionBlob(row) { start, count -> rows.encryptedChunk(row.key, start, count) }
            // A row this build cannot read is not the value the caller expected; it is left for the caller's own decision, never thrown.
            val stored = try { String(cipher.decrypt(encrypted, row.key), Charsets.UTF_8) } catch (e: CancellationException) { throw e } catch (_: Exception) { return@tx false }
            if (stored != expected) return@tx false
        }
        if (commitIf?.invoke() == false) return@tx false
        // A row saved after this removal was asked for stays; a removed chat stays removed.
        if (expected == null && kind != "session" && (savedTurns[key(scope, kind)] ?: 0L) > turn) return@tx true
        rows.deleteCurrent(key(scope, kind), legacyKey(scope, kind)); forgetRecent(kind, scope)
        if (tracksRunningTurn(kind)) Edit(rows).indexRunningTurn(scope)
        true
        // A save asked for earlier does not bring the row back; the removal of one value says nothing about another.
    } as Boolean).also { if (it && expected == null) savedTurns.merge(key(scope, kind), turn) { a, b -> maxOf(a, b) } } } } }
    suspend fun trim() = withContext(Dispatchers.IO) { locked { db.rows().expire(System.currentTimeMillis() - MAX_AGE) } }
    /** Expired cache lease: drop every disposable row of this account, including other profiles, and its kept jobs, whose output is Hermes' words. Nothing else. */
    internal suspend fun wipeExpiredCache(accountScope: Scope) = withContext(Dispatchers.IO) {
        val account = account(accountScope)
        locked {
            for ((key, owner) in recentOwners) if (owner == account.key) { recent.remove(key); recentOwners.remove(key, owner) }
            transact { db.rows().run {
                deleteUnprotectedOfAccount(account.key)
                delete(key(account, BACKGROUND_ACTIVITY_KIND)); delete(legacyKey(account, BACKGROUND_ACTIVITY_KIND))
            } }
        }
    }
    /** A chat learned to be private: no row, pointer or cached-list entry for its id may remain. */
    internal suspend fun purgePrivateChat(scope: Scope) = withContext(Dispatchers.IO) {
        val ids = if (scope.session.isNotBlank()) privateIds(scope) + scope.session else privateIds(scope)
        val profile = profile(scope)
        locked {
            recent.remove(scope.key)
            recentOwners.remove(scope.key)
            transact {
                val rows = db.rows()
                // What he wrote there before the phone knew lives on in memory, as in any private chat, and what waits there still goes.
                for (kind in listOf("draft", PENDING_SEND_KIND)) if (scope to kind !in privateBoxes)
                    (rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind)))?.let { readRow(rows, scope, it, key(scope, kind)) }?.let { words ->
                        holdPrivate(scope, kind, words)
                        runCatching { if (kind == "draft") Draft.decode(words) else PendingSend.decode(scope, words).draft }
                            .onSuccess { box -> ChatAttachmentStore.move(box.attachments + box.queued.flatMap { it.attachments }, toPrivate = true) }
                    }
                for (kind in listOf(QUEUED_OUTBOX_KIND, OFFLINE_OUTBOX_KIND)) outboxIds(Edit(rows).read(profile, kind)).takeIf { scope.session in it }?.let { waiting ->
                    holdPrivate(scope, kind, "1")
                    Edit(rows).write(profile, kind, JSONArray(waiting - scope.session).toString(), protected = true)
                }
                rows.deleteAllOf(scope.key)
                for (kind in listOf("conversation-index", UNSENT_CHATS_KIND, "chat-glances", RUNNING_TURNS_KIND, "selected-session", "new-chat-shell", BEACON_SESSION_CACHE_KIND, BACKGROUND_ACTIVITY_KIND)) {
                    // The jobs of an account's chats share one row, each chat under its own key.
                    val jobs = kind == BACKGROUND_ACTIVITY_KIND
                    val owner = if (jobs) account(scope) else profile
                    val id = key(owner, kind)
                    val row = rows.get(id) ?: rows.get(legacyKey(owner, kind)) ?: continue
                    val stored = readRow(rows, owner, row, id) ?: continue
                    if (kind in setOf("selected-session", "new-chat-shell", BEACON_SESSION_CACHE_KIND)) {
                        if (stored == scope.session) { rows.delete(id); rows.delete(legacyKey(profile, kind)) }
                    } else {
                        val clean = sanitizePrivateProjection(kind, stored, if (jobs) ids.mapTo(HashSet()) { profile.session(it).key } else ids)
                        if (kind == UNSENT_CHATS_KIND && savedUnsentRows(clean).isEmpty()) { rows.delete(id); rows.delete(legacyKey(owner, kind)) }
                        else if (clean != stored) {
                            val encrypted = cipher.encrypt(clean.toByteArray(), id)
                            rows.delete(legacyKey(owner, kind))
                            rows.put(Projection(id, owner.key, encrypted, System.currentTimeMillis(), jobs || kind == "chat-glances" || kind == UNSENT_CHATS_KIND, encrypted.size.toLong(), account(owner).key))
                        }
                    }
                }
            }
        }
    }
    companion object { const val LIMIT = 128L * 1024 * 1024; internal const val MAX_AGE = 2 * 24 * 60 * 60 * 1000L }
}
