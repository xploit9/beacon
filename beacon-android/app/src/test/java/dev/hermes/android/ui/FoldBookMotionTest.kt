package dev.hermes.android.ui

import dev.hermes.android.data.AppLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Lane fold-book: the book's closure follows the hinge, settles exactly flat, opens when held still, and keeps real time. */
class FoldBookMotionTest {
    private val log = mutableListOf<String>()
    private var now = 0L

    @Before fun freshProcess() { FoldBookMotion.flatFrom = Float.NaN }

    /** Runs [seconds] of 60 Hz frames. */
    private fun FoldBookMotion.run(seconds: Float) {
        val frames = (seconds * 60).toInt()
        repeat(frames) { now += 16; step(.016f, now) }
    }

    @Test fun anUnfoldFollowsTheHingeOpenAndSettlesExactlyFlat() {
        val book = FoldBookMotion(hinge = true) { log += it }
        book.arrive(now)
        assertEquals(FoldBookMotion.ARRIVE, book.closure)
        book.posture(inner = true, flat = false, now)
        var last = 1f
        for (angle in 40..140 step 20) {
            book.angle(angle.toFloat(), now)
            book.run(.3f)
            val expected = (180f - angle) / 180f
            assertEquals("closure at $angle", expected, book.closure, .02f)
            assertTrue("opens as the hinge opens", book.closure < last)
            last = book.closure
        }
        book.angle(150f, now); book.run(.1f)
        book.posture(inner = true, flat = true, now)
        book.run(1.5f)
        assertEquals(0f, book.closure)
        assertFalse(book.moving)
        assertEquals(listOf("unfold hinge 40-150"), log)
    }

    @Test fun aFoldFromFlatStartsAtTheFirstReadingWithoutAJumpAndClosesAsTheHingeCloses() {
        val book = FoldBookMotion(hinge = true) { log += it }
        book.posture(inner = true, flat = true, now)
        book.posture(inner = true, flat = false, now)
        book.angle(150f, now)
        assertEquals(0f, book.target)
        var last = 0f
        for (angle in 130 downTo 30 step 20) {
            val before = book.closure
            book.angle(angle.toFloat(), now)
            now += 16; book.step(.016f, now)
            assertTrue("one frame moves a little, not a jump: ${book.closure - before}", book.closure - before < .1f)
            book.run(.3f)
            assertEquals("closure at $angle", (150f - angle) / 150f, book.closure, .02f)
            assertTrue(book.closure > last); last = book.closure
        }
        // Folded shut: Beacon leaves the inner screen.
        book.posture(inner = false, flat = true, now)
        assertEquals(0f, book.closure)
        assertEquals(listOf("fold hinge 30-150"), log)
    }

    @Test fun heldStillPartWayTheBookOpensSoTheAppWorksAndTheNextMoveClosesFromThere() {
        val book = FoldBookMotion(hinge = true) { log += it }
        book.posture(inner = true, flat = true, now)
        book.posture(inner = true, flat = false, now)
        book.angle(150f, now); book.angle(100f, now)
        book.run(.5f)
        assertTrue(book.closure > .3f)
        book.run(2f)
        assertEquals("laptop posture: the plain app", 0f, book.closure)
        assertFalse(book.moving)
        book.angle(70f, now)
        book.run(.3f)
        assertEquals((100f - 70f) / 100f, book.closure, .02f)
    }

    @Test fun nearlyShutAPauseHoldsTheBookAndTheUnfoldOpensItWithTheHinge() {
        val book = FoldBookMotion(hinge = true) { log += it }
        book.posture(inner = true, flat = true, now)
        book.posture(inner = true, flat = false, now)
        for (angle in 150 downTo 34 step 4) { book.angle(angle.toFloat(), now); book.run(.03f) }
        book.angle(34f, now)
        book.run(1.5f)
        assertEquals("held at 34°: still closed with the hinge", (150f - 34f) / 150f, book.closure, .02f)
        for (angle in 40..140 step 20) {
            book.angle(angle.toFloat(), now); book.run(.2f)
            assertEquals("opening at $angle", (150f - angle) / 150f, book.closure, .02f)
        }
    }

    @Test fun aFoldWhoseFirstReadingComesLateStartsWhereSlowFoldsStarted() {
        val book = FoldBookMotion(hinge = true)
        book.posture(inner = true, flat = true, now)
        for (first in listOf(141f, 148f, 139f)) {
            book.posture(inner = true, flat = false, now)
            book.angle(first, now); book.angle(120f, now); book.run(.3f)
            book.posture(inner = true, flat = true, now)
            book.run(1.5f)
        }
        assertEquals(148f, FoldBookMotion.flatFrom)
        // A quick fold: the sensor's first reading arrives with the hinge already at 80°.
        book.posture(inner = true, flat = false, now)
        book.angle(80f, now)
        assertEquals((148f - 80f) / 148f, book.target, .001f)
        now += 16; book.step(.016f, now)
        assertTrue("springs there, no jump: ${book.closure}", book.closure in .01f..(book.target - .1f))
    }

    @Test fun openedHalfOpenTheBookStaysOpenAndOpenedNearlyShutItOpensWithTheHinge() {
        val laptop = FoldBookMotion(hinge = true) { log += it }
        laptop.posture(inner = true, flat = false, now)
        laptop.angle(100f, now)
        laptop.run(.3f)
        assertEquals("Beacon opened on a phone in laptop posture", 0f, laptop.closure)
        assertFalse(laptop.moving)
        FoldBookMotion.flatFrom = 150f
        val woken = FoldBookMotion(hinge = true) { log += it }
        woken.posture(inner = true, flat = false, now)
        woken.angle(20f, now)
        assertEquals((180f - 20f) / 180f, woken.closure, .001f)
        woken.angle(90f, now); woken.run(.3f)
        assertEquals(.5f, woken.closure, .02f)
        assertEquals(listOf<String>(), log)
    }

