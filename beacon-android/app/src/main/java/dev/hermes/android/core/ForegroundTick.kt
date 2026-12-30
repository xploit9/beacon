package dev.hermes.android.core

import android.os.SystemClock
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/** One clock for the screen's polls, with deadlines aligned to whole seconds. */
internal const val FOREGROUND_TICK_MS = 1_000L

/** The wait from [nowMillis] to the next shared tick: the first boundary after now, never zero. */
internal fun foregroundTickWait(nowMillis: Long): Long =
    FOREGROUND_TICK_MS - Math.floorMod(nowMillis, FOREGROUND_TICK_MS)

/** One sleeper wakes for the earliest foreground deadline and releases every due subscriber. */
internal class ForegroundTickStream(
    private val nowMillis: () -> Long = { SystemClock.elapsedRealtime() },
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val producerScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    private class Subscriber(var lastAt: Long) {
        var dueAt = 0L
        var waiter: CancellableContinuation<Long>? = null
    }

    private val lock = Any()
    private val subscribers = mutableMapOf<Job, Subscriber>()
    private var producer: Job? = null
    private var scheduledAt: Long? = null
    private var closed = false

    internal suspend fun await(intervalMillis: Long): Long {
        require(intervalMillis > 0L) { "A foreground interval must be positive" }
        val job = currentCoroutineContext()[Job] ?: error("A foreground poll needs a coroutine job")
        return suspendCancellableCoroutine { continuation ->
            val registration = synchronized(lock) {
                if (closed || !job.isActive) null else {
                    val now = nowMillis()
                    val previous = subscribers[job]
                    val subscriber = previous ?: Subscriber(now).also { subscribers[job] = it }
                    check(subscriber.waiter == null) { "One coroutine cannot wait for two foreground ticks at once" }
                    val after = maxOf(now, subscriber.lastAt + intervalMillis - 1)
                    subscriber.dueAt = after + foregroundTickWait(after)
                    subscriber.waiter = continuation
                    scheduleLocked()
                    subscriber to (previous == null)
                }
            }
            if (registration == null) {
                continuation.cancel()
                return@suspendCancellableCoroutine
            }
            val (subscriber, isNew) = registration
            continuation.invokeOnCancellation {
                synchronized(lock) {
                    if (subscriber.waiter === continuation) {
                        subscriber.waiter = null
                        scheduleLocked()
                    }
                }
            }
            if (isNew) job.invokeOnCompletion {
                synchronized(lock) {
                    subscribers.remove(job)
                    scheduleLocked()
                }
            }
        }
    }

    private fun scheduleLocked() {
        val next = subscribers.values.asSequence().filter { it.waiter != null }.minOfOrNull { it.dueAt }
        if (next == scheduledAt) return
        producer?.cancel()
        scheduledAt = next
        producer = next?.let { due -> producerScope.launch(start = CoroutineStart.LAZY) { wake(due) } }
        producer?.start()
    }

    private suspend fun wake(due: Long) {
        val mine = currentCoroutineContext()[Job]
        sleep((due - nowMillis()).coerceAtLeast(0L))
        currentCoroutineContext().ensureActive()
        val at = Math.floorDiv(nowMillis(), FOREGROUND_TICK_MS) * FOREGROUND_TICK_MS
        val ready = mutableListOf<CancellableContinuation<Long>>()
        synchronized(lock) {
            if (producer !== mine) return
            producer = null
            scheduledAt = null
            for (subscriber in subscribers.values) {
                val waiter = subscriber.waiter ?: continue
                if (subscriber.dueAt > at) continue
                subscriber.lastAt = at
                subscriber.waiter = null
                ready += waiter
            }
            scheduleLocked()
        }
        ready.forEach { if (it.isActive) it.resume(at) }
    }

    /** Test and device fixture cleanup; the process-wide stream below stays alive for the app's foreground jobs. */
    internal fun close() {
        val waiters = synchronized(lock) {
            closed = true
            val waiting = subscribers.values.mapNotNull { it.waiter }
            subscribers.clear()
            scheduleLocked()
            waiting
        }
        waiters.forEach { it.cancel() }
    }
}

internal val foregroundTicks = ForegroundTickStream()

/** Waits on the shared tick until [intervalMillis] has passed, and answers with the tick's own moment. */
internal suspend fun awaitForegroundTurn(intervalMillis: Long): Long = foregroundTicks.await(intervalMillis)

/** True when [requests] wakes the poll, false when its own cadence wins; both wait on the same shared producer. */
internal suspend fun awaitForegroundRequest(
    intervalMillis: Long,
    requests: ReceiveChannel<Unit>,
    stream: ForegroundTickStream = foregroundTicks,
): Boolean = kotlinx.coroutines.coroutineScope {
    val tick = async { stream.await(intervalMillis) }
    try {
        select {
            tick.onAwait { false }
            requests.onReceive { true }
        }
    } finally {
        if (!tick.isCompleted) tick.cancelAndJoin()
    }
}
