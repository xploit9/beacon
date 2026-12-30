package dev.hermes.android

import androidx.datastore.core.CorruptionException
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AppLog
import dev.hermes.android.data.PhoneStorageFull
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import java.io.IOException
import java.net.SocketTimeoutException
import org.json.JSONException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class RootStorageFailureTest {
    @Test fun rootStorageReadFailureLeavesTheOtherJobRunning() = runBlocking {
        val unreadable = IOException("private draft text").apply {
            stackTrace = arrayOf(StackTraceElement("dev.hermes.android.StoredDraft", "read", "StoredDraft.kt", 23))
        }
        val store = object : androidx.datastore.core.DataStore<androidx.datastore.preferences.core.Preferences> {
            override val data = kotlinx.coroutines.flow.flow<androidx.datastore.preferences.core.Preferences> {
                throw IllegalStateException("private wrapper text", unreadable)
            }
            override suspend fun updateData(
                transform: suspend (androidx.datastore.preferences.core.Preferences) -> androidx.datastore.preferences.core.Preferences,
            ) = transform(androidx.datastore.preferences.core.emptyPreferences())
        }
        val job = SupervisorJob()
        val original = CoroutineScope(Dispatchers.Unconfined + job)
        val guarded = original.withStorageFailures()
        val thread = Thread.currentThread()
        val oldHandler = thread.uncaughtExceptionHandler
        val uncaught = mutableListOf<Throwable>()
        thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> uncaught += error }
        AppLog.resetForTest()
        AppLog.enabled = true
        try {
            assertSame(job, guarded.coroutineContext[Job])
            val alerts = mutableListOf<Throwable>()
            val observed = guarded.launch(start = CoroutineStart.UNDISPATCHED) {
                storageAlerts.collect { alerts += it }
            }
            guarded.launch { store.data.first() }.join()
            assertTrue(observed.isActive)
            assertTrue(job.isActive)
            val detail = AppLog.snapshot().single().detail
            assertTrue(detail, "IOException" in detail && "dev.hermes.android.StoredDraft.read" in detail && ":23" in detail)
            assertFalse(detail, "private" in detail)
            assertTrue(uncaught.isEmpty())

            for (failure in listOf(SocketTimeoutException(), JSONException("synthetic wire JSON"),
                ApiFailure(507, "No space left").apply { initCause(PhoneStorageFull()) })) guarded.launch { throw failure }.join()
            assertTrue("unqualified reads and server failures are silent", alerts.isEmpty())
            val corrupt = CorruptionException("synthetic preferences")
            val full = PhoneStorageFull()
            guarded.launch { throw IllegalStateException("wrapper", corrupt) }.join()
            guarded.launch { throw full }.join()
            assertEquals(listOf(corrupt, full), alerts)

            guarded.launch { throw CancellationException("normal") }.join()
            assertTrue(uncaught.isEmpty())
            val bug = IllegalStateException("programming error")
            guarded.launch { throw bug }.join()
            assertEquals(listOf(bug), uncaught)
        } finally {
            job.cancelAndJoin()
            thread.uncaughtExceptionHandler = oldHandler
            AppLog.resetForTest()
        }
    }

}