    @Test fun aHingeReadingThatArrivesBeforeThePostureStillCounts() {
        val arrived = FoldBookMotion(hinge = true)
        arrived.arrive(now)
        arrived.angle(50f, now)
        arrived.posture(inner = true, flat = false, now)
        assertEquals("unfolding from the cover at 50°", (180f - 50f) / 180f, arrived.target, .001f)
        val folding = FoldBookMotion(hinge = true)
        folding.posture(inner = true, flat = true, now)
        folding.angle(140f, now)
        folding.posture(inner = true, flat = false, now)
        folding.angle(139f, now)
        assertEquals("the fold starts where the posture changed", 0f, folding.target)
    }

    @Test fun withoutAHingeSensorThePostureOpensAndClosesSlowly() {
        val book = FoldBookMotion(hinge = false) { log += it }
        book.arrive(now)
        book.posture(inner = true, flat = true, now)
        book.run(.4f)
        assertTrue("still opening after 0.4 s: ${book.closure}", book.closure > .4f)
        book.run(2f)
        assertEquals(0f, book.closure)
        book.posture(inner = true, flat = false, now)
        book.run(.6f)
        assertTrue("closing slowly: ${book.closure}", book.closure in .3f..FoldBookMotion.CLOSE_REACH)
        book.run(3f)
        assertEquals("stopped part way: the plain app again", 0f, book.closure)
        assertEquals(listOf("unfold posture, no hinge sensor", "fold posture, no hinge sensor"), log)
    }

    @Test fun aSlowFrameKeepsRealTimeInsteadOfSlowingTheBook() {
        fun after(frames: List<Float>): Float {
            val book = FoldBookMotion(hinge = false)
            book.arrive(0); book.posture(inner = true, flat = true, 0)
            var t = 0L
            frames.forEach { t += (it * 1000).toLong(); book.step(it, t) }
            return book.closure
        }
        assertEquals(after(List(30) { .016f }), after(List(4) { .12f }), .01f)
    }

    /** Row 149, the owner's Honor: a fold gives angles, an unfold gives none and flat is never reported. */
    @Test fun theListStandsBesideOnlyWhereTheHingeIsHeldAndEachWayOutIsEnough() {
        val hold = FoldHold { log += it }
        fun stop(degrees: Float, wait: Long = 900): Boolean { hold.angle(degrees, now); now += wait; hold.rest(now); return hold.held }
        now += 5_000; hold.rest(now)
        assertFalse("half open with no reading is no book", hold.held)
        listOf(148f, 130f, 114f).forEach { assertFalse("passing $it", stop(it, 200)) }
        assertFalse("not yet at rest", stop(110f, 600))
        assertTrue("a hand's tremble is rest", stop(111f, 300))
        assertTrue("moving on part way keeps it", stop(75f, 0))
        assertTrue("150 is still held", stop(150f, 0))
        assertFalse("opened", stop(151f))
        assertFalse("a tremble at the end is no rest", stop(149f))
        assertFalse("too far shut to use", stop(56f))
        assertTrue(stop(60f))

        hold.sendAway()
        assertFalse("sent away while still held", stop(62f))
        assertFalse("and while it moves on", stop(80f))
        assertFalse("flat, unsaid, then folded again: passing", stop(140f, 100))
        assertTrue("the next fold from flat", stop(100f))
        hold.flat()
        assertFalse(hold.held)
        now += 5_000; hold.rest(now)
        assertFalse("flat waits for a new reading", hold.held)
        assertEquals(listOf("list beside, held at 110", "list gone, at 151", "list beside, held at 60", "list gone, sent away", "list beside, held at 100", "list gone, flat"), log)
        log.forEach { assertEquals(it, AppLog.redacted(it)) }
    }

    /** The list held at 100 and sent away there, then the hinge as given; whether the list is back once it rests. */
    private fun backAfterSentAway(vararg degrees: Float): Boolean {
        val hold = FoldHold()
        hold.angle(100f, now); now += 900; hold.rest(now)
        assertTrue(hold.held)
        hold.sendAway()
        degrees.forEach { now += 5_000; hold.angle(it, now) }
        now += 900; hold.rest(now)
        return hold.held
    }

    @Test fun openedWiderAfterBeingSentAwayTheListStaysAway() = assertFalse(backAfterSentAway(125f))
    @Test fun openedWiderAndFoldedAgainTheListIsBack() = assertTrue(backAfterSentAway(125f, 110f))
    /** The owner's phone is silent while it opens. */
    @Test fun afterASilentOpeningTheNextFoldBringsTheListBack() = assertTrue(backAfterSentAway(140f, 105f))
    @Test fun foldedFurtherAfterBeingSentAwayTheListStaysAway() = assertFalse(backAfterSentAway(80f))

    @Test fun theLogLineIsAFoldRowTheAppLogKeepsWhole() {
        assertTrue("fold" in AppLog.EVENTS)
        listOf("unfold hinge 34-180", "fold posture, no hinge sensor", "fold posture, hinge quiet").forEach { assertEquals(it, AppLog.redacted(it)) }
    }
}
