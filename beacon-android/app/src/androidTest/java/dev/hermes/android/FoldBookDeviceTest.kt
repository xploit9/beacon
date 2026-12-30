package dev.hermes.android

import android.os.SystemClock
import android.util.Log
import dev.hermes.android.data.AppLog
import dev.hermes.android.ui.FoldBook
import dev.hermes.android.ui.FoldBookMotion
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import kotlin.math.abs

/**
 * Lane fold-book, Part 2 (owner, 11 Dec): "the more i fold the more it shows like a closing book. same goes with unfolding". The fold
 * emulator's real hinge sensor drives Beacon's book; flat is the plain app, motion off is no book, and the sensor is on only while
 * Beacon is in front half open.
 */
class FoldBookDeviceTest {
    private val beacon = ResumedBeacon()
    private val scale = FoldDrive.sh("settings get global animator_duration_scale").trim()
    private var logWas = false
    private var logFrom = 0

    @Before fun start() {
        assumeTrue("needs fold-drive.py and the fold emulator", FoldDrive.enabled)
        FoldDrive.sh("rm -f ${FoldDrive.ACK}")
        FoldDrive.hinge(180)
        FoldDrive.wake()
        // Each test starts like a fresh process: no fold has taught the book where this phone stops being flat.
        FoldBookMotion.flatFrom = Float.NaN
        // The phone log, on for this test only (it is on for signed-in phones).
        logWas = AppLog.enabled
        AppLog.enabled = true
        logFrom = AppLog.snapshot().size
    }

    @After fun restore() {
        beacon.close()
        if (!FoldDrive.enabled) return
        AppLog.enabled = logWas
        FoldDrive.sh("settings put global animator_duration_scale ${if (scale == "null" || scale.isBlank()) "1" else scale}")
        FoldDrive.hinge(180)
        FoldDrive.wake()
        FoldDrive.sh("rm -f ${FoldDrive.ACK}")
    }

    private fun book() = checkNotNull(FoldBook.current) { "no book" }
    private fun closure() = book().motion.closure

    /**
     * The drawn book reaches [expected] soon after the hinge's reading reaches the app (well before a held hinge opens it again).
     * The reading itself can lag the console command on a loaded host, so the time counts from the reading.
     */
    private fun follows(angle: Int, expected: Float) {
        FoldDrive.hinge(angle)
        waitFor("the hinge's $angle° reading reaches the book", 5_000, { "target ${book().motion.target}" }) { abs(book().motion.target - expected) < .02f }
        val until = SystemClock.elapsedRealtime() + 600
        while (abs(closure() - expected) > .04f && SystemClock.elapsedRealtime() < until) Thread.sleep(10)
        assertEquals("book at hinge $angle°", expected, closure(), .04f)
        assertTrue("pages drawn at hinge $angle°", book().bookDrawn)
    }

    /** One phone-log row for the fold or unfold, naming the hinge range it saw. */
    private fun logged(prefix: String) {
        fun rows() = AppLog.snapshot().drop(logFrom).filter { it.event == "fold" }.map { it.detail }
        waitFor("one fold row starting '$prefix'", 3_000, { "rows ${rows()}" }) { rows().count { it.startsWith(prefix) } == 1 }
    }

    private fun flatAndPlain(what: String) {
        waitFor("$what: closure exactly 0 and the plain app drawn", 3_000) { closure() == 0f && !book().bookDrawn }
        assertFills(beacon, inner = true, what)
        waitFor("$what: hinge sensor released", 2_000) { FoldBook.listening == 0 && !FoldDrive.appHoldsHingeSensor() }
    }

