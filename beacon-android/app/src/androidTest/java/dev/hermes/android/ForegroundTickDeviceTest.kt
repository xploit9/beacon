package dev.hermes.android

import android.os.Bundle
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.ForegroundTickStream
import dev.hermes.android.core.foregroundTickWait
import dev.hermes.android.ui.BackgroundActivityPollClock
import dev.hermes.android.ui.BackgroundActivityRefresher
import dev.hermes.android.ui.BackgroundReads
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 290 acceptance: four readers use separate timers on the historical base and shared deadlines on the app clock. */
class ForegroundTickDeviceTest {
    private fun report(line: String) = InstrumentationRegistry.getInstrumentation().sendStatus(2,
        Bundle().apply { putString("chat_b5_tick", line) })

    private val intervals = listOf(10_000L, 5_000L, 30_000L)
    private val panelInterval = 10_000L

    /** The pre-row-290 poll: its own wait to every one-second boundary until its interval passes. */
    private suspend fun baseTurn(intervalMillis: Long, sleep: suspend (Long) -> Unit): Long {
        val since = SystemClock.elapsedRealtime()
        while (true) {
            sleep(foregroundTickWait(SystemClock.elapsedRealtime()))
            val at = SystemClock.elapsedRealtime()
            if (at - since >= intervalMillis) return at
        }
    }

    /** The pre-integration cache-panel wait: each boundary timeout polled the request channel itself. */
    private suspend fun basePanelWait(refresher: BackgroundActivityRefresher, lastAtMillis: Long, onWake: () -> Unit): Boolean {
        while (true) {
            val wait = foregroundTickWait(SystemClock.elapsedRealtime())
            val requested = withTimeoutOrNull(wait) { refresher.requests.receive(); true }
            onWake()
            if (requested == true) return true
            if (SystemClock.elapsedRealtime() - lastAtMillis >= panelInterval) return false
        }
    }

    private fun summary(intervals: List<Long>, reads: List<List<Long>>, started: Long, panelReads: List<Pair<Long, Boolean>>): String =
        reads.mapIndexed { index, rows -> "${intervals[index]}:" + rows.map { it - started } }.joinToString(" ") +
            " panel:" + panelReads.joinToString(",") { "${it.first}:${it.second}" }

    @Test fun baseVsBatchWakeupsPerMinute() = runBlocking {
        val baseStarted = SystemClock.elapsedRealtime()
        val baseWakeups = AtomicInteger()
        val baseSleep: suspend (Long) -> Unit = { wait -> delay(wait); baseWakeups.incrementAndGet() }
        val baseFirstThree = intervals.map { interval ->
            async {
                val moments = mutableListOf<Long>()
                withTimeoutOrNull(61_000L) {
                    while (true) {
                        val at = baseTurn(interval, baseSleep)
                        if (at - baseStarted > 60_000L) return@withTimeoutOrNull
                        moments += at
                    }
                }
                moments
            }
        }
        val baseRefresher = BackgroundActivityRefresher()
        val basePanel = async {
            val moments = mutableListOf<Pair<Long, Boolean>>()
            withTimeoutOrNull(61_000L) {
                var lastAt = SystemClock.elapsedRealtime()
                while (true) {
                    val requested = basePanelWait(baseRefresher, lastAt) { baseWakeups.incrementAndGet() }
                    val offset = SystemClock.elapsedRealtime() - baseStarted
                    if (offset > 60_000L) return@withTimeoutOrNull
                    moments += offset to requested
                    lastAt = SystemClock.elapsedRealtime()
                }
            }
            moments
        }
        val baseRequester = async { delay(12_000L); baseRefresher.request(reads = BackgroundReads(true, true)) }
        val baseReads = baseFirstThree.awaitAll()
        val basePanelReads = basePanel.await()
        baseRequester.join()
        val baseCount = baseWakeups.get()
        val baseElapsed = SystemClock.elapsedRealtime() - baseStarted
        report("phase=base wakeups=$baseCount elapsed=$baseElapsed reads=" +
            summary(intervals, baseReads, baseStarted, basePanelReads))

        val batchStarted = SystemClock.elapsedRealtime()
        val batchWakeups = AtomicInteger()
        val stream = ForegroundTickStream({ SystemClock.elapsedRealtime() },
            { wait -> delay(wait); batchWakeups.incrementAndGet() }, this)
        val batchRefresher = BackgroundActivityRefresher()
        val clock = BackgroundActivityPollClock(stream)
        try {
            val batchFirstThree = intervals.map { interval ->
                async {
                    val moments = mutableListOf<Long>()
                    withTimeoutOrNull(61_000L) {
                        while (true) {
                            val at = stream.await(interval)
                            if (at - batchStarted > 60_000L) return@withTimeoutOrNull
                            moments += at
                        }
                    }
                    moments
                }
            }
            val batchPanel = async {
                val moments = mutableListOf<Pair<Long, Boolean>>()
                withTimeoutOrNull(61_000L) {
                    while (true) {
                        clock.pause(retrySoon = false, timed = { BackgroundReads(true, false) }, refresher = batchRefresher)
                        val offset = SystemClock.elapsedRealtime() - batchStarted
                        if (offset > 60_000L) return@withTimeoutOrNull
                        moments += offset to clock.reads().processes
                    }
                }
                moments
            }
            val batchRequester = async { delay(12_000L); batchRefresher.request(reads = BackgroundReads(true, true)) }
            val batchReads = batchFirstThree.awaitAll()
            val batchPanelReads = batchPanel.await()
            batchRequester.join()
            val batchCount = batchWakeups.get()
            val batchElapsed = SystemClock.elapsedRealtime() - batchStarted
            report("phase=batch wakeups=$batchCount elapsed=$batchElapsed reads=" +
                summary(intervals, batchReads, batchStarted, batchPanelReads))

            for ((label, reads, panelReads) in listOf(
                Triple("base", baseReads, basePanelReads),
                Triple("batch", batchReads, batchPanelReads),
            )) {
                val expected = listOf(5..6, 11..12, 1..2)
                reads.forEachIndexed { index, rows ->
                    assertTrue("$label read count for interval ${intervals[index]}: ${rows.size}", rows.size in expected[index])
                }
                assertTrue("$label request wakes the panel at twelve seconds",
                    panelReads.any { (offset, requested) -> requested && offset in 11_900L..14_500L })
                val timedPairs = panelReads.zipWithNext().filterNot { (previous, next) -> previous.second || next.second }
                assertTrue("$label panel keeps its ten-second cadence: $panelReads", panelReads.size in 5..7 &&
                    timedPairs.all { (previous, next) -> next.first - previous.first in panelInterval - 2_500L..panelInterval + 2_500L })
            }
            assertTrue("the shared producer only wakes for scheduled reads: $batchCount", batchCount in 10..30)
            assertTrue("base per-poll timers wake several times per second (base=$baseCount, batch=$batchCount)",
                baseCount >= batchCount * 2)
        } finally {
            stream.close()
        }
    }
}
