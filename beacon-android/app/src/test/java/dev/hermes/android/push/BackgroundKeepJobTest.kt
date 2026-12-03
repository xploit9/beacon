package dev.hermes.android.push

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * REVIEW-DELTA7-129 SHOULD 3, scenario A: two view models (the activity's and the assist overlay's) can hold a grace at once, so the job's end must be
 * keyed by its owner. A second model's grace never replaces the first for the same slot, and each job ends only its own grace (once).
 */
class BackgroundKeepJobTest {
    @Test fun eachGraceHasItsOwnJobId() {
        assertNotEquals(BackgroundKeepJob.newId(), BackgroundKeepJob.newId())
    }

    @Test fun theJobForOneGraceNeverEndsAnother() {
        val first = BackgroundKeepJob.newId()
        val second = BackgroundKeepJob.newId()
        var firstEnds = 0
        var secondEnds = 0
        BackgroundKeepJob.hold(first) { firstEnds++ }
        BackgroundKeepJob.hold(second) { secondEnds++ }
        BackgroundKeepJob.end(first)
        assertEquals("its own grace ended", 1, firstEnds)
        assertEquals("the other grace is still live", 0, secondEnds)
        BackgroundKeepJob.end(first)
        assertEquals("a job fires once", 1, firstEnds)
        BackgroundKeepJob.end(second)
        assertEquals(1, secondEnds)
    }

    @Test fun aLaterGraceDoesNotReplaceAnEarlierModelsEnd() {
        val overlay = BackgroundKeepJob.newId()
        val activity = BackgroundKeepJob.newId()
        var overlayEnds = 0
        var activityEnds = 0
        // Scenario A: the overlay went away first, then the activity was backgrounded; the later hold must not replace the earlier one.
        BackgroundKeepJob.hold(overlay) { overlayEnds++ }
        BackgroundKeepJob.hold(activity) { activityEnds++ }
        BackgroundKeepJob.end(activity)
        assertEquals("the activity's grace ends", 1, activityEnds)
        assertEquals("the overlay's grace was not lost", 0, overlayEnds)
        BackgroundKeepJob.end(overlay)
        assertEquals("the overlay's grace ends by its own job", 1, overlayEnds)
    }
}
