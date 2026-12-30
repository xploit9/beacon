package dev.hermes.android.ui

import android.graphics.Bitmap
import android.graphics.Color
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.OnBackPressedDispatcher
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconRoot
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.catalogFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.openSyntheticScreens
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.Before
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/** Row 117: predictive back follows swipe, cancel and commit on More pages, drawer and sheets, with RTL and Still rules. */
class PredictiveBackUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private var priorScale: String? = null

    @Before fun forceMotionOn() {
        priorScale = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale 1")
    }

    @After fun restoreMotion() {
        val prior = priorScale
        shell(if (prior.isNullOrBlank() || prior == "null") "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
    }

    /** Wide enough for the drawer: a folded phone has the list as a page (row 147). */
    private val UNFOLDED = 640f

    @Composable
    private fun Frame(rtl: Boolean = false, width: Float = 360f, content: @Composable () -> Unit) {
        CompositionLocalProvider(
            LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
            LocalWindowInfo provides testWindowInfo(width, 740f),
        ) {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Box(Modifier.wrapContentSize(Alignment.TopStart, unbounded = true).requiredSize(width.dp, 740.dp)) { content() }
                }
            }
        }
    }

    private fun morePage(vm: BeaconViewModel, page: String) {
        vm.appFlow.value = vm.appFlow.value.copy(
            origin = "https://gaps.example.com", owner = "synthetic-owner", profile = "default",
            authenticated = true, connected = false, loading = false, restoringSession = false,
            setupWizard = false, setupComplete = true, tab = "More", morePage = page, showSessions = false,
        )
    }

    private fun backEvent(progress: Float) = BackEventCompat(0f, 400f, progress, BackEventCompat.EDGE_LEFT)

    private fun start(dispatcher: OnBackPressedDispatcher, progress: Float = 0f) =
        compose.runOnIdle { dispatcher.dispatchOnBackStarted(backEvent(progress)) }

    private fun progress(dispatcher: OnBackPressedDispatcher, value: Float) =
        compose.runOnIdle { dispatcher.dispatchOnBackProgressed(backEvent(value)) }

    @Test fun morePageFollowsTheSwipeAndHonorsCancelAndCommit() = withClientlessVm(compose) { vm ->
        morePage(vm, "Connection")
        compose.setContent { Frame { MoreScreen(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-connection-page").fetchSemanticsNodes().isNotEmpty() }
        val dispatcher = compose.activity.onBackPressedDispatcher
        val before = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot()

        start(dispatcher)
        compose.waitForIdle()
        progress(dispatcher, 0.5f)
        compose.waitForIdle()
        val swiping = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot()
        assertEquals("the page follows the swipe toward the end edge", 180f, (swiping.left - before.left).value, 2f)
        assertEquals("a swipe in progress keeps the page", "Connection", vm.ui.value.morePage)

        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        compose.waitUntil(5_000) { abs((compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot().left - before.left).value) < 1f }
        assertEquals("cancel keeps the page", "Connection", vm.ui.value.morePage)

        start(dispatcher)
        compose.waitForIdle()
        progress(dispatcher, 0.5f)
        compose.waitForIdle()
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitUntil(5_000) { vm.ui.value.morePage.isBlank() }
        compose.waitForIdle()
        assertEquals("commit returns to the Settings hub", "More", vm.ui.value.tab)
        compose.onNodeWithTag("settings-connection-page").assertDoesNotExist()
    }

    /** Only every 9th row, the ones [distance] reads: ten whole unfolded screens do not fit in the app's memory. */
    private class Picture(bitmap: Bitmap) {
        val width = bitmap.width
        val rows = (bitmap.height + 8) / 9
        val pixels = IntArray(width * rows).also { for (row in 0 until rows) bitmap.getPixels(it, row * width, width, 0, row * 9, width, 1) }
    }
    /** How much of [frame] differs from [rest], the same page standing still, wherever its entry has it within 24 dp: 0 = the same picture. */
    private fun distance(frame: Picture, rest: Picture): Float {
        fun gap(a: Int, b: Int) = abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))
        val reach = (24 * compose.density.density).toInt() + 2
        val points = (0 until frame.rows).flatMap { y -> (reach until frame.width - reach step 7).map { x -> y * frame.width + x } }
        return (-reach..reach).minOf { shift -> points.count { gap(frame.pixels[it], rest.pixels[it + shift]) > 40 } } / points.size.toFloat()
    }

    /** The page the finger carried away must not stand in its place again before Settings shows. */
    @Test fun aPageSwipedAwayNeverComesBackForAMoment() = withClientlessVm(compose) { vm ->
        morePage(vm, "")
        compose.setContent { Frame { MoreScreen(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-search").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        fun picture() = Picture(compose.onRoot().captureToImage().asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false))
        val hub = picture()
        compose.runOnIdle { morePage(vm, "Connection") }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-connection-page").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle(); compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle()
        val page = picture()
        assertTrue("the two pages must differ for this check to mean anything", distance(page, hub) > .02f)
        val dispatcher = compose.activity.onBackPressedDispatcher
        start(dispatcher); compose.waitForIdle()
        progress(dispatcher, .8f); compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { dispatcher.onBackPressed() }
        val seen = (1..8).map { compose.mainClock.advanceTimeByFrame(); picture() }.map { distance(it, page) to distance(it, hub) }
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        assertEquals("", vm.ui.value.morePage)
        assertTrue("Settings shows after the swipe: $seen", seen.last().let { it.second < it.first })
        assertTrue("the swiped page stood there again (to the page, to Settings): $seen", seen.none { it.first < .01f && it.first < it.second })
    }

    @Test fun voiceKeyFollowsBackAndReturnsToVoiceHome() = withClientlessVm(compose) { vm ->
        morePage(vm, "Beacon")
        vm.setVoicePage("key")
        compose.setContent { Frame { MoreScreen(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-voice-page").fetchSemanticsNodes().isNotEmpty() }
        val dispatcher = compose.activity.onBackPressedDispatcher
        val before = compose.onNodeWithTag("settings-voice-page").getUnclippedBoundsInRoot()
        start(dispatcher)
        progress(dispatcher, .5f)
        compose.waitForIdle()
        assertEquals(180f, (compose.onNodeWithTag("settings-voice-page").getUnclippedBoundsInRoot().left - before.left).value, 2f)
        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        compose.waitUntil(5_000) { abs((compose.onNodeWithTag("settings-voice-page").getUnclippedBoundsInRoot().left - before.left).value) < 1f }
        assertEquals("key", vm.voicePage.value)
        start(dispatcher)
        progress(dispatcher, .5f)
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitUntil(5_000) { vm.voicePage.value == "home" }
        assertEquals("Beacon", vm.ui.value.morePage)
    }

    @Test fun returningFromVoiceKeyEntersFromTheStartEdge() = withClientlessVm(compose) { vm ->
        morePage(vm, "Beacon")
        compose.setContent { Frame { MoreScreen(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-voice-page").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.setVoicePage("key") }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { vm.setVoicePage("home") }
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val entering = compose.onNodeWithTag("settings-voice-page").getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(500)
            compose.waitForIdle()
            val settled = compose.onNodeWithTag("settings-voice-page").getUnclippedBoundsInRoot()
            assertEquals(-24f, (entering.left - settled.left).value, 4f)
        } finally { compose.mainClock.autoAdvance = true }
    }

    @Test fun morePageMeetsTheEndEdgeInRtl() = withClientlessVm(compose) { vm ->
        morePage(vm, "Connection")
        compose.setContent { Frame(rtl = true) { MoreScreen(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-connection-page").fetchSemanticsNodes().isNotEmpty() }
        val dispatcher = compose.activity.onBackPressedDispatcher
        val before = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot()

        start(dispatcher)
        compose.waitForIdle()
        progress(dispatcher, 0.5f)
        compose.waitForIdle()
        val swiping = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot()
        assertEquals("RTL swipe moves toward the end edge", -180f, (swiping.left - before.left).value, 2f)

        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        compose.waitUntil(5_000) { abs((compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot().left - before.left).value) < 1f }
    }

    @Test fun deeperPagesArriveFromTheEndAndBackFromTheStart() = withClientlessVm(compose) { vm ->
        morePage(vm, "")
        compose.setContent { Frame { MoreScreen(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-overview").fetchSemanticsNodes().isNotEmpty() }
        checkEntryDirections(vm, rtl = false)
    }

    @Test fun pageEntriesFlipForRtl() = withClientlessVm(compose) { vm ->
        morePage(vm, "")
        compose.setContent { Frame(rtl = true) { MoreScreen(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-overview").fetchSemanticsNodes().isNotEmpty() }
        checkEntryDirections(vm, rtl = true)
    }

    private fun checkEntryDirections(vm: BeaconViewModel, rtl: Boolean) {
        compose.mainClock.autoAdvance = false
        try {
            vm.appFlow.value = vm.appFlow.value.copy(morePage = "Connection")
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val deeperEntering = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(500)
            compose.waitForIdle()
            val deeperSettled = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot()
            assertEquals(if (rtl) -24f else 24f, (deeperEntering.left - deeperSettled.left).value, 4f)

            vm.appFlow.value = vm.appFlow.value.copy(morePage = "")
            compose.waitForIdle()
            compose.mainClock.advanceTimeByFrame()
            compose.waitForIdle()
            val backEntering = compose.onNodeWithTag("settings-overview").getUnclippedBoundsInRoot()
            compose.mainClock.advanceTimeBy(500)
            compose.waitForIdle()
            val backSettled = compose.onNodeWithTag("settings-overview").getUnclippedBoundsInRoot()
            assertEquals(if (rtl) 24f else -24f, (backEntering.left - backSettled.left).value, 4f)
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun drawerFollowsPredictiveBackAndHonorsCancelAndCommit() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("predictive-drawer", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(
                setupWizard = false, setupComplete = true, initialChatReady = true,
                tab = "Chat", showSessions = true, restoringSession = false, launchRestore = false,
            )
        }
        compose.setContent { Frame(width = UNFOLDED) { BeaconRoot(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("navigation-menu").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
        val dispatcher = compose.activity.onBackPressedDispatcher
        val before = compose.onNodeWithTag("navigation-menu").getUnclippedBoundsInRoot()

        start(dispatcher)
        compose.waitForIdle()
        progress(dispatcher, 0.5f)
        compose.waitForIdle()
        val swiping = compose.onNodeWithTag("navigation-menu").getUnclippedBoundsInRoot()
        assertTrue("the real drawer follows Back progress", abs(swiping.left.value - before.left.value) > .5f || abs((swiping.right - swiping.left).value - (before.right - before.left).value) > .5f)
        assertTrue("a swipe in progress keeps the drawer", vm.ui.value.showSessions)

        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        compose.waitForIdle()
        assertTrue("cancel keeps the drawer open", vm.ui.value.showSessions)
        compose.onNodeWithTag("navigation-menu").assertIsDisplayed()

        start(dispatcher)
        compose.waitForIdle()
        progress(dispatcher, 0.8f)
        compose.waitForIdle()
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitUntil(5_000) { !vm.ui.value.showSessions }
        compose.waitForIdle()
        compose.onNodeWithTag("navigation-menu").assertIsNotDisplayed()
    }

    /** Row 117: Schedules/Kanban, Files and Projects follow the swipe as the Settings pages do. */
    @Test fun schedulesFilesAndProjectsFollowTheSwipe() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("predictive-pages", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(
                setupWizard = false, setupComplete = true, initialChatReady = true,
                tab = "Tasks", showSessions = false, restoringSession = false, launchRestore = false,
            )
        }
        compose.setContent { Frame { BeaconRoot(vm) } }
        val dispatcher = compose.activity.onBackPressedDispatcher
        fun body() = compose.onNodeWithTag("beacon-tab-body").getUnclippedBoundsInRoot()
        for (tab in listOf("Tasks", "Spaces", "Projects")) {
            compose.runOnIdle { vm.appFlow.value = vm.appFlow.value.copy(tab = tab, showSessions = false) }
            compose.waitForIdle()
            val before = body()
            start(dispatcher); compose.waitForIdle()
            progress(dispatcher, .5f); compose.waitForIdle()
            assertEquals("$tab follows the swipe", 180f, (body().left - before.left).value, 2f)
            assertEquals("a swipe in progress keeps $tab", tab, vm.ui.value.tab)
            compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            compose.waitUntil(5_000) { abs((body().left - before.left).value) < 1f }
            start(dispatcher); compose.waitForIdle()
            progress(dispatcher, .5f); compose.waitForIdle()
            compose.runOnIdle { dispatcher.onBackPressed() }
            compose.waitUntil(5_000) { vm.ui.value.tab == "Chat" }
            compose.waitForIdle()
            // Folded, the next page is the list itself (row 147).
            compose.onNodeWithTag("navigation-menu").assertIsDisplayed()
            assertEquals("$tab: the next page stands at rest", before.left.value, compose.onNodeWithTag("home-list").getUnclippedBoundsInRoot().left.value, 1f)
        }
    }

    @Test fun filesOpenedFromSettingsFollowsTheSwipe() = withClientlessVm(compose) { vm ->
        morePage(vm, "Files")
        compose.setContent { Frame { MoreScreen(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("files-back").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val dispatcher = compose.activity.onBackPressedDispatcher
        fun arrow() = compose.onNodeWithTag("files-back").getUnclippedBoundsInRoot()
        val before = arrow()
        start(dispatcher); compose.waitForIdle()
        progress(dispatcher, .5f); compose.waitForIdle()
        assertEquals("Files follows the swipe", 180f, (arrow().left - before.left).value, 2f)
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitUntil(5_000) { vm.ui.value.morePage.isBlank() }
    }

    @Test fun stillSkipsMotionButStillNavigatesBack() {
        shell("settings put global animator_duration_scale 0")
        withClientlessVm(compose) { vm ->
            morePage(vm, "Connection")
            compose.setContent { Frame { MoreScreen(vm) } }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-connection-page").fetchSemanticsNodes().isNotEmpty() }
            val dispatcher = compose.activity.onBackPressedDispatcher
            val before = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot()
            start(dispatcher)
            compose.waitForIdle()
            progress(dispatcher, 0.5f)
            compose.waitForIdle()
            val still = compose.onNodeWithTag("settings-connection-page").getUnclippedBoundsInRoot()
            assertEquals("Still skips the predictive page offset", before.left.value, still.left.value, 0.5f)
            compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
            compose.waitForIdle()
            assertEquals("Still keeps the page on cancel", "Connection", vm.ui.value.morePage)
            compose.runOnIdle { dispatcher.onBackPressed() }
            compose.waitUntil(5_000) { vm.ui.value.morePage.isBlank() }
        }
    }

    @Test fun stillDrawerDoesNotMoveButClosesOnBack() {
        shell("settings put global animator_duration_scale 0")
        withClientlessVm(compose) { vm ->
            vm.openSyntheticChat("predictive-still-drawer", scoped = true)
            vm.appFlow.value = vm.appFlow.value.copy(setupWizard = false, setupComplete = true, initialChatReady = true,
                tab = "Chat", showSessions = true, restoringSession = false, launchRestore = false)
            compose.setContent { Frame(width = UNFOLDED) { BeaconRoot(vm) } }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("navigation-menu").fetchSemanticsNodes().isNotEmpty() }
            val before = compose.onNodeWithTag("navigation-menu").getUnclippedBoundsInRoot()
            val dispatcher = compose.activity.onBackPressedDispatcher
            start(dispatcher)
            progress(dispatcher, .5f)
            compose.waitForIdle()
            val swiping = compose.onNodeWithTag("navigation-menu").getUnclippedBoundsInRoot()
            assertEquals(before.left.value, swiping.left.value, .5f)
            assertEquals((before.right - before.left).value, (swiping.right - swiping.left).value, .5f)
            compose.runOnIdle { dispatcher.onBackPressed() }
            compose.waitUntil(5_000) { !vm.ui.value.showSessions }
        }
    }

    @Test fun glassModelPickerSheetFollowsPredictiveBackAndHonorsCancelAndCommit() = withClientlessVm(compose) { vm ->
        vm.openSyntheticScreens()
        vm.openSyntheticChat("predictive-glass-sheet", scoped = true)
        vm.catalogFlow.value = "Model & provider"
        val dismissed = AtomicInteger(0)
        var shown by mutableStateOf(true)
        compose.setContent {
            Frame {
                if (shown) GlassModelPickerSheet(vm) {
                    dismissed.incrementAndGet()
                    shown = false
                }
            }
        }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val dispatcher = compose.activity.onBackPressedDispatcher
        val before = compose.onNodeWithTag("glass-model-sheet").getUnclippedBoundsInRoot()

        start(dispatcher)
        compose.waitForIdle()
        progress(dispatcher, 0.5f)
        compose.waitForIdle()
        val swiping = compose.onNodeWithTag("glass-model-sheet").getUnclippedBoundsInRoot()
        assertTrue("the sheet follows the swipe down", swiping.top.value - before.top.value >= 120f)
        assertEquals("a swipe in progress keeps the sheet", 0, dismissed.get())

        compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
        compose.waitUntil(5_000) { abs((compose.onNodeWithTag("glass-model-sheet").getUnclippedBoundsInRoot().top - before.top).value) < 1f }
        assertEquals("cancel keeps the sheet", 0, dismissed.get())

        start(dispatcher)
        compose.waitForIdle()
        progress(dispatcher, 0.8f)
        compose.waitForIdle()
        compose.runOnIdle { dispatcher.onBackPressed() }
        compose.waitUntil(5_000) { dismissed.get() == 1 }
        compose.waitForIdle()
        compose.onNodeWithTag("glass-model-sheet").assertDoesNotExist()
    }

    /** Row 475: pulled down by Back and let go, the panel closes from where the finger left it; it does not stand up first. */
    @Test fun aPulledThroughBackClosesTheModelPanelFromWhereItIs() = withClientlessVm(compose) { vm ->
        vm.openSyntheticScreens()
        vm.openSyntheticChat("predictive-glass-pulled", scoped = true)
        vm.catalogFlow.value = "Model & provider"
        compose.setContent { Frame { GlassModelPickerSheet(vm, vm::closeCatalog) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val dispatcher = compose.activity.onBackPressedDispatcher
        start(dispatcher)
        progress(dispatcher, .4f)
        compose.waitForIdle()
        fun top() = compose.onNodeWithTag("glass-model-sheet").getUnclippedBoundsInRoot().top.value
        compose.mainClock.autoAdvance = false
        try {
            val tops = mutableListOf(top())
            compose.runOnIdle { dispatcher.onBackPressed() }
            for (frame in 1..60) {
                compose.mainClock.advanceTimeByFrame()
                if (compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isEmpty()) break
                tops += top()
            }
            compose.onNodeWithTag("glass-model-sheet").assertDoesNotExist()
            assertTrue("it closes in steps: $tops", tops.size > 5)
            assertTrue("its upper edge never goes up again: $tops", tops.zipWithNext().all { (a, b) -> b >= a - 1f })
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun glassModelPickerClosingSheetDoesNotConsumeBack() = withClientlessVm(compose) { vm ->
        vm.openSyntheticScreens()
        vm.openSyntheticChat("predictive-glass-closing", scoped = true)
        vm.catalogFlow.value = "Model & provider"
        val dismissed = AtomicInteger(0)
        val beneath = AtomicInteger(0)
        val under = object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { beneath.incrementAndGet() }
        }
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.addCallback(compose.activity, under) }
        compose.setContent { Frame { GlassModelPickerSheet(vm) { dismissed.incrementAndGet() } } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("glass-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        try {
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle { vm.closeCatalog() }
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(96)
            compose.onNodeWithTag("glass-model-sheet").assertExists()
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.mainClock.advanceTimeByFrame()
            compose.runOnIdle {
                assertEquals("the closing sheet must not be dismissed again", 0, dismissed.get())
                assertEquals("Back reaches the screen beneath the closing sheet", 1, beneath.get())
            }
            compose.mainClock.advanceTimeBy(1_000)
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("glass-model-sheet").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun nativeReasoningCatalogClosesOnSystemBack() = withClientlessVm(compose) { vm ->
        vm.openSyntheticScreens()
        vm.openSyntheticChat("predictive-native-sheet", scoped = true)
        vm.catalogFlow.value = "Reasoning"
        compose.setContent { Frame { NativeCatalog(vm) } }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("catalog-sheet").fetchSemanticsNodes().isNotEmpty() }
        shell("input keyevent KEYCODE_BACK")
        compose.waitUntil(5_000) { vm.catalog.value.isBlank() }
    }

    private fun shell(command: String): String =
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
            java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
        }
}
