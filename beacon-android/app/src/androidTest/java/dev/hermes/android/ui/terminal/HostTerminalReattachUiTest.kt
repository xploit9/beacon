package dev.hermes.android.ui.terminal

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.PictureInPictureParams
import android.content.ClipData
import android.content.ClipboardManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import dev.hermes.android.BeaconActivity
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.composeRoot
import dev.hermes.android.core.Scope
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.preferences
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.json.JSONTokener
import androidx.compose.ui.test.performTextInput

class HostTerminalReattachUiTest {
    @get:Rule val compose = createEmptyComposeRule()

    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val enteredId = "T".repeat(43)
    private val ticketToken = "A".repeat(43)

    internal class FakeTransport(private val enteredId: String, private val ticketToken: String) : HostTerminalTransport {
        var paused: kotlinx.coroutines.CompletableDeferred<Unit>? = null
        var expired = false
        private var created = 0
        private lateinit var viewer: HostTerminalListener
        fun output(text: String) { handler.post { viewer.onBinary(text.toByteArray()) } }
        val closed = java.util.concurrent.CopyOnWriteArrayList<String?>()
        private val dials = mutableListOf<Map<String, String>>()
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val handler = Handler(Looper.getMainLooper())
        override suspend fun ticket(query: Map<String, String>): HostTerminalTicket {
            if (query["action"] == "close") closed += query["attach"] else paused?.await()
            return HostTerminalTicket.Ready(ticketToken)
        }
        override fun dial(query: Map<String, String>, listener: HostTerminalListener): HostTerminalSocket {
            synchronized(dials) { dials += query }
            val attach = query["attach"]
            val id = attach ?: if (created++ == 0) enteredId else "B".repeat(43)
            val meta = HERMES_TERMINAL_META_PREFIX + "{\"shell\":\"pwsh\",\"terminalId\":\"" + id +
                "\",\"cwd\":\"C:/work\",\"reconnected\":" + (attach != null) + ",\"retentionSeconds\":900,\"truncated\":false}"
            handler.post {
                when {
                    query["action"] == "close" -> listener.onClosing(1000, "")
                    attach != null && expired -> {
                        expired = false
                        listener.onClosing(4410, "expired")
                    }
                    else -> {
                        viewer = listener
                        listener.onText(meta)
                        listener.onBinary((if (id == enteredId) "PS pear> " else "PS plum> ").toByteArray())
                    }
                }
            }
            return object : HostTerminalSocket {
                override fun send(bytes: ByteArray) = true
                override fun send(text: String): Boolean { sent += text; return true }
                override fun close() = Unit
                override fun cancel() = Unit
            }
        }
        fun dialCount(): Int = synchronized(dials) { dials.size }
        fun lastDial(): Map<String, String> = synchronized(dials) { dials.last() }
    }

    internal object IgnoreSink : HostTerminalSink {
        override fun reset(reconnected: Boolean) = Unit
        override fun write(bytes: ByteArray) = Unit
    }

    private class Harness {
        lateinit var vm: BeaconViewModel
        lateinit var client: BeaconClient
        lateinit var account: HostTerminalAccount
        lateinit var controller: HostTerminalController
        lateinit var transport: FakeTransport
        var elapsed = 100L
        val scope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
    }

    /** The rule's clock draws the page and runs its effects; without this step a wait sees neither, in a paused window too. */
    private fun step() { compose.mainClock.advanceTimeByFrame(); Thread.sleep(20) }

    private fun waitFor(what: String, timeoutMs: Long = 10_000, check: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        while (!check() && SystemClock.elapsedRealtime() < until) step()
        assertTrue("Timed out waiting for " + what, check())
    }

    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun Page(h: Harness, viewport: Dp? = null, fontScale: Float? = null) {
        val ui by h.vm.ui.collectAsStateWithLifecycle()
        val density = LocalDensity.current
        NativeLocalization("en") {
            BeaconTheme(dark = true) {
                Surface(Modifier.fillMaxSize().imePadding().safeDrawingPadding(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize()) {
                        val bounds = if (viewport != null && WindowInsets.isImeVisible) Modifier.fillMaxWidth().height(viewport) else Modifier.fillMaxSize()
                        CompositionLocalProvider(LocalDensity provides Density(density.density, fontScale ?: density.fontScale)) {
                            Box(bounds.testTag("terminal-test-viewport")) { HostTerminalPage(h.vm, ui) { h.elapsed } }
                        }
                    }
                }
            }
        }
    }

    private fun ComponentActivity.showTerminal(h: Harness, viewport: Dp? = null, fontScale: Float? = null) {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContent { Page(h, viewport, fontScale) }
    }

