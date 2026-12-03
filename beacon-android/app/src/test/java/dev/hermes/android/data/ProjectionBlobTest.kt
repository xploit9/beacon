package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ProjectionBlobTest {
    private fun row(size: Long, recorded: Long = size) = ProjectionMetadata("legacy-scoped-key", "scope", 123L, true, recorded, size)
    private val key = SecretKeySpec(ByteArray(32) { it.toByte() }, "AES")
    private fun encrypt(clear: ByteArray, aad: String): ByteArray {
        val iv = ByteArray(12) { (it + 1).toByte() }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv)); updateAAD(aad.toByteArray()) }
        return iv + cipher.doFinal(clear)
    }
    private fun decrypt(value: ByteArray, aad: String): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, value.copyOfRange(0, 12))); updateAAD(aad.toByteArray())
    }.doFinal(value.copyOfRange(12, value.size))
    @Test fun legacyCiphertextLargerThanCursorWindowAssemblesWithoutChangingAadOrBytes() = runBlocking<Unit> {
        val clear = ByteArray(3 * 1024 * 1024 + 19) { (it % 251).toByte() }
        val source = encrypt(clear, "legacy-scoped-key")
        val requested = mutableListOf<Pair<Int, Int>>()
        val restored = readProjectionBlob(row(source.size.toLong())) { start, count -> requested.add(start to count); source.copyOfRange(start - 1, start - 1 + count) }
        assertArrayEquals(source, restored)
        assertArrayEquals(clear, decrypt(restored, "legacy-scoped-key"))
        assertTrue(requested.size > 1)
        assertTrue(requested.all { it.first >= 1 && it.second in 1..PROJECTION_CHUNK_BYTES })
        assertEquals(source.size, requested.sumOf { it.second })
        assertTrue(runCatching { decrypt(restored, "new-scoped-key") }.isFailure)
    }
    @Test fun invalidLengthOrMetadataNeverAllocatesOrReadsPayload() = runBlocking<Unit> {
        for (size in listOf(-1L, 0L, 27L, MAX_PROJECTION_BYTES.toLong() + 1, Long.MAX_VALUE)) {
            var read = false
            assertTrue(runCatching { readProjectionBlob(row(size)) { _, _ -> read = true; ByteArray(0) } }.isFailure)
            assertFalse(read)
        }
        var read = false
        assertTrue(runCatching { readProjectionBlob(row(28, 29)) { _, _ -> read = true; ByteArray(28) } }.isFailure)
        assertFalse(read)
    }
    @Test fun missingShortAndOversizedChunksFailRatherThanTruncate() = runBlocking<Unit> {
        for (chunk in listOf<ByteArray?>(null, ByteArray(27), ByteArray(29))) {
            assertTrue(runCatching { readProjectionBlob(row(28)) { _, _ -> chunk } }.isFailure)
        }
    }
    @Test fun corruptionStillFailsAuthenticatedDecryption() = runBlocking<Unit> {
        val source = encrypt(ByteArray(100) { 7 }, "legacy-scoped-key").apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        val original = source.copyOf()
        val restored = readProjectionBlob(row(source.size.toLong())) { start, count -> source.copyOfRange(start - 1, start - 1 + count) }
        assertTrue(runCatching { decrypt(restored, "legacy-scoped-key") }.isFailure)
        assertArrayEquals(original, source)
    }
    /**
     * A row sealed with another key (a keystore reset or a backup restored onto a new install) is a cache miss on every read path. A read inside a
     * transaction must not throw an AEADBadTagException out of it, and the owner's unsent draft must survive for the build that can still read it.
     */
    @Test fun aRowSealedUnderAnotherKeyIsACacheMissAndTheOwnersDraftSurvives() = runBlocking<Unit> {
        val scope = Scope("https://cache.example", "synthetic-owner", "default", "synthetic-chat", "fixture")
        fun id(kind: String) = "${scope.key}:${kind.digest()}"
        val cipher = AppCipher()
        AppCipher::class.java.getDeclaredField("key\$delegate").apply { isAccessible = true }.set(cipher, lazyOf(key))
        val otherKey = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        // Sealed under a key this process does not hold: a real GCM tag failure, as the device reports it.
        fun sealedElsewhere(clear: String, aad: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, otherKey, GCMParameterSpec(128, ByteArray(12) { (it + 3).toByte() })); updateAAD(aad.toByteArray())
        }.doFinal(clear.toByteArray()).let { ByteArray(12) { (it + 3).toByte() } + it }
        // A row with a well-formed size whose tag does not verify at all (a key that no longer exists on this phone).
        val unreadable = ByteArray(12) { (it + 9).toByte() } + ByteArray(29) { (it * 3).toByte() }
        val saved = mutableMapOf(
            id("session") to sealedElsewhere("the old transcript", id("session")),
            id("conversation-index") to sealedElsewhere("{}", id("conversation-index")),
            id("draft") to sealedElsewhere("words the owner typed and never sent", id("draft")),
            id("alerts") to encrypt("healthy row".toByteArray(), id("alerts")),
            // The selection handle is written protected, as the app writes it; an unreadable one is still a miss and stays for its own build.
            id("selected-session") to unreadable,
        )
        val rows = object : ProjectionDao {
            override suspend fun get(key: String) = saved[key]?.let {
                ProjectionMetadata(key, scope.key, System.currentTimeMillis(), key in setOf(id("draft"), id("selected-session"), id("alerts")), it.size.toLong(), it.size.toLong())
            }
            override suspend fun encryptedChunk(key: String, start: Int, count: Int) =
                saved[key]?.copyOfRange(start - 1, start - 1 + count)
            override suspend fun matchesEncrypted(key: String, encrypted: ByteArray) = saved[key]?.contentEquals(encrypted) == true
            override suspend fun delete(key: String) { saved.remove(key) }
            override suspend fun put(row: Projection): Unit = error("Unexpected write")
            override fun deleteCurrent(key: String, legacyKey: String): Unit = error("Unexpected deletion")
            override suspend fun expire(before: Long): Unit = error("Unexpected expiry")
            override fun deleteUnprotectedOf(scope: String): Unit = error("Unexpected wipe")
            override suspend fun total(): Long = error("Unexpected size request")
            override suspend fun oldest(): ProjectionMetadata? = error("Unexpected eviction")
        }
        val db = object : ProjectionDb() {
            override fun rows() = rows
            override fun createInvalidationTracker(): androidx.room.InvalidationTracker = error("Unexpected tracker")
            override fun clearAllTables(): Unit = error("Unexpected wipe")
        }
        val edit = ProjectionCache(db, cipher).Edit(rows)
        // Disposable projections this build cannot read are dropped so the next fetch refills them.
        assertNull(edit.read(scope, "session"))
        assertFalse(saved.containsKey(id("session")))
        assertNull(edit.read(scope, "conversation-index"))
        assertFalse(saved.containsKey(id("conversation-index")))
        assertNull(edit.read(scope, "selected-session"))
        assertArrayEquals(unreadable, saved[id("selected-session")])
        // A healthy row in the same pass is still read, so one poisoned row never empties the frame.
        assertEquals("healthy row", edit.read(scope, "alerts"))
        // The owner's unsent words are not deleted; the read is a miss and the row stays for the build that can open it.
        assertNull(edit.read(scope, "draft"))
        assertArrayEquals(sealedElsewhere("words the owner typed and never sent", id("draft")), saved[id("draft")])
    }
    @Test fun maximumPermittedSizeIsReadInBoundedChunks() = runBlocking<Unit> {
        var calls = 0
        val restored = readProjectionBlob(row(MAX_PROJECTION_BYTES.toLong())) { _, count -> calls++; ByteArray(count) }
        assertEquals(MAX_PROJECTION_BYTES, restored.size)
        assertEquals(MAX_PROJECTION_BYTES / PROJECTION_CHUNK_BYTES, calls)
    }
    /**
     * REVIEW-DELTA5-129 SHOULD 3: the migrating read (the Beacon chat pointer) used to delete the new-key and legacy rows before trying the legacy key, so a
     * keystore reset lost the owner's saved pointer on its first read. A miss now leaves every row exactly where the read paths leave it: the protected
     * row survives and the call returns no value, while a readable legacy row still migrates to the new key.
     */
    @Test fun readMigratingKeepsEveryProtectedRowItCannotRead() = runBlocking<Unit> {
        val scope = Scope("https://cache.example", "synthetic-owner", "default", "", "fixture")
        fun id(kind: String) = scope.key + ":" + kind.digest()
        fun legacyKey(kind: String) = scope.key + ":" + kind
        val cipher = AppCipher()
        AppCipher::class.java.getDeclaredField("key\$delegate").apply { isAccessible = true }.set(cipher, lazyOf(key))
        val otherKey = SecretKeySpec(ByteArray(32) { (it + 7).toByte() }, "AES")
        // Sealed under a key this process does not hold: a real GCM tag failure, as a keystore reset leaves it.
        fun sealedElsewhere(clear: String, aad: String) = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, otherKey, GCMParameterSpec(128, ByteArray(12) { (it + 3).toByte() })); updateAAD(aad.toByteArray())
        }.doFinal(clear.toByteArray()).let { ByteArray(12) { (it + 3).toByte() } + it }
        fun savedRows(entries: MutableMap<String, ByteArray>) = object : ProjectionDao {
            override suspend fun get(key: String) = entries[key]?.let {
                ProjectionMetadata(key, scope.key, System.currentTimeMillis(), true, it.size.toLong(), it.size.toLong())
            }
            override suspend fun encryptedChunk(key: String, start: Int, count: Int) = entries[key]?.copyOfRange(start - 1, start - 1 + count)
            override suspend fun matchesEncrypted(key: String, encrypted: ByteArray) = entries[key]?.contentEquals(encrypted) == true
            override suspend fun delete(key: String) { entries.remove(key) }
            // Moving a legacy row to the new key is the migration's own write, so it lands in the same map.
            override suspend fun put(row: Projection) { entries[row.key] = row.encrypted }
            override fun deleteCurrent(key: String, legacyKey: String): Unit = error("Unexpected deletion")
            override suspend fun expire(before: Long): Unit = error("Unexpected expiry")
            override fun deleteUnprotectedOf(scope: String): Unit = error("Unexpected wipe")
            override suspend fun total(): Long = error("Unexpected size request")
            override suspend fun oldest(): ProjectionMetadata? = error("Unexpected eviction")
        }
        fun db(rows: ProjectionDao) = object : ProjectionDb() {
            override fun rows() = rows
            override fun createInvalidationTracker(): androidx.room.InvalidationTracker = error("Unexpected tracker")
            override fun clearAllTables(): Unit = error("Unexpected wipe")
        }
        // The row keys this test builds are the cache's own: key = scope:digest(kind), and the legacy spelling scope:kind.
        val kind = BEACON_SESSION_CACHE_KIND
        val legacy = LEGACY_BEACON_SESSION_CACHE_KIND
        // An unreadable row under each spelling: both stay, and neither is reported as the pointer.
        val bothUnreadable = mutableMapOf(
            id(kind) to sealedElsewhere("chat-new", id(kind)),
            id(legacy) to sealedElsewhere("chat-old", id(legacy)),
        )
        val bothRows = savedRows(bothUnreadable)
        assertNull(ProjectionCache(db(bothRows), cipher).readMigratingRows(bothRows, scope, kind, legacy))
        assertTrue(bothUnreadable.containsKey(id(kind))); assertTrue(bothUnreadable.containsKey(id(legacy)))
        // Only the legacy spelling of the legacy kind is saved: it is read through the new key and so is found, not dropped.
        val legacyOnly = mutableMapOf(legacyKey(legacy) to cipher.encrypt("chat-old".toByteArray(), legacyKey(legacy)))
        val legacyRows = savedRows(legacyOnly)
        assertEquals("chat-old", ProjectionCache(db(legacyRows), cipher).readMigratingRows(legacyRows, scope, kind, legacy))
        // A readable new-key row answers, and the legacy spellings that would shadow it go.
        val readable = mutableMapOf<String, ByteArray>(
            id(kind) to cipher.encrypt("chat-new".toByteArray(), id(kind)),
            legacyKey(legacy) to cipher.encrypt("chat-stale".toByteArray(), legacyKey(legacy)),
        )
        val readableRows = savedRows(readable)
        assertEquals("chat-new", ProjectionCache(db(readableRows), cipher).readMigratingRows(readableRows, scope, kind, legacy))
        assertFalse(readable.containsKey(legacyKey(legacy)))
    }
}
