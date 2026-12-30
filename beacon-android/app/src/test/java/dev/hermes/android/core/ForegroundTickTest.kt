package dev.hermes.android.core

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Rows 189 and 290: shared one-second boundaries, then one producer wake-up for every foreground subscriber. */
@OptIn(ExperimentalCoroutinesApi::class)
class ForegroundTickTest {
    @Test fun theWaitIsToTheNextSharedOneSecondBoundary() {
        assertEquals(1_000L, foregroundTickWait(0))
        assertEquals(900L, foregroundTickWait(100))
        assertEquals(1L, foregroundTickWait(999))
        assertEquals("a poll asking on the boundary waits the whole second", 1_000L, foregroundTickWait(2_000))
        assertEquals(600L, foregroundTickWait(2_400))
    }

    /** The four screen polls keep their own intervals and every read lands on a shared whole-second boundary. */
    @Test fun theListTheChatThePanelAndThePhoneRequestPollAllLeaveOnTheSameTicks() = runTest {
        val list = turns(10_000L, untilOffset = 30_000L)
        val chat = turns(5_000L, untilOffset = 30_000L)
        val panel = turns(10_000L, untilOffset = 30_000L)
        val phoneRequests = turns(30_000L, untilOffset = 30_000L)

        assertEquals(listOf(10_000L, 20_000L, 30_000L), list)
        assertEquals(listOf(5_000L, 10_000L, 15_000L, 20_000L, 25_000L, 30_000L), chat)
        assertEquals("the panel poll rides the same ticks as the list", list, panel)
        assertEquals(listOf(30_000L), phoneRequests)
        assertTrue("every read landed on the shared clock", (list + chat + panel + phoneRequests).all { it % FOREGROUND_TICK_MS == 0L })
        assertTrue("the chat watch and the list leave in the same window", chat.containsAll(list))
    }

    /** Polls that joined at different moments keep their own start and meet on a later shared boundary. */
    @Test fun pollsThatStartedAtDifferentMomentsLeaveTogether() = runTest {
        val wakeups = AtomicInteger()
        val stream = ForegroundTickStream({ currentTime }, { delay(it); wakeups.incrementAndGet() }, this)
        try {
            val first = async { stream.await(1_000L) }
            runCurrent()
            advanceTimeBy(300L)
            val second = async { stream.await(1_000L) }
            runCurrent()
            advanceTimeBy(600L)
            val third = async { stream.await(1_000L) }
            runCurrent()
            advanceTimeBy(100L)
            runCurrent()

            assertEquals(1_000L, first.await())
            assertFalse(second.isCompleted)
            assertFalse(third.isCompleted)
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals("its own second ends at 1 300 ms, and the shared clock answers at 2 000", 2_000L, second.await())
            assertEquals("a poll that started 600 ms later still lands on the same later boundary", 2_000L, third.await())
            assertEquals("two producer wake-ups fed all three subscribers", 2, wakeups.get())
        } finally { stream.close() }
    }

    /** Every read lands on a tick, and none of them reads twice inside one second. */
    @Test fun noPollReadsTwiceInTheSameSecond() = runTest {
        val moments = turns(500L, untilOffset = 4_000L)
        assertEquals(listOf(1_000L, 2_000L, 3_000L, 4_000L), moments)
        assertEquals("no second is read twice", moments.size, moments.toSet().size)
    }

