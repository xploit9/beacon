package dev.hermes.android.data

import dev.hermes.android.core.Scope
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The app's own ProjectionCache over a DAO that keeps the bytes in memory, driven through the cache's Edit so the keys and the cipher are the
 * app's and no Room transaction is needed (ProjectionBlobTest's unreadable-row case builds the same Edit).
 */
internal class InMemoryProjectionCache(
    beforeUse: suspend (Scope) -> Boolean = { true },
    allows: (Scope) -> Boolean = { true },
    privateChatIds: suspend (Scope) -> Set<String> = { emptySet() },
    initialSaved: Map<String, Projection> = emptyMap(),
) {
    private val saved = initialSaved.toMutableMap()
    var failReads = false
    var failWrites = false
    var failAtWrite: Int? = null
    var writeFailure: Exception? = null
    var failDeletes = false
    var writeCount = 0
        private set
    var transactions = 0
        private set
    var deleteCount = 0
        private set
    private val cipher = AppCipher().also {
        AppCipher::class.java.getDeclaredField("key\$delegate").apply { isAccessible = true }
            .set(it, lazyOf(SecretKeySpec(ByteArray(32) { (it * 7 + 1).toByte() }, "AES")))
    }
    private val rows = object : ProjectionDao {
        override suspend fun get(key: String): ProjectionMetadata? {
            if (failReads) throw IllegalStateException("Synthetic phone storage read failure")
            return saved[key]?.let { row ->
                ProjectionMetadata(row.key, row.scope, row.updated, row.protected, row.encrypted.size.toLong(), row.encrypted.size.toLong())
            }
        }
        override suspend fun of(scope: String): List<ProjectionMetadata> = saved.values.filter { it.scope == scope }.mapNotNull { get(it.key) }
        override suspend fun encryptedChunk(key: String, start: Int, count: Int): ByteArray? = saved[key]?.encrypted?.copyOfRange(start - 1, start - 1 + count)
        override suspend fun matchesEncrypted(key: String, encrypted: ByteArray) = saved[key]?.encrypted?.contentEquals(encrypted) == true
        override suspend fun delete(key: String) { saved.remove(key) }
        override suspend fun put(row: Projection) {
            writeFailure?.let { writeFailure = null; throw it }
            if (failWrites || failAtWrite == writeCount + 1) throw IllegalStateException("Synthetic phone storage write failure")
            writeCount++
            saved[row.key] = row
        }
        override fun deleteCurrent(key: String, legacyKey: String) {
            if (failDeletes) throw IllegalStateException("Synthetic phone storage delete failure")
            deleteCount++
            saved.remove(key)
            saved.remove(legacyKey)
        }
        override suspend fun expire(before: Long) { saved.values.removeAll { !it.protected && it.updated < before } }
        override fun deleteUnprotectedOf(scope: String) { saved.values.removeAll { it.scope == scope && !it.protected } }
        override fun deleteUnprotectedOfAccount(account: String) { saved.values.removeAll { (it.account == account || it.account.isEmpty()) && !it.protected } }
        override fun deleteAllOf(scope: String) { saved.values.removeAll { it.scope == scope } }
        override suspend fun total(): Long = saved.values.sumOf { it.encrypted.size.toLong() }
        override suspend fun oldest(): ProjectionMetadata? = saved.values.filterNot { it.protected }.minByOrNull { it.updated }?.let { get(it.key) }
    }
    private val db = object : ProjectionDb() {
        override fun rows() = rows
        override fun createInvalidationTracker(): androidx.room.InvalidationTracker = error("Unexpected tracker")
        override fun clearAllTables() = Unit
    }
    val cache = ProjectionCache(db, cipher, beforeUse, allows, privateChatIds, transact = { block ->
        transactions++
        if (failAtWrite == null) block() else {
            val before = saved.toMap()
            try { block() } catch (failure: Throwable) { saved.clear(); saved.putAll(before); throw failure }
        }
    })
    private val edit = cache.Edit(rows)
    suspend fun write(scope: Scope, kind: String, value: String, protected: Boolean = false) = cache.write(scope, kind, value, protected)
    suspend fun read(scope: Scope, kind: String): String? = edit.read(scope, kind)
    /** Runs one edit as a transaction; the real cache rolls a cancelled edit back, while this fake keeps a restorable copy. */
    suspend fun <T> transactional(block: suspend ProjectionCache.Edit.() -> T): T {
        val before = saved.toMap()
        return try { edit.block() } catch (failure: Throwable) {
            saved.clear(); saved.putAll(before); throw failure
        }
    }
    val rowsWritten: Int get() = saved.size
    val savedSnapshot: Map<String, Projection> get() = saved.toMap()
}
