package dev.hermes.android.push

import dev.hermes.android.data.ApiFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InterruptedIOException
import java.net.ConnectException

/**
 * 473 round 3 (audit M1, S4): a try keeps its own time limit and its own request-written event. The phone sleeping inside a held try
 * stops that try's timer, so the limit plus the pause grace on the clock that keeps counting is what every sign of the owner acts on,
 * written request or not; and a failure knows whether Hermes can have seen it.
 */
class KeepConnectedHeldTryTest {
    @Test fun aTryPastItsOwnLimitIsOverdueEvenAfterItWrote() {
        var clock = 1_000L
        val progress = KeepConnectedTryProgress { clock }
        progress.begin("default", 900_000)
        progress.requestStarted("default")
        clock += 900_000 + KEEP_CONNECTED_PAUSE_GRACE_MILLIS
        assertFalse("a try inside its own limit is waited out", progress.overdue(clock))
        clock += 1
        assertTrue("the phone slept: the same held try is overdue on the clock that kept counting", progress.overdue(clock))
    }

    @Test fun eachTryCountsItsOwnLimit() {
        var clock = 0L
        val progress = KeepConnectedTryProgress { clock }
        progress.begin("default", 900_000)
        progress.begin("work", 20_000)
        clock = 20_000 + KEEP_CONNECTED_PAUSE_GRACE_MILLIS + 1
        assertTrue("the 20 s probe is overdue", progress.overdue(clock))
        progress.end("work")
        assertFalse("the 900 s hold keeps its own, longer limit", progress.overdue(clock))
    }

    @Test fun aFailureStillSeesWhetherItsRequestLeft() {
        val progress = KeepConnectedTryProgress { 0L }
        progress.begin("default", 20_000)
        progress.requestStarted("default")
        progress.end("default")
        assertTrue("the write event outlives the try, so its failure can tell Hermes may have seen it", progress.wrote("default"))
        progress.begin("default", 20_000)
        assertFalse("the next try starts unheard", progress.wrote("default"))
    }

    /** 473 (S4): a try whose write event never fired keeps 191's minutes, even when the exception itself reads like a taken request. */
    @Test fun aTryThatNeverWroteKeepsTheLongWaits() {
        assertTrue("slow DNS and connect up to the call limit", keepConnectedLongWait(InterruptedIOException("timeout"), written = false))
        assertFalse("a request that was written and then timed out asks again within the minute", keepConnectedLongWait(InterruptedIOException("timeout"), written = true))
        assertTrue("with no write event the exception decides, here a refused connection", keepConnectedLongWait(ConnectException("refused")))
        assertFalse("Tailscale Serve answers 502 while Hermes restarts", keepConnectedLongWait(ApiFailure(502, "Bad Gateway")))
        assertFalse("Hermes' own 5xx is Hermes there and slow", keepConnectedLongWait(ApiFailure(503, "Server error")))
    }

    /** 473 (M2): five slowly answered tries must not hand a connection that never opened their five-minute wait. */
    @Test fun aNeverReachedTryAfterSlowOnesStartsItsOwnCount() {
        var attempts = 0
        var longWait = true
        repeat(5) {
            attempts = keepConnectedFailureCount(attempts, longWait, longWait = false)
            longWait = false
        }
        assertEquals("five slow answers count together", 5, attempts)
        assertEquals("and the wait after them is the 16 s one", 16_000L, keepConnectedBackoffMs(attempts, longWait = false))
        val fresh = keepConnectedFailureCount(attempts, longWait, longWait = true)
        assertEquals("a connection that never opened starts its own count", 1, fresh)
        assertEquals("so it waits one second, not five minutes", 1_000L, keepConnectedBackoffMs(fresh, longWait = true))
        assertEquals("and a slow answer after that starts its own count too", 1, keepConnectedFailureCount(6, true, longWait = false))
    }
}
