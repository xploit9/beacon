package dev.hermes.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 192: how long Keep connected asks Hermes to hold its request. Three clean holds step 240 -> 480 -> 900 s, so an idle night costs about
 * five answers an hour instead of fifteen; one lost link goes back to 240 s. An older plugin answers at its own 240 s cap, and that answer
 * must not read as a drop (the phone would then never settle and the plugin log would show a drop per night).
 */
class KeepConnectedHoldTest {
    @Test fun threeCleanHoldsStepTheHoldToEightThenFifteenMinutes() {
        val hold = KeepConnectedHold()
        assertEquals(240, hold.seconds)

        repeat(2) { hold.noteAnswer(240, 240_000L) }
        assertEquals("two clean holds are not three", 240, hold.seconds)
        hold.noteAnswer(240, 240_000L)
        assertEquals(480, hold.seconds)

        repeat(3) { hold.noteAnswer(480, 480_000L) }
        assertEquals(900, hold.seconds)

        repeat(3) { hold.noteAnswer(900, 900_000L) }
        assertEquals("the longest hold stays", 900, hold.seconds)
    }

    @Test fun oneDropSendsTheHoldBackToFourMinutes() {
        val hold = KeepConnectedHold()
        repeat(3) { hold.noteAnswer(240, 240_000L) }
        repeat(2) { hold.noteAnswer(480, 480_000L) }
        assertEquals(480, hold.seconds)

        hold.noteDrop()
        assertEquals(240, hold.seconds)
        // After a drop the phone owes three fresh clean holds again.
        repeat(2) { hold.noteAnswer(240, 240_000L) }
        assertEquals(240, hold.seconds)
        hold.noteAnswer(240, 240_000L)
        assertEquals(480, hold.seconds)
    }

    @Test fun anOlderPluginsFourMinuteAnswerIsNotADrop() {
        val hold = KeepConnectedHold()
        repeat(3) { hold.noteAnswer(240, 240_000L) }
        assertEquals(480, hold.seconds)

        // The plugin caps a hold at 240 s, so it answers this 480 s ask four minutes early. Held, not lost.
        repeat(5) { hold.noteAnswer(480, 240_000L) }
        assertEquals("the phone keeps asking for what it settled on", 480, hold.seconds)
    }

    @Test fun anAnswerOneGraceEarlyStillCounts() {
        val hold = KeepConnectedHold()
        val early = 240_000L - KEEP_CONNECTED_HOLD_EARLY_GRACE_MILLIS
        repeat(3) { hold.noteAnswer(240, early) }
        assertEquals("a second-alarm difference is not the plugin's cap", 480, hold.seconds)
    }

    @Test fun theTrysOwnBoundsAndTheAlertsFreshnessFollowTheLongestHold() {
        assertEquals(260_000L, keepConnectedHoldTimeoutMillis(KEEP_CONNECTED_LONG_POLL_SECONDS))
        assertEquals(252_000L, keepConnectedHoldReadTimeoutMillis(KEEP_CONNECTED_LONG_POLL_SECONDS))
        for (hold in KEEP_CONNECTED_HOLD_STEPS) {
            assertTrue("the read outlives the $hold s hold", keepConnectedHoldReadTimeoutMillis(hold) > hold * 1_000L)
            assertTrue("the try outlives its read", keepConnectedHoldTimeoutMillis(hold) > keepConnectedHoldReadTimeoutMillis(hold))
        }
        assertTrue("a healthy longest hold never reads as Reconnecting",
            KEEP_CONNECTED_RESPONSE_FRESH_MILLIS > keepConnectedHoldTimeoutMillis(KEEP_CONNECTED_HOLD_STEPS.last()))
    }
}