    /** Row 290: three interval readers and one request-woken reader share one producer for thirty seconds. */
    @Test fun oneQuietStream() = runTest {
        val startAt = 600_000L
        val began = currentTime
        val wakeups = AtomicInteger()
        val stream = ForegroundTickStream({ startAt + currentTime - began }, { delay(it); wakeups.incrementAndGet() }, this)
        val requests = Channel<Unit>(Channel.CONFLATED)
        try {
            val intervals = listOf(10_000L, 5_000L, 10_000L)
            val expected = listOf(
                listOf(10_000L, 20_000L, 30_000L),
                listOf(5_000L, 10_000L, 15_000L, 20_000L, 25_000L, 30_000L),
                listOf(10_000L, 20_000L, 30_000L),
            )
            val subscribers = intervals.zip(expected).map { (interval, wanted) ->
                async {
                    val moments = mutableListOf<Long>()
                    repeat(wanted.size) { moments += stream.await(interval) - startAt }
                    moments
                }
            }
            val fourth = async {
                val requested = awaitForegroundRequest(30_000L, requests, stream)
                requested to (currentTime - began)
            }
            val requester = async {
                delay(12_000L)
                requests.send(Unit)
            }
            assertEquals(expected, subscribers.awaitAll())
            assertEquals(true to 12_000L, fourth.await())
            requester.join()
            assertEquals("the last due tick is thirty seconds away", 30_000L, currentTime)
            assertEquals("five-second deadlines also serve the ten-second readers", 6, wakeups.get())
        } finally {
            requests.close()
            stream.close()
        }
    }

    @Test fun aRequestWaitAlsoReturnsOnItsOwnCadence() = runTest {
        val wakeups = AtomicInteger()
        val stream = ForegroundTickStream({ currentTime }, { delay(it); wakeups.incrementAndGet() }, this)
        val requests = Channel<Unit>(Channel.CONFLATED)
        try {
            val waiting = async { awaitForegroundRequest(5_000L, requests, stream) }
            runCurrent()
            advanceTimeBy(4_999L)
            runCurrent()
            assertFalse(waiting.isCompleted)
            advanceTimeBy(1L)
            runCurrent()
            assertFalse("with no request the shared cadence answers false", waiting.await())
            assertEquals(1, wakeups.get())
        } finally {
            requests.close()
            stream.close()
        }
    }

    @Test fun theFirstReadAtEpochZeroKeepsItsOwnInterval() = runTest {
        val stream = ForegroundTickStream({ currentTime }, { delay(it) }, this)
        try {
            val reading = async { stream.await(5_000L) }
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertFalse("the first one-second boundary is not yet five seconds", reading.isCompleted)
            advanceTimeBy(4_000L)
            runCurrent()
            assertEquals(5_000L, reading.await())
        } finally { stream.close() }
    }

    /** Cancelling the last subscriber stops the producer; a later subscriber starts a fresh one. */
    @Test fun cancellingTheLastSubscriberStopsTheProducer() = runTest {
        val startAt = 600_000L
        val began = currentTime
        val wakeups = AtomicInteger()
        val stream = ForegroundTickStream({ startAt + currentTime - began }, { delay(it); wakeups.incrementAndGet() }, this)
        try {
            val waiting = async { stream.await(10_000L) }
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(0, wakeups.get())
            waiting.cancelAndJoin()
            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals("the cancelled sleeper never wakes", 0, wakeups.get())

            val next = async { stream.await(1_000L) }
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(607_000L, next.await())
            assertEquals("only the next read wakes", 1, wakeups.get())
        } finally { stream.close() }
    }

    /** A normal answer retires the sleeper until the next read; a read racing the retirement either joins it or starts a fresh one. */
    @Test fun aNormalResumeRetiresTheWaiterlessProducer() = runTest {
        val wakeups = AtomicInteger()
        val stream = ForegroundTickStream({ currentTime }, { delay(it); wakeups.incrementAndGet() }, this)
        try {
            val first = async { stream.await(1_000L) }
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(1_000L, first.await())
            assertEquals(1, wakeups.get())

            advanceTimeBy(5_000L)
            runCurrent()
            assertEquals("no sleeper wakes while the subscriber is between reads", 1, wakeups.get())

            val second = async { stream.await(1_000L) }
            runCurrent()
            advanceTimeBy(1_000L)
            runCurrent()
            assertEquals(7_000L, second.await())
            assertEquals("the next read adds one wake-up", 2, wakeups.get())
        } finally { stream.close() }
    }