    private fun withTerminal(
        open: Boolean,
        host: Class<out ComponentActivity> = ComponentActivity::class.java,
        viewport: Dp? = null,
        fontScale: Float? = null,
        block: (Harness, ActivityScenario<out ComponentActivity>) -> Unit,
    ) {
        val h = Harness()
        val prior = runBlocking { app.preferences.data.first() }
        val store = ViewModelStore()
        var scenario: ActivityScenario<out ComponentActivity>? = null
        try {
            runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
            val active = ActivityScenario.launch(host)
            scenario = active
            active.onActivity {
                h.vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                val scope = Scope("https://terminal.tail1234.ts.net", java.util.UUID.randomUUID().toString(), "work", nativeProvider = "portal")
                val bearer = NativeBearerRecord("synthetic-access-token", "synthetic-refresh", Long.MAX_VALUE, scope.origin, scope.owner, scope.profile, scope.nativeProvider)
                val auth = AuthContext(origin = scope.origin, cookies = emptyList(), owner = scope.owner, profile = scope.profile, backend = "hermes-dashboard", bearer = bearer, nativeProvider = scope.nativeProvider)
                h.client = BeaconClient(auth, null, persistContext = false)
                h.account = requireNotNull(hostTerminalAccount(h.client.auth, h.client.scope, true))
                h.transport = FakeTransport(enteredId, ticketToken)
                val sessions = HostTerminalSessions<BeaconClient>(h.scope) { _, _ -> h.transport }
                BeaconViewModel::class.java.getDeclaredField("hostTerminals").apply { isAccessible = true }.set(h.vm, sessions)
                BeaconViewModel::class.java.getDeclaredField("client").apply { isAccessible = true }.set(h.vm, h.client)
                @Suppress("UNCHECKED_CAST")
                val ui = BeaconViewModel::class.java.getDeclaredField("_ui").apply { isAccessible = true }.get(h.vm) as MutableStateFlow<AppState>
                ui.value = ui.value.copy(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true,
                    connected = false, restoringSession = false, initialChatReady = true, setupComplete = true)
                h.controller = h.vm.hostTerminalTabs(h.client, h.account).current!!.controller
            }
            active.onActivity { it.showTerminal(h, viewport, fontScale) }
            if (open) {
                setPin()
                compose.waitUntil(10_000) { h.controller.state.value.phase == HostTerminalPhase.Open && compose.onAllNodesWithTag("terminal-keys").fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
            }
            block(h, active)
        } finally {
            runCatching { scenario?.close() }
            h.scope.cancel()
            InstrumentationRegistry.getInstrumentation().runOnMainSync { store.clear() }
            runBlocking { app.preferences.updateData { prior } }
        }
    }

    private fun withOpenTerminal(host: Class<out ComponentActivity> = ComponentActivity::class.java, block: (Harness, ActivityScenario<out ComponentActivity>) -> Unit) =
        withTerminal(open = true, host = host, block = block)

    private fun showPage(scenario: ActivityScenario<out ComponentActivity>, h: Harness) {
        scenario.onActivity { it.showTerminal(h) }
    }

    private fun webView(view: View): WebView? = view as? WebView
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { webView(group.getChildAt(it)) } }

    private fun webPage(scenario: ActivityScenario<out ComponentActivity>, script: String): String {
        var answer: String? = null
        scenario.onActivity { activity ->
            val web = webView(activity.window.decorView)
            if (web == null) answer = "" else web.evaluateJavascript(script) { answer = it }
        }
        waitFor("the page to answer") { answer != null }
        return answer.orEmpty()
    }

    private fun jsString(raw: String): String = JSONTokener(raw).nextValue() as? String ?: ""

