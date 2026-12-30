package dev.hermes.android.ui

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import dev.hermes.android.ChatState
import dev.hermes.android.uiux.gaps.catalogFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.dataFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class GlassMotionUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val density get() = compose.activity.resources.displayMetrics.density

    private fun captureNow(name: String) {
        if (InstrumentationRegistry.getArguments().getString("shots") != "1") return
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val bitmap = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "No screenshot for $name" }
        val directory = java.io.File(requireNotNull(compose.activity.getExternalFilesDir(null)), "platform-b1-shots").apply { mkdirs() }
        val saved = java.io.File(directory, "$name.png").outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
        check(saved) { "Could not save $name" }
    }

    private fun width(tag: String): Float =
        compose.onNodeWithTag(tag).getBoundsInRoot().let { (it.right - it.left).value }

    private fun centerInPx(parentTag: String, child: SemanticsNodeInteraction): Offset {
        val parent = compose.onNodeWithTag(parentTag).getBoundsInRoot()
        val bounds = child.getBoundsInRoot()
        return Offset(
            (((bounds.left + bounds.right) / 2f - parent.left).value) * density,
            (((bounds.top + bounds.bottom) / 2f - parent.top).value) * density,
        )
    }

    /** How much of the red page shows at [at] of the screen: 0 under solid glass, 1 beside it. */
    private fun pageShare(at: Offset): Float {
        Thread.sleep(60) // the frame just made has to reach the screen before it is photographed
        val shot = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        val pixel = shot.copy(android.graphics.Bitmap.Config.ARGB_8888, false).getPixel(at.x.toInt(), at.y.toInt())
        return (android.graphics.Color.red(pixel) - maxOf(android.graphics.Color.green(pixel), android.graphics.Color.blue(pixel))) / 255f
    }

    /** A real finger, so the menu's own window decides what the tap does. */
    private fun fingerTap(at: Offset) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val down = android.os.SystemClock.uptimeMillis()
        for ((action, time) in listOf(android.view.MotionEvent.ACTION_DOWN to down, android.view.MotionEvent.ACTION_UP to down + 40)) {
            val event = android.view.MotionEvent.obtain(down, time, action, at.x, at.y, 0).apply { source = android.view.InputDevice.SOURCE_TOUCHSCREEN }
            instrumentation.uiAutomation.injectInputEvent(event, true)
            event.recycle()
        }
        instrumentation.waitForIdleSync()
    }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Row 475: a tap beside a menu fades it to nothing; a row's tap ends it before anything it opens is drawn; it is never see-through before. */
    @Test fun aMenuFadesOnlyWhenHeTapsBesideIt() {
        val expanded = mutableStateOf(false)
        val opened = mutableStateOf(false)
        try {
            compose.setContent {
                BeaconTheme(dark = true) {
                    Box(Modifier.fillMaxSize().background(Color.Red)) {
                        Box(Modifier.align(Alignment.Center)) {
                            Button({ expanded.value = true }, Modifier.testTag("menu-chip")) { Text("Open") }
                            GlassDropdownMenu(expanded.value, { expanded.value = false }) {
                                DropdownMenuItem({ Text("Synthetic action") }, { expanded.value = false; opened.value = true }, Modifier.testTag("menu-item"))
                            }
                        }
                        if (opened.value) Box(Modifier.testTag("opened-panel"))
                    }
                }
            }
            val chip = compose.onNodeWithTag("menu-chip").fetchSemanticsNode().let { it.positionOnScreen + Offset(it.size.width / 2f, it.size.height / 2f) }
            compose.mainClock.autoAdvance = false
            fingerTap(chip)
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            assertTrue("the chip opens the menu", shown("menu-item"))
            // Beside the row's words, on the bare card as it is drawn: it still grows, and its full width would reach past its edge.
            val card = compose.onNodeWithTag("menu-item").fetchSemanticsNode().let { it.positionOnScreen + Offset(it.boundsInWindow.width - 8f * density, it.boundsInWindow.height / 2f) }
            val opening = List(20) { pageShare(card).also { compose.mainClock.advanceTimeByFrame() } }
            // Android may take longer than the photograph to put the card's new window up: the bare page before it is no card yet.
            val solid = opening.dropWhile { it > .95f }
            assertTrue("the page through the card, frame by frame: $opening", solid.size >= 17 && solid.all { it < .05f })

            fingerTap(chip)
            val fade = mutableListOf<Float>()
            for (frame in 1..30) {
                compose.mainClock.advanceTimeByFrame()
                if (!shown("glass-menu-surface")) break
                assertTrue("no row is live while the card fades", !shown("menu-item"))
                fade += pageShare(card)
            }
            assertTrue("the menu is gone after its fade", !shown("glass-menu-surface"))
            assertTrue("a short fade, frame by frame: $fade", fade.size in 4..10 && fade.zipWithNext().all { (a, b) -> b >= a - .02f })
            assertTrue("it ends at nothing, not see-through and then cut: $fade", fade.last() > .75f)

            fingerTap(chip)
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            assertTrue("the chip opens it again", shown("menu-item"))
            compose.mainClock.advanceTimeBy(500)
            fingerTap(chip)
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            assertTrue("it is fading", shown("glass-menu-surface") && !shown("menu-item"))
            fingerTap(chip)
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            assertTrue("a tap on the chip opens it in the middle of its fade", shown("menu-item"))
            assertTrue("and it is solid at once", pageShare(card) < .05f)
            compose.mainClock.advanceTimeBy(500)

            compose.onNodeWithTag("menu-item").performClick()
            for (frame in 1..10) {
                compose.mainClock.advanceTimeByFrame()
                if (shown("opened-panel")) break
            }
            assertTrue("the row opened its panel", shown("opened-panel"))
            assertTrue("no menu in the frame where the panel first stands", !shown("glass-menu-surface"))
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** Row 475: stripes of the page stand behind the panel; none shows through it in any frame, coming or going, and it ends at no size. */
    @Test fun theModelPanelIsNeverSeeThroughAndGoesBackToNothing() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.chatFlow.value = ChatState()
            vm.dataFlow.value = mapOf("picker:models" to JSONObject().put("groups", JSONArray()))
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Box(Modifier.fillMaxSize().drawBehind {
                        val stripe = 6.dp.toPx()
                        for (i in 0..(size.width / stripe).toInt()) drawRect(if (i % 2 == 0) Color.White else Color.Black, Offset(i * stripe, 0f), Size(stripe, size.height))
                    }) { GlassModelPickerSheet(vm) {} }
                }
            }
        }
        /** The brightest less the darkest point of a line low on the panel, where it has no words; null while it is too small to tell. */
        fun stripes(): Int? {
            val box = compose.onNodeWithTag("glass-model-sheet").fetchSemanticsNode().boundsInWindow
            if (box.width < 80f * density) return null
            Thread.sleep(60)
            val shot = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()).copy(android.graphics.Bitmap.Config.ARGB_8888, false)
            val y = (box.top + box.height * .93f).toInt()
            val line = ((box.left + box.width * .2f).toInt()..(box.left + box.width * .8f).toInt()).map { android.graphics.Color.green(shot.getPixel(it, y)) }
            return line.max() - line.min()
        }
        // As it is drawn: getUnclippedBoundsInRoot has the size before the scale.
        fun panelWidth() = compose.onNodeWithTag("glass-model-sheet").fetchSemanticsNode().boundsInRoot.width
        try {
            compose.mainClock.autoAdvance = false
            fun catalog(kind: String) { compose.runOnIdle { vm.catalogFlow.value = kind }; compose.mainClock.advanceTimeByFrame() }
            catalog("Model & provider")
            val coming = (1..25).mapNotNull { compose.mainClock.advanceTimeByFrame(); stripes() }
            assertTrue("the page's stripes on the way in: $coming", coming.isNotEmpty() && coming.all { it < 24 })
            val full = panelWidth()
            catalog("")
            compose.mainClock.advanceTimeBy(1_000)
            catalog("Model & provider")
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            val cut = mutableListOf(panelWidth())
            catalog("")
            while (shown("glass-model-sheet") && cut.size < 60) { cut += panelWidth(); compose.mainClock.advanceTimeByFrame() }
            assertTrue("closed in the middle of its opening it goes back from there: $cut", cut.first() > full * .2f && cut.first() < full * .9f &&
                cut.zipWithNext().all { (a, b) -> kotlin.math.abs(a - b) < full * .2f } && cut.last() < full * .05f)
            catalog("Model & provider")
            compose.mainClock.advanceTimeBy(1_000)
            catalog("")
            repeat(4) { compose.mainClock.advanceTimeByFrame() }
            val half = panelWidth()
            assertTrue("it is on its way back: $half of $full", half < full * .9f && half > full * .1f)
            catalog("Model & provider")
            // It still closes in the frame the tap comes in: no more than any frame may move.
            assertEquals("it turns round from where it is", half, panelWidth(), full * .2f)
            compose.mainClock.advanceTimeBy(1_000)
            assertEquals("and stands again", full, panelWidth(), 1f)
            catalog("")
            val going = mutableListOf<Int>()
            var last = full
            for (frame in 1..60) {
                if (!shown("glass-model-sheet")) break
                last = panelWidth()
                stripes()?.let(going::add)
                compose.mainClock.advanceTimeByFrame()
            }
            assertTrue("the page's stripes on the way out: $going", going.all { it < 24 })
            assertTrue("it leaves at no size, not in one cut: $last of $full", !shown("glass-model-sheet") && last < full * .05f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun interruptingGlassModelPickerBlocksActionsAndRetargetsItsOuterSurface() = withClientlessVm(compose) { vm ->
        var dismissals = 0
        var behindClicks = 0
        try {
            compose.runOnIdle {
                vm.catalogFlow.value = "Model & provider"
                vm.chatFlow.value = ChatState()
                vm.dataFlow.value = mapOf("picker:models" to JSONObject().put("groups", JSONArray()))
            }
            compose.setContent {
                NativeLocalization("en") {
                    BeaconTheme(dark = false) {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.fillMaxSize()) {
                                Button(
                                    onClick = {},
                                    modifier = Modifier.align(Alignment.TopStart).testTag("live-before"),
                                ) { Text("Before") }
                                GlassModelPickerSheet(vm) { dismissals++ }
                                Button(
                                    onClick = { behindClicks++ },
                                    modifier = Modifier.align(Alignment.TopEnd).testTag("behind-action"),
                                ) { Text("Behind") }
                            }
                        }
                    }
                }
            }
            compose.mainClock.autoAdvance = false
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(1_000)
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val openWidth = width("glass-model-sheet")
            val close = compose.onNodeWithContentDescription("Close picker").assertExists().assertHasClickAction()
            val closeCenter = centerInPx("glass-model-sheet", close)
            compose.onNodeWithTag("glass-model-sheet").performTouchInput { click(closeCenter) }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals("the enabled close action fires while open", 1, dismissals) }
            compose.runOnIdle { dismissals = 0 }
            instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 0, 0))
            instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB, 0, 0))
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithContentDescription("Close picker").performSemanticsAction(SemanticsActions.RequestFocus)
            compose.onNodeWithContentDescription("Close picker").assertIsFocused()

            compose.runOnIdle { vm.catalogFlow.value = "" }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(48)
            val closingWidth = width("glass-model-sheet")
            assertTrue("the outer glass surface recedes: opening=$openWidth closing=$closingWidth",
                closingWidth > 0f && closingWidth < openWidth - 0.2f)
            captureNow("glass-picker-exit")
            compose.onNodeWithTag("glass-model-sheet").assertExists()
            compose.onNodeWithContentDescription("Close picker").assertDoesNotExist()
            instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 0, 0))
            instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB, 0, 0))
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("live-before").performSemanticsAction(SemanticsActions.RequestFocus)
            compose.onNodeWithTag("live-before").assertIsFocused()
            instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB, 0, 0))
            instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB, 0, 0))
            compose.onNodeWithTag("behind-action").assertIsFocused()
            instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0, 0))
            instrumentation.sendKeySync(KeyEvent(0L, 0L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 0, 0))
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle {
                assertEquals("the live control behind receives the key", 1, behindClicks)
                assertEquals("the dismissed close action cannot fire by key", 0, dismissals)
            }
            compose.onNodeWithTag("glass-model-sheet").performTouchInput { click(closeCenter) }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals("the dismissed close action cannot fire by touch", 0, dismissals) }

            val beforeReopen = width("glass-model-sheet")
            compose.runOnIdle { vm.catalogFlow.value = "Model & provider" }
            compose.mainClock.advanceTimeByFrame()
            val retargeted = width("glass-model-sheet")
            compose.onNodeWithContentDescription("Close picker").assertExists().assertHasClickAction()
            // It still carries its way back for a moment: one frame's step, never a jump.
            assertEquals("the panel turns round from where it is", beforeReopen, retargeted, openWidth * .15f)
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(192)
            val reopenedWidth = width("glass-model-sheet")
            assertTrue("the retargeted spring advances toward open: closing=$closingWidth reopened=$reopenedWidth",
                reopenedWidth > closingWidth + 0.2f)
            captureNow("glass-picker-retarget")
            compose.onNodeWithContentDescription("Close picker").assertExists().assertHasClickAction()
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithContentDescription("Close picker").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals("the close action works again after reopening", 1, dismissals); vm.catalogFlow.value = "" }
            compose.mainClock.advanceTimeBy(1_000)
            compose.onNodeWithTag("glass-model-sheet").assertDoesNotExist()
            compose.runOnIdle { vm.catalogFlow.value = "Model & provider" }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            assertTrue("the panel is still small", width("glass-model-sheet") < openWidth / 2)
            compose.onRoot().performTouchInput { click(Offset(centerX, height * .4f)) }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { assertEquals("the second tap of a double tap on its row does not close it", 1, dismissals) }
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    /** Row 481: the title and the section name are their own TalkBack stops, a tap on the panel does nothing, and only a tap outside closes it. */
    @Test fun theModelSheetKeepsItsOwnTalkBackStopsAndOnlyTheOutsideClosesIt() = withClientlessVm(compose) { vm ->
        var dismissals = 0
        compose.runOnIdle {
            vm.catalogFlow.value = "Model & provider"
            vm.chatFlow.value = ChatState()
            vm.dataFlow.value = mapOf("picker:models" to JSONObject().put("groups", JSONArray().put(JSONObject()
                .put("provider_id", "fixture").put("provider", "Fixture")
                .put("models", JSONArray().put(JSONObject().put("id", "synthetic-model").put("label", "Synthetic Model"))))))
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = false) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) { GlassModelPickerSheet(vm) { dismissals++ } }
                    }
                }
            }
        }
        compose.waitForIdle()
        val problems = mutableListOf<String>()
        fun probe(what: String, body: () -> Unit) {
            // The whole message, not just its first line: Compose puts why the touch was refused on the second.
            runCatching(body).onFailure { problems += "$what (${it.message?.replace('\n', ' ').orEmpty()})" }
        }
        // Halfway between the window top and the panel's own top: outside the panel, and a point the injection can always reach. Read here so a
        // failing panel tap above cannot hide the outside tap behind a missing node.
        val abovePx = with(compose.density) { compose.onNodeWithTag("glass-model-sheet").getUnclippedBoundsInRoot().top.toPx() } / 2f
        probe("the open sheet is one TalkBack pane") {
            assertEquals("Model & provider", compose.onNodeWithTag("catalog-sheet").fetchSemanticsNode()
                .config[androidx.compose.ui.semantics.SemanticsProperties.PaneTitle])
        }
        probe("the sheet title is its own TalkBack stop") {
            compose.onNodeWithText("Model & provider").assert(!hasClickAction())
        }
        probe("a section name is its own TalkBack stop") {
            compose.onNodeWithText("Fixture").assert(!hasClickAction())
        }
        probe("the panel is not a button") {
            compose.onNodeWithTag("glass-model-sheet").assert(!hasClickAction())
        }
        probe("a tap on the panel leaves the sheet open") {
            compose.onNodeWithText("Model & provider").performTouchInput { click(center) }
            compose.waitForIdle()
            assertTrue("the panel tap closed the sheet", dismissals == 0)
            compose.onNodeWithTag("glass-model-sheet").assertExists()
        }
        probe("a tap outside the panel closes the sheet") {
            val before = dismissals
            compose.onRoot().performTouchInput { click(Offset(centerX, abovePx)) }
            compose.waitUntil(2_000) { dismissals == before + 1 }
        }
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }

    /** Row 481: a finger moving in quarter-slop steps scrolls the model list; consuming every movement would cancel the drag. */
    @Test fun aSlowQuarterSlopDragScrollsTheModelsList() = withClientlessVm(compose) { vm ->
        val groups = JSONArray()
            .put(JSONObject().put("provider_id", "fixture").put("provider", "Fixture").put("models", JSONArray()
                .put(JSONObject().put("id", "synthetic-model").put("label", "Synthetic Model"))
                .put(JSONObject().put("id", "other-model").put("label", "Other Model"))))
        for (i in 1..8) groups.put(JSONObject().put("provider_id", "provider-$i").put("provider", "Provider $i")
            .put("models", JSONArray().put(JSONObject().put("id", "model-$i").put("label", "Model $i"))))
        compose.runOnIdle {
            vm.openSyntheticChat("models-drag", raw = JSONObject().put("model", "synthetic-model").put("model_provider", "fixture"), scoped = true)
            vm.dataFlow.value = mapOf("picker:models" to JSONObject().put("groups", groups))
            vm.catalogFlow.value = "Model & provider"
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = false) {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize()) { GlassModelPickerSheet(vm) {} }
                    }
                }
            }
        }
        compose.waitForIdle()
        val before = compose.onNodeWithTag("model:fixture:other-model").getBoundsInRoot().top
        compose.onNodeWithTag("models-list").performTouchInput {
            down(center)
            val step = viewConfiguration.touchSlop / 4f
            repeat(32) {
                moveBy(Offset(0f, -step))
                advanceEventTime(16)
            }
            up()
        }
        compose.waitForIdle()
        val after = compose.onNodeWithTag("model:fixture:other-model").getBoundsInRoot().top
        assertTrue("quarter-slop moves scroll the model list (before=$before after=$after)", after.value < before.value - 1f)
    }
}
