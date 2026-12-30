package dev.hermes.android.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.ViewGroup
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Motion 475 phase 1 interaction evidence over synthetic fixtures. */
@RunWith(AndroidJUnit4::class)
class BeaconSceneDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun hostSetup(state: MutableState<AppState>) {
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    SetupWizardScreen(
                        state = state.value,
                        onProbe = {}, onSignIn = {}, onAdvancePermission = {}, onFinish = {}, onReopen = {}, onCancel = {},
                    )
                }
            }
        }
        compose.waitForIdle()
    }

    private fun setupState(step: String = "connect") = AppState(
        origin = "https://hermes.example", setupOrigin = "https://hermes.example", setupWizard = true,
        setupStep = step, restoringSession = false, setupComplete = false,
    )

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation
        .executeShellCommand(command).use { java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim() }

    private fun animations(scale: String, block: () -> Unit) {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale $scale")
        try { block() } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    // Compose captureToImage/runOnIdle synchronize through waitForIdle; cap the draw and PixelCopy waits here.
    private fun captureRootFrameBounded(): Bitmap {
        val activity = compose.activity
        val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
        val decorView = activity.window.decorView
        val frame = CountDownLatch(1)
        compose.runOnUiThread {
            decorView.viewTreeObserver.registerFrameCommitCallback { frame.countDown() }
            decorView.invalidate()
        }
        assertTrue("the intermediate frame did not commit within 2s", frame.await(2, TimeUnit.SECONDS))

        val location = IntArray(2).also(root::getLocationInWindow)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        val region = android.graphics.Rect(location[0], location[1], location[0] + root.width, location[1] + root.height)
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

    @Test fun openingOverlayLeavesTheCachedControlInteractive() {
        compose.mainClock.autoAdvance = false
        var text by mutableStateOf("Cached destination")
        var focused by mutableStateOf(false)
        compose.setContent {
            BeaconTheme(dark = true) {
                BeaconScene(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize()) {
                        BasicTextField(
                            value = text,
                            onValueChange = { text = it },
                            modifier = Modifier.testTag("cached-control").background(Color.Red).onFocusChanged { focused = it.isFocused },
                        )
                        BeaconOpeningOverlay(tier = MotionTier.Full, onFinished = {})
                    }
                }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("beacon-opening").assertExists()
        val control = compose.onNodeWithTag("cached-control").fetchSemanticsNode().boundsInRoot
        val frame = compose.onRoot().captureToImage().asAndroidBitmap()
        assertTrue("the opening starts over a visible page", isSceneRed(frame.getPixel(control.center.x.toInt(), control.top.toInt() + 1)))
        compose.onNodeWithTag("cached-control").performTouchInput { click() }
        compose.mainClock.advanceTimeByFrame()
        assertTrue("the cached control took the tap during the opening", focused)
        compose.mainClock.autoAdvance = true
    }

    @Test(timeout = 30_000) fun hiddenCallerManagedSharedEndpointReleasesInsideSceneVisibility() {
        animations("1") {
            val hiddenSource by mutableStateOf(true)
            var shownSource by mutableStateOf(false)
            var shown by mutableStateOf(true)
            compose.mainClock.autoAdvance = false
            compose.setContent {
                BeaconTheme(dark = true) {
                    if (shown) {
                        BeaconScene(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize().background(Color.Black)) {
                                BeaconSceneSwitch("target", Modifier.fillMaxSize()) { _ ->
                                    Box(Modifier.fillMaxSize()) {
                                        Box(Modifier.offset(x = 220.dp, y = 120.dp).size(80.dp).testTag("shared-hidden-inside-anchor")) {
                                            Box(Modifier.fillMaxSize().beaconShared("scene-hidden-release", visible = false)) {
                                                Box(Modifier.fillMaxSize().background(Color.Blue).testTag("shared-hidden-inside"))
                                            }
                                        }
                                        Box(Modifier.offset(x = 220.dp, y = 260.dp).size(80.dp).testTag("shared-shown-inside-anchor")) {
                                            Box(Modifier.fillMaxSize().beaconShared("scene-shown-control", visible = !shownSource)) {
                                                Box(Modifier.fillMaxSize().background(Color.Green).testTag("shared-shown-inside"))
                                            }
                                        }
                                    }
                                }
                                Box(Modifier.offset(x = 40.dp, y = 120.dp).size(40.dp).testTag("shared-hidden-outside-anchor")) {
                                    Box(Modifier.fillMaxSize().beaconShared("scene-hidden-release", visible = hiddenSource)) {
                                        Box(Modifier.fillMaxSize().background(Color.Red).testTag("shared-hidden-outside"))
                                    }
                                }
                                Box(Modifier.offset(x = 40.dp, y = 260.dp).size(40.dp).testTag("shared-shown-outside-anchor")) {
                                    Box(Modifier.fillMaxSize().beaconShared("scene-shown-control", visible = shownSource)) {
                                        Box(Modifier.fillMaxSize().background(Color.Yellow).testTag("shared-shown-outside"))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val hiddenSourceBounds = compose.onNodeWithTag("shared-hidden-outside-anchor", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val hiddenEndpointBounds = compose.onNodeWithTag("shared-hidden-inside-anchor", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val shownSourceBounds = compose.onNodeWithTag("shared-shown-outside-anchor", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val shownEndpointBounds = compose.onNodeWithTag("shared-shown-inside-anchor", useUnmergedTree = true).getUnclippedBoundsInRoot()
            val density = compose.density.density
            fun centerColor(bounds: androidx.compose.ui.unit.DpRect, bitmap: android.graphics.Bitmap): Int {
                val x = ((bounds.left.value + (bounds.right.value - bounds.left.value) / 2f) * density).toInt().coerceIn(0, bitmap.width - 1)
                val y = ((bounds.top.value + (bounds.bottom.value - bounds.top.value) / 2f) * density).toInt().coerceIn(0, bitmap.height - 1)
                return bitmap.getPixel(x, y)
            }
            fun gapHasBrightPixels(
                source: androidx.compose.ui.unit.DpRect,
                endpoint: androidx.compose.ui.unit.DpRect,
                bitmap: android.graphics.Bitmap,
            ): Boolean {
                val leftToRight = source.left.value <= endpoint.left.value
                val leftEdge = if (leftToRight) source.right.value else endpoint.right.value
                val rightEdge = if (leftToRight) endpoint.left.value else source.left.value
                val gap = rightEdge - leftEdge
                require(gap > 0f) { "shared endpoints must leave a gap" }
                val top = maxOf(source.top.value, endpoint.top.value)
                val bottom = minOf(source.bottom.value, endpoint.bottom.value)
                val height = bottom - top
                require(height > 0f) { "shared endpoints must share a vertical band" }
                val x0 = ((leftEdge + gap / 3f) * density).toInt().coerceIn(0, bitmap.width - 1)
                val x1 = ((rightEdge - gap / 3f) * density).toInt().coerceIn(x0, bitmap.width - 1)
                val y0 = ((top + height / 4f) * density).toInt().coerceIn(0, bitmap.height - 1)
                val y1 = ((bottom - height / 4f) * density).toInt().coerceIn(y0, bitmap.height - 1)
                for (y in y0..y1) for (x in x0..x1) {
                    val pixel = bitmap.getPixel(x, y)
                    if (maxOf((pixel shr 16) and 0xFF, (pixel shr 8) and 0xFF, pixel and 0xFF) > 40) return true
                }
                return false
            }
            try {
                compose.runOnUiThread { shownSource = true }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(120)
                val frame = captureRootFrameBounded()
                assertTrue("the visible control paints through the gap", gapHasBrightPixels(shownSourceBounds, shownEndpointBounds, frame))
                // An endpoint that was never visible must not seed the shared transition's bounds.
                assertTrue("an explicitly hidden endpoint stays out of the shared transition", !gapHasBrightPixels(hiddenSourceBounds, hiddenEndpointBounds, frame))

                compose.mainClock.advanceTimeBy(880)
                val rest = captureRootFrameBounded()
                assertTrue("the hidden source rests at its own anchor at 1000ms", isSceneRed(centerColor(hiddenSourceBounds, rest)))
                compose.mainClock.advanceTimeBy(100)
                val still = captureRootFrameBounded()
                assertTrue("the hidden source stands still at its own anchor at 1100ms", isSceneRed(centerColor(hiddenSourceBounds, still)))
                assertTrue("the scene comes to rest within one second", rest.sameAs(still))

                // Reverse once, let the visible endpoint rest for two seconds, then hand it over again.
                compose.runOnUiThread { shownSource = false }
                compose.mainClock.advanceTimeBy(1_000)
                compose.mainClock.advanceTimeBy(2_000)
                compose.runOnUiThread { shownSource = true }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(120)
                val restedFrame = captureRootFrameBounded()
                assertTrue(
                    "a source that rested for two seconds still hands over through the gap",
                    gapHasBrightPixels(shownSourceBounds, shownEndpointBounds, restedFrame),
                )
            } finally {
                compose.runOnUiThread { shown = false }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /** Live on 26 Dec: "All voices" opens a window over the Voice page. Its heading joined the page's flying one, and Beacon closed. */
    @Test fun aHeadingInAWindowOverASettingsPageStaysOutOfThePagesScene() {
        animations("1") {
            var open by mutableStateOf(false)
            compose.setContent {
                BeaconTheme(dark = true) { BeaconScene { CompositionLocalProvider(LocalSettingsHeaderShare provides settingsHeaderSharedKey("Voice & calls")) {
                    Header("Voice & calls")
                    if (open) androidx.compose.ui.window.Dialog({ open = false }) { Header("Voices", back = { open = false }) }
                } } }
            }
            compose.waitForIdle()
            compose.runOnIdle { open = true }
            compose.waitForIdle()
            compose.onAllNodesWithText("Voices").assertCountEquals(1)
            compose.runOnIdle { open = false }
            compose.waitForIdle()
            compose.onAllNodesWithText("Voice & calls").assertCountEquals(1)
        }
    }

    @Test fun aTapDuringTheSceneGoesToTheDestinationAndOldSemanticsAreHidden() {
        animations("1") {
            var state by mutableStateOf("source")
            var destinationTaps by mutableIntStateOf(0)
            compose.mainClock.autoAdvance = false
            try {
                compose.setContent {
                    BeaconTheme(dark = true) {
                        BeaconScene(Modifier.fillMaxSize()) {
                            BeaconSceneSwitch(state, Modifier.fillMaxSize()) { current ->
                                if (current == "source") Button({ state = "destination" }, Modifier.testTag("source-control")) { Text("Source") }
                                else Button({ destinationTaps++ }, Modifier.testTag("destination-control")) { Text("Destination") }
                            }
                        }
                    }
                }
                compose.mainClock.advanceTimeByFrame()
                compose.onNodeWithTag("source-control").performClick()
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(48)
                compose.onAllNodesWithText("Source").assertCountEquals(0)
                compose.onNodeWithTag("destination-control").performClick()
                compose.mainClock.advanceTimeByFrame()
                assertEquals("the tap while sliding landed on the destination", 1, destinationTaps)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun setupMorphHidesTheOutgoingTitleFromAccessibility() {
        animations("1") {
            val state = mutableStateOf(setupState())
            hostSetup(state)
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { state.value = state.value.copy(setupStep = "signin") }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(48)
                compose.onAllNodesWithText("Connect to Hermes").assertCountEquals(0)
                assertTrue("the destination title is announced", compose.onAllNodesWithText("Sign in with Hermes").fetchSemanticsNodes().isNotEmpty())
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun forwardWipeShowsDestinationAndOutgoingOnOppositeSides() {
        animations("1") {
            var state by mutableStateOf("source")
            compose.mainClock.autoAdvance = false
            try {
                compose.setContent {
                    BeaconTheme(dark = true) {
                        BeaconScene(Modifier.fillMaxSize()) {
                            BeaconSceneSwitch(state, Modifier.fillMaxSize()) { current ->
                                Box(Modifier.fillMaxSize().background(if (current == "source") Color.Red else Color.Blue))
                            }
                        }
                    }
                }
                compose.mainClock.advanceTimeByFrame()
                compose.runOnIdle { state = "destination" }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(96)
                val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                val left = bitmap.getPixel(bitmap.width / 10, bitmap.height / 2)
                val right = bitmap.getPixel(bitmap.width * 9 / 10, bitmap.height / 2)
                assertEquals("leading pixel was ${Integer.toHexString(left)}", Color.Blue.toArgb(), left)
                assertEquals("trailing pixel was ${Integer.toHexString(right)}", Color.Red.toArgb(), right)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /** Row 477 round 2: a known tapped box grows the destination and Back closes into the same box. */
    @Test fun forwardGrowsFromTheTappedBoxAndBackClosesIntoIt() {
        animations("1") {
            var state by mutableStateOf("source")
            var startRect by mutableStateOf<Rect?>(null)
            compose.mainClock.autoAdvance = false
            try {
                compose.setContent {
                    BeaconTheme(dark = true) {
                        BeaconScene(Modifier.fillMaxSize()) {
                            BeaconSceneSwitch(
                                targetState = state,
                                modifier = Modifier.fillMaxSize(),
                                direction = { from, to -> if (from == "source" && to == "destination") 1 else -1 },
                                startRect = startRect,
                            ) { current ->
                                Box(Modifier.fillMaxSize().background(if (current == "source") Color.Red else Color.Blue))
                            }
                        }
                    }
                }
                compose.mainClock.advanceTimeByFrame()
                val root = compose.onRoot().fetchSemanticsNode().size
                val box = Rect(root.width * 0.4f, root.height * 0.4f, root.width * 0.6f, root.height * 0.6f)
                fun boxFrame(): Boolean {
                    val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                    fun px(x: Float, y: Float) = bitmap.getPixel((bitmap.width * x).toInt(), (bitmap.height * y).toInt())
                    return px(.5f, .5f) == Color.Blue.toArgb() && px(.5f, .3f) == Color.Blue.toArgb() &&
                        px(.5f, .05f) == Color.Red.toArgb() && px(.5f, .95f) == Color.Red.toArgb() &&
                        px(.05f, .5f) == Color.Red.toArgb() && px(.95f, .5f) == Color.Red.toArgb()
                }

                compose.runOnIdle { startRect = box; state = "destination" }
                var forwardFrame = -1
                for (frame in 1..40) {
                    compose.mainClock.advanceTimeBy(16)
                    if (boxFrame()) { forwardFrame = frame; break }
                }
                assertTrue("the destination grows from the tapped box, not an edge (frame $forwardFrame)", forwardFrame > 0)
                compose.mainClock.autoAdvance = true
                compose.waitForIdle()
                compose.mainClock.autoAdvance = false

                compose.runOnIdle { startRect = null; state = "source" }
                var backFrame = -1
                for (frame in 1..40) {
                    compose.mainClock.advanceTimeBy(16)
                    if (boxFrame()) { backFrame = frame; break }
                }
                assertTrue("Back closes into that same box, not from an edge (frame $backFrame)", backFrame > 0)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /** Row 477 round 3: pages have no background of their own, so inside the box only the opened page may show and outside it only the other one. */
    @Test fun aTappedBoxNeverShowsBothPagesInOnePlace() {
        animations("1") {
            var state by mutableStateOf("parent")
            var startRect by mutableStateOf<Rect?>(null)
            compose.mainClock.autoAdvance = false
            try {
                compose.setContent {
                    BeaconTheme(dark = true) {
                        BeaconScene(Modifier.fillMaxSize().background(Color.Black)) {
                            BeaconSceneSwitch(
                                targetState = state,
                                modifier = Modifier.fillMaxSize(),
                                direction = { from, to -> if (from == "parent" && to == "folder") 1 else -1 },
                                startRect = startRect,
                            ) { current ->
                                Row(Modifier.fillMaxSize()) {
                                    Box(Modifier.weight(1f).fillMaxHeight().background(if (current == "parent") Color.Red else Color.Transparent))
                                    Box(Modifier.weight(1f).fillMaxHeight().background(if (current == "folder") Color.Blue else Color.Transparent))
                                }
                            }
                        }
                    }
                }
                compose.mainClock.advanceTimeByFrame()
                val root = compose.onRoot().fetchSemanticsNode().size
                val box = Rect(root.width * .4f, root.height * .4f, root.width * .6f, root.height * .6f)
                /** Left to right: outside the box, inside it on the parent's side, inside it on the folder's side, outside it. */
                fun moveShowsOnePageInEachPlace(move: String) {
                    val frames = (1..40).map {
                        compose.mainClock.advanceTimeBy(16)
                        val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                        listOf(.05f, .35f, .65f, .95f).map { x -> bitmap.getPixel((bitmap.width * x).toInt(), bitmap.height / 2) }
                    }
                    val red = Color.Red.toArgb(); val blue = Color.Blue.toArgb(); val none = Color.Black.toArgb()
                    val seen = frames.map { frame -> frame.joinToString("/") { Integer.toHexString(it) } }.distinct()
                    assertTrue("$move: halfway the folder is only inside the box and the parent only outside it: $seen", listOf(red, none, blue, none) in frames)
                    assertTrue("$move: never both pages in one place: $seen", frames.none { it[1] == red && it[2] == blue })
                }

                compose.runOnIdle { startRect = box; state = "folder" }
                moveShowsOnePageInEachPlace("opening")
                compose.runOnIdle { startRect = null; state = "parent" }
                moveShowsOnePageInEachPlace("Back")
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /** Row 477: the tapped folder's icon flies to the header and back; it may not blink away in any frame. */
    @Test fun aFlyingElementIsThereInEveryFrame() {
        animations("1") {
            var state by mutableStateOf("parent")
            var startRect by mutableStateOf<Rect?>(null)
            compose.mainClock.autoAdvance = false
            try {
                compose.setContent {
                    BeaconTheme(dark = true) {
                        BeaconScene(Modifier.fillMaxSize().background(Color.Black)) {
                            BeaconSceneSwitch(
                                targetState = state,
                                modifier = Modifier.fillMaxSize(),
                                direction = { from, to -> if (from == "parent" && to == "folder") 1 else -1 },
                                startRect = startRect,
                            ) { current ->
                                Box(Modifier.fillMaxSize()) {
                                    Box(Modifier.align(if (current == "parent") Alignment.Center else Alignment.TopStart)
                                        .size(if (current == "parent") 64.dp else 40.dp).beaconShared("icon").background(Color.Green))
                                }
                            }
                        }
                    }
                }
                compose.mainClock.advanceTimeByFrame()
                val root = compose.onRoot().fetchSemanticsNode().size
                fun framesWithoutIt() = (1..40).filter {
                    compose.mainClock.advanceTimeBy(16)
                    val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                    (0 until bitmap.height step 12).none { y -> (0 until bitmap.width step 12).any { x -> bitmap.getPixel(x, y) == Color.Green.toArgb() } }
                }
                compose.runOnIdle { startRect = Rect(root.width * .4f, root.height * .4f, root.width * .6f, root.height * .6f); state = "folder" }
                assertEquals("Frames without it while opening", emptyList<Int>(), framesWithoutIt())
                compose.runOnIdle { startRect = null; state = "parent" }
                assertEquals("Frames without it during Back", emptyList<Int>(), framesWithoutIt())
                // Row 475: the same with no tapped box, where the page wipes in from the side.
                compose.runOnIdle { state = "folder" }
                assertEquals("Frames without it in the side move", emptyList<Int>(), framesWithoutIt())
                compose.runOnIdle { state = "parent" }
                assertEquals("Frames without it in the side move back", emptyList<Int>(), framesWithoutIt())
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /** Row 475: a chat switch. One page is alive, the last one goes as a picture, and there is never a second picture. */
    @Test fun aPageTurnWipesThePictureOfTheLastPageAway() {
        animations("1") {
            val colors = mapOf("red" to Color.Red, "blue" to Color.Blue, "green" to Color.Green)
            fun argb(name: String) = colors.getValue(name).toArgb()
            var page by mutableStateOf("red")
            var keep by mutableStateOf(true)
            var direction by mutableStateOf(LayoutDirection.Ltr)
            var alive = 0
            var mostAlive = 0
            compose.mainClock.autoAdvance = false
            try {
                compose.setContent {
                    BeaconTheme(dark = true) {
                        CompositionLocalProvider(LocalLayoutDirection provides direction) {
                            Box(Modifier.fillMaxSize().background(Color.Black).beaconPageTurn(page, keep)) {
                                key(page) {
                                    DisposableEffect(Unit) { alive++; mostAlive = maxOf(mostAlive, alive); onDispose { alive-- } }
                                    Box(Modifier.fillMaxSize().graphicsLayer {}.background(colors.getValue(page)))
                                }
                            }
                        }
                    }
                }
                compose.mainClock.advanceTimeByFrame()
                fun frames(count: Int = 40) = (1..count).map {
                    compose.mainClock.advanceTimeByFrame()
                    val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                    bitmap.getPixel(bitmap.width / 10, bitmap.height / 2) to bitmap.getPixel(bitmap.width * 9 / 10, bitmap.height / 2)
                }

                compose.runOnIdle { page = "blue" }
                val forward = frames()
                assertTrue("the new page comes from the start while the old one still shows: $forward", argb("blue") to argb("red") in forward)
                assertEquals("only the new page is left", argb("blue") to argb("blue"), forward.last())

                compose.runOnIdle { direction = LayoutDirection.Rtl }
                frames(2)
                compose.runOnIdle { page = "red" }
                assertTrue("mirrored from right to left", argb("blue") to argb("red") in frames())

                compose.runOnIdle { direction = LayoutDirection.Ltr; page = "blue" }
                frames(4)
                compose.runOnIdle { page = "green" }
                val quick = frames()
                assertTrue("a second switch drops the first picture: $quick", quick.none { it.first == argb("red") || it.second == argb("red") })
                assertEquals("the newest page stays", argb("green") to argb("green"), quick.last())

                compose.runOnIdle { keep = false }
                frames(2)
                compose.runOnIdle { page = "red"; keep = true }
                val unkept = frames()
                assertTrue("a page not to be kept leaves at once: $unkept", unkept.none { it.first != it.second })
                assertEquals(argb("red") to argb("red"), unkept.last())
                assertEquals("never two pages alive", 1, mostAlive)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    @Test fun outgoingSceneKeepsItsCompositionDuringTheWipe() {
        animations("1") {
            var state by mutableStateOf("source")
            val entries = java.util.concurrent.ConcurrentHashMap<String, Int>()
            compose.mainClock.autoAdvance = false
            try {
                compose.setContent {
                    BeaconTheme(dark = true) {
                        BeaconScene(Modifier.fillMaxSize()) {
                            BeaconSceneSwitch(state, Modifier.fillMaxSize()) { current ->
                                DisposableEffect(current) {
                                    entries[current] = (entries[current] ?: 0) + 1
                                    onDispose { }
                                }
                                Box(Modifier.fillMaxSize())
                            }
                        }
                    }
                }
                compose.mainClock.advanceTimeByFrame()
                compose.runOnIdle { state = "destination" }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(96)
                assertEquals("the outgoing page stays composed", 1, entries["source"])
                assertEquals("the destination enters once", 1, entries["destination"])
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    /** Seen on the phone on 26 Dec: a settings page scrolled down stood at its top again after Home and back, and the page Voices was closed. */
    @Test fun aPageStaysAsItWasWhenMotionStopsAndStarts() = animations("1") {
        var moving by mutableStateOf(true)
        var page by mutableStateOf("voice")
        val built = java.util.concurrent.ConcurrentHashMap<String, Int>()
        compose.setContent {
            BeaconTheme(dark = true) {
                MotionTierProvider(moving) {
                    BeaconScene(Modifier.fillMaxSize()) {
                        BeaconSceneSwitch(page, Modifier.fillMaxSize(), immediate = true) { current ->
                            DisposableEffect(current) { built.merge(current, 1, Int::plus); onDispose { } }
                            Text(current)
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { moving = false }
        compose.waitForIdle()
        compose.runOnIdle { moving = true }
        compose.waitForIdle()
        assertEquals("leaving the app built the page anew", 1, built["voice"])
        compose.runOnIdle { moving = false }
        compose.runOnIdle { page = "model" }
        compose.waitForIdle()
        compose.onAllNodesWithText("voice").assertCountEquals(0)
        compose.onAllNodesWithText("model").assertCountEquals(1)
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Test fun cachedListReentersWhileTheComposerExpands() = animations("1") {
        var stage by mutableStateOf("chat")
        compose.setContent {
            BeaconTheme(dark = true) {
                BeaconScene {
                    val list = rememberLazyListState(cacheWindow = transcriptCacheWindow())
                    Column(Modifier.requiredSize(240.dp)) {
                        BeaconSceneSwitch(stage, Modifier.weight(1f)) { current ->
                            if (current == "call") Box(Modifier.fillMaxSize())
                            else LazyColumn(Modifier.fillMaxSize().testTag("transcript"), state = list) {
                                items(20) { Box(Modifier.size(48.dp)) }
                            }
                        }
                        AnimatedVisibility(stage == "view", enter = expandVertically(tween(180))) {
                            Box(Modifier.size(96.dp))
                        }
                    }
                }
            }
        }
        val transcript = compose.onNodeWithTag("transcript")
        transcript.assertHeightIsEqualTo(240.dp)
        compose.runOnIdle { stage = "call" }
        compose.waitForIdle()
        transcript.assertDoesNotExist()
        // The hoisted cache still knows five rows. Only three fit beside the expanded composer.
        compose.runOnIdle { stage = "view" }
        compose.waitForIdle()
        transcript.assertHeightIsEqualTo(144.dp)
    }

    /** 475 p2: a predictive back gesture scrubs the scene kit, cancel restores it, and release commits to the previous scene. */
    @Test fun predictiveBackScrubsHalfwayThenCancelsAndCommits() {
        animations("1") {
            var state by mutableStateOf("source")
            compose.setContent {
                BeaconTheme(dark = true) {
                    BeaconScene(Modifier.fillMaxSize()) {
                        BeaconSceneSwitch(
                            targetState = state,
                            modifier = Modifier.fillMaxSize(),
                            direction = { from, to -> if (from == "source" && to == "destination") 1 else -1 },
                            back = { state = "source" },
                        ) { current ->
                            Box(Modifier.fillMaxSize().background(if (current == "source") Color.Red else Color.Blue))
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.runOnIdle { state = "destination" }
            compose.waitForIdle()
            assertEquals("the pooled emulator runs the scene kit at Full", MotionTier.Full, deviceMotionTier())

            val dispatcher = compose.activity.onBackPressedDispatcher
            fun event(progress: Float) = BackEventCompat(0f, 400f, progress, BackEventCompat.EDGE_LEFT)
            fun sidePixels(): Pair<Int, Int> {
                val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                return bitmap.getPixel(bitmap.width / 10, bitmap.height / 2) to
                    bitmap.getPixel(bitmap.width * 9 / 10, bitmap.height / 2)
            }

            compose.runOnIdle { dispatcher.dispatchOnBackStarted(event(0f)) }
            compose.runOnIdle { dispatcher.dispatchOnBackProgressed(event(0.5f)) }
            compose.waitForIdle()
            val (left, right) = sidePixels()
            assertEquals("the scene stays on the destination while the finger holds", "destination", state)
            assertEquals("back scrub shows the destination on the leading side at half", Color.Blue.toArgb(), left)
            assertEquals("back scrub shows the returning scene on the trailing side at half", Color.Red.toArgb(), right)

            compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            compose.waitForIdle()
            repeat(8) { compose.mainClock.advanceTimeByFrame() }
            compose.waitForIdle()
            val (cancelLeft, cancelRight) = sidePixels()
            assertEquals("cancel keeps the scene", "destination", state)
            assertEquals("cancel snaps the leading side back to the destination", Color.Blue.toArgb(), cancelLeft)
            assertEquals("cancel snaps the trailing side back to the destination", Color.Blue.toArgb(), cancelRight)

            compose.runOnIdle { dispatcher.dispatchOnBackStarted(event(0f)) }
            compose.runOnIdle { dispatcher.dispatchOnBackProgressed(event(0.5f)) }
            compose.waitForIdle()
            val (heldLeft, heldRight) = sidePixels()
            assertEquals(Color.Blue.toArgb(), heldLeft)
            assertEquals(Color.Red.toArgb(), heldRight)
            compose.runOnIdle { dispatcher.onBackPressed() }
            compose.waitUntil(5_000) { state == "source" }
            compose.waitForIdle()
            val (commitLeft, commitRight) = sidePixels()
            assertEquals("the committed back lands on the returning scene", Color.Red.toArgb(), commitLeft)
            assertEquals(Color.Red.toArgb(), commitRight)
        }
    }

    /** 475 p2: system Back has no progress events, so it commits the previous scene at once. */
    @Test fun systemBackCommitsWithoutAScrub() {
        animations("1") {
            var state by mutableStateOf("source")
            compose.setContent {
                BeaconTheme(dark = true) {
                    BeaconScene(Modifier.fillMaxSize()) {
                        BeaconSceneSwitch(
                            targetState = state,
                            modifier = Modifier.fillMaxSize(),
                            direction = { from, to -> if (from == "source" && to == "destination") 1 else -1 },
                            back = { state = "source" },
                        ) { current ->
                            Box(Modifier.fillMaxSize().background(if (current == "source") Color.Red else Color.Blue))
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.runOnIdle { state = "destination" }
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                repeat(8) { compose.mainClock.advanceTimeByFrame() }
                compose.waitForIdle()
                assertEquals("system Back commits the scene", "source", state)
                val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                val left = bitmap.getPixel(bitmap.width / 10, bitmap.height / 2)
                val right = bitmap.getPixel(bitmap.width * 9 / 10, bitmap.height / 2)
                assertEquals("system Back shows the source scene at once", Color.Red.toArgb(), left)
                assertEquals("system Back shows the source scene at once", Color.Red.toArgb(), right)
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    private fun deviceMotionTier(): MotionTier {
        val power = compose.activity.getSystemService(android.os.PowerManager::class.java)
        val activityManager = compose.activity.getSystemService(android.app.ActivityManager::class.java)
        val thermal = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q &&
            power.currentThermalStatus >= android.os.PowerManager.THERMAL_STATUS_MODERATE
        return motionTierFor(true, batterySaver = power.isPowerSaveMode, thermalModerate = thermal, lowRamDevice = activityManager.isLowRamDevice)
    }

    /** 475 p2: with no previous scene on the trail, Back falls through to the caller instead of being swallowed. */
    @Test fun firstSceneBackFallsThroughToTheUnderlyingHandler() {
        animations("1") {
            var backCalls by mutableIntStateOf(0)
            var underCalls by mutableIntStateOf(0)
            val under = object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() { underCalls++ }
            }
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                compose.activity.onBackPressedDispatcher.addCallback(compose.activity, under)
            }
            try {
                compose.setContent {
                    BeaconTheme(dark = true) {
                        BeaconScene(Modifier.fillMaxSize()) {
                            BeaconSceneSwitch(
                                targetState = "first",
                                modifier = Modifier.fillMaxSize(),
                                back = { backCalls++ },
                            ) { Box(Modifier.fillMaxSize()) }
                        }
                    }
                }
                compose.waitForIdle()
                compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
                compose.waitForIdle()
                assertEquals("Back at the first scene reaches the handler underneath", 1, underCalls)
                assertEquals("the kit back callback stays idle at the first scene", 0, backCalls)
            } finally {
                InstrumentationRegistry.getInstrumentation().runOnMainSync { under.remove() }
            }
        }
    }

    /** 475 p2: a second move during the first must retarget to the new scene and never show the first one again. */
    @Test fun aSecondMoveDuringTheFirstLandsOnCWithoutShowingAAgain() {
        animations("1") {
            var state by mutableStateOf("a")
            compose.setContent {
                BeaconTheme(dark = true) {
                    BeaconScene(Modifier.fillMaxSize()) {
                        BeaconSceneSwitch(targetState = state, modifier = Modifier.fillMaxSize()) { current ->
                            Box(
                                Modifier.fillMaxSize().background(
                                    when (current) {
                                        "a" -> Color.Red
                                        "b" -> Color.Green
                                        else -> Color.Blue
                                    },
                                ),
                            )
                        }
                    }
                }
            }
            compose.waitForIdle()
            compose.mainClock.autoAdvance = false
            try {
                compose.runOnIdle { state = "b" }
                compose.mainClock.advanceTimeByFrame()
                compose.mainClock.advanceTimeBy(100)
                compose.runOnIdle { state = "c" }
                val frames = ArrayList<String>()
                var sawA = -1
                repeat(24) { frame ->
                    compose.mainClock.advanceTimeByFrame()
                    compose.waitForIdle()
                    val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
                    val pixels = listOf(bitmap.width / 50, bitmap.width / 10, bitmap.width / 2, bitmap.width * 9 / 10, bitmap.width * 49 / 50)
                        .map { x -> bitmap.getPixel(x, bitmap.height / 2) }
                    if (sawA < 0 && pixels.any(::isSceneRed)) sawA = frame
                    frames += "$frame:" + pixels.joinToString("/") { Integer.toHexString(it) }
                }
                assertTrue("the first scene showed again after the switch to C (first frame $sawA): $frames", sawA < 0)
                compose.mainClock.autoAdvance = true
                compose.waitForIdle()
                val settled = compose.onRoot().captureToImage().asAndroidBitmap()
                listOf(settled.width / 50, settled.width / 10, settled.width / 2, settled.width * 9 / 10, settled.width * 49 / 50).forEach { x ->
                    assertEquals("the second move lands on C", Color.Blue.toArgb(), settled.getPixel(x, settled.height / 2))
                }
            } finally {
                compose.mainClock.autoAdvance = true
            }
        }
    }

    private fun isSceneRed(color: Int): Boolean {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return r >= 180 && g <= 80 && b <= 80
    }

    @After fun clean() {
        runCatching { compose.mainClock.autoAdvance = true }
    }
}
