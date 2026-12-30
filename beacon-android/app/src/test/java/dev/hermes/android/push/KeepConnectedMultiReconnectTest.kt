package dev.hermes.android.push

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException

/**
 * Row 473: once the link fails, the phone must prove recovery with Hermes' no-wait answer instead of sitting in another held
 * multi-profile poll. The owner saw "Reconnecting… Retrying…" while Hermes' computer and Tailscale were reachable.
 */
class KeepConnectedMultiReconnectTest {
    private val origin = "https://native.example"
    private val owner = "owner"

    private fun cursors(): KeepConnectedCursors {
        val values = mutableMapOf<String, String>()
        return KeepConnectedCursors({ values[it] }, { key, value -> values[key] = value; true }).apply {
            reset(origin, owner, "default", 0)
            reset(origin, owner, "work", 0)
        }
    }

    private fun page(saved: Map<String, Long>) = KeepConnectedPage(emptyList(), saved.values.maxOrNull() ?: 0L, cursors = saved)

    @Test fun afterAFailedMultiPollTheNextTryIsTheNoWaitProbe() = runTest {
        var down = false
        val calls = mutableListOf<String>()
        val poller = KeepConnectedPoller(
            origin, owner, cursors(), { listOf("default", "work") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, _ -> error("per-profile poll must not run while the multi route is supported") },
            onEvent = { _, _ -> },
            multiProbe = { saved ->
                calls += "probe"
                if (down) throw ConnectException("down")
                page(saved)
            },
            multiPoll = { saved ->
                calls += "poll"
                if (down) throw ConnectException("down")
                delay(KEEP_CONNECTED_LONG_POLL_SECONDS * 1_000L)
                page(saved)
            },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(listOf("probe"), calls)
        down = true
        assertTrue(poller.pollOnce() is KeepConnectedCycle.Reconnecting)
        assertEquals(listOf("probe", "poll"), calls)

        // The link is back and a sign (network, unlock, screen on, app foreground) arrives while the loop waits.
        down = false
        poller.retryNow()
        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals("the retry after a failure asks without Hermes' hold", listOf("probe", "poll", "probe"), calls)
        assertEquals("the retry returned without waiting out a held poll", 0L, testScheduler.currentTime)
    }

    @Test fun theMultiBackoffStaysCappedAndEveryRetryAfterAFailureProbesAtOnce() = runTest {
        var now = 0L
        var down = false
        var probes = 0
        var polls = 0
        val poller = KeepConnectedPoller(
            origin, owner, cursors(), { listOf("default", "work") }, { "default" },
            nowMillis = { now },
            poll = { _, _ -> error("per-profile poll must not run while the multi route is supported") },
            onEvent = { _, _ -> },
            multiProbe = { saved ->
                probes++
                if (down) throw ConnectException("down")
                page(saved)
            },
            multiPoll = { saved ->
                polls++
                if (down) throw ConnectException("down")
                page(saved)
            },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        down = true
        val waits = mutableListOf<Long>()
        repeat(8) {
            val wait = (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis
            waits += wait
            now += wait
        }
        assertEquals("every retry after the first failure is a no-wait probe", 1, polls)
        assertEquals("one detection probe plus one probe for each of the seven probe retries among the eight failures", 8, probes)
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 300_000L, 900_000L, 900_000L), waits)

        down = false
        now -= 10_000
        poller.retryNow()
        val before = now
        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals("a nudge while reconnecting probes at once", before, now)
        assertEquals(9, probes)
    }

    @Test fun aFailedNudgedMultiProbeGetsOneBoundedFollowUpThenTheLongWaitReturns() = runTest {
        var now = 0L
        var down = false
        val poller = KeepConnectedPoller(
            origin, owner, cursors(), { listOf("default", "work") }, { "default" },
            nowMillis = { now },
            poll = { _, _ -> error("per-profile poll must not run while the multi route is supported") },
            onEvent = { _, _ -> },
            multiProbe = { saved -> if (down) throw ConnectException("down") else page(saved) },
            multiPoll = { saved -> if (down) throw ConnectException("down") else page(saved) },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        down = true
        repeat(8) {
            val wait = (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis
            now += wait
        }
        now -= 10_000
        poller.retryNow()
        val followUpDelay = (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis
        assertEquals("the nudged probe failure gets one short follow-up", 16_000L, followUpDelay)
        now += followUpDelay
        val longWait = (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis
        assertEquals("the follow-up failure restores the five-minute wait", 300_000L, longWait)
    }
}
