package dev.hermes.android

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.Scope
import dev.hermes.android.data.AppCipher
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.ProjectionDb
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/** Base-red sibling of [ParDataCacheLockDeviceTest]: it compiles against both trees and holds only the cache mutex. */
class ParDataLockBypassDeviceTest {
    @Test fun aHeldCacheLockDoesNotBlockACacheRead() = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ProjectionDb::class.java).build()
        val cache = ProjectionCache(db, AppCipher())
        val scope = Scope("https://lock.example", "synthetic-owner", "default", "synthetic-chat", "fixture")
        try {
            cache.write(scope, "draft", "the draft", true)
            val lock = ProjectionCache::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(cache) as Mutex
            lock.lock()
            try { assertEquals("the draft", withTimeout(2_000) { cache.read(scope, "draft") }) }
            finally { lock.unlock() }
        } finally { db.close() }
    }

    @Test fun aHeldCacheLockReadLatency() = runBlocking<Unit> {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), ProjectionDb::class.java).build()
        val cache = ProjectionCache(db, AppCipher())
        val scope = Scope("https://lock.example", "synthetic-owner", "default", "synthetic-chat", "fixture")
        try {
            cache.write(scope, "draft", "the draft", true)
            val lock = ProjectionCache::class.java.getDeclaredField("lock").apply { isAccessible = true }.get(cache) as Mutex
            lock.lock()
            try {
                val started = System.nanoTime()
                val read = async(Dispatchers.IO) { cache.read(scope, "draft") }
                delay(500)
                val completedWhileHeld = read.isCompleted
                lock.unlock()
                assertEquals("the draft", read.await())
                println("PAR_DATA_HELD_LOCK completed_while_held=$completedWhileHeld read_ms=${(System.nanoTime() - started) / 1_000_000}")
            } finally { if (lock.isLocked) lock.unlock() }
        } finally { db.close() }
    }
}
