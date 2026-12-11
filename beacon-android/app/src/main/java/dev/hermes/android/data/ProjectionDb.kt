package dev.hermes.android.data

import android.content.Context
import androidx.room.*
import dev.hermes.android.BuildConfig
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Entity(tableName = "projections", indices = [Index("scope"), Index("updated")])
data class Projection(@PrimaryKey val key: String, val scope: String, val encrypted: ByteArray, val updated: Long, val protected: Boolean, val bytes: Long)

data class ProjectionMetadata(val key: String, val scope: String, val updated: Long, val protected: Boolean, val bytes: Long, val encryptedSize: Long)

/** Where the app keeps the id of the Beacon chat for an account and profile; the chat opener writes it and the notification code reads it. */
internal const val BEACON_SESSION_CACHE_KIND = "beacon-session"
internal const val LEGACY_BEACON_SESSION_CACHE_KIND = "xara-session" // Migrate the existing encrypted conversation pointer on first read.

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
    @Query("SELECT substr(encrypted, :start, :count) FROM projections WHERE `key`=:key") suspend fun encryptedChunk(key: String, start: Int, count: Int): ByteArray?
    @Query("SELECT EXISTS(SELECT 1 FROM projections WHERE `key`=:key AND encrypted=:encrypted)") suspend fun matchesEncrypted(key: String, encrypted: ByteArray): Boolean
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun put(row: Projection)
    @Query("DELETE FROM projections WHERE `key`=:key") suspend fun delete(key: String)
    @Query("DELETE FROM projections WHERE `key`=:key OR `key`=:legacyKey") fun deleteCurrent(key: String, legacyKey: String)
    @Query("DELETE FROM projections WHERE protected=0 AND updated<:before") suspend fun expire(before: Long)
    @Query("DELETE FROM projections WHERE scope=:scope AND protected=0") fun deleteUnprotectedOf(scope: String)
    @Query("SELECT COALESCE(SUM(length(encrypted)),0) FROM projections") suspend fun total(): Long
    @Query("SELECT `key`, scope, updated, protected, bytes, length(encrypted) AS encryptedSize FROM projections WHERE protected=0 ORDER BY updated ASC LIMIT 1") suspend fun oldest(): ProjectionMetadata?
}
@Database(entities = [Projection::class], version = 1, exportSchema = false)
abstract class ProjectionDb : RoomDatabase() { abstract fun rows(): ProjectionDao }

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

