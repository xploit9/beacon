package dev.hermes.android

import android.app.Activity
import android.graphics.Rect
import android.os.SystemClock
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.platform.ViewRootForTest
import androidx.test.platform.app.InstrumentationRegistry
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import androidx.window.layout.WindowInfoTrackerDecorator
import androidx.window.layout.WindowLayoutInfo
import androidx.window.layout.WindowMetricsCalculator
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Lane fold-book, Part 1 (owner, 11 Dec): "unfolded it shows half the screen then i have to exit the app and go in again". Beacon put
 * the whole app on one page whenever the window reported a half-open fold, and every unfold passes through half open; a phone that
 * then never reports FLAT (the owner's Honor) kept it there until Beacon was reopened. The app must fill its window, without leaving.
 */
class FoldFillDeviceTest {
    private val beacon = ResumedBeacon()
    private var imeSetting: String? = null

    @Before fun awake() { FoldDrive.wake(); FoldDrive.sh("rm -f ${FoldDrive.ACK}") }

    @After fun restore() {
        beacon.close()
        WindowInfoTracker.reset()
        imeSetting?.let { FoldDrive.sh("settings put secure show_ime_with_hard_keyboard ${if (it.trim() in setOf("0", "1")) it.trim() else "0"}") }
        if (FoldDrive.enabled) { FoldDrive.hinge(180); FoldDrive.wake() }
        FoldDrive.sh("rm -f ${FoldDrive.ACK}")
    }

    /** A vertical fold down the middle of the window, as a phone reports it. */
    private class Fold(override val bounds: Rect, override val state: FoldingFeature.State) : FoldingFeature {
        override val isSeparating get() = state == FoldingFeature.State.HALF_OPENED
        override val occlusionType get() = FoldingFeature.OcclusionType.NONE
        override val orientation get() = FoldingFeature.Orientation.VERTICAL
    }

    /** The owner's Honor: half open while unfolding, and then no FLAT report while Beacon stays in front. */
    @Test fun aPhoneThatNeverReportsFlatAfterHalfOpenStillShowsTheWholeApp() {
        WindowInfoTracker.overrideDecorator(object : WindowInfoTrackerDecorator {
            override fun decorate(tracker: WindowInfoTracker) = object : WindowInfoTracker {
                override fun windowLayoutInfo(activity: Activity): Flow<WindowLayoutInfo> {
                    val window = WindowMetricsCalculator.getOrCreate().computeCurrentWindowMetrics(activity).bounds
                    val middle = window.width() / 2
                    return flowOf(WindowLayoutInfo(listOf(Fold(Rect(middle, 0, middle, window.height()), FoldingFeature.State.HALF_OPENED))))
                }
            }
        })
        beacon.launch()
        val activity = waitForAny()
        assertFills(beacon, activity.resources.configuration.smallestScreenWidthDp >= 600, "after a half-open report and no FLAT")
    }

    /** The real hinge: open from the cover through half open, checking every step, then fold back onto the cover. */
    @Test fun unfoldingFromTheCoverFillsTheInnerScreenAtEveryAngleAndFoldingFillsTheCover() {
        assumeTrue("needs fold-drive.py and the fold emulator", FoldDrive.enabled)
        coverWithBeacon().run {
            for (angle in listOf(45, 75, 105, 135, 165, 180)) {
                FoldDrive.hinge(angle)
                beacon.on(inner = true, "at $angle°")
                assertFills(beacon, inner = true, "unfolding, hinge at $angle°")
            }
            for (angle in listOf(150, 100, 50, 0)) FoldDrive.hinge(angle)
            FoldDrive.wake()
            beacon.on(inner = false, "after folding")
            assertFills(beacon, inner = false, "after folding shut")
        }
    }

    /** Unfold with the keyboard up in a text field on the cover. */
    @Test fun unfoldingWithTheKeyboardUpFillsTheInnerScreen() {
        assumeTrue("needs fold-drive.py and the fold emulator", FoldDrive.enabled)
        coverWithBeacon().run {
            showKeyboard(beacon.on(inner = false, "before typing"))
            for (angle in listOf(60, 120, 180)) {
                FoldDrive.hinge(angle)
                beacon.on(inner = true, "at $angle°")
                assertFills(beacon, inner = true, "unfolding with the keyboard up, hinge at $angle°")
            }
        }
    }

    /** Folded and unfolded while Beacon was in the background: whole on return, also when it went away half open. */
    @Test fun aFoldAndUnfoldWhileAwayFillsTheInnerScreenOnReturn() {
        assumeTrue("needs fold-drive.py and the fold emulator", FoldDrive.enabled)
        FoldDrive.hinge(180)
        beacon.launch()
        run {
            beacon.on(inner = true, "at the start")
            FoldDrive.sh("input keyevent KEYCODE_HOME")
            for (angle in listOf(120, 60, 0)) FoldDrive.hinge(angle)
            FoldDrive.wake()
            for (angle in listOf(60, 120, 180)) FoldDrive.hinge(angle)
            FoldDrive.wake()
            beacon.launch()
            beacon.on(inner = true, "on return")
            assertFills(beacon, inner = true, "after a fold and unfold while away")
            FoldDrive.hinge(100)
            assertFills(beacon, inner = true, "half open in front")
            FoldDrive.sh("input keyevent KEYCODE_HOME")
            FoldDrive.hinge(180)
            beacon.launch()
            beacon.on(inner = true, "on return after flattening while away")
            assertFills(beacon, inner = true, "after going away half open and flattening")
        }
    }

    private fun waitForAny(): Activity {
        waitFor("Beacon in front", 15_000) { beacon.activity?.window?.decorView?.width?.let { it > 0 } == true }
        return beacon.activity!!
    }

    /** Folded shut with Beacon in front on the cover. */
    private fun coverWithBeacon() {
        FoldDrive.hinge(0)
        waitFor("folded") { FoldDrive.state() == 0 }
        FoldDrive.wake()
        beacon.launch()
        beacon.on(inner = false, "folded")
        assertFills(beacon, inner = false, "folded shut")
    }

    /** Focuses the first text field (as a tap does) and waits for the on-screen keyboard. */
    private fun showKeyboard(activity: Activity) {
        // The emulator has a hardware keyboard; the on-screen one shows only with this on (restored after the test).
        imeSetting = FoldDrive.sh("settings get secure show_ime_with_hard_keyboard")
        FoldDrive.sh("settings put secure show_ime_with_hard_keyboard 1")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun up(): Boolean {
            var shown = false
            instrumentation.runOnMainSync { shown = ViewCompat.getRootWindowInsets(activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
            return shown
        }
        var field = "no text field on screen"
        repeat(5) {
            if (up()) return
            instrumentation.runOnMainSync {
                val root = generateSequence(listOf(activity.window.decorView)) { level -> level.flatMap { v -> (v as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).map(g::getChildAt) } ?: emptyList() }.takeIf { it.isNotEmpty() } }
                    .flatten().firstNotNullOfOrNull { it as? ViewRootForTest } ?: return@runOnMainSync
                val node = root.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true).firstOrNull { it.config.getOrNull(SemanticsActions.SetText) != null } ?: return@runOnMainSync
                field = "field at ${node.boundsInWindow}"
                node.config.getOrNull(SemanticsActions.RequestFocus)?.action?.invoke()
                WindowCompat.getInsetsController(activity.window, root.view).show(WindowInsetsCompat.Type.ime())
            }
            val until = SystemClock.elapsedRealtime() + 1_500
            while (!up() && SystemClock.elapsedRealtime() < until) Thread.sleep(50)
        }
        if (!up()) throw AssertionError("the keyboard did not come up ($field)")
    }
}
