package dev.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Test

/** 190: an unreachable Hermes is asked every 5 s at first, then half a minute, and never less often while the owner looks at Beacon. */
class ReachCheckBackoffTest {
    @Test fun anUnreachableHermesIsCheckedAt5Then10Then20Then30Seconds() {
        assertEquals(5_000L, reachCheckWaitMs(0))
        assertEquals(10_000L, reachCheckWaitMs(1))
        assertEquals(20_000L, reachCheckWaitMs(2))
        assertEquals(30_000L, reachCheckWaitMs(3))
        assertEquals("it settles at half a minute while the phone is being used", 30_000L, reachCheckWaitMs(4))
    }

    /** Root's pass 2, must 5: this check runs only while the owner is looking at Beacon, so it may never stretch to minutes. The five and
     *  fifteen minute ladder lives in Keep connected's reconnect wait (191), where the app is closed and nobody waits on the screen. */
    @Test fun theOnScreenCheckNeverWaitsLongerThanHalfAMinute() {
        for (attempt in 5..40) {
            assertEquals("attempt $attempt on screen", 30_000L, reachCheckWaitMs(attempt))
        }
    }

    /** 219: the computer answers and only Hermes is missing: a restart is over soon. */
    @Test fun aStoppedHermesIsCheckedEveryTenSecondsAtMost() {
        assertEquals(listOf(5_000L, 10_000L, 10_000L, 10_000L, 10_000L), (0..4).map { reachCheckWaitMs(it, hermesStopped = true) })
    }

    @Test fun aNetworkReturnAResumeUnlockOrRetryChecksAtOnce() {
        assertEquals(0L, reachCheckWaitMs(0, immediate = true))
        assertEquals(0L, reachCheckWaitMs(5, immediate = true))
        assertEquals(0L, reachCheckWaitMs(9, immediate = true))
    }
}
