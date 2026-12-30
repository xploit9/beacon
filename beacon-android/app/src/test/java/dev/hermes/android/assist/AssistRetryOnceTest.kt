package dev.hermes.android.assist

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Owner, 4 Nov 2026: "when I hold click, sometimes it doesnt connect which leaves me to hold click again". A side-button conversation
 * that fails before it gets going is tried once more by itself; a call that already listened or spoke is a dropped call and is not.
 */
class AssistRetryOnceTest {
    @Test fun aStartThatFailsBeforeACallExistsGetsOneMoreTry() {
        val book = AssistLiveBook()
        book.shown(); book.requested()
        assertTrue(book.retryOnce(running = false))
        book.requested(retry = true)
        assertFalse("only one automatic try per ask", book.retryOnce(running = false))
    }

    @Test fun aCallStartedHereThatFailsBeforeItListenedGetsOneMoreTry() {
        val book = AssistLiveBook()
        book.shown(); book.requested()
        assertEquals(LiveActive.Adopted, book.callActive(startedAt = 1_000))
        assertTrue(book.retryOnce(running = true))
        book.requested(retry = true)
        assertEquals(LiveActive.Adopted, book.callActive(startedAt = 2_000))
        assertFalse("the second failure is shown", book.retryOnce(running = true))
    }

    /** Hermes refuses the call after it showed as "connecting" (a phone without a voice key): the ask is open again, for one more try and then its line. */
    @Test fun aStartThatFailsAfterItsCallShowedGetsOneMoreTryAndThenItsLine() {
        val book = AssistLiveBook()
        book.shown(); book.requested(); book.launched(at = 1_000)
        assertFalse(book.starting)
        assertEquals(LiveActive.Adopted, book.callActive(startedAt = 1_100))
        assertTrue("the start says itself whether it failed", book.starting)
        assertTrue(book.startFailed(book.ask))
        assertTrue(book.retryOnce(running = false))
        book.requested(retry = true); book.settled(returned = false, active = false, startedAt = 0)
        assertFalse(book.starting)
        book.launched(at = 2_000); book.callActive(startedAt = 2_100)
        assertTrue(book.startFailed(book.ask))
        assertFalse("only one automatic try per ask", book.retryOnce(running = false))
        assertTrue("its line is still owed", book.gaveUp())
    }

    @Test fun aStartTheOwnerEndedSaysNothingWhenItFails() {
        val book = AssistLiveBook()
        book.shown(); book.requested(); book.launched(at = 1_000); book.callActive(startedAt = 1_100)
        book.end()
        book.startFailed(book.ask)
        assertFalse(book.retryOnce(running = false))
        assertFalse(book.gaveUp())
    }

    /** End, then a tap while Hermes still owes the ended start its answer: that start's failure is not the new ask's. */
    @Test fun aTapAfterEndIsAnotherAskAndOutlivesTheEndedStart() {
        val book = AssistLiveBook()
        book.shown(); book.requested(); book.launched(at = 1_000); book.callActive(startedAt = 1_100)
        val ended = book.ask
        book.end(); book.requested()
        assertTrue("another ask", book.ask != ended)
        assertFalse("not the new ask's failure", book.startFailed(ended))
        book.settled(returned = false, active = false, startedAt = 0)
        assertTrue("still asked for", book.wanted)
        val now = book.ask
        book.launched(at = 2_000); book.callActive(startedAt = 2_100)
        assertFalse(book.startFailed(ended))
        assertTrue("the new call still shows here", book.here)
        assertTrue(book.startFailed(now))
        assertTrue("its second try is still there", book.retryOnce(running = false))
        book.requested(retry = true)
        assertEquals("the automatic second try belongs to the same ask", now, book.ask)
    }

    @Test fun aCallThatAlreadyListenedOrSpokeIsNotRetried() {
        val book = AssistLiveBook()
        book.shown(); book.requested()
        book.callActive(startedAt = 1_000)
        book.heard()
        assertFalse(book.retryOnce(running = true))
    }

    @Test fun aNewHoldGetsItsOwnTry() {
        val book = AssistLiveBook()
        book.shown(); book.requested()
        assertTrue(book.retryOnce(running = false))
        book.end()
        book.shown(); book.requested()
        assertTrue(book.retryOnce(running = false))
    }

    @Test fun aCallTheOverlayDidNotStartIsNeverRetried() {
        val book = AssistLiveBook()
        book.shown()
        assertEquals(LiveActive.Other, book.callActive(startedAt = 1_000))
        assertFalse(book.retryOnce(running = true))
        assertFalse("nothing was asked for", book.retryOnce(running = false))
    }
}
