package dev.hermes.android

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.Scope
import dev.hermes.android.data.AppCipher
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.ProjectionDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Row 1: the cache lock covers the transaction, never the Keystore cipher or JSON work. */
class ParDataCacheLockDeviceTest {
    private fun cache(cipher: AppCipher): Pair<ProjectionCache, ProjectionDb> {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ProjectionDb::class.java).build()
        return ProjectionCache(db, cipher) to db
    }

    @Test fun aHeldDecryptDoesNotBlockACacheWrite() = runBlocking<Unit> {
        val cipher = AppCipher()
        val (cache, db) = cache(cipher)
        val scope = Scope("https://lock.example", "synthetic-owner", "default", "synthetic-chat", "fixture")
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            cache.write(scope, "draft", "the draft", true)
            cipher.beforeDecryptForTest = { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
            val read = async(Dispatchers.IO) { cache.read(scope, "draft") }
            assertTrue("the read reached its decrypt", entered.await(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            withTimeout(3_000) { cache.write(scope, "other", "written while the read decrypts") }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("a write took ${elapsedMs}ms behind the read's decrypt", elapsedMs < 2_000)
            release.countDown()
            assertEquals("the draft", read.await())
        } finally {
            release.countDown(); cipher.beforeDecryptForTest = null; db.close()
        }
    }

    @Test fun aHeldEncryptDoesNotBlockACacheRead() = runBlocking<Unit> {
        val cipher = AppCipher()
        val (cache, db) = cache(cipher)
        val scope = Scope("https://lock.example", "synthetic-owner", "default", "synthetic-chat", "fixture")
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            cache.write(scope, "draft", "the draft", true)
            cipher.beforeEncryptForTest = { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
            val write = async(Dispatchers.IO) { cache.write(scope, "other", "held before the lock") }
            assertTrue("the write reached its encrypt", entered.await(5, TimeUnit.SECONDS))
            val started = System.nanoTime()
            assertEquals("the draft", withTimeout(3_000) { cache.read(scope, "draft") })
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("a read took ${elapsedMs}ms behind the write's encrypt", elapsedMs < 2_000)
            release.countDown(); write.await()
        } finally {
            release.countDown(); cipher.beforeEncryptForTest = null; db.close()
        }
    }
}