    /** One coroutine reading again after an answer keeps its own registration and interval on one producer. */
    @Test fun oneCoroutineKeepsItsRegistrationAcrossSequentialReads() = runTest {
        val startAt = 600_000L
        val began = currentTime
        val wakeups = AtomicInteger()
        val stream = ForegroundTickStream({ startAt + currentTime - began }, { delay(it); wakeups.incrementAndGet() }, this)
        try {
            val reading = async {
                listOf(stream.await(2_000L), stream.await(2_000L))
            }
            runCurrent()
            advanceTimeBy(4_000L)
            runCurrent()
            assertEquals("the same coroutine keeps its interval across both reads", listOf(602_000L, 604_000L), reading.await())
            assertEquals("the producer sleeps until each two-second read", 2, wakeups.get())
        } finally { stream.close() }
    }

    /** Scheduler jitter must not make a reader miss a whole second and turn its cadence into six seconds. */
    @Test fun jitteredWakeTimesStillKeepTheCadence() = runTest {
        val startAt = 600_000L
        var now = startAt
        val jitter = ArrayDeque(listOf(9L, 6L, 2L, 1L, 8L, 3L, 7L, 4L, 5L, 1L, 9L, 2L, 6L, 0L, 8L, 3L, 7L, 1L, 4L, 5L, 9L, 2L, 6L, 1L))
        val stream = ForegroundTickStream({ now }, { wait ->
            val extra = jitter.removeFirstOrNull() ?: 0L
            delay(wait + extra)
            now += wait + extra
        }, this)
        try {
            val reading = async {
                val moments = mutableListOf<Long>()
                repeat(4) { moments += stream.await(5_000L) - startAt }
                moments
            }
            runCurrent()
            advanceTimeBy(21_000L)
            runCurrent()
            assertEquals(listOf(5_000L, 10_000L, 15_000L, 20_000L), reading.await())
        } finally { stream.close() }
    }

    @Test fun closeReleasesAParkedWaiter() = runTest {
        val stream = ForegroundTickStream({ currentTime }, { delay(it) }, this)
        val waiting = async { stream.await(10_000L) }
        runCurrent()
        stream.close()
        waiting.join()
        assertTrue("close cancels the waiter as well as the producer", waiting.isCancelled)
    }

    @Test fun anEarlierWaitCanJoinAndLeaveWithoutWakingTheParkedDeadline() = runTest {
        val wakeups = mutableListOf<Long>()
        val stream = ForegroundTickStream({ currentTime }, { delay(it); wakeups += currentTime }, this)
        val requests = Channel<Unit>(Channel.CONFLATED)
        try {
            val later = async { stream.await(30_000L) }
            runCurrent()
            advanceTimeBy(100L)
            val requested = async { awaitForegroundRequest(2_000L, requests, stream) }
            runCurrent()
            advanceTimeBy(400L)
            requests.send(Unit)
            runCurrent()
            assertTrue(requested.await())
            val sooner = async { stream.await(2_000L) }
            runCurrent()
            assertEquals(3_000L, sooner.await())
            assertEquals(30_000L, later.await())
            assertEquals(listOf(3_000L, 30_000L), wakeups)
        } finally {
            requests.close()
            stream.close()
        }
    }

    @Test fun kanbanBoardAndTaskFollowWaitOnTheSharedClock() {
        val root = listOf(".", "app", "beacon-android/app").map { File(it, "src/main/java/dev/hermes/android/ui") }.first { it.isDirectory }
        mapOf("KanbanScreen.kt" to "KANBAN_LIVE_POLL_MS", "KanbanTaskDetail.kt" to "KANBAN_FOLLOW_POLL_MS").forEach { (file, interval) ->
            val source = File(root, file).readText()
            assertTrue("$file waits its turn on the shared clock", source.contains("awaitForegroundTurn($interval)"))
            assertFalse("$file keeps no clock of its own", source.contains("delay($interval)"))
        }
    }

    /** One subscriber's sequential reads stay registered between reads and retain its own interval. */
    private suspend fun TestScope.turns(intervalMillis: Long, untilOffset: Long, startAt: Long = 600_000L): List<Long> {
        val began = currentTime
        val stream = ForegroundTickStream({ startAt + currentTime - began }, { delay(it) }, this)
        try {
            val moments = mutableListOf<Long>()
            while (true) {
                val offset = stream.await(intervalMillis) - startAt
                if (offset > untilOffset) break
                moments += offset
            }
            return moments
        } finally { stream.close() }
    }
}
