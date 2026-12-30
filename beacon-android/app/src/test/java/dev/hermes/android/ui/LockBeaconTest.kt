package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 270, owner 14 Dec 2026: anyone holding the unlocked phone could open every chat, the vault list, memory and the agent phone,
 * even offline. Off by default; the owner chooses how long Beacon may be away before it asks the phone's own unlock
 * (fingerprint, face or screen lock), and the app can never ask for more than Android's own lock can give.
 */
class LockBeaconTest {
    @Test fun aWaitingExplicitUnlockCanAskAfterAnotherWindowDeclines() {
        val requests = UnlockRequests()
        assertTrue(requests.begin())
        assertFalse(requests.mayAskExplicitly)
        requests.finish()
        assertFalse(requests.mayAsk)
        assertTrue(requests.mayAskExplicitly)
        assertTrue(requests.begin())
        assertFalse(requests.mayAskExplicitly)
        requests.finish()
        assertFalse("declining must not re-enable auto prompt", requests.mayAsk)
    }

    @Test fun foregroundAndRestoredActivitiesUseTheSharedLock() {
        assertFalse("an open Beacon ignores an old leave", lockOnCreate(false, 1, false, true))
        assertFalse("a restored activity does not revive an old saved lock", lockOnCreate(false, 0, false, false))
        assertFalse("a foreground rotation ignores an old leave", lockOnCreate(false, 0, true, true))
        assertTrue("an unsettled rotation under at once asks", lockOnCreate(false, 0, false, true))
        assertTrue("a shared lock always covers the next activity", lockOnCreate(true, 1, false, false))
        assertTrue("restoring after a real leave checks the persisted leave", lockOnCreate(false, 0, false, true))
        assertTrue("a fresh launch after the app was left checks the leave", lockOnCreate(false, 0, false, true))
        assertFalse("the grace period stays open", lockOnCreate(false, 0, false, false))
        assertEquals("a PiP window is not an unlocked foreground", 0, lockForegroundActivities(1, true))
        assertEquals("another gated activity still counts", 1, lockForegroundActivities(2, true))
    }

    @Test fun aForegroundRecreationNeverCountsAsAwayEvenAtOnce() {
        val due = lockDue("now", 2 * 60_000L)
        assertTrue("a real leave is due at once", due)
        assertFalse("an in-app recreation keeps the shared unlocked state", lockOnCreate(false, 0, true, due))
        assertTrue("a genuine return still covers the app", lockOnCreate(false, 0, false, due))
    }

    @Test fun aNoticeIsDueOnlyWhileNoForegroundActivityOwnsTheLeave() {
        val now = 10_000L
        val leave = LockLeave(now - 60_000L, bootCount = 7)
        assertTrue("the shared cover always wins", lockDueNow(true, 2, "off", null, now, 7))
        assertTrue("an unowned aged leave hides a notice", lockDueNow(false, 0, "1m", leave, now, 7))
        assertTrue("At once applies on an unowned leave", lockDueNow(false, 0, "now", LockLeave(now, 7), now, 7))
        assertFalse("a foreground app keeps its notice", lockDueNow(false, 1, "now", leave, now, 7))
        assertFalse("off never hides a notice", lockDueNow(false, 0, "off", leave, now, 7))
    }

    @Test fun oneQuestionStaysInFlightAndDeclineWaitsForAnotherLeave() {
        val prompt = UnlockRequests()
        assertTrue(prompt.mayAsk)
        assertTrue(prompt.begin())
        assertFalse("a rebuilt or second window cannot begin another prompt", prompt.begin())
        prompt.left()
        assertFalse("leaving for Android credentials does not count as a new return", prompt.mayAsk)
        prompt.finish()
        assertFalse(prompt.mayAsk)
        prompt.left()
        assertTrue(prompt.mayAsk)
        assertTrue(prompt.begin())
    }

    @Test fun offNeverAsks() {
        assertNull("off has no time", lockAfterMillis("off"))
        assertFalse("an hour away is still open with the lock off", lockDue("off", 60 * 60_000L))
        assertFalse("so is a week", lockDue("off", 7 * 24 * 60 * 60_000L))
    }

    @Test fun theFourChoicesAreTheTimesTheOwnerReads() {
        assertEquals("at once asks as soon as it was left", 0L, lockAfterMillis("now"))
        assertEquals(60_000L, lockAfterMillis("1m"))
        assertEquals(5 * 60_000L, lockAfterMillis("5m"))
        assertEquals(60 * 60_000L, lockAfterMillis("1h"))
    }