    /** Fold from flat and back: the book closes as the hinge closes and opens as it opens, then flat is the plain app. */
    @Test fun theBookClosesAndOpensWithTheHinge() {
        beacon.launch().run {
            beacon.on(inner = true, "flat")
            assertEquals(0f, closure())
            assertFalse("no sensor while flat", FoldDrive.appHoldsHingeSensor())
            Log.i("FoldDrive", "note: flat inner screen reports a fold: ${!book().spine.isNaN()}")
            // The first half-open reading is where the book is open: nothing jumps when the posture changes.
            FoldDrive.hinge(140)
            waitFor("hinge sensor on while half open") { FoldBook.listening == 1 && FoldDrive.appHoldsHingeSensor() }
            assertEquals("the fold starts where the posture changed, so nothing jumps", 0f, book().motion.target)
            var last = 0f
            for (angle in listOf(120, 100, 80, 60, 40)) {
                follows(angle, (140f - angle) / 140f)
                assertTrue("closes further at $angle°", closure() > last); last = closure()
            }
            for (angle in listOf(60, 80, 100, 120)) {
                follows(angle, (140f - angle) / 140f)
                assertTrue("opens at $angle°", closure() < last); last = closure()
            }
            FoldDrive.hinge(180)
            flatAndPlain("flat again")
            logged("fold hinge 40-")
        }
    }

    /** Unfold from the cover: Beacon arrives as a nearly shut book and opens with the hinge, settling flat. */
    @Test fun unfoldingFromTheCoverOpensTheBookWithTheHinge() {
        FoldDrive.hinge(0)
        waitFor("folded") { FoldDrive.state() == 0 }
        FoldDrive.wake()
        beacon.launch().run {
            beacon.on(inner = false, "folded")
            assertEquals("no book on the cover", 0f, closure())
            FoldDrive.hinge(50)
            beacon.on(inner = true, "unfolding")
            waitFor("the inner screen's book follows the hinge") { FoldBook.listening == 1 }
            waitFor("arrived nearly shut, at the hinge's 50°", 1_500, { "closure ${closure()} target ${book().motion.target}; ${FoldBook.left(System.nanoTime() / 1_000_000)}" }) { abs(closure() - (180f - 50f) / 180f) < .04f }
            assertTrue(book().bookDrawn)
            var last = 1f
            for (angle in listOf(80, 110, 140)) {
                follows(angle, (180f - angle) / 180f)
                assertTrue("opens at $angle°", closure() < last); last = closure()
            }
            FoldDrive.hinge(180)
            flatAndPlain("unfolded")
            logged("unfold hinge 50-")
        }
    }

    /** Remove animations (the system setting) means no book and no sensor. */
    @Test fun withMotionOffThereIsNoBookAndTheSensorServesOnlyTheHeldList() {
        FoldDrive.sh("settings put global animator_duration_scale 0")
        beacon.launch().run {
            beacon.on(inner = true, "flat")
            for (angle in listOf(140, 100, 60)) {
                FoldDrive.hinge(angle)
                Thread.sleep(300)
                assertEquals("no book at $angle°", 0f, closure())
                assertFalse(book().bookDrawn)
                assertFills(beacon, inner = true, "motion off at $angle°")
                assertEquals(1, FoldBook.listening)
            }
            FoldDrive.hinge(100)
            waitFor("held at 100° with motion off") { book().hold.held }
            FoldDrive.hinge(180)
            waitFor("flat ends it, and the sensor") { !book().hold.held && FoldBook.listening == 0 }
        }
    }

    /** The sensor is held only in front and half open: off when flat, off in the background, on again on return. */
    @Test fun theHingeSensorIsOffWhenFlatOrInTheBackground() {
        beacon.launch().run {
            beacon.on(inner = true, "flat")
            assertFalse("flat", FoldDrive.appHoldsHingeSensor())
            FoldDrive.hinge(110)
            waitFor("on while half open in front") { FoldDrive.appHoldsHingeSensor() }
            FoldDrive.sh("input keyevent KEYCODE_HOME")
            waitFor("off in the background") { FoldBook.listening == 0 && !FoldDrive.appHoldsHingeSensor() }
            FoldDrive.hinge(100)
            Thread.sleep(500)
            assertFalse("still off in the background after a hinge move", FoldDrive.appHoldsHingeSensor())
            beacon.launch()
            beacon.on(inner = true, "back")
            waitFor("on again in front half open") { FoldDrive.appHoldsHingeSensor() }
            FoldDrive.hinge(180)
            flatAndPlain("flat")
        }
    }
}
