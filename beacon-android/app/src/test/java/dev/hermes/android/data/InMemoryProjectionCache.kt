package dev.hermes.android.data

import dev.hermes.android.core.Scope
import javax.crypto.SecretKey
import javax.crypto.spec.SecretKeySpec

/**
 * The app's own ProjectionCache over a DAO that keeps the bytes in memory, driven through the cache's Edit so the keys and the cipher are the
 * app's and no Room transaction is needed (ProjectionBlobTest's unreadable-row case builds the same Edit).
 */
internal class InMemoryProjectionCache {
    private val saved = mutableMapOf<String, Projection>()
    private val cipher = AppCipher().also {
        AppCipher::class.java.getDeclaredField("key\$delegate").apply { isAccessible = true }
            .set(it, lazyOf(SecretKeySpec(ByteArray(32) { (it * 7 + 1).toByte() }, "AES")))
    }
    private val rows = object : ProjectionDao {
        override suspend fun get(key: String): ProjectionMetadata? = saved[key]?.let { row ->
            ProjectionMetadata(row.key, row.scope, row.updated, row.protected, row.encrypted.size.toLong(), row.encrypted.size.toLong())
        }
        override suspend fun encryptedChunk(key: String, start: Int, count: Int): ByteArray? = saved[key]?.encrypted?.copyOfRange(start - 1, start - 1 + count)
        override suspend fun matchesEncrypted(key: String, encrypted: ByteArray) = saved[key]?.encrypted?.contentEquals(encrypted) == true
        override suspend fun delete(key: String) { saved.remove(key) }
        override suspend fun put(row: Projection) { saved[row.key] = row }
        override fun deleteCurrent(key: String, legacyKey: String) { saved.remove(key); saved.remove(legacyKey) }
        override suspend fun expire(before: Long) = Unit
        override fun deleteUnprotectedOf(scope: String) { saved.values.removeAll { it.scope == scope && !it.protected } }
        override suspend fun total(): Long = saved.values.sumOf { it.encrypted.size.toLong() }
        override suspend fun oldest(): ProjectionMetadata? = null
    }
    private val db = object : ProjectionDb() {
        override fun rows() = rows
        override fun createInvalidationTracker(): androidx.room.InvalidationTracker = error("Unexpected tracker")
        override fun clearAllTables() = Unit
    }
    val cache = ProjectionCache(db, cipher)
    private val edit = cache.Edit(rows)
    suspend fun write(scope: Scope, kind: String, value: String, protected: Boolean = false) = edit.write(scope, kind, value, protected)
    suspend fun read(scope: Scope, kind: String): String? = edit.read(scope, kind)
    val rowsWritten: Int get() = saved.size
}
