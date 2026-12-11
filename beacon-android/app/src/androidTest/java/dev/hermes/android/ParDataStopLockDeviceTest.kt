package dev.hermes.android

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeBearerRecord
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 4: Stop's cancel leaves while a send or upload still holds the app client's operationLock. */
class ParDataStopLockDeviceTest {
    @Test fun cancelTurnDoesNotWaitForTheAppClientsOperationLock() = runBlocking<Unit> {
        val origin = "https://127.0.0.1:9"
        val client = BeaconClient(AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("fixture-access", "fixture-refresh", 4_000_000_000L, origin, "owner", "default", "basic")), null)
        val lock = BeaconClient::class.java.getDeclaredField("operationLock").apply { isAccessible = true }.get(client) as Mutex
        lock.lock()
        try {
            val started = System.nanoTime()
            val outcome = runCatching { withTimeout(10_000) { client.cancelTurn("synthetic-stream", "synthetic-session", false) } }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            val failure = outcome.exceptionOrNull()
            assertTrue("the cancel timed out behind operationLock", failure !is TimeoutCancellationException)
            assertTrue("the cancel never left the lock: $failure", failure !is LinkageError)
            assertTrue("the cancel took ${elapsedMs}ms behind operationLock", elapsedMs < 5_000)
        } finally {
            lock.unlock(); client.closeNative()
        }
    }

    /** Base characterization: the Stop path this patch replaces calls get(), which waits on operationLock. */
    @Test fun baseCancelPathWaitsBehindTheAppClientsOperationLock() = runBlocking<Unit> {
        org.junit.Assume.assumeTrue("only meaningful where the detached cancel is absent",
            BeaconClient::class.java.methods.none { it.name.startsWith("cancelTurn") })
        val origin = "https://127.0.0.1:9"
        val client = BeaconClient(AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("fixture-access", "fixture-refresh", 4_000_000_000L, origin, "owner", "default", "basic")), null)
        val lock = BeaconClient::class.java.getDeclaredField("operationLock").apply { isAccessible = true }.get(client) as Mutex
        lock.lock()
        try {
            val started = System.nanoTime()
            val outcome = runCatching { withTimeout(1_500) {
                client.get("/api/chat/cancel", mapOf("stream_id" to "synthetic-stream", "session_id" to "synthetic-session"))
            } }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("the base cancel path returned while operationLock was held", outcome.exceptionOrNull() is TimeoutCancellationException)
            assertTrue("the base cancel path waited ${elapsedMs}ms", elapsedMs < 5_000)
        } finally {
            lock.unlock(); client.closeNative()
        }
    }
}