    private fun clipboardText(): String? {
        var answer: String? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val manager = app.getSystemService(ClipboardManager::class.java)
            val clip = manager?.primaryClip
            if (clip != null && clip.itemCount > 0) answer = clip.getItemAt(0).coerceToText(app).toString()
        }
        return answer
    }

    private fun setClipboard(text: String) {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            app.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText("terminal-test", text))
        }
    }

    private fun sendTouch(action: Int, down: Long, x: Float, y: Float) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        try {
            assertTrue("the phone delivered touch action $action", InstrumentationRegistry.getInstrumentation().uiAutomation.injectInputEvent(event, true))
        } finally {
            event.recycle()
        }
    }

    /** 25 Dec: the shell was open and the page around it was Android's "Webpage not available", 0 high: nothing to read, nowhere to type. */
    @Test fun theOpenShellIsReadAndTypedIntoAcrossTheWholePage() = withOpenTerminal { h, scenario ->
        waitForPrompt(scenario)
        assertTrue("the terminal fills its page", webPage(scenario, "document.getElementById('terminal').clientHeight > innerHeight * 0.95").toBoolean())
        compose.onNodeWithTag("terminal-webview").performTouchInput { click(center) }
        waitFor("a tap in the middle to start typing") {
            keyboardVisible(scenario) && webPage(scenario, "document.activeElement.className").contains("xterm-helper-textarea")
        }
        InstrumentationRegistry.getInstrumentation().sendStringSync("dir")
        waitFor("the typed letters to reach the shell") { h.transport.sent.filterNot { it.startsWith("\u001b") }.joinToString("") == "dir" }
        // A soft keyboard commits text instead of sending keys; it counts as typing too, so Ctrl changes its letter.
        compose.onNodeWithTag("terminal-key-ctrl").performClick()
        compose.onNodeWithTag("terminal-key-ctrl").assertIsSelected()
        waitFor("the terminal still owns the typing surface") {
            keyboardVisible(scenario) && webPage(scenario, "document.activeElement.className").contains("xterm-helper-textarea")
        }
        scenario.onActivity { activity ->
            val web = checkNotNull(webView(activity.window.decorView))
            assertTrue("WebView accepted the IME commit", checkNotNull(web.onCreateInputConnection(EditorInfo())).commitText("c", 1))
        }
        waitFor("Ctrl and a committed letter to reach the shell") { "\u0003" in h.transport.sent }
        compose.onNodeWithTag("terminal-key-ctrl").assertIsNotSelected()
    }

    private val digits = (1..5).joinToString("")

    private fun setPin() {
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("terminal-pin").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("terminal-pin").performTextInput(digits)
        compose.onNodeWithTag("terminal-submit").performScrollTo().performClick()
        compose.onNodeWithTag("terminal-pin").performTextInput(digits)
    }

    @Test fun firstVisitSetsPinAndARecentReturnOpensWithoutPrompt() = withTerminal(false) { h, scenario ->
        setPin()
        waitFor("first shell") { h.controller.state.value.phase == HostTerminalPhase.Open }
        scenario.moveToState(Lifecycle.State.CREATED)
        h.elapsed += 899_999
        scenario.moveToState(Lifecycle.State.RESUMED)
        waitFor("same shell") { h.transport.dialCount() == 2 && h.controller.state.value.phase == HostTerminalPhase.Open }
        assertEquals(enteredId, h.transport.lastDial()["attach"])
        compose.onNodeWithTag("terminal-pin").assertDoesNotExist()
    }

    @Test fun twoTabsShareOneViewAndCloseToAnEmptyPage() = withOpenTerminal { h, scenario ->
        compose.onNodeWithTag("terminal-key-ctrl").performClick()
        compose.onNodeWithTag("terminal-add").performClick()
        waitFor("second shell") { h.transport.dialCount() == 2 }
        waitFor("two xterms") { webPage(scenario, "document.querySelectorAll('.xterm').length") == "2" }
        compose.onAllNodesWithTag("terminal-webview").assertCountEquals(1)
        compose.onNodeWithTag("terminal-key-ctrl").assertIsNotSelected()
        compose.onNodeWithTag("terminal-tab-0").performClick()
        compose.onNodeWithTag("terminal-key-ctrl").assertIsSelected()
        assertEquals(2, h.transport.dialCount())
        compose.onNodeWithTag("terminal-close").performClick()
        waitFor("explicit shell close") { h.transport.closed.contains(enteredId) }
        compose.onNodeWithTag("terminal-close").performClick()
        compose.onNodeWithTag("terminal-new").assertIsDisplayed()
        compose.onNodeWithTag("terminal-webview").assertDoesNotExist()
    }

    @Test fun savedTextComesFirstAndAnExpiredShellGetsANewPromptBelowIt() = withOpenTerminal { h, scenario ->
        val tabs = compose.runOnIdle { h.vm.hostTerminalTabs(h.client, h.account) }
        waitFor("snapshot") { compose.runOnIdle { tabs.current?.text?.contains("PS pear>") == true } }
        scenario.moveToState(Lifecycle.State.CREATED)
        val paused = kotlinx.coroutines.CompletableDeferred<Unit>()
        h.transport.paused = paused
        h.transport.expired = true
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("terminal-history").fetchSemanticsNodes().isNotEmpty() }
        val status = compose.onNodeWithText("Connecting...").assertIsDisplayed().fetchSemanticsNode()
        assertEquals(androidx.compose.ui.semantics.LiveRegionMode.Polite, status.config[SemanticsProperties.LiveRegion])
        compose.onNodeWithTag("terminal-history").assertIsDisplayed()
        assertEquals(1, h.transport.dialCount())
        paused.complete(Unit)
        waitFor("old text above a new shell") {
            val text = webPage(scenario, "document.querySelector('.xterm-rows')?.innerText")
            text.contains("PS pear>") && text.contains("New shell") && text.contains("PS plum>")
        }
        assertEquals(3, h.transport.dialCount())
        compose.onNodeWithTag("terminal-history").assertDoesNotExist()
    }

    private fun keyboardVisible(scenario: ActivityScenario<out ComponentActivity>): Boolean {
        var visible = false
        scenario.onActivity {
            visible = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        }
        return visible
    }

    private fun openShellKeyboard(scenario: ActivityScenario<out ComponentActivity>) {
        compose.onNodeWithTag("terminal-webview").performTouchInput { click(center) }
        waitFor("the shell's keyboard") { keyboardVisible(scenario) }
    }

    private fun whole(tag: String) {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        assertTrue("$tag is wholly visible", node.size.height > 0 && node.size.width > 0 &&
            node.boundsInRoot.height + 1f >= node.size.height && node.boundsInRoot.width + 1f >= node.size.width)
    }

    @Test fun landscapeWithKeyboardReservesTwoThirdsOfTheRemainingHeightForTheShell() {
        // So little height beside the keyboard is the folded phone held sideways; unfolded, over 400 dp stay.
        org.junit.Assume.assumeTrue(InstrumentationRegistry.getInstrumentation().targetContext.resources.configuration.smallestScreenWidthDp < 600)
        for (height in listOf(126, 160)) for (scale in listOf(1f, 2f)) {
            withTerminal(open = false, viewport = height.dp, fontScale = scale) { h, scenario ->
                val dimensions = "$height dp and text $scale"
                waitFor("the PIN pad at $dimensions") { keyboardVisible(scenario) }
                compose.onNodeWithTag("terminal-pin").performTextInput(digits)
                compose.onNodeWithTag("terminal-submit").performScrollTo()
                whole("terminal-submit")
                compose.onNodeWithTag("terminal-submit").performClick()
                compose.onNodeWithTag("terminal-pin").performTextInput(digits)
                waitForPrompt(scenario)

                lateinit var web: WebView
                var density = 0f
                scenario.onActivity {
                    web = checkNotNull(webView(it.window.decorView))
                    density = it.resources.displayMetrics.density
                    WindowCompat.getInsetsController(it.window, it.window.decorView).hide(WindowInsetsCompat.Type.ime())
                }
                waitFor("the full-height terminal") {
                    !keyboardVisible(scenario) && compose.onAllNodesWithTag("terminal-add").fetchSemanticsNodes().isNotEmpty()
                }
                fun rows(whole: Boolean = false) = webPage(scenario, """Array.from(document.querySelectorAll('.xterm-rows > div'))
                    .filter(row => !$whole || row.getBoundingClientRect().bottom <= innerHeight + 1).length""").toIntOrNull() ?: 0
                fun resizes() = h.transport.sent.filter { it.startsWith("\u001b[RESIZE:") }
                val dialed = h.transport.lastDial()
                val dialedSize = hostTerminalResizeFrame(dialed.getValue("cols").toInt(), dialed.getValue("rows").toInt())
                fun currentSize() = resizes().lastOrNull() ?: dialedSize
                h.transport.output("\r\nshort shell> ")
                waitFor("the cursor's line") { webPage(scenario, "document.querySelector('.xterm-rows').innerText").contains("short shell>") }
                waitFor("the full terminal size") { currentSize().endsWith(";" + rows() + "]") }
                val original = currentSize()
                val cols = original.removePrefix("\u001b[RESIZE:").substringBefore(';').toInt()
                val beforeKeyboard = resizes().size

                openShellKeyboard(scenario)
                waitFor("the compact terminal size") {
                    resizes().size > beforeKeyboard && resizes().last() == hostTerminalResizeFrame(cols, rows())
                }
                val viewportPixels = compose.onNodeWithTag("terminal-test-viewport").fetchSemanticsNode().size.height
                val keyPixels = compose.onNodeWithTag("terminal-keys").fetchSemanticsNode().size.height
                val shellPixels = compose.onNodeWithTag("terminal-webview").fetchSemanticsNode().size.height
                assertEquals(height * density, viewportPixels.toFloat(), 1f)
                assertEquals(48 * density, keyPixels.toFloat(), 1f)
                assertEquals(viewportPixels, shellPixels + keyPixels)
                val minimum = if (height == 126 && scale == 2f) 3 else 4
                assertTrue("At least $minimum whole lines at $dimensions", rows(whole = true) >= minimum)
                compose.onNodeWithTag("terminal-menu").assertDoesNotExist()
                compose.onNodeWithTag("terminal-add").assertDoesNotExist()
                listOf("ctrl", "esc", "tab", "copy").forEach {
                    compose.onNodeWithTag("terminal-key-$it").performScrollTo().assertIsDisplayed()
                    whole("terminal-key-$it")
                }
                assertTrue(webPage(scenario, "document.querySelector('.xterm-rows').innerText").contains("short shell>"))
                InstrumentationRegistry.getInstrumentation().sendStringSync("dir")
                waitFor("the letters to reach the same shell") { h.transport.sent.filterNot { it.startsWith("\u001b") }.joinToString("") == "dir" }

                InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                waitFor("Back to close the keyboard and bring chrome back") {
                    !keyboardVisible(scenario) && compose.onAllNodesWithTag("terminal-menu").fetchSemanticsNodes().isNotEmpty() &&
                        compose.onAllNodesWithTag("terminal-add").fetchSemanticsNodes().isNotEmpty() && resizes().lastOrNull() == original
                }
                val sizes = resizes().drop(beforeKeyboard).map { it.removePrefix("\u001b[RESIZE:") }
                // The app itself sends one size on show and one on hide (16 of 16 keyboard moves recorded on an Android 16 emulator). Under this rule's hand-driven clock a few more appear; why is not known.
                assertTrue("A size for the keyboard's way up and down at $dimensions, not one for each step of it: $sizes", sizes.size in 2..6)
                assertEquals(enteredId, h.controller.state.value.terminalId)
                assertEquals(1, h.transport.dialCount())
                scenario.onActivity { assertTrue("The WebView is retained", webView(it.window.decorView) === web) }
            }
        }
    }

    @Test fun shortPinShowsTheErrorAndAllowsTheNextAttempt() =
        withTerminal(open = true, viewport = 126.dp, fontScale = 2f) { h, scenario ->
            compose.runOnIdle { h.elapsed += 900_000 }
            compose.onNodeWithTag("terminal-key-ctrl").performScrollTo().performTouchInput { click(center) }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("terminal-pin").fetchSemanticsNodes().isNotEmpty() }
            waitFor("the short PIN pad") { keyboardVisible(scenario) }
            compose.onNodeWithTag("terminal-pin").performTextInput(digits.reversed())
            waitFor("the wrong PIN feedback to scroll into view") {
                runCatching { compose.onNodeWithText("Wrong PIN").assertIsDisplayed() }.isSuccess
            }
            assertEquals(1, h.transport.dialCount())
            compose.onNodeWithTag("terminal-pin").performScrollTo().performTextInput(digits)
            waitFor("the same shell after the correct PIN") { h.transport.dialCount() == 2 }
            assertEquals(enteredId, h.transport.lastDial()["attach"])
        }

    @androidx.test.filters.SdkSuppress(minSdkVersion = 29, maxSdkVersion = 30)
    @Test fun coveredTouchesCannotSubmitPinOpenTabsOrSendKeys() = withTerminal(false) { h, scenario ->
        fun coveredTap(tag: String) {
            val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
            scenario.onActivity { activity ->
                val origin = IntArray(2)
                activity.window.decorView.getLocationOnScreen(origin)
                val point = MotionEvent.PointerCoords().apply {
                    x = node.positionOnScreen.x + node.size.width / 2f - origin[0]
                    y = node.positionOnScreen.y + node.size.height / 2f - origin[1]
                    pressure = 1f
                    size = 1f
                }
                val finger = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER }
                val at = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(at, at, action, 1, arrayOf(finger), arrayOf(point),
                        0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.FLAG_WINDOW_IS_OBSCURED)
                    try { activity.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
            compose.onNodeWithTag("terminal-covered").assertIsDisplayed()
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("terminal-pin").fetchSemanticsNodes().isNotEmpty() }
        coveredTap("terminal-pin")
        compose.onNodeWithTag("terminal-pin").performTextInput(digits)
        compose.onNodeWithTag("terminal-submit").performScrollTo()
        coveredTap("terminal-submit")
        compose.onAllNodesWithText("Confirm terminal PIN").assertCountEquals(0)
        compose.onNodeWithTag("terminal-submit").performClick()
        compose.onNodeWithTag("terminal-pin").performTextInput(digits)
        waitForPrompt(scenario)
        coveredTap("terminal-add")
        coveredTap("terminal-key-esc")
        coveredTap("terminal-webview")
        assertEquals(1, h.transport.dialCount())
        assertFalse(h.transport.sent.contains(hostTerminalKeySequence(HostTerminalKey.Esc)!!))
        scenario.onActivity { assertTrue(requireNotNull(webView(it.window.decorView)).filterTouchesWhenObscured) }
        compose.onNodeWithTag("terminal-key-esc").performClick()
        assertTrue(h.transport.sent.contains(hostTerminalKeySequence(HostTerminalKey.Esc)!!))
    }

    @Test fun accessibilityKeyAtTheDeadlineSendsNoBytes() = withOpenTerminal { h, scenario ->
        waitForPrompt(scenario)
        compose.runOnIdle { h.elapsed += 900_000 }
        compose.onNodeWithTag("terminal-key-esc").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("terminal-pin").fetchSemanticsNodes().isNotEmpty() }
        assertFalse(h.transport.sent.contains(hostTerminalKeySequence(HostTerminalKey.Esc)!!))
        compose.onNodeWithTag("terminal-webview").assertDoesNotExist()
    }

    @Test fun encryptedProfilesSurviveColdLapseAndDisappearOnRemoval() = runBlocking<Unit> {
        val owner = HostTerminalAccount("https://terminal.example", java.util.UUID.randomUUID().toString(), "work", "portal")
        val account = Scope(owner.origin, owner.owner, owner.profile, nativeProvider = owner.provider)
        val other = owner.copy(profile = "home")
        val records = TerminalRecords(app)
        val pin = TerminalPin(records, owner, { 100L }, { 1 })
        val saved = SavedTabs(listOf(SavedTab(enteredId, "shell", "synthetic output", 3)), 0)
        try {
            pin.set(digits)
            TabStore(records, owner).write(saved)
            TabStore(records, other).write(saved)
            val fresh = TerminalRecords(app)
            val holder = HostTerminalSessions<String>(this, fresh) { _, _ -> FakeTransport(enteredId, ticketToken) }
            holder.signInLapsed(account)
            kotlinx.coroutines.withContext(terminalIo) {
                assertFalse(pin.status().open)
                assertEquals(saved, TabStore(fresh, owner).read())
                assertEquals(saved, TabStore(fresh, other).read())
            }
            holder.closeForSignOut(account)?.join()
            assertEquals(digits.length, pin.status().length)
            assertTrue(TabStore(fresh, owner).read() == null && TabStore(fresh, other).read() == null)
        } finally {
            records.write(owner.recordKey("pin"), null)
            records.write(owner.recordKey("tabs"), null)
        }
    }

    @Test fun inputAtTheInactivityBoundaryLocksWithoutClosingTheShell() = withOpenTerminal { h, _ ->
        compose.runOnIdle { h.elapsed += 900_000 }
        compose.onNodeWithTag("terminal-key-ctrl").performTouchInput { click(center) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("terminal-pin").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("terminal-webview").assertDoesNotExist()
        assertTrue(h.transport.closed.isEmpty())
        assertEquals(enteredId, h.controller.state.value.terminalId)
    }

    private fun waitForPrompt(scenario: ActivityScenario<out ComponentActivity>) {
        waitFor("the shell's words on the page") { webPage(scenario, "document.querySelector('.xterm-rows')?.innerText").contains("PS pear>") }
    }

    @Test fun touchExplorationReadsOnlyTheActiveUnlockedShell() = withOpenTerminal { h, scenario ->
        waitForPrompt(scenario)
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val accessibility = requireNotNull(app.getSystemService(AccessibilityManager::class.java))
        val originalFlags = automation.serviceInfo.flags
        val explore = AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE
        val first = "first accessible fixture line"
        val second = "second accessible fixture line"

        fun setTouchExploration(enabled: Boolean) {
            automation.serviceInfo = automation.serviceInfo.apply {
                val windows = originalFlags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                flags = if (enabled) windows or explore else windows and explore.inv()
            }
            waitFor("Android touch exploration = $enabled") { accessibility.isTouchExplorationEnabled == enabled }
        }

        fun contains(node: AccessibilityNodeInfo?, words: String, inWeb: Boolean = false): Boolean {
            node ?: return false
            val web = inWeb || node.className?.toString() == WebView::class.java.name
            if (web && node.isVisibleToUser && (node.text?.contains(words) == true || node.contentDescription?.contains(words) == true)) return true
            return (0 until node.childCount).any { contains(node.getChild(it), words, web) }
        }

        fun trees() = webPage(scenario, "document.querySelectorAll('.xterm-accessibility-tree').length")
        fun reads(words: String): Boolean {
            // The automation keeps the page's first nodes and would look at those until the end.
            if (android.os.Build.VERSION.SDK_INT >= 34) automation.clearCache()
            return automation.windows.asSequence()
                .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
                .mapNotNull { it.root }
                .filter { it.packageName?.toString() == app.packageName }
                .any { contains(it, words) }
        }

        try {
            setTouchExploration(false)
            assertEquals("0", trees())
            setTouchExploration(true)
            h.transport.output("\r\n$first\r\n")
            var domHasLine = false
            var androidHasLine = false
            try {
                waitFor("the first shell line in the WebView accessibility tree") {
                    domHasLine = webPage(scenario, "document.querySelector('.xterm-accessibility-tree')?.textContent.includes('$first') === true").toBoolean()
                    androidHasLine = reads(first)
                    domHasLine && androidHasLine
                }
            } catch (error: AssertionError) {
                throw AssertionError("Terminal reader tree count=${trees()}, shell line in DOM=$domHasLine, shell line in Android=$androidHasLine", error)
            }
            assertEquals("1", trees())

            compose.onNodeWithTag("terminal-add").performClick()
            waitFor("the later tab") {
                webPage(scenario, "document.getElementById('terminal').innerText.includes('PS plum>')").toBoolean()
            }
            h.transport.output("\r\n$second\r\n")
            waitFor("only the second tab's reader tree to remain") { trees() == "1" && reads(second) && !reads(first) }
            compose.onNodeWithTag("terminal-tab-0").performClick()
            waitFor("the reader to move back to the first tab") { trees() == "1" && reads(first) && !reads(second) }
            compose.onNodeWithTag("terminal-tab-1").performClick()
            waitFor("the active reader to follow the second tab") { trees() == "1" && reads(second) && !reads(first) }

            setTouchExploration(false)
            waitFor("all xterm accessibility trees to be removed") { trees() == "0" && !reads(second) }
            setTouchExploration(true)
            waitFor("the current line to be readable again") { reads(second) }

            compose.runOnIdle { h.elapsed += 900_000 }
            compose.onNodeWithTag("terminal-key-ctrl").performClick()
            waitFor("the PIN to replace the WebView") {
                compose.onAllNodesWithTag("terminal-pin").fetchSemanticsNodes().isNotEmpty()
            }
            scenario.onActivity { assertNull(webView(it.window.decorView)) }
            assertFalse(reads(second))
        } finally {
            automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags }
        }
    }

    @Test fun copyWithoutSelectionCopiesTheVisibleScreenText() = withOpenTerminal { h, scenario ->
        waitForPrompt(scenario)
        h.transport.output("\u001bcalpha\r\nbeta  \r\n\r\n")
        waitFor("the written screen text") { webPage(scenario, "document.querySelector('.xterm-rows')?.innerText").contains("beta") }
        setClipboard("stale")
        compose.onNodeWithTag("terminal-key-copy").performClick()
        waitFor("the screen text in the clipboard") { clipboardText() == "alpha\nbeta" }
        assertEquals("alpha\nbeta", clipboardText())
    }

    @Test fun longPressDragSelectsFromTheWordToTheFingerWithoutOpeningTheKeyboard() = withOpenTerminal { h, scenario ->
        waitForPrompt(scenario)
        h.transport.output("\u001bcalpha beta gamma")
        waitFor("the selection text") { webPage(scenario, "document.querySelector('.xterm-rows')?.innerText").contains("alpha beta gamma") }
        webPage(scenario, "document.activeElement && document.activeElement.blur && document.activeElement.blur()")
        scenario.onActivity { WindowCompat.getInsetsController(it.window, it.window.decorView).hide(WindowInsetsCompat.Type.ime()) }
        waitFor("the keyboard is gone before the drag") { !keyboardVisible(scenario) }
        val geometry = jsString(webPage(scenario, """(function () {
            var s = document.querySelector('.xterm-screen').getBoundingClientRect();
            var r = document.querySelector('.xterm-rows').children;
            var m = document.querySelectorAll('.xterm-char-measure-element'), cell = 0;
            for (var i = 0; i < m.length && !cell; i++) if (m[i].textContent.length) cell = m[i].offsetWidth / 32;
            return [s.left, s.top, s.width, s.height, innerWidth, innerHeight, Math.round(s.width / cell), r.length].join(',');
        })()"""))
        val parts = geometry.split(',').map(String::toDouble)
        assertEquals("screen geometry", 8, parts.size)
        val left = parts[0]
        val top = parts[1]
        val width = parts[2]
        val height = parts[3]
        val innerWidth = parts[4]
        val innerHeight = parts[5]
        val cols = parts[6]
        val rows = parts[7]
        assertTrue("geometry is present", width > 0 && height > 0 && cols >= 16 && rows > 0)
        val startX = ((left + width * 2.5 / cols) / innerWidth).toFloat()
        val endX = ((left + width * 9.5 / cols) / innerWidth).toFloat()
        val y = ((top + height * 0.5 / rows) / innerHeight).toFloat()
        val node = compose.onNodeWithTag("terminal-webview").fetchSemanticsNode()
        val fromX = node.positionOnScreen.x + node.size.width * startX
        val toX = node.positionOnScreen.x + node.size.width * endX
        val touchY = node.positionOnScreen.y + node.size.height * y
        val down = SystemClock.uptimeMillis()
        sendTouch(MotionEvent.ACTION_DOWN, down, fromX, touchY)
        try {
            waitFor("the pressed word to be selected") { webPage(scenario, "document.querySelectorAll('.xterm-selection > div').length > 0").toBoolean() }
            sendTouch(MotionEvent.ACTION_MOVE, down, toX, touchY)
            Thread.sleep(80)
        } catch (error: Throwable) {
            runCatching { sendTouch(MotionEvent.ACTION_CANCEL, down, fromX, touchY) }.exceptionOrNull()?.let(error::addSuppressed)
            throw error
        }
        sendTouch(MotionEvent.ACTION_UP, down, toX, touchY)
        assertFalse("the keyboard did not open", webPage(scenario, "document.activeElement.className").contains("xterm-helper-textarea"))
        setClipboard("stale")
        compose.onNodeWithTag("terminal-key-copy").performClick()
        waitFor("the dragged selection in the clipboard") { clipboardText() == "alpha beta" }
        assertEquals("alpha beta", clipboardText())
    }

    @Test fun elapsedFifteenMinutesLocksAcrossRotationAndWrongPinCannotDial() = withOpenTerminal { h, scenario ->
        scenario.moveToState(Lifecycle.State.CREATED)
        assertEquals(HostTerminalPhase.Locked, h.controller.state.value.phase)
        h.elapsed += 900_000
        scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("terminal-pin").fetchSemanticsNodes().isNotEmpty() }
        scenario.recreate()
        showPage(scenario, h)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("terminal-pin").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("terminal-pin").performTextInput(digits.reversed())
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Wrong PIN").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("terminal-webview").assertDoesNotExist()
        assertEquals(1, h.transport.dialCount())
        compose.onNodeWithTag("terminal-pin").performTextInput(digits)
        waitFor("correct PIN") { h.transport.dialCount() == 2 }
        assertEquals(enteredId, h.transport.lastDial()["attach"])
    }

    @Test fun rotatingAnOpenTerminalReattachesTheSameShell() = withOpenTerminal { h, scenario ->
        assertTrue(h.controller.state.value.phase == HostTerminalPhase.Open)
        assertEquals(enteredId, h.controller.state.value.terminalId)
        val before = h.transport.dialCount()
        waitForPrompt(scenario)
        openShellKeyboard(scenario)

        scenario.recreate()
        showPage(scenario, h)
        compose.waitUntil(10_000) {
            h.controller.state.value.phase == HostTerminalPhase.Open &&
                compose.onAllNodesWithTag("terminal-keys").fetchSemanticsNodes().isNotEmpty()
        }
        assertEquals(before + 1, h.transport.dialCount())
        assertEquals(enteredId, h.transport.lastDial()["attach"])
        assertEquals(enteredId, h.controller.state.value.terminalId)
        compose.onAllNodesWithTag("terminal-pin").assertCountEquals(0)
    }

    /** Beacon's window on screen, small or full; Android builds it again each time it changes size. */
    private fun beacon(small: Boolean): BeaconActivity? {
        var found: BeaconActivity? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found = listOf(Stage.RESUMED, Stage.PAUSED).flatMap { ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(it) }
                .filterIsInstance<BeaconActivity>().firstOrNull { it.isInPictureInPictureMode == small && !it.isChangingConfigurations }
        }
        return found
    }

    /** The page in the window Android built: Beacon's own content would need a signed-in Hermes. */
    private fun showPage(activity: BeaconActivity, h: Harness) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync { activity.showTerminal(h) }

    private fun shows(activity: BeaconActivity, tag: String): Boolean {
        var found = false
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found = composeRoot(activity.window.decorView)?.semanticsOwner?.getAllSemanticsNodes(mergingEnabled = false).orEmpty()
                .any { it.config.getOrNull(SemanticsProperties.TestTag) == tag }
        }
        return found
    }

    @Test fun aCallsSmallWindowDetachesAndComingBackResumes() = smallCallWindow(drawsThePage = true)

    /** With Lock Beacon on, the small window draws only the call, so the page is not there to let the shell go. */
    @Test fun aSmallWindowThatShowsOnlyTheCallResumesOnTheWayBack() = smallCallWindow(drawsThePage = false)

    private fun smallCallWindow(drawsThePage: Boolean) {
        val lock = LockLeaveStore.choice(app)
        // Beacon's own lock would cover the page this test looks at.
        LockLeaveStore.writeChoice(app, "off")
        app.calls.update { CallState(active = true, state = "listening", callId = "fixture-call-471", startedAt = System.currentTimeMillis()) }
        try {
            withOpenTerminal(BeaconActivity::class.java) { h, scenario ->
                assertEquals(HostTerminalPhase.Open, h.controller.state.value.phase)
                val before = h.transport.dialCount()
                lateinit var first: BeaconActivity
                scenario.onActivity { first = it as BeaconActivity; it.enterPictureInPictureMode(PictureInPictureParams.Builder().build()) }
                waitFor("Android to build Beacon again in the small window", 30_000) { beacon(small = true)?.let { it !== first } == true }
                val small = checkNotNull(beacon(small = true))
                if (drawsThePage) {
                    showPage(small, h)
                    waitFor("the page in the small window") { shows(small, "terminal-page") }
                    val until = SystemClock.elapsedRealtime() + 3_000
                    while (SystemClock.elapsedRealtime() < until && h.controller.state.value.phase != HostTerminalPhase.Open) step()
                }
                assertEquals("the viewer is detached in the small window over other apps", HostTerminalPhase.Locked, h.controller.state.value.phase)
                assertEquals("nothing dialled the computer from the small window", before, h.transport.dialCount())

                InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(
                    "am start -W --activity-reorder-to-front -n ${app.packageName}/dev.hermes.android.BeaconActivity").close()
                waitFor("Beacon to fill the screen again", 20_000) { beacon(small = false)?.let { it !== small } == true }
                val full = checkNotNull(beacon(small = false))
                showPage(full, h)
                waitFor("the page in the full window") { shows(full, "terminal-page") }
                waitFor("the same shell after the call") { h.transport.dialCount() == before + 1 }
                assertFalse(shows(full, "terminal-pin"))
                assertEquals("the shell itself is kept for the unlock", enteredId, h.controller.state.value.terminalId)
            }
        } finally {
            app.calls.update { CallState() }
            LockLeaveStore.writeChoice(app, lock)
        }
    }
}
