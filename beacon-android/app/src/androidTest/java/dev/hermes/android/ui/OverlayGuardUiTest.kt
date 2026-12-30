package dev.hermes.android.ui

import android.content.Intent
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.CallToolApprovalDialog
import dev.hermes.android.agentphone.ObscuredTouch
import dev.hermes.android.core.Scope
import dev.hermes.android.data.BotModeAction
import dev.hermes.android.data.BotModeMember
import dev.hermes.android.data.NativeBotModeState
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.PhoneApprovalText
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicInteger

/**
 * 269: another app's overlay, drawn for real. The test APK keeps its own UID and its own process, so its sheet
 * (`overlaytest/CoveringOverlay`) is another app's overlay to Beacon, and what hides it can only be Beacon's own window asking
 * Android to hide overlays. Everything here is measured off the device: the sheet's colour is counted in screenshots, taps are
 * real touches injected through Android, and where a tap was refused its refusal is the card's own line.
 *
 * The two tests that need a class the old app does not have (the connect card and the answered card) change what Beacon shows
 * through fields this build only has, so the red run leaves them out and they run on the green build alone.
 */
@RunWith(AndroidJUnit4::class)
class OverlayGuardUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    // The phone's elapsed clock when the countdown card was asked; it never moves here, so the card counts down and never places a call.
    private val asked = 100_000L
    private val scope = Scope("https://overlay.test", "owner-overlay", "default", "overlay-269")
    private val approval = JSONObject().put("approval_id", "approval-269").put("command", "rm -rf /data/tmp/scan")
        .put("description", "Clears the temp folder.").put("choices", JSONArray().put("once").put("deny"))
    private val call = CallToolApproval("request-269", "p".repeat(32), "write_file",
        JSONObject().put("path", "/data/Documents/Notes/plan.md").put("content", "Keep the rollback note.").toString(2))
    private val connection = JSONObject().put("op_id", "op-269")
        .put("targets", JSONArray().put(JSONObject().put("name", "Linear").put("state", "connect")))
    // Taps the probe view took. Android filters a tap that came through an overlay before any view sees it, so this counts clean taps only.
    private val probeTaps = AtomicInteger()
    private var store: ViewModelStore? = null
    private lateinit var vm: BeaconViewModel
    private var wasWhitelisted = false
    private var lastCommand = ""

    private val overlayClass = "dev.hermes.android.overlaytest.CoveringOverlay"
    private val testPackage get() = InstrumentationRegistry.getInstrumentation().context.packageName
    private val service get() = "$testPackage/$overlayClass"

    private fun shell(command: String): String {
        lastCommand = command
        return ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command))
            .bufferedReader().use { it.readText() }
    }

    @Before fun letTheTestAppCoverTheScreenAndBuildTheChat() {
        // A killed earlier run may have left its sheet or overlay permission behind; reset both before this run.
        stopSheet()
        shell("appops set $testPackage SYSTEM_ALERT_WINDOW default")
        shell("appops set $testPackage SYSTEM_ALERT_WINDOW allow")
        // Android 16 refuses a background service start, and the test package has no screen of its own to be foreground with; the
        // power exemption is what Android offers for that, and it is put back below.
        wasWhitelisted = shell("cmd deviceidle whitelist").contains(testPackage)
        if (!wasWhitelisted) shell("cmd deviceidle whitelist +$testPackage")
        // A phone the guard restarted, or one that fell asleep, draws no sheet at all; the first test would then fail for it.
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        val saved = ViewModelStore()
        store = saved
        compose.runOnUiThread {
            vm = ViewModelProvider(saved, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
        }
    }

    @After fun takeTheSheetAndTheAppopBack() {
        stopSheet()
        if (!wasWhitelisted) shell("cmd deviceidle whitelist -$testPackage")
        shell("appops set $testPackage SYSTEM_ALERT_WINDOW default")
        compose.runOnUiThread { store?.clear(); store = null }
        Thread.sleep(400)
    }

    /** A plain view that refuses a tap Android says came through an overlay, and counts the taps it is handed. */
    @androidx.compose.runtime.Composable
    private fun Probe(modifier: Modifier) {
        AndroidView(
            factory = { context -> View(context).apply {
                setBackgroundColor(android.graphics.Color.DKGRAY)
                filterTouchesWhenObscured = true
                setOnTouchListener { _, event -> if (event.actionMasked == MotionEvent.ACTION_UP) probeTaps.incrementAndGet(); true }
            } },
            modifier = modifier,
        )
    }

    /** Whether the sheet's colour is on the screen now: half-strength magenta over whatever Beacon draws, sampled across the display. */
    private fun covered(): Boolean {
        val shot = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "The device gave no screenshot" }
        var hits = 0
        var total = 0
        try {
            var y = 0
            while (y < shot.height) {
                var x = 0
                while (x < shot.width) {
                    val pixel = shot.getPixel(x, y)
                    val r = (pixel shr 16) and 0xFF
                    val g = (pixel shr 8) and 0xFF
                    val b = pixel and 0xFF
                    if (r >= 80 && b >= 80 && g + 40 <= minOf(r, b)) hits++
                    total++
                    x += 16
                }
                y += 16
            }
        } finally {
            shot.recycle()
        }
        return hits * 3 >= total
    }

    /**
     * Waits for the sheet to be on the screen, or off it, and says which way it failed. Both ways settle only after the window
     * manager takes in the app window's new flag and relays out again, which took about seven seconds on the loaded emulator
     * (22 Dec 13:11), so both get the same long limit.
     */
    private fun awaitOverlay(shown: Boolean, what: String) {
        // A card comes and goes on a state change, and Compose only applies a pending one when the test asks for idle: a plain
        // sleep would wait on a screen that never redrew.
        compose.waitForIdle()
        val limit = 25_000L
        if (waitForOverlay(shown, limit)) return
        fail(
            if (shown) "$what: another app's overlay never came back on the screen in ${limit}ms (last command: $lastCommand)"
            else "$what: another app's overlay is still drawn over Beacon after ${limit}ms (last command: $lastCommand)",
        )
    }

    private fun waitForOverlay(shown: Boolean, limitMs: Long): Boolean {
        val limit = SystemClock.uptimeMillis() + limitMs
        var now = covered()
        while (now != shown && SystemClock.uptimeMillis() < limit) {
            Thread.sleep(250)
            now = covered()
        }
        return now == shown
    }

    /**
     * Starts the sheet from this app's own process. A shell `am startservice` is refused as a background start on Android 16, so the
     * foreground process the instrumentation runs in is asked instead, and the shell is only the fallback.
     */
    private fun startSheet() {
        val intent = Intent().setClassName(testPackage, overlayClass)
        runCatching { InstrumentationRegistry.getInstrumentation().context.startService(intent) }
            .onFailure { shell("am startservice -n $service") }
    }

    private fun stopSheet() {
        val intent = Intent().setClassName(testPackage, overlayClass)
        runCatching { InstrumentationRegistry.getInstrumentation().context.stopService(intent) }
        shell("am stopservice -n $service")
    }

    /** Starts the sheet over a screen with no card on it: from here on every check is about what a card does about it. */
    private fun startOverlay() {
        probeTaps.set(0)
        // A phone that has just woken, or a service process that has just been made, can take longer than one window to draw:
        // asking again only ever retries the control state, so it cannot hide a card that fails to hide the sheet.
        repeat(3) {
            startSheet()
            if (waitForOverlay(shown = true, limitMs = 8_000)) return
        }
        fail("with no card up: another app's overlay never came back on the screen after three starts (last command: $lastCommand)")
    }

    /** Touches the control through Android's own input, at the spot it has stood still on, as the owner's finger does. */
    private fun touch(node: () -> SemanticsNodeInteraction) {
        var spot = ""
        var since = SystemClock.uptimeMillis()
        val limit = since + 5_000
        while (SystemClock.uptimeMillis() < limit) {
            compose.waitForIdle()
            val now = node().fetchSemanticsNode().let { "${it.positionOnScreen} ${it.size}" }
            if (now != spot) { spot = now; since = SystemClock.uptimeMillis() } else if (SystemClock.uptimeMillis() - since >= 500) break
            Thread.sleep(50)
        }
        val placed = node().fetchSemanticsNode()
        val x = placed.positionOnScreen.x + placed.size.width / 2f
        val y = placed.positionOnScreen.y + placed.size.height / 2f
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val at = SystemClock.uptimeMillis()
        for ((action, time) in listOf(MotionEvent.ACTION_DOWN to at, MotionEvent.ACTION_UP to at + 60)) {
            val event = MotionEvent.obtain(at, time, action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            try { assertTrue("The device took no touch at $x,$y", automation.injectInputEvent(event, true)) } finally { event.recycle() }
        }
        compose.waitForIdle()
        // Android hands a tap on after the touch is injected; the card's own click arrives with it.
        Thread.sleep(300)
    }

    /** Hands ObscuredTouch a real MotionEvent carrying Android's overlay flag, without touching private state. */
    private fun obscuringAnotherApp(obscured: Boolean) {
        val now = SystemClock.uptimeMillis()
        val properties = Array(1) { MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val coords = Array(1) { MotionEvent.PointerCoords().apply { x = 1f; y = 1f; pressure = 1f; size = 1f } }
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 1, properties, coords, 0, 0, 1f, 1f, 0, 0,
            InputDevice.SOURCE_TOUCHSCREEN, if (obscured) MotionEvent.FLAG_WINDOW_IS_OBSCURED else 0)
        try {
            assertEquals("the MotionEvent carries the requested overlay flag",
                obscured, event.flags and MotionEvent.FLAG_WINDOW_IS_OBSCURED != 0)
            ObscuredTouch.note(event)
        } finally {
            event.recycle()
        }
    }

    /** Puts this card's answer in flight, which is what an answered card looks like. */
    @Suppress("UNCHECKED_CAST")
    private fun answerInFlight(choice: String) {
        val flow = BeaconViewModel::class.java.getDeclaredField("_answering").apply { isAccessible = true }.get(vm) as MutableStateFlow<Map<Triple<Scope, String, String>, String>>
        compose.runOnUiThread { flow.value = mapOf(Triple(scope, "approval", "approval-269") to choice) }
    }

    @androidx.compose.runtime.Composable
    private fun chatCard(shown: () -> Boolean) { if (shown()) ApprovalPromptCard(vm, approval, scope, false) }

    @Test fun theChatCardKeepsTheOverlayOffTheScreenAndTheTapsItCoversClean() {
        val shown = mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth()) { chatCard { shown.value } }
                    Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth()) { Probe(Modifier.fillMaxWidth().height(120.dp).testTag("probe")) }
                }
            } }
        }
        startOverlay()
        touch { compose.onNodeWithTag("probe") }
        assertEquals("with no card up, the overlay really does cover the screen: Android drops the probe's tap", 0, probeTaps.get())
        compose.runOnIdle { shown.value = true }
        compose.onNodeWithText("Allow once").assertIsDisplayed()
        awaitOverlay(shown = false, what = "the chat approval card up")
        touch { compose.onNodeWithTag("probe") }
        assertEquals("with the card up the overlay is hidden and the tap is the owner's own, so the probe takes it", 1, probeTaps.get())
        compose.runOnIdle { shown.value = false }
        awaitOverlay(shown = true, what = "the chat approval card gone")
        touch { compose.onNodeWithTag("probe") }
        assertEquals("once the card has left, the overlay covers the screen again", 1, probeTaps.get())
    }

    @Test fun theChatCardTakesARealTapOnAllowOnce() {
        val shown = mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) { Column(Modifier.fillMaxWidth()) { chatCard { shown.value } } }
            } }
        }
        startOverlay()
        compose.runOnIdle { shown.value = true }
        awaitOverlay(shown = false, what = "the chat approval card up")
        compose.onNodeWithText("Allow once").assertIsDisplayed()
        touch { compose.onNodeWithText("Allow once") }
        compose.waitUntil(5_000) { vm.ui.value.notice.isNotEmpty() }
        assertEquals("Reconnect before responding. Your answers are kept.", vm.ui.value.notice)
    }

    @Test fun aTapAnotherAppCarriedIsRefusedAndTheCardSaysWhy() {
        val shown = mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) { Column(Modifier.fillMaxWidth()) { chatCard { shown.value } } }
            } }
        }
        startOverlay()
        compose.runOnIdle { shown.value = true }
        awaitOverlay(shown = false, what = "the chat approval card up")
        obscuringAnotherApp(true)
        touch { compose.onNodeWithText("Allow once") }
        compose.onNodeWithTag("prompt-covered").assertIsDisplayed()
        assertEquals("a tap that came through an overlay answers nothing", "", vm.ui.value.notice)
        obscuringAnotherApp(false)
        touch { compose.onNodeWithText("Allow once") }
        compose.waitUntil(5_000) { vm.ui.value.notice.isNotEmpty() }
        compose.onNodeWithTag("prompt-covered").assertDoesNotExist()
        assertEquals("Reconnect before responding. Your answers are kept.", vm.ui.value.notice)
    }

    @Test fun theCallCardHidesTheOverlayAndItsAllowTakesARealTap() {
        val decisions = mutableListOf<String>()
        val shown = mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) { if (shown.value) CallToolApprovalDialog(call) { decisions += it; shown.value = false } }
            } }
        }
        startOverlay()
        compose.runOnIdle { shown.value = true }
        compose.onNodeWithTag("beacon-tool-allow").assertIsDisplayed()
        awaitOverlay(shown = false, what = "the call approval card up")
        touch { compose.onNodeWithTag("beacon-tool-allow") }
        compose.waitUntil(5_000) { decisions.isNotEmpty() }
        assertEquals("a tap the dialog's own window would refuse if the overlay still covered it", listOf("approve"), decisions)
        awaitOverlay(shown = true, what = "the call approval card answered and gone")
    }

    @Test fun theCountdownHidesTheOverlayAndItsCancelTakesARealTap() {
        val answers = mutableListOf<String>()
        val shown = mutableStateOf(false)
        val card = call.copy(allowCall = false, phone = PhoneApprovalText("Call Mona Test", "+966501234567", "", "", countdown = 60, askedAt = asked))
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) {
                    if (shown.value) PhoneCallCountdownDialog(card, { answers += it; shown.value = false }, now = { asked }, locked = { false })
                }
            } }
        }
        startOverlay()
        compose.runOnIdle { shown.value = true }
        compose.onNodeWithTag("phone-countdown").assertIsDisplayed()
        awaitOverlay(shown = false, what = "the call countdown up")
        compose.onNodeWithTag("phone-countdown-cancel").assertIsDisplayed()
        touch { compose.onNodeWithTag("phone-countdown-cancel") }
        compose.waitUntil(5_000) { answers.isNotEmpty() }
        assertEquals("a tap the dialog's own window would refuse if the overlay still covered it", listOf("deny"), answers)
        awaitOverlay(shown = true, what = "the countdown cancelled and gone")
    }

    @Test fun twoCardsKeepTheOverlayHiddenUntilTheLastOneLeaves() {
        val chat = mutableStateOf(false)
        val popup = mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxWidth()) { chatCard { chat.value } }
                    if (popup.value) CallToolApprovalDialog(call) { popup.value = false }
                }
            } }
        }
        startOverlay()
        compose.runOnIdle { chat.value = true; popup.value = true }
        compose.onNodeWithTag("beacon-tool-allow").assertIsDisplayed()
        assertTrue("the chat card and the call card are both up, one Allow once each",
            compose.onAllNodesWithText("Allow once").fetchSemanticsNodes().size == 2)
        awaitOverlay(shown = false, what = "the chat card and the call card up")
        compose.runOnIdle { popup.value = false }
        compose.waitForIdle()
        // One card is still asking: the window that holds the other one keeps the overlay off, so it must not come back.
        repeat(3) {
            Thread.sleep(600)
            assertFalse("the overlay came back while the chat card was still up", covered())
        }
        compose.runOnIdle { chat.value = false }
        awaitOverlay(shown = true, what = "the last card gone")
    }

    @Test fun theConnectCardHidesTheOverlayAndItsConnectRefusesACoveredTap() {
        val shown = mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) { Column(Modifier.fillMaxWidth()) { if (shown.value) ConnectionRequestCard(vm, connection, scope) } }
            } }
        }
        startOverlay()
        compose.runOnIdle { shown.value = true }
        compose.onNodeWithTag("connection-approve:0").assertIsDisplayed()
        awaitOverlay(shown = false, what = "the connect card up")
        obscuringAnotherApp(true)
        touch { compose.onNodeWithTag("connection-approve:0") }
        compose.onNodeWithTag("connection-covered").assertIsDisplayed()
        obscuringAnotherApp(false)
        compose.runOnUiThread { shown.value = false }
        awaitOverlay(shown = true, what = "the connect card gone")
    }

    @Test fun thePhoneApprovalCardHidesTheOverlay() {
        val shown = mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) {
                    if (shown.value) PhoneApprovalCard(
                        headline = "Read the synthetic calendar",
                        expired = false,
                        locked = false,
                        busy = false,
                        onAllow = {},
                        onDeny = {},
                        onClose = {},
                    )
                }
            } }
        }
        startOverlay()
        compose.runOnIdle { shown.value = true }
        compose.onNodeWithTag("phone-request-allow").assertIsDisplayed()
        awaitOverlay(shown = false, what = "the phone approval card up")
        compose.runOnIdle { shown.value = false }
        awaitOverlay(shown = true, what = "the phone approval card gone")
    }

    @Test fun theGroupSpaceApprovalCardHidesTheOverlay() {
        val shown = mutableStateOf(false)
        val action = BotModeAction(
            kind = "approval",
            task = "task-269",
            member = "coder",
            request = "request-269",
            generation = 1,
            description = "Read the synthetic calendar",
            choices = listOf("once", "deny"),
        )
        val state = NativeBotModeState(
            selectedSpace = "space-269",
            roster = listOf(BotModeMember("coder", "coder", "coder", "Coder")),
            actions = listOf(action),
            loaded = true,
        )
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize()) {
                        if (shown.value) SharedSpaceChat(
                            state = state,
                            profiles = emptyList(),
                            onDraft = {},
                            draftNow = { state.draft },
                            onSend = {},
                            onAction = { _, _ -> },
                            onReviewProfiles = {},
                        ) { text, _ -> Text(text) }
                    }
                }
            } }
        }
        startOverlay()
        compose.runOnIdle { shown.value = true }
        compose.onNodeWithText("Allow once").assertIsDisplayed()
        awaitOverlay(shown = false, what = "the group-space approval card up")
        compose.runOnIdle { shown.value = false }
        awaitOverlay(shown = true, what = "the group-space approval card gone")
    }

    @Test fun anAnsweredCardKeepsNothingHidden() {
        val shown = mutableStateOf(false)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) { Column(Modifier.fillMaxWidth()) { chatCard { shown.value } } }
            } }
        }
        startOverlay()
        compose.runOnIdle { shown.value = true }
        compose.onNodeWithText("Allow once").assertIsDisplayed()
        awaitOverlay(shown = false, what = "the chat approval card up")
        answerInFlight("once")
        compose.waitForIdle()
        compose.onNodeWithTag("prompt-answer").assertIsDisplayed()
        awaitOverlay(shown = true, what = "the answered card")
    }
}