    @Test fun theAskComesWhenTheChosenTimeHasPassedAndNotBefore() {
        assertFalse("a 2 s trip to the shade is not a lock", lockDue("1m", 2_000L))
        assertFalse("just under the minute is still open", lockDue("1m", 59_999L))
        assertTrue("the minute is up", lockDue("1m", 60_000L))
        assertTrue("the review's case: after 1 min, back after 2", lockDue("1m", 2 * 60_000L))
        assertFalse("a 2 min trip under 5 min stays open", lockDue("5m", 2 * 60_000L))
        assertTrue("5 minutes", lockDue("5m", 5 * 60_000L))
        assertTrue("an hour", lockDue("1h", 60 * 60_000L))
    }

    @Test fun atOnceAsksOnTheFirstReturn() {
        assertTrue("left and came back at all", lockDue("now", 0))
        assertTrue("even a moment", lockDue("now", 1))
    }

    @Test fun anUnknownChoiceIsTheSameAsOff() {
        // A stored value this build does not know (a downgrade, a hand edit) must never lock the owner out.
        assertNull(lockAfterMillis("tomorrow"))
        assertFalse(lockDue("tomorrow", 10 * 60_000L))
    }

    @Test fun aKilledProcessDecidesFromTheLeaveItWrote() {
        // Root review, 15 Dec: after a kill there is no leave in memory, so the record the process wrote at onStop is the age.
        val leave = LockLeave(elapsedMillis = 10_000L, bootCount = 7)
        assertFalse("2 s away is not a lock", lockDueAfterLeave("1m", leave, 12_000L, 7))
        assertTrue("the minute passed while the app was gone", lockDueAfterLeave("1m", leave, 70_000L, 7))
        assertTrue("at once, on the first frame back", lockDueAfterLeave("now", leave, 10_001L, 7))
        assertFalse("off asks nothing, however long the record has sat there", lockDueAfterLeave("off", leave, 10L * 24 * 60 * 60_000L, 7))
    }

    @Test fun aRecordFromAnotherBootOrNoneAtAllCountsAsAway() {
        // A phone switched off and on again has restarted elapsedRealtime: the record cannot be aged, so it is a leave.
        assertTrue("another boot is as away as it gets", lockDueAfterLeave("1h", LockLeave(1L, 7), 1L, 8))
        assertTrue("nothing left behind is away too", lockDueAfterLeave("5m", null, 1L, 7))
        assertFalse("but the lock being off is still off", lockDueAfterLeave("off", null, 1L, 7))
        assertFalse("and a stored choice this build does not know never locks the owner out", lockDueAfterLeave("tomorrow", null, 1L, 7))
    }
    @Test fun oneReturnFromABeaconsOwnScreenIsFreeWithinAMinute() {
        // Should 7: the camera, a file picker, the browser sign-in and Android settings are one free return under "At once".
        assertTrue("the picker returned at once", lockLeavesForOwnScreen(1_000, 1_200))
        assertFalse("nothing was opened", lockLeavesForOwnScreen(0, 1_200))
        assertFalse("a stop long after the open is another app's doing", lockLeavesForOwnScreen(1_000, 61_000))
        assertFalse("a stop before the open cannot happen", lockLeavesForOwnScreen(2_000, 1_000))
        assertTrue("at once, back within the minute", freeReturnFromOwnScreen("now", true, 1_000))
        assertTrue("at once, the minute itself", freeReturnFromOwnScreen("now", true, 60_000))
        assertFalse("at once, after the minute", freeReturnFromOwnScreen("now", true, 60_001))
        assertFalse("the other choices ask their own way", freeReturnFromOwnScreen("1m", true, 1_000))
        assertFalse("a return Beacon did not open asks", freeReturnFromOwnScreen("now", false, 1_000))
    }

    @Test fun anUnknownBootCountOnBothSidesCountsAsAnotherBoot() {
        // Nice 1: -1 is what the platform says when it cannot say, so two unknowns used to look like the same boot.
        assertTrue("an unreadable boot count is never a fresh age", lockDueAfterLeave("1h", LockLeave(10_000L, -1), 10_001L, -1))
        assertTrue("unreadable on one side is as away as another boot", lockDueAfterLeave("1h", LockLeave(10_000L, 7), 10_001L, -1))
        assertFalse("and the lock being off stays off", lockDueAfterLeave("off", LockLeave(10_000L, -1), 20_000_000L, -1))
    }

    @Test fun everyChoiceHasWords() {
        assertEquals(listOf("Off", "At once", "After 1 minute", "After 5 minutes", "After 1 hour"), lockChoices.map(::lockChoiceLabel))
    }
}
