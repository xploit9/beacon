package dev.hermes.android.ui

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Row 371 Must 5: the opening overlay hands its mark to the header without leaving a second mark behind. */
@RunWith(AndroidJUnit4::class)
class SharedOwnerVisibilityDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    // Same bounded frame capture as BeaconSceneDeviceTest: Compose synchronization remains bounded inside PixelCopy.
    private fun captureRootFrameBounded(): Bitmap {
        val activity = compose.activity
        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val decorView = activity.window.decorView
        val frame = CountDownLatch(1)
        compose.runOnUiThread {
            decorView.viewTreeObserver.registerFrameCommitCallback { frame.countDown() }
            decorView.invalidate()
        }
        assertTrue("the frame did not commit within 2s", frame.await(2, TimeUnit.SECONDS))

        val location = IntArray(2).also(root::getLocationInWindow)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        val region = Rect(location[0], location[1], location[0] + root.width, location[1] + root.height)
        val handler = Handler(Looper.getMainLooper())
        for (attempt in 0 until 3) {
            val copied = CountDownLatch(1)
            var result = PixelCopy.ERROR_UNKNOWN
            PixelCopy.request(activity.window, region, bitmap, {
                result = it
                copied.countDown()
            }, handler)
            assertTrue("PixelCopy did not finish within 1s", copied.await(1, TimeUnit.SECONDS))
            if (result == PixelCopy.SUCCESS) return bitmap
            if (result != PixelCopy.ERROR_SOURCE_NO_DATA || attempt == 2) {
                throw AssertionError("PixelCopy failed with result $result")
            }
        }
        error("PixelCopy retry loop ended unexpectedly")
    }

    private fun centerColor(bitmap: Bitmap, bounds: DpRect, density: Float): Int {
        val x = ((bounds.left.value + (bounds.right.value - bounds.left.value) / 2f) * density).toInt().coerceIn(0, bitmap.width - 1)
        val y = ((bounds.top.value + (bounds.bottom.value - bounds.top.value) / 2f) * density).toInt().coerceIn(0, bitmap.height - 1)
        return bitmap.getPixel(x, y)
    }

    private fun colorNear(actual: Int, expected: Int, tolerance: Int = 24): Boolean =
        listOf(0, 8, 16).all { shift ->
            abs(((actual shr shift) and 0xFF) - ((expected shr shift) and 0xFF)) <= tolerance
        }

    /** The pixel columns that hold [color] anywhere, left to right. */
    private fun columnsOf(bitmap: Bitmap, color: Color): List<Int> {
        val wanted = color.toArgb()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return (0 until bitmap.width).filter { x -> (0 until bitmap.height).any { y -> colorNear(pixels[y * bitmap.width + x], wanted) } }
    }

    @Test(timeout = 30_000) fun openingHeaderHandoffKeepsOneVisibleMarkAndRestsWithinOneSecond() = animations("1") {
        val overlayVisible = mutableStateOf(true)
        val leaving = mutableStateOf(false)
        val shown = mutableStateOf(true)
        try {
            compose.setContent {
                BeaconTheme(dark = true) {
                    if (shown.value) {
                        BeaconScene(Modifier.fillMaxSize()) {
                            BeaconSceneSwitch("header-scene", Modifier.fillMaxSize()) { _ ->
                                Box(Modifier.fillMaxSize().background(Color.Black)) {
                                    Box(Modifier.offset(220.dp, 120.dp).size(80.dp).testTag("opening-header-anchor")) {
                                        CompositionLocalProvider(LocalOpeningOwnsMark provides (overlayVisible.value && !leaving.value)) {
                                            Box(Modifier.fillMaxSize().beaconOpeningMark(visible = true).background(Color.Blue))
                                        }
                                    }
                                    if (overlayVisible.value) Box(Modifier.fillMaxSize()) {
                                        Box(Modifier.offset(40.dp, 120.dp).size(40.dp).testTag("opening-overlay-anchor")) {
                                            Box(
                                                Modifier.fillMaxSize()
                                                    .beaconShared(BeaconOpeningMarkKey, visible = !leaving.value)
                                                    .background(Color.Red),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.waitForIdle()
            val headerBounds = compose.onNodeWithTag("opening-header-anchor").getUnclippedBoundsInRoot()
            val overlayBounds = compose.onNodeWithTag("opening-overlay-anchor").getUnclippedBoundsInRoot()
            val density = compose.density.density
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeByFrame()
            val initial = captureRootFrameBounded()
            assertTrue(
                "the overlay owns the opening mark first",
                colorNear(centerColor(initial, overlayBounds, density), Color.Red.toArgb()),
            )
            assertTrue("no second mark shows while the overlay is up", columnsOf(initial, Color.Blue).isEmpty())

            compose.runOnUiThread { leaving.value = true }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(BeaconMotion.Emphasis / 2L)
            val frame = captureRootFrameBounded()
            val moving = columnsOf(frame, Color.Blue)
            assertTrue("the mark is drawn while it moves", moving.isNotEmpty())
            assertTrue("only one mark while it moves", columnsOf(frame, Color.Red).isEmpty() && (moving.last() - moving.first()) / density <= 82f)
            val middle = (moving.first() + moving.last()) / 2f / density
            val from = (overlayBounds.left.value + overlayBounds.right.value) / 2f
            val to = (headerBounds.left.value + headerBounds.right.value) / 2f
            assertTrue("halfway the mark is between its two places: $middle in $from..$to", middle > from + 10f && middle < to - 10f)

            compose.mainClock.advanceTimeBy(1_000)
            compose.runOnUiThread { overlayVisible.value = false }
            compose.mainClock.advanceTimeByFrame()
            val rest = captureRootFrameBounded()
            assertTrue(
                "the header owns the mark after the handoff",
                colorNear(centerColor(rest, headerBounds, density), Color.Blue.toArgb()),
            )
            assertTrue("no overlay mark is left behind", columnsOf(rest, Color.Red).isEmpty())
            compose.mainClock.advanceTimeBy(100)
            val still = captureRootFrameBounded()
            assertTrue("the opening scene comes to rest within one second", rest.sameAs(still))
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnUiThread { shown.value = false }
            compose.mainClock.advanceTimeByFrame()
        }
    }
}
