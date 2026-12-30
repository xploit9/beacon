package dev.hermes.android.ui

import dev.hermes.android.core.ForegroundTickStream
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackgroundActivityPollClockTest {
    private fun TestScope.panelStream(start: Long = 600_000L, wakeups: AtomicInteger? = null) =
        ForegroundTickStream({ start + testScheduler.currentTime }, { wait -> delay(wait); wakeups?.incrementAndGet() }, this)

    @Test fun aFailedReadRetriesAfterOneAndAHalfSecondsEvenWhenTimedReadsAreIdle() = runTest {
        val refresher = BackgroundActivityRefresher()
        val stream = panelStream()
        try {
            val clock = BackgroundActivityPollClock(stream)
            val pause = launch { clock.pause(retrySoon = true, timed = { BackgroundReads(false, false) }, refresher = refresher) }

            runCurrent()
            advanceTimeBy(BACKGROUND_ACTIVITY_RETRY_MS - 1)
            runCurrent()
            assertFalse("the retry does not fire early", pause.isCompleted)
            advanceTimeBy(1)
            runCurrent()

            assertTrue("the live pause retries at 1.5 s", pause.isCompleted)
            assertEquals("an idle timed policy must not lose the retry", BackgroundReads(true, true), clock.reads())
        } finally { stream.close() }
    }

    @Test fun aRefreshRequestWakesTheRealPanelPauseBeforeItsInterval() = runTest {
        val refresher = BackgroundActivityRefresher()
        val stream = panelStream()
        try {
            val clock = BackgroundActivityPollClock(stream)
            val pause = launch { clock.pause(retrySoon = false, timed = { BackgroundReads(true, false) }, refresher = refresher) }

            runCurrent()
            refresher.request(reads = BackgroundReads(false, true))
            runCurrent()

            assertTrue("the event does not wait for the ten-second timer", pause.isCompleted)
            assertEquals(BackgroundReads(false, true), clock.reads())
        } finally { stream.close() }
    }

    @Test fun aRequestDuringRetryKeepsItsOwnReadWidth() = runTest {
        val refresher = BackgroundActivityRefresher()
        val stream = panelStream()
        try {
            val clock = BackgroundActivityPollClock(stream)
            val pause = launch { clock.pause(retrySoon = true, timed = { BackgroundReads(true, false) }, refresher = refresher) }

            runCurrent()
            refresher.request(reads = BackgroundReads(false, true))
            runCurrent()

            assertTrue("the request wakes the retry", pause.isCompleted)
            assertEquals(BackgroundReads(false, true), clock.reads())
        } finally { stream.close() }
    }

    @Test fun aRetryReusesTheFailedReadPolicy() = runTest {
        val refresher = BackgroundActivityRefresher()
        val stream = panelStream()
        try {
            val clock = BackgroundActivityPollClock(stream)
            val initial = launch { clock.pause(retrySoon = false, timed = { BackgroundReads(true, false) }, refresher = refresher) }
            runCurrent()
            refresher.request(reads = BackgroundReads(true, false))
            runCurrent()
            assertTrue(initial.isCompleted)

            val retry = launch { clock.pause(retrySoon = true, timed = { BackgroundReads(false, true) }, refresher = refresher) }
            runCurrent()
            advanceTimeBy(BACKGROUND_ACTIVITY_RETRY_MS)
            runCurrent()

            assertTrue(retry.isCompleted)
            assertEquals("the retry does not widen the read that failed", BackgroundReads(true, false), clock.reads())
        } finally { stream.close() }
    }

    @Test fun aWakeRecomputesTheTimedReadPolicy() = runTest {
        val refresher = BackgroundActivityRefresher()
        val stream = panelStream()
        try {
            val clock = BackgroundActivityPollClock(stream)
            var timed = BackgroundReads(false, false)
            val pause = launch { clock.pause(retrySoon = false, timed = { timed }, refresher = refresher) }

            runCurrent()
            timed = BackgroundReads(true, false)
            refresher.request(reads = BackgroundReads(false, false))
            runCurrent()
            assertFalse("an empty request does not finish the pause", pause.isCompleted)
            advanceTimeBy(BACKGROUND_ACTIVITY_PANEL_MS)
            runCurrent()

            assertTrue("the recomputed policy reads on the shared panel interval", pause.isCompleted)
            assertEquals(BackgroundReads(true, false), clock.reads())
        } finally { stream.close() }
    }

    @Test fun detachingAReplyWakesThePausedClockToRecomputeTimedReads() = runTest {
        val refresher = BackgroundActivityRefresher()
        val stream = panelStream()
        try {
            val clock = BackgroundActivityPollClock(stream)
            var timed = BackgroundReads(false, false)
            val pause = launch { clock.pause(retrySoon = false, timed = { timed }, refresher = refresher) }

            runCurrent()
            timed = BackgroundReads(true, false)
            requestBackgroundReattach(refresher, "")
            runCurrent()
            assertFalse("an empty wake only recomputes the policy", pause.isCompleted)
            advanceTimeBy(BACKGROUND_ACTIVITY_PANEL_MS)
            runCurrent()

            assertTrue("the resumed timed read runs on the panel interval", pause.isCompleted)
            assertEquals(BackgroundReads(true, false), clock.reads())
        } finally { stream.close() }
    }

    @Test fun aPendingRequestIsRememberedForTheRetryPolicy() = runTest {
        val refresher = BackgroundActivityRefresher()
        val stream = panelStream()
        try {
            val clock = BackgroundActivityPollClock(stream)
            val initial = launch { clock.pause(retrySoon = false, timed = { BackgroundReads(true, false) }, refresher = refresher) }
            runCurrent()
            refresher.request(reads = BackgroundReads(true, false))
            runCurrent()
            assertTrue(initial.isCompleted)

            assertEquals("the pending process read widens the policy actually used", BackgroundReads(true, true),
                clock.reads(BackgroundReads(false, true)))
            val retry = launch { clock.pause(retrySoon = true, timed = { BackgroundReads(false, false) }, refresher = refresher) }
            runCurrent()
            advanceTimeBy(BACKGROUND_ACTIVITY_RETRY_MS)
            runCurrent()

            assertTrue(retry.isCompleted)
            assertEquals("the retry keeps the widened policy", BackgroundReads(true, true), clock.reads())
        } finally { stream.close() }
    }

    @Test fun theCachePanelRidesOneSharedStreamWithOtherForegroundPolls() = runTest {
        val start = 600_000L
        val wakeups = AtomicInteger()
        val stream = panelStream(start, wakeups)
        try {
            val refresher = BackgroundActivityRefresher()
            val clock = BackgroundActivityPollClock(stream)
            val panel = launch { clock.pause(retrySoon = false, timed = { BackgroundReads(true, false) }, refresher = refresher) }
            val other = async {
                val moments = mutableListOf<Long>()
                while (moments.size < 6) moments += stream.await(5_000L) - start
                moments
            }
            runCurrent()
            advanceTimeBy(30_000L)
            runCurrent()

            assertTrue("the panel reads on its ten-second cadence", panel.isCompleted)
            assertEquals(listOf(5_000L, 10_000L, 15_000L, 20_000L, 25_000L, 30_000L), other.await())
            assertEquals("the panel shares the other reader's five-second deadlines", 6, wakeups.get())
            assertEquals(BackgroundReads(true, false), clock.reads())
        } finally { stream.close() }
    }
}
