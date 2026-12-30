package dev.hermes.android.push

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.SocketTimeoutException

/**
 * 191 (Root's pass 2, must 5): the long waits belong to Keep connected, the link that keeps trying while Beacon is closed, not to the
 * on-screen reach check. After five tries that never reach Hermes the link waits five minutes, then fifteen, so about sixty tries an hour
 * overnight become six or fewer. An unlock, a returning network or the owner opening Beacon still tries at once.
 */
class KeepConnectedSleepTest {
    private val origin = "https://native.example"
    private val owner = "owner"

    private fun cursors(): KeepConnectedCursors {
        val values = mutableMapOf<String, String>()
        return KeepConnectedCursors({ values[it] }, { key, value -> values[key] = value; true })
            .apply { reset(origin, owner, "default", 0) }
    }

    private fun unreachablePoller(now: () -> Long, tries: () -> Unit = {}) = KeepConnectedPoller(
        origin, owner, cursors(), { listOf("default") }, { "default" },
        nowMillis = now,
        poll = { _, _ -> tries(); throw SocketTimeoutException("connect timed out") },
        onEvent = { _, _ -> },
    )

    /** Five failed tries wait 1, 2, 4, 8 and 16 s; the sixth waits five minutes and every one after it fifteen. */
    @Test fun fiveFailedTriesThenFiveMinutesThenFifteen() = runTest {
        var now = 0L
        val poller = unreachablePoller({ now })

        val waits = mutableListOf<Long>()
        repeat(8) {
            val wait = (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis
            waits += wait
            now += wait
        }

        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 300_000L, 900_000L, 900_000L), waits)
    }

    /** The wait counts from the failed try's own start: a try that already waited out its timeout is not followed by another wait. */
    @Test fun theMinutesCountFromTheFailedTrysStart() = runTest {
        assertEquals(300_100L, keepConnectedLinkRetryAt(startedAtMillis = 100, completedAtMillis = 100, failures = 6))
        assertEquals(300_100L, keepConnectedLinkRetryAt(startedAtMillis = 100, completedAtMillis = 200, failures = 6))
        assertEquals("a try that took longer than its wait tries again at once", 200_000L,
            keepConnectedLinkRetryAt(startedAtMillis = 0, completedAtMillis = 200_000, failures = 1))
        assertEquals(900_000L, keepConnectedLinkRetryAt(startedAtMillis = 0, completedAtMillis = 0, failures = 7))
        assertEquals(900_000L, keepConnectedBackoffMs(40))
    }

    /** An unlock, a network that came back or the owner opening Beacon tries at once and gets one bounded follow-up. */
    @Test fun anUnlockANetworkOrTheAppComingToTheFrontTriesAtOnceAndGetsOneBoundedFollowUp() = runTest {
        var now = 0L
        var tries = 0
        val poller = unreachablePoller({ now }) { tries += 1 }

        repeat(7) { now += (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis }
        assertEquals(7, tries)

        // Ten seconds into the fifteen-minute wait nothing goes out, and the check that asks reports what is left of it.
        now -= 10_000
        assertEquals(10_000L, (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis)
        assertEquals(7, tries)

        // The sign arrives: the try goes out at once and a failure gets one short follow-up rather than fifteen minutes.
        poller.retryNow()
        assertEquals(16_000L, (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis)
        assertEquals(8, tries)

        // Once that bounded follow-up also fails, the ordinary long backoff resumes.
        now += 16_000
        assertEquals(300_000L, (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis)
        assertEquals(9, tries)
    }
}
