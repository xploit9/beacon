package dev.hermes.android.push

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

/**
 * 473: the five- and fifteen-minute waits are for a try Hermes never saw. Once Hermes took the request, every path waits under a minute,
 * so a stalled answer cannot hide the owner's next alert for fourteen minutes. A bare "timeout" is the read timeout after the request was
 * written; a refused connection is the failure that never left the phone.
 */
class KeepConnectedAnswerWaitTest {
    private val origin = "https://native.example"
    private val owner = "owner"

    private fun cursors(vararg profiles: String): KeepConnectedCursors {
        val values = mutableMapOf<String, String>()
        return KeepConnectedCursors({ values[it] }, { key, value -> values[key] = value; true }).apply {
            profiles.forEach { reset(origin, owner, it, 0) }
        }
    }

    private fun page(saved: Map<String, Long>) = KeepConnectedPage(emptyList(), saved.values.maxOrNull() ?: 0L, cursors = saved)

    @Test fun aProfileTryHermesTookWaitsUnderAMinute() = runTest {
        var now = 0L
        var failure: Exception = SocketTimeoutException("timeout")
        val poller = KeepConnectedPoller(
            origin, owner, cursors("default"), { listOf("default") }, { "default" },
            nowMillis = { now },
            poll = { _, _ -> throw failure },
            onEvent = { _, _ -> },
        )
        val answered = (1..8).map { (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis.also { now += it } }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 60_000L, 60_000L, 60_000L), answered)

        failure = ConnectException("refused")
        // 473 (M2): a try that never left the phone counts on its own, so a refused connection after eight slow answers asks again in
        // a second and only then climbs to 191's minutes.
        val neverSent = (1..8).map { (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis.also { now += it } }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 300_000L, 900_000L, 900_000L), neverSent)
    }

    @Test fun aProfileListHermesTookWaitsUnderAMinuteToo() = runTest {
        var now = 0L
        var failure: Exception = SocketTimeoutException("timeout")
        val poller = KeepConnectedPoller(
            origin, owner, cursors("default"), { throw failure }, { "default" },
            nowMillis = { now },
            poll = { _, _ -> error("no profile poll while the profile list fails") },
            onEvent = { _, _ -> },
        )
        val answered = (1..8).map { (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis.also { now += it } }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 60_000L, 60_000L, 60_000L), answered)

        failure = ConnectException("refused")
        // 473 (M2): a try that never left the phone counts on its own, so a refused connection after eight slow answers asks again in
        // a second and only then climbs to 191's minutes.
        val neverSent = (1..8).map { (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis.also { now += it } }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 300_000L, 900_000L, 900_000L), neverSent)
    }

    @Test fun aMultiPollHermesTookWaitsUnderAMinuteToo() = runTest {
        var now = 0L
        var down = false
        var refused = false
        val poller = KeepConnectedPoller(
            origin, owner, cursors("default", "work"), { listOf("default", "work") }, { "default" },
            nowMillis = { now },
            poll = { _, _ -> error("per-profile poll must not run while the multi route is supported") },
            onEvent = { _, _ -> },
            multiProbe = { saved -> if (refused) throw ConnectException("refused") else if (down) throw SocketTimeoutException("timeout") else page(saved) },
            multiPoll = { saved -> if (refused) throw ConnectException("refused") else if (down) throw SocketTimeoutException("timeout") else page(saved) },
        )
        assertEquals("the detection probe answers", KeepConnectedCycle.Connected, poller.pollOnce())
        down = true
        val answered = (1..8).map { (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis.also { now += it } }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 60_000L, 60_000L, 60_000L), answered)
        down = false
        refused = true
        // 473 (M2): the multi route counts the two kinds on their own too, so one refused try after eight slow ones asks in a second.
        val neverSent = (1..6).map { (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis.also { now += it } }
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 300_000L), neverSent)
    }
}
