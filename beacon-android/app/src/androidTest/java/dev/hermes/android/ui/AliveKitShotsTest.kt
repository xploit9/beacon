package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.runBlocking

/**
 * The shared kit's captures (round 3, ideas 317-332): the event card family, the status dots, the ring and the thread, the run
 * strip and the spark, the working signal, the still dust mark, done and failed, the learned and needs-you moments, and the skeleton
 * with its ghost. PNGs are written under the app's external files `alive-kit`, dark, light, Arabic and 1.3x text; no network or
 * Hermes connection is touched.
 */
class AliveKitShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "alive-kit").apply { mkdirs() } }

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean, val scale: Float) {
        Dark("dark", true, false, 1f),
        Light("light", false, false, 1f),
        ArabicDark("ar", true, true, 1f),
        LargeLight("light-x13", false, false, 1.3f),
    }

    private val look = mutableStateOf(Look.Dark)

    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    /**
     * Two frames: the second one is the state this test set, not the one it replaced. A part that loops forever ([still]) is drawn
     * from a clock this test advances, because Compose never reports idle while a loop is running.
     */
    private fun capture(name: String, still: Boolean = false) {
        if (!still) compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(250)
        if (!still) compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$name.png").outputStream().use { assertTrue("$name was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    /** Every capture runs the real glass theme, the phone's own language and the four looks. */
    private fun shotsFor(name: String, still: Boolean = false, content: @androidx.compose.runtime.Composable () -> Unit) {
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
                            Column(Modifier.fillMaxSize().padding(16.dp).testTag("alive-kit-host"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                content()
                            }
                        }
                    }
                }
            }
        }
        if (still) compose.mainClock.advanceTimeBy(64)
        awaitTag("alive-kit-host")
        for (next in Look.entries) {
            compose.runOnIdle { look.value = next }
            if (still) compose.mainClock.advanceTimeBy(320) else compose.waitForIdle()
            capture("$name-${next.key}", still)
        }
        if (still) compose.mainClock.autoAdvance = true
    }

    private fun samples() = listOf(
        BeaconEvent(id = "skill-1", kind = BeaconEventKind.Skill, detail = "booking-availability-watch", state = BeaconEventState.Done,
            spoken = "Hermes created a skill for the booking watch.", time = "14:19"),
        BeaconEvent(id = "mem-1", kind = BeaconEventKind.Memory, detail = "Prefers morning calls", state = BeaconEventState.None),
        BeaconEvent(id = "wait-1", kind = BeaconEventKind.Waiting, detail = "Memory tidy-up", state = BeaconEventState.NeedsYou,
            preview = "Removes two entries the watch added last week.", time = "14:21",
            actions = listOf(BeaconEventAction("Apply", {}), BeaconEventAction("Discard", {}))),
        BeaconEvent(id = "fail-1", kind = BeaconEventKind.Helper, detail = "Web search", state = BeaconEventState.Failed),
        BeaconEvent(id = "run-1", kind = BeaconEventKind.Task, detail = "Fetching prices", state = BeaconEventState.Working),
    )

    /** 317: the four variants, with a tile that keeps its quiet tint in every state. */
    @Test fun theEventFamily() = withClientlessVm(compose) { _ ->
        shotsFor("events") {
            val events = samples()
            BeaconEventRow(events[0])
            BeaconEventRow(events[1])
            BeaconEventCard(events[2], initiallyOpen = true)
        }
    }

    /** 317: a tile keeps one quiet accent tint in every state, in the card and the rows as on its own, on dark and light glass and in Arabic right to left; the state shows on its badge instead. */
    @Test fun aTileKeepsItsQuietTintInEveryState() = withClientlessVm(compose) { _ ->
        val look = mutableStateOf(Look.Dark)
        var accent = Color.Unspecified
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, current.scale),
                LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (current.arabic) "ar" else "en") {
                    BeaconTheme(dark = current.dark, skin = "default") {
                        accent = MaterialTheme.colorScheme.primary
                        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainer) {
                            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(BeaconEventState.None, BeaconEventState.Done, BeaconEventState.NeedsYou, BeaconEventState.Failed).forEach {
                                    EventTile(BeaconEventKind.Memory, it, Modifier.testTag("event-tile:$it"))
                                }
                                BeaconEventCard(BeaconEvent(id = "card-done", kind = BeaconEventKind.Skill, detail = "booking-availability-watch",
                                    state = BeaconEventState.Done, spoken = "Hermes created a skill for the booking watch.", time = "14:19",
                                    actions = listOf(BeaconEventAction("Open", {}))), initiallyOpen = true)
                                BeaconEventRow(BeaconEvent(id = "row-wait", kind = BeaconEventKind.Waiting, detail = "Memory tidy-up",
                                    state = BeaconEventState.NeedsYou, time = "14:21"))
                                BeaconEventRow(BeaconEvent(id = "row-fail", kind = BeaconEventKind.Helper, detail = "Web search", state = BeaconEventState.Failed))
                                BeaconServicePill("Memory · 2 waiting")
                            }
                        }
                    }
                }
            }
        }
        for (next in listOf(Look.Dark, Look.Light, Look.ArabicDark)) {
            compose.runOnIdle { look.value = next }
            compose.waitForIdle()
            val rtl = next.arabic
            val shot = compose.onRoot(useUnmergedTree = true).captureToImage().toPixelMap()
            val d = compose.density.density
            fun bounds(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            /** A tile wears its badge in its bottom end corner, so the badge says where the tile ends. */
            fun badge(owner: String, state: BeaconEventState): androidx.compose.ui.geometry.Rect {
                val box = bounds(owner)
                fun within(b: androidx.compose.ui.geometry.Rect) = b.left >= box.left && b.top >= box.top && b.right <= box.right && b.bottom <= box.bottom
                return compose.onAllNodesWithTag("event-badge:$state", useUnmergedTree = true).fetchSemanticsNodes().map { it.boundsInRoot }.first(::within)
            }
            listOf(
                "event-tile:${BeaconEventState.None}" to BeaconEventState.None,
                "event-tile:${BeaconEventState.Done}" to BeaconEventState.Done,
                "event-tile:${BeaconEventState.NeedsYou}" to BeaconEventState.NeedsYou,
                "event-tile:${BeaconEventState.Failed}" to BeaconEventState.Failed,
                "event-card:card-done" to BeaconEventState.Done,
                "event-row:row-wait" to BeaconEventState.NeedsYou,
                "event-row:row-fail" to BeaconEventState.Failed,
            ).forEach { (owner, state) ->
                // Two dp in from its near edge, half way down, is plain tile, never the icon. A card is lighter than the page, so the tint is measured over what lies beside this very tile.
                val edge = if (state == BeaconEventState.None) bounds(owner) else badge(owner, state)
                val end = if (rtl) edge.left else edge.right
                val out = if (rtl) -d else d
                val y = (edge.bottom - 16 * d).toInt()
                val tile = shot[(end - 30 * out).toInt(), y]
                val quiet = accent.copy(alpha = if (next.dark) .09f else .12f).compositeOver(shot[(end + 4 * out).toInt(), y])
                val distance = abs(tile.red - quiet.red) + abs(tile.green - quiet.green) + abs(tile.blue - quiet.blue)
                assertTrue("A tile must keep its quiet tint in $state on $owner in ${next.key}: $tile against $quiet", distance <= .02f)
            }
            fun ink(state: BeaconEventState): androidx.compose.ui.graphics.Color =
                compose.onAllNodesWithTag("event-badge:$state", useUnmergedTree = true).onFirst().captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2] }
            val done = ink(BeaconEventState.Done)
            val failed = ink(BeaconEventState.Failed)
            val badgeDistance = abs(done.red - failed.red) + abs(done.green - failed.green) + abs(done.blue - failed.blue)
            assertTrue("Done and failed must not share an ink in ${next.key}: $done against $failed", badgeDistance > .15f)
        }
        compose.onNodeWithText("Memory · 2 waiting").assertExists()
        assertTrue("The pill sits between its two lines", compose.onAllNodesWithTag("service-line").fetchSemanticsNodes().size == 2)
        compose.onNodeWithTag("event-card:card-done").assertIsDisplayed()
        compose.onNodeWithTag("event-row:row-wait").assertIsDisplayed()
        compose.onNodeWithTag("event-row:row-fail").assertIsDisplayed()
    }

    /** 324 and 325: the dot in each state, the ring at three values and a metric. */
    @Test fun dotsRingsAndStrips() = withClientlessVm(compose) { _ ->
        shotsFor("meters") {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(BeaconState.Ok, BeaconState.Attention, BeaconState.Error, BeaconState.Off, BeaconState.Working, BeaconState.Learned).forEach {
                    StatusDot(it, live = it == BeaconState.Working, label = it.name)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                BeaconRing(.5f, size = 48.dp, label = "50%")
                BeaconRing(.8f, size = 48.dp, label = "80%")
                BeaconRing(.95f, size = 48.dp, label = "95%")
            }
            SettingsMetricRow(
                metrics = listOf("7 days" to "128", "Calls" to "9"),
            )
        }
    }

    /** 321 and 322: the one working signal, and the still mark that means "not working". */
    @Test fun theWorkingSignalAndTheStillMark() = withClientlessVm(compose) { _ ->
        shotsFor("working", still = true) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                BeaconDustCore(32.dp)
                BeaconDustMark(32.dp)
                BeaconDustMarkIdle(32.dp)
            }
        }
    }

    /** 331 and 332: the ramp's roles and a skeleton with its sheen. */
    @Test fun theRampAndSkeleton() = withClientlessVm(compose) { _ ->
        shotsFor("type-empty") {
            Text(uiText("Skills"), style = MaterialTheme.typography.titleLarge)
            Text(uiText("Memory updated"), style = glassTypography().labelLarge)
            Text("62 / 62", style = beaconLiveNumbers(MaterialTheme.typography.titleLarge))
            SettingsSkeletonRows(2)
        }
    }
}
