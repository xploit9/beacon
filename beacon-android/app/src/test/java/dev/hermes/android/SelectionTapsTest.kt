package dev.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Controls-129: a pick made while Hermes answers is the one sent next, and only the newest of several is kept. */
class SelectionTapsTest {
    @Test fun theFirstTapSendsAtOnceAndTheNextWaits() {
        val first = LatestTaps<String>().tap("low")
        assertEquals("low", first.sending)
        assertNull(first.waiting)
        val second = first.tap("high")
        assertEquals("the first request keeps running", "low", second.sending)
        assertEquals("the second tap waits for it", "high", second.waiting)
    }

    @Test fun theNewestWaitingTapBecomesTheNextSend() {
        val taps = LatestTaps<String>().tap("low").tap("medium").tap("high")
        val (settled, next) = taps.settle()
        assertEquals("the last tap is the one sent next", "high", next)
        assertEquals("high", settled.sending)
        assertNull(settled.waiting)
    }

    @Test fun theChainGoesIdleAfterTheLastAnswer() {
        val (settled, next) = LatestTaps<String>(sending = "low").settle()
        assertNull(next)
        assertNull(settled.sending)
        assertTrue(settled.waiting == null)
    }

    @Test fun theSentTapIsStillReportedIfNobodyQueuedAnother() {
        val taps = LatestTaps<String>().tap("low")
        val (settled, next) = taps.settle()
        assertNull(next)
        assertNull(settled.sending)
    }
}
