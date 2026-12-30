package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs

/**
 * Platform batch 2 (rows 57, 85, 321, 325 and 332) on a device: the kit working signals, the threshold colours of the meter,
 * the kit progress surfaces, the shared bottom-end create button, the real-item empty ghost and the skeleton's sheen. Every
 * assertion runs without capture mode; `-e shots=1` additionally writes the four-look PNGs under the app's external files
 * `platform-b2`, which the capture gate verifies.
 */
class PlatformBatch2DeviceTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "platform-b2").apply { mkdirs() } }
    private val shoot get() = InstrumentationRegistry.getArguments().getString("shots") == "1"

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f),
        Light("light", false, false, 1f),
        ArabicDark("ar", true, true, 1f),
        LargeLight("light-x13", false, false, 1.3f),
    }

    private val look = mutableStateOf(Look.Dark)
    private val expectedGold = AtomicInteger()
    private val expectedAmber = AtomicInteger()
    private val expectedRed = AtomicInteger()
    @Volatile private var directClicks = 0
    @Volatile private var botClicks = 0
    @Volatile private var spaceClicks = 0

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) {
        compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    private fun capture(name: String, still: Boolean = false) {
        if (!still) compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(250)
        if (!still) compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    /** The real glass theme, the phone's own language and the four looks, in a host the tests can tag and measure. */
    private fun setHost(still: Boolean = false, content: @Composable BoxScope.() -> Unit) {
        if (still) compose.mainClock.autoAdvance = false
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, current.scale),
                LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (current.arabic) "ar" else "en") {
                    BeaconTheme(dark = current.dark, skin = "default") {
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Box(Modifier.fillMaxSize().padding(16.dp).testTag("platform-b2-host"), content = content)
                        }
                    }
                }
            }
        }
        if (still) compose.mainClock.advanceTimeBy(64)
        awaitTag("platform-b2-host")
    }

    private fun captureLooks(name: String, still: Boolean = false) {
        if (!shoot) {
            if (still) compose.mainClock.autoAdvance = true
            return
        }
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            if (still) compose.mainClock.advanceTimeBy(320) else compose.waitForIdle()
            capture("$name-${next.key}", still)
        }
        if (still) compose.mainClock.autoAdvance = true
    }

    /** A theme host without a Compose rule clock wait, for the frame-counting probes. */
    private fun setFrameContent(content: @Composable () -> Unit) {
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                NativeLocalization("en") {
                    Surface(Modifier.fillMaxSize()) { content() }
                }
            }
        }
    }

    private fun frameHash(tag: String): Int {
        val bitmap = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()
        var hash = 1
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) hash = 31 * hash + bitmap.getPixel(x, y)
        bitmap.recycle()
        return hash
    }

    private fun distinctColors(tag: String): Int {
        val bitmap = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()
        val seen = HashSet<Int>()
        for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) seen += bitmap.getPixel(x, y)
        bitmap.recycle()
        return seen.size
    }

    private fun sampleMidPixel(tag: String): Int {
        val bitmap = compose.onNodeWithTag(tag, useUnmergedTree = true).captureToImage().asAndroidBitmap()
        val pixel = bitmap.getPixel(bitmap.width / 4, bitmap.height / 2)
        bitmap.recycle()
        return pixel
    }

    private fun assertColorNear(what: String, expected: Int, actual: Int) {
        val distance = maxOf(
            abs(android.graphics.Color.red(expected) - android.graphics.Color.red(actual)),
            abs(android.graphics.Color.green(expected) - android.graphics.Color.green(actual)),
            abs(android.graphics.Color.blue(expected) - android.graphics.Color.blue(actual)),
        )
        assertTrue("$what: expected #${Integer.toHexString(expected)} but read #${Integer.toHexString(actual)}", distance <= 12)
    }

    private fun assertThreadSemantics(tag: String, fraction: Float) {
        val config = compose.onNodeWithTag(tag).fetchSemanticsNode().config
        assertTrue("$tag exposes its progress", config.contains(SemanticsProperties.ProgressBarRangeInfo))
        val info = config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals("$tag value", fraction, info.current, .0001f)
        assertEquals("$tag range", 0f..1f, info.range)
    }

    /** Row 321: with no work, the gold thread has no progress and draws nothing at all, even on the Full tier. */
    @Test fun row321IdleGoldThreadDrawsNothing() {
        setHost {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                GoldThread(working = false, modifier = Modifier.width(200.dp), tier = MotionTier.Full, testTag = "idle-gold-thread")
            }
        }
        compose.waitForIdle()
        val node = compose.onNodeWithTag("idle-gold-thread").fetchSemanticsNode()
        assertFalse("an idle thread has no progress semantics", node.config.contains(SemanticsProperties.ProgressBarRangeInfo))
        assertEquals("an idle thread draws nothing over its background", 1, distinctColors("idle-gold-thread"))
    }

    /** Row 321: all four drawings render, carry real working semantics, and the idle thread stays blank. */
    @Test fun row321WorkingSignalsRenderAndLoopOnlyWhileWorking() {
        setHost(still = true) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    BeaconWorkingCore()
                    Text(uiText("Working"))
                    GoldThread(working = true, modifier = Modifier.width(150.dp), tier = MotionTier.Full, testTag = "working-gold-thread", label = uiText("Working"))
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TypingDots(working = true, tier = MotionTier.Full)
                    BeaconWorkingRing(28.dp, working = true, tier = MotionTier.Full)
                }
                Text(uiText("Idle"))
                GoldThread(working = false, modifier = Modifier.width(150.dp), tier = MotionTier.Full, testTag = "idle-gold-thread")
            }
        }
        listOf("working-core", "working-gold-thread", "typing-dots", "working-ring", "idle-gold-thread").forEach(::awaitTag)
        val gold = compose.onNodeWithTag("working-gold-thread").fetchSemanticsNode()
        assertTrue("a working thread exposes indeterminate progress", gold.config.contains(SemanticsProperties.ProgressBarRangeInfo))
        assertEquals(ProgressBarRangeInfo.Indeterminate, gold.config[SemanticsProperties.ProgressBarRangeInfo])
        assertTrue("a working thread reads its label", gold.config[SemanticsProperties.ContentDescription].contains("Working"))
        listOf("working-core", "typing-dots", "working-ring", "working-gold-thread").forEach { tag ->
            assertTrue("$tag draws more than a flat background", distinctColors(tag) > 1)
        }
        assertEquals("an idle thread draws nothing", 1, distinctColors("idle-gold-thread"))
        captureLooks("working", still = true)
    }

    /** Row 57: the settings refresh bar and a busy settings row use the kit's thread and dust core. */
    @Test fun row57ProgressAndRefreshSurfacesUseTheKitSignals() {
        setHost(still = true) {
            SettingsList(refreshing = true, testTag = "progress-settings") {
                item {
                    SettingsSection(title = uiText("Devices"), testTag = "progress-section") {
                        SettingsActionRow(label = uiText("Refresh devices"), onClick = {}, busy = true, testTag = "devices-busy")
                    }
                }
            }
        }
        listOf("progress-settings", "settings-refreshing", "devices-busy", "working-core").forEach(::awaitTag)
        val refresh = compose.onNodeWithTag("settings-refreshing").fetchSemanticsNode()
        assertTrue("the settings refresh exposes progress", refresh.config.contains(SemanticsProperties.ProgressBarRangeInfo))
        assertEquals(ProgressBarRangeInfo.Indeterminate, refresh.config[SemanticsProperties.ProgressBarRangeInfo])
        compose.onNodeWithTag("devices-busy").assertIsDisplayed()
        assertTrue("the refresh thread is drawn", distinctColors("settings-refreshing") > 1)
        assertTrue("the busy row draws the dust core", distinctColors("working-core") > 1)
        captureLooks("progress-surfaces", still = true)
    }

    /** Row 325: budgets turn amber and red; progress stays gold all the way to 95%. */
    @Test fun row325MeterThresholdsUseGoldAmberAndRed() {
        setHost {
            val hues = rememberBeaconHues()
            SideEffect {
                expectedGold.set(hues.ink(BeaconState.Working).toArgb())
                expectedAmber.set(hues.ink(BeaconState.Attention).toArgb())
                expectedRed.set(hues.ink(BeaconState.Error).toArgb())
            }
            Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("50%", style = MaterialTheme.typography.labelMedium)
                BeaconThread(.5f, Modifier.fillMaxWidth(), label = "50%", testTag = "thread-50")
                Text("80%", style = MaterialTheme.typography.labelMedium)
                BeaconThread(.8f, Modifier.fillMaxWidth(), label = "80%", testTag = "thread-80")
                Text("95%", style = MaterialTheme.typography.labelMedium)
                BeaconThread(.95f, Modifier.fillMaxWidth(), label = "95%", testTag = "thread-95")
                Text("95% progress", style = MaterialTheme.typography.labelMedium)
                BeaconThread(.95f, Modifier.fillMaxWidth(), label = "95% progress", testTag = "thread-progress-95", kind = BeaconMeterKind.Progress)
            }
        }
        compose.waitForIdle()
        assertThreadSemantics("thread-50", .5f)
        assertThreadSemantics("thread-80", .8f)
        assertThreadSemantics("thread-95", .95f)
        assertThreadSemantics("thread-progress-95", .95f)
        assertTrue("the theme gave the working hue", expectedGold.get() != 0)
        assertColorNear("50% uses the working gold", expectedGold.get(), sampleMidPixel("thread-50"))
        assertColorNear("80% uses attention amber", expectedAmber.get(), sampleMidPixel("thread-80"))
        assertColorNear("95% uses the error red", expectedRed.get(), sampleMidPixel("thread-95"))
        assertColorNear("95% progress stays working gold", expectedGold.get(), sampleMidPixel("thread-progress-95"))
        captureLooks("meter-thresholds")
    }

    /** Row 325: a stable meter draws nothing; a changed value tweens once and then sleeps again. */
    @Test fun row325MeterTweensOnlyWhenItsValueChangesThenRests() {
        val value = mutableStateOf(.5f)
        compose.mainClock.autoAdvance = false
        setFrameContent { BeaconThread(value.value, Modifier.width(240.dp), label = "Usage", testTag = "meter-tween") }
        compose.mainClock.advanceTimeBy(64)
        awaitTag("meter-tween")
        val initial = frameHash("meter-tween")
        compose.mainClock.advanceTimeBy(300)
        assertEquals("a stable meter rests", initial, frameHash("meter-tween"))
        compose.runOnUiThread { value.value = .95f }
        compose.mainClock.advanceTimeBy(50)
        val during = frameHash("meter-tween")
        compose.mainClock.advanceTimeBy(650)
        val settled = frameHash("meter-tween")
        assertNotEquals("a changed value reaches a new colour", initial, settled)
        assertNotEquals("a changed value tweens through an intermediate frame", during, settled)
        compose.mainClock.advanceTimeBy(300)
        assertEquals("the tween settles and rests", settled, frameHash("meter-tween"))
        compose.mainClock.autoAdvance = true
    }

    /** Row 321: on the Full tier the working drawings keep drawing; when the work ends every one of them stops. */
    @Test fun row321WorkingSignalsRunWhileWorkingAndStopWhenIdle() {
        val working = mutableStateOf(true)
        compose.mainClock.autoAdvance = false
        setFrameContent {
            Column(Modifier.fillMaxSize()) {
                GoldThread(working = working.value, modifier = Modifier.width(180.dp), tier = MotionTier.Full, testTag = "run-gold")
                TypingDots(working = working.value, tier = MotionTier.Full)
                BeaconWorkingRing(28.dp, working = working.value, tier = MotionTier.Full)
            }
        }
        compose.mainClock.advanceTimeBy(64)
        val moving = listOf("run-gold", "typing-dots", "working-ring")
        moving.forEach(::awaitTag)
        compose.mainClock.advanceTimeBy(300)
        val first = moving.associateWith(::frameHash)
        compose.mainClock.advanceTimeBy(300)
        val second = moving.associateWith(::frameHash)
        moving.forEach { assertNotEquals("$it moves while working", first[it], second[it]) }
        compose.runOnUiThread { working.value = false }
        compose.mainClock.advanceTimeBy(64)
        assertTrue("idle dots are removed", compose.onAllNodesWithTag("typing-dots").fetchSemanticsNodes().isEmpty())
        assertFalse("idle gold thread has no progress", compose.onNodeWithTag("run-gold").fetchSemanticsNode().config.contains(SemanticsProperties.ProgressBarRangeInfo))
        val resting = listOf("run-gold", "working-ring")
        compose.mainClock.advanceTimeBy(300)
        val restA = resting.associateWith(::frameHash)
        compose.mainClock.advanceTimeBy(300)
        val restB = resting.associateWith(::frameHash)
        resting.forEach { assertEquals("$it rests when the work ends", restA[it], restB[it]) }
        compose.mainClock.autoAdvance = true
    }

    /** Row 332: the empty Skills page shows a real skill-row ghost and the kit skeleton. */
    @Test fun row332EmptyPagePreviewsTheRealItemAndUsesTheKitSkeleton() {
        setHost(still = true) {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(uiText("Skills"), style = MaterialTheme.typography.titleLarge)
                BeaconSkeletonRows(2, testTag = "empty-skeleton")
                BeaconEmpty(
                    title = uiText("No skills yet"),
                    action = uiText("New skill"),
                    onAction = {},
                    ghost = {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            SettingsIconTile(HermesGlyphs.skillGlyph("booking"))
                            Text(uiText("Booking watch"), Modifier.weight(1f))
                            Switch(checked = true, onCheckedChange = null)
                        }
                    },
                    testTag = "skills-empty",
                )
            }
        }
        listOf("empty-skeleton", "skills-empty", "skills-empty-ghost").forEach(::awaitTag)
        compose.onNodeWithText("No skills yet").assertIsDisplayed()
        compose.onNodeWithTag("empty-skeleton").assertIsDisplayed()
        compose.onNodeWithTag("skills-empty-ghost", useUnmergedTree = true).assertExists()
        assertTrue("the ghost text is not announced", compose.onAllNodesWithText("Booking watch").fetchSemanticsNodes().isEmpty())
        assertFalse("the ghost is not a control", compose.onNodeWithTag("skills-empty-ghost", useUnmergedTree = true).fetchSemanticsNode().config.contains(SemanticsActions.OnClick))
        captureLooks("empty-skeleton", still = true)
    }

    /** Row 332: the skeleton sheen crosses three times and then holds still. */
    @Test fun row332SkeletonSheenStopsAfterThreePasses() {
        assertNotNull("the sheen starts with the row", skeletonSheenAt(0L))
        assertNotNull("the third pass still draws", skeletonSheenAt((SkeletonSheenMillis * (SkeletonSheenPasses - 1) + 10).toLong()))
        assertNull("after three passes the sheen is gone", skeletonSheenAt((SkeletonSheenMillis * SkeletonSheenPasses).toLong()))
        assertNull("negative time draws nothing", skeletonSheenAt(-1L))
        compose.mainClock.autoAdvance = false
        setFrameContent { BeaconSkeletonRows(3, testTag = "frame-skeleton") }
        compose.mainClock.advanceTimeBy(64)
        awaitTag("frame-skeleton")
        compose.mainClock.advanceTimeBy(300)
        val early = frameHash("frame-skeleton")
        compose.mainClock.advanceTimeBy(300)
        val later = frameHash("frame-skeleton")
        assertNotEquals("the skeleton sheen draws during its passes", early, later)
        compose.mainClock.advanceTimeBy(SkeletonSheenMillis * SkeletonSheenPasses + 500L)
        val done = frameHash("frame-skeleton")
        compose.mainClock.advanceTimeBy(300)
        assertEquals("the skeleton rests after three passes", done, frameHash("frame-skeleton"))
        compose.mainClock.autoAdvance = true
    }

    /** Row 85: one shared create button sits at the bottom-end in all four looks and opens its two-action menu. */
    @Test fun row85CreateFabSitsAtTheBottomEndAndOpensOneMenu() {
        setHost {
            val actions = listOf(
                BeaconCreateAction(label = uiText("New bot"), onClick = { botClicks++ }, testTag = "create-new-bot"),
                BeaconCreateAction(label = uiText("New space"), onClick = { spaceClicks++ }, testTag = "create-new-space"),
            )
            Box(Modifier.fillMaxSize()) {
                Text(uiText("Working"), Modifier.align(Alignment.TopStart))
                BeaconCreateFab(
                    label = uiText("Create"),
                    actions = actions,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                    testTag = "shared-create",
                )
            }
        }
        compose.waitForIdle()
        compose.onNodeWithTag("shared-create").assertIsDisplayed().assertIsEnabled().assertHeightIsAtLeast(48.dp).assertContentDescriptionContains("Create")
        fun assertBottomEnd(rtl: Boolean) {
            val host = compose.onNodeWithTag("platform-b2-host").getUnclippedBoundsInRoot()
            val fab = compose.onNodeWithTag("shared-create").getUnclippedBoundsInRoot()
            if (rtl) assertTrue("in RTL the end is the left ($fab, $host)", fab.left >= host.left + 8.dp && fab.left <= host.left + 48.dp)
            else assertTrue("in LTR the end is the right ($fab, $host)", fab.right <= host.right - 8.dp && fab.right >= host.right - 48.dp)
            assertTrue("the create button sits at the bottom ($fab, $host)", fab.bottom <= host.bottom - 8.dp && fab.bottom >= host.bottom - 48.dp)
        }
        assertBottomEnd(rtl = false)
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            compose.waitForIdle()
            if (next != Look.Dark) assertBottomEnd(next.arabic)
            if (shoot) capture("create-fab-${next.key}")
        }
        compose.runOnIdle { look.value = Look.Dark }
        compose.waitForIdle()
        compose.onNodeWithTag("shared-create").performClick()
        compose.onNodeWithTag("create-new-bot").assertIsDisplayed().assertTextContains("New bot")
        compose.onNodeWithTag("create-new-space").assertIsDisplayed().assertTextContains("New space")
        if (shoot) capture("create-fab-menu-dark")
        compose.onNodeWithTag("create-new-bot").performClick()
        assertEquals("the menu action ran once", 1, botClicks)
        assertEquals("the other menu action did not run", 0, spaceClicks)
        compose.waitForIdle()
        assertTrue("the menu closes after its action", compose.onAllNodesWithTag("create-new-bot").fetchSemanticsNodes().isEmpty())
    }

    /** Row 85: a screen with one create action taps directly, with no menu. */
    @Test fun row85SingleCreateActionTapsDirectly() {
        setHost {
            BeaconCreateFab(
                label = uiText("New project"),
                onClick = { directClicks++ },
                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                testTag = "single-create",
            )
        }
        compose.waitForIdle()
        compose.onNodeWithTag("single-create").assertIsDisplayed().assertIsEnabled().assertContentDescriptionContains("New project").performClick()
        assertEquals("the single create action ran once", 1, directClicks)
        compose.waitForIdle()
        assertTrue("a single create action opens no popup menu", compose.onAllNodes(isPopup()).fetchSemanticsNodes().isEmpty())
    }
}