class ProjectionCache internal constructor(private val db: ProjectionDb, private val cipher: AppCipher) {
    constructor(context: Context, cipher: AppCipher) : this(Room.databaseBuilder(context, ProjectionDb::class.java, "hermes-projections.db").build(), cipher)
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
    /** A test's own view of the kinds one [readMany] asked for; the app leaves it null. */
    @Volatile internal var readKindsForTest: ((Scope, List<String>) -> Unit)? = null
    /** The transcript of [scope] as this process last saved it, or null: drawn at once when its chat opens again. */
    fun recentSession(scope: Scope): String? = recent.get(scope.key)
    internal fun forgetRecentSession(scope: Scope) { recent.remove(scope.key) }
    /** The sign-out and device-removal clear delete the account's "screens" row; the transcripts held in process memory go with it. */
    private fun forgetRecent(kind: String, scope: Scope) { if (kind == "screens") recent.clear() else if (kind == "session") recent.remove(scope.key) }
    suspend fun writeSession(scope: Scope, value: String) { recent.put(scope.key, value); persistSessionProjection(value) { write(scope, "session", it) } }
    suspend fun read(scope: Scope, kind: String): String? = readMany(scope, listOf(kind))[kind]
    /** When [kind] was last saved for [scope], from the row's metadata alone (nothing is decrypted); null when nothing is saved. */
    suspend fun updatedAt(scope: Scope, kind: String): Long? = withContext(Dispatchers.IO) {
        locked { db.rows().let { rows -> rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind)) }?.updated }
    }
    /** The Beacon chat this phone keeps for [scope]'s account and profile, as the app wrote it when it opened or adopted it; null when none is saved or it cannot be read. */
    suspend fun beaconChat(scope: Scope): String? = try { readMigrating(scope.copy(session = ""), BEACON_SESSION_CACHE_KIND, LEGACY_BEACON_SESSION_CACHE_KIND)?.takeIf { it.isNotBlank() } } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
    suspend fun readMigrating(scope: Scope, kind: String, legacyKind: String): String? = withContext(Dispatchers.IO) {
        require(kind != legacyKind)
        locked { db.withTransaction { readMigratingRows(db.rows(), scope, kind, legacyKind) } }
    }
    /**
     * The new key first, then the legacy one; the row this build read is moved to the new key and the other legacy spelling goes.
     * A row this build cannot read is a miss and is left where it is, exactly as [readRow] decides it: protected rows survive a keystore
     * change for the build that can read them, so a miss here never deletes the owner's saved pointer. Runs inside the caller's transaction.
     */
    internal suspend fun readMigratingRows(rows: ProjectionDao, scope: Scope, kind: String, legacyKind: String): String? {
        require(kind != legacyKind)
        val newKey = key(scope, kind)
        val legacyKeys = listOf(key(scope, legacyKind), legacyKey(scope, legacyKind))
        val current = (rows.get(newKey) ?: rows.get(legacyKey(scope, kind)))?.let { readRow(rows, scope, it, newKey) }
        if (current != null) {
            legacyKeys.forEach { rows.delete(it) }
            return current
        }
        var old: String? = null
        for (legacyKey in legacyKeys) {
            val row = rows.get(legacyKey) ?: continue
            old = readRow(rows, scope, row, newKey)
            if (old != null) break
        }
        if (old != null) legacyKeys.forEach { rows.delete(it) }
        return old
    }
    private class CapturedProjection(val kind: String, val row: ProjectionMetadata, val encrypted: ByteArray)
    /** Reads every ciphertext in one transaction, then decrypts outside the cache lock (as [snapshot] does). */
    suspend fun readMany(scope: Scope, kinds: List<String>): Map<String, String> = withContext(Dispatchers.IO) {
        readKindsForTest?.invoke(scope, kinds)
        val distinct = kinds.distinct()
        if (distinct.isEmpty()) return@withContext emptyMap()
        val captured = db.withTransaction {
            val rows = db.rows()
            distinct.mapNotNull { kind ->
                val row = rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind)) ?: return@mapNotNull null
                if (!row.protected && row.updated < System.currentTimeMillis() - MAX_AGE) { rows.delete(row.key); return@mapNotNull null }
                require(row.scope == scope.key) { "Checkpoint belongs to another scope; saved state was retained" }
                CapturedProjection(kind, row, readProjectionBlob(row) { start, count -> rows.encryptedChunk(row.key, start, count) })
            }
        }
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
        if (retire.isNotEmpty() || migrate.isNotEmpty()) locked { db.withTransaction {
            val rows = db.rows()
            suspend fun unchanged(item: CapturedProjection) = rows.get(item.row.key) == item.row && rows.matchesEncrypted(item.row.key, item.encrypted)
            for (item in retire) if (unchanged(item)) rows.delete(item.row.key)
            for ((item, encrypted) in migrate) if (unchanged(item)) {
                rows.put(Projection(key(scope, item.kind), item.row.scope, encrypted, item.row.updated, item.row.protected, encrypted.size.toLong()))
                rows.delete(item.row.key)
            }
        } }
        values
    }

    internal class Snapshot(val scope: Scope, val kind: String, val row: ProjectionMetadata?,
        val encrypted: ByteArray?, val value: String?)

    /** Read a consistent ciphertext snapshot, then decrypt outside the write transaction. */
    internal suspend fun snapshot(scope: Scope, kind: String): Snapshot = withContext(Dispatchers.IO) {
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
        return Projection(id, scope.key, encrypted, 0L, protected, encrypted.size.toLong())
    }
    /** Read and change related encrypted checkpoints together, including across activity and overlay. */
    internal suspend fun <T> edit(block: suspend Edit.() -> T): T = withContext(Dispatchers.IO) {
        locked { db.withTransaction { Edit(db.rows()).block() } }
    }

    internal inner class Edit(private val rows: ProjectionDao) {
        private suspend fun metadata(scope: Scope, kind: String): ProjectionMetadata? =
            rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind))

        suspend fun contains(scope: Scope, kind: String): Boolean = metadata(scope, kind) != null

        suspend fun unchanged(snapshot: Snapshot): Boolean {
            val row = metadata(snapshot.scope, snapshot.kind)
            return row == snapshot.row && (row == null || rows.matchesEncrypted(row.key, checkNotNull(snapshot.encrypted)))
        }

        suspend fun read(scope: Scope, kind: String, protectedOnly: Boolean = false): String? {
            val id = key(scope, kind)
            val row = metadata(scope, kind) ?: return null
            if (protectedOnly && !row.protected) return null
            return readRow(rows, scope, row, id)
        }

        suspend fun write(scope: Scope, kind: String, value: String, protected: Boolean = false) {
            write(scope, kind, prepareWrite(scope, kind, value, protected))
        }

        suspend fun write(scope: Scope, kind: String, prepared: Projection) {
            val id = key(scope, kind)
            require(prepared.key == id && prepared.scope == scope.key)
            rows.delete(legacyKey(scope, kind))
            rows.expire(System.currentTimeMillis() - MAX_AGE)
            var oldSize = rows.get(id)?.encryptedSize ?: 0
            var totalSize = rows.total()
            while (totalSize - oldSize + prepared.bytes > LIMIT) {
                val oldest = rows.oldest() ?: error("Phone storage for drafts is full. Send or clear a draft.")
                rows.delete(oldest.key)
                totalSize -= oldest.encryptedSize
                if (oldest.key == id) oldSize = 0
            }
            rows.put(prepared.copy(updated = System.currentTimeMillis()))
        }

        suspend fun delete(scope: Scope, kind: String) {
            rows.delete(key(scope, kind))
            rows.delete(legacyKey(scope, kind))
        }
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
            rows.put(Projection(target, row.scope, encrypted, row.updated, row.protected, encrypted.size.toLong()))
            rows.delete(row.key)
        }
        return String(clear, Charsets.UTF_8)
    }
    suspend fun write(scope: Scope, kind: String, value: String, protected: Boolean = false) {
        val prepared = prepareWrite(scope, kind, value, protected)
        edit { write(scope, kind, prepared) }
    }
    @Volatile internal var beforeDeleteForTest: (suspend (Scope, String) -> Unit)? = null
    suspend fun delete(scope: Scope, kind: String) { delete(scope, kind, null) }
    internal suspend fun deleteIfCurrent(scope: Scope, kind: String, removal: DeviceRemovalAuthority): Boolean = withContext(Dispatchers.IO) {
        require(scope.sameAccount(removal.scope)) { "Removal belongs to another account" }
        locked { forgetRecent(kind, scope); db.withTransaction {
            // Room has acquired its transaction before AuthStore is held; the guarded DAO call cannot suspend.
            removal.ifCurrent { db.rows().deleteCurrent(key(scope, kind), legacyKey(scope, kind)) }
        } }
    }
    /** Sign-out and device removal: every unprotected row of one scope, whatever its kind (a chat's saved transcript, its attachment notes, its read marks). Drafts and the other protected rows follow their own rules. */
    internal suspend fun deleteUnprotected(scope: Scope, removal: DeviceRemovalAuthority?): Boolean = withContext(Dispatchers.IO) {
        if (removal != null) require(scope.sameAccount(removal.scope)) { "Removal belongs to another account" }
        // Chat join (rules21): the transcripts held in memory (CACHEFIX-B) go too, so a write that landed after the first sweep cannot draw again.
        locked { recent.clear(); db.withTransaction { removal?.ifCurrent { db.rows().deleteUnprotectedOf(scope.key) } ?: run { db.rows().deleteUnprotectedOf(scope.key); true } } }
    }
    suspend fun delete(scope: Scope, kind: String, expected: String?, commitIf: (() -> Boolean)? = null): Boolean = withContext(Dispatchers.IO) {
        beforeDeleteForTest?.invoke(scope, kind)
        locked { db.withTransaction {
        val rows = db.rows()
        if (expected != null) {
            val row = rows.get(key(scope, kind)) ?: rows.get(legacyKey(scope, kind)) ?: return@withTransaction true
            require(row.scope == scope.key) { "Checkpoint belongs to another scope; saved state was retained" }
            val encrypted = readProjectionBlob(row) { start, count -> rows.encryptedChunk(row.key, start, count) }
            // A row this build cannot read is not the value the caller expected; it is left for the caller's own decision, never thrown.
            val stored = try { String(cipher.decrypt(encrypted, row.key), Charsets.UTF_8) } catch (e: CancellationException) { throw e } catch (_: Exception) { return@withTransaction false }
            if (stored != expected) return@withTransaction false
        }
        if (commitIf?.invoke() == false) return@withTransaction false
        rows.deleteCurrent(key(scope, kind), legacyKey(scope, kind)); forgetRecent(kind, scope); true
    } } }
    suspend fun trim() = withContext(Dispatchers.IO) { locked { db.rows().expire(System.currentTimeMillis() - MAX_AGE) } }
    companion object { const val LIMIT = 128L * 1024 * 1024; internal const val MAX_AGE = 2 * 24 * 60 * 60 * 1000L }
}
