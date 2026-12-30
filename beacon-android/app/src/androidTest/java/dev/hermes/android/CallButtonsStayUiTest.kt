package dev.hermes.android

import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.ui.CallUiActions
import dev.hermes.android.ui.LiveCallDock
import dev.hermes.android.ui.LiveCallSurface
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeWindowLayout
import dev.hermes.android.ui.nativeContrast
import dev.hermes.android.ui.touchCallControl
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.voice.CallController
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolApproval
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Row 492: during a call Mute and End call are whole and take a touch, with the keyboard open beside the chat, in a low sideways window,
 * and while the card that asks for an answer is up. No word on the card's answers breaks. The unfolded tests need the owner's size
 * (device-test.py --unfolded), the sideways ones a phone; each is skipped on the other. Synthetic call state only.
 */
class CallButtonsStayUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val automation get() = InstrumentationRegistry.getInstrumentation().uiAutomation
    private var priorKeyboard: String? = null
    private var dark by mutableStateOf(false)

    private val approval = CallToolApproval("request-1", "p".repeat(32), "write_file", org.json.JSONObject()
        .put("path", "/data/Documents/Notes/plan.md").put("content", (1..12).joinToString("\n") { "Line $it of the synthetic note." }).toString(2))
    /** All of it is in the card's lines, so there is no Details. */
    private val shortNote = CallToolApproval("request-2", "p".repeat(32), "write_file", org.json.JSONObject()
        .put("path", "/data/Documents/Notes/plan.md").put("content", "Keep the rollback note.").toString(2))
    private val answers = listOf("beacon-tool-deny", "beacon-tool-allow", "beacon-tool-allow-call")
    private val buttons = listOf("beacon-mute", "beacon-hang-up")
    private val toggle = "beacon-tool-approval-details-toggle"

    private fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use { it.readText().trim() }

    @After fun restoreKeyboardSetting() {
        val prior = priorKeyboard ?: return
        shell(if (prior == "null" || prior.isBlank()) "settings delete secure show_ime_with_hard_keyboard" else "settings put secure show_ime_with_hard_keyboard $prior")
    }

    /** As Beacon's own window: the keyboard shortens what is drawn. The test's bare one is pushed up by it instead. */
    @Before fun prepareWindow() = compose.runOnUiThread {
        compose.activity.enableEdgeToEdge()
        @Suppress("DEPRECATION")
        compose.activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }

    /** At the phone's own text size [scale]: the card is a window of its own and takes it from there, not from the composition around it. */
    private fun atTextSize(scale: Float, block: () -> Unit) {
        val prior = shell("settings get system font_scale")
        try {
            shell("settings put system font_scale $scale")
            Thread.sleep(1_500)
            compose.activityRule.scenario.recreate()
            assertEquals("the text size", scale, compose.activity.resources.configuration.fontScale, .01f)
            prepareWindow()
            block()
        } finally {
            shell(if (prior == "null" || prior.isBlank()) "settings delete system font_scale" else "settings put system font_scale $prior")
            Thread.sleep(1_500)
        }
    }

    private fun insets() = checkNotNull(ViewCompat.getRootWindowInsets(compose.activity.window.decorView))
    /** It stands there, and is not only asked for. */
    private fun keyboardUp() = insets().run { getInsets(WindowInsetsCompat.Type.ime()).bottom > getInsets(WindowInsetsCompat.Type.navigationBars()).bottom }

    /** For the field with the tag [field], which keeps the cursor. The keyboard is asked for until it stands; how often that took is in the log. */
    private fun openKeyboard(field: String = "message-input") {
        if (priorKeyboard == null) priorKeyboard = shell("settings get secure show_ime_with_hard_keyboard")
        shell("settings put secure show_ime_with_hard_keyboard 1")
        compose.onNodeWithTag(field).performClick()
        var asked = 0L
        var times = 0
        compose.waitUntil(30_000) {
            if (!keyboardUp() && SystemClock.uptimeMillis() - asked > 1_000) {
                asked = SystemClock.uptimeMillis()
                times++
                compose.runOnUiThread { WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).show(WindowInsetsCompat.Type.ime()) }
            }
            keyboardUp()
        }
        settle()
        android.util.Log.i("Row492", "asked $times times, the keyboard leaves ${floor() / compose.activity.resources.displayMetrics.density} dp")
        compose.onNodeWithTag(field).assertIsFocused()
    }

    @Test(timeout = 180_000) fun setupKeepsTheFieldHeTypesInOverTheKeyboardOnAShortScreen() = setupOnAShortScreen("1080x1500", 1f, "short")
    @Test(timeout = 180_000) fun setupKeepsTheFieldInLargeTextOverTheKeyboardOnAShortScreen() = setupOnAShortScreen("1080x1500", 1.5f, "short-large")
    @Test(timeout = 180_000) fun setupKeepsTheFieldHeTypesInOverTheKeyboardSideways() = setupOnAShortScreen("2400x1080", 1f, "sideways")
    @Test(timeout = 180_000) fun setupKeepsTheFieldInLargeTextOverTheKeyboardSideways() = setupOnAShortScreen("2400x1080", 1.5f, "sideways-large")

    /** Every page of setup with a field, on a screen of [size] at 480 dpi: the field stays in sight with its letters when the keyboard rises, and the button can be reached. */
    private fun setupOnAShortScreen(size: String, text: Float, name: String) {
        try {
            shell("wm size $size"); shell("wm density 480")
            atTextSize(text) {
                var step by mutableStateOf("connect")
                val asked = mutableListOf<String>()
                compose.setContent { NativeLocalization("en") { BeaconTheme(dark = dark) {
                    dev.hermes.android.ui.SetupWizardScreen(AppState(origin = if (step == "connect") "" else "https://hermes.example", setupWizard = true, setupStep = step, restoringSession = false),
                        onProbe = { asked += it }, onSignIn = {}, onAdvancePermission = {}, onFinish = {}, onReopen = {}, onCancel = {}, modifier = Modifier.fillMaxSize().safeDrawingPadding())
                } } }
                for ((page, field, button) in listOf(Triple("connect", "setup-address", "setup-connect"), Triple("voice-key", "voice-provider-key", "setup-voice-skip"))) {
                    compose.runOnIdle { step = page }
                    compose.onNodeWithTag(field).performScrollTo()
                    compose.onNodeWithTag(field).performTextInput("hermes.example")
                    openKeyboard(field)
                    // The key page lets nobody take its picture.
                    if (page == "connect") dev.hermes.android.ui.fixUxShot("setup-$name-$page")
                    val at = place(field)
                    // A password keyboard at 1.5 text once left less than the field's 77 dp here: then its lower edge, with the letters, is what must stand.
                    val edge = insets().getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()).top - 1f
                    assertTrue("$page: the field $at does not stand between $edge and the keyboard at ${floor()}", at.bottom <= floor() && (at.top >= edge || at.height > floor() - edge))
                    assertEquals("$page: letters left in the field", 14, compose.onNodeWithTag(field).fetchSemanticsNode().config[SemanticsProperties.EditableText].length)
                    compose.onNodeWithTag(button).performScrollTo().assertIsDisplayed()
                    settle()
                    assertTrue("$page: the button ${place(button)} is under the keyboard at ${floor()}", place(button).bottom <= floor())
                    if (page == "connect") {
                        dev.hermes.android.ui.fixUxShot("setup-$name-button")
                        compose.onNodeWithTag(button).performClick()
                        compose.onNodeWithTag(field).performImeAction()
                        assertEquals("Go on the keyboard does what Continue does", List(2) { "hermes.example" }, asked)
                    }
                    // Leaving the key page saves what is typed.
                    compose.onNodeWithTag(field).performTextClearance()
                    closeKeyboard()
                }
            }
        } finally {
            shell("wm size reset"); shell("wm density reset")
            Thread.sleep(1_500)
        }
    }

    private fun closeKeyboard() {
        compose.runOnIdle { WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView).hide(WindowInsetsCompat.Type.ime()) }
        compose.waitUntil(15_000) { !keyboardUp() }
        settle()
    }

    private val setup = listOf("setup-address", "setup-connect", "voice-provider-key", "setup-voice-skip")

    /** Everything stands still: the keyboard is all the way up and the pane has followed it. Its height is told at once, the page follows in an animation. */
    private fun settle() {
        var last = ""; var since = SystemClock.uptimeMillis()
        compose.waitUntil(15_000) {
            val now = insets().getInsets(WindowInsetsCompat.Type.ime()).bottom.toString() + (buttons + answers + setup).map { tag -> compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { it.positionOnScreen } }
            if (now != last) { last = now; since = SystemClock.uptimeMillis() }
            SystemClock.uptimeMillis() - since > 600
        }
        compose.waitForIdle()
    }

    private fun exists(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    /** Where [tag] is laid out on the screen, whole, also when a part of it is cut off. */
    private fun place(tag: String) = compose.onNodeWithTag(tag).fetchSemanticsNode().let { Rect(it.positionOnScreen, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }

    /** The lowest line a finger can reach: the keyboard's upper edge, or the navigation bar's. */
    private fun floor(): Float {
        val view = compose.activity.window.decorView
        val spot = IntArray(2).also(view::getLocationOnScreen)
        return (spot[1] + view.height - insets().getInsets(WindowInsetsCompat.Type.ime() or WindowInsetsCompat.Type.navigationBars()).bottom).toFloat()
    }

    private fun assertWhole(label: String, tags: List<String>, within: String) {
        val area = place(within)
        val least = 48f * compose.activity.resources.displayMetrics.density - 1f
        for (tag in tags) {
            assertTrue("$label: $tag is drawn", exists(tag))
            val b = place(tag)
            assertTrue("$label: $tag is at least 48 dp: $b", b.width >= least && b.height >= least)
            assertTrue("$label: $tag is whole in $within: $b in $area", b.left >= area.left - 1 && b.top >= area.top - 1 && b.right <= area.right + 1 && b.bottom <= area.bottom + 1)
            assertTrue("$label: $tag is above the keyboard: $b, ${floor()}", b.bottom <= floor() + 1)
        }
    }

    private fun layoutOf(tag: String) = mutableListOf<TextLayoutResult>()
        .also { compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(it) }.singleOrNull()

    /** No line of the heading, Deny, Allow once or Details ends inside a word. With [oneLine] Deny and Allow once take one line each. */
    private fun assertWords(label: String, oneLine: Boolean = true) {
        for (tag in listOf("beacon-tool-approval-heading", "beacon-tool-deny", "beacon-tool-allow", toggle)) {
            if (!exists(tag)) continue
            val layout = layoutOf(tag)
            if (layout == null) {
                val name = compose.onNodeWithTag(tag).fetchSemanticsNode().config.getOrNull(SemanticsProperties.ContentDescription)
                assertTrue("$label: the arrow has its name for a screen reader: $name", tag == toggle && !name?.singleOrNull().isNullOrBlank())
                continue
            }
            val text = layout.layoutInput.text.text
            for (line in 0 until layout.lineCount - 1) {
                val end = layout.getLineEnd(line)
                assertTrue("$label: a line of \"$text\" ends inside a word, after \"${text.take(end)}\"", text[end - 1].isWhitespace())
            }
            if (oneLine && tag in answers) assertEquals("$label: \"$text\" is on one line", 1, layout.lineCount)
        }
    }

    /** Nobody allows what is not on screen: the action's own line is whole in the card, over Deny and Allow once, and "Always allow" is never seen above it. */
    private fun assertActionOverTheAnswers(label: String) {
        val card = place("beacon-tool-approval")
        val action = place("beacon-tool-approval-action")
        compose.onNodeWithTag("beacon-tool-approval-action").assertIsDisplayed()
        assertTrue("$label: the action's line is whole in the card: $action in $card", action.top >= card.top - 1 && action.bottom <= card.bottom + 1)
        for (tag in answers.take(2)) assertTrue("$label: the action's line is over $tag: $action, ${place(tag)}", action.bottom <= place(tag).top + 1)
        val always = compose.onNodeWithTag(answers[2]).fetchSemanticsNode().boundsInWindow
        assertTrue("$label: the action's line is over ${answers[2]}", always.height == 0f || always.top >= compose.onNodeWithTag("beacon-tool-approval-action").fetchSemanticsNode().boundsInWindow.bottom - 1)
    }

    /** Neither Send nor the cursor is under the card, and Send is above the keyboard. */
    private fun assertCardClearOfTheMessageBox(label: String) {
        val card = place("beacon-tool-approval")
        val send = place("message-send")
        android.util.Log.i("Row492", "$label: card $card, field ${place("message-input")}, cursor ${cursor()}, send $send, dock ${place("beacon-call-dock")}, floor ${floor()}")
        assertFalse("$label: the card covers the cursor: $card over ${cursor()}", card.overlaps(cursor()))
        assertFalse("$label: the card covers Send: $card over $send", card.overlaps(send))
        assertTrue("$label: Send is above the keyboard: $send, ${floor()}", send.bottom <= floor() + 1)
    }

    private fun assertCardClearOfTheButtons(label: String) {
        assertWhole(label, buttons, "beacon-live-call-surface")
        assertWhole(label, answers, "beacon-tool-approval")
        assertActionOverTheAnswers(label)
        val card = place("beacon-tool-approval")
        for (tag in buttons) assertFalse("$label: the card covers $tag: $card over ${place(tag)}", card.overlaps(place(tag)))
        assertWords(label)
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        val dir = File(app.getExternalFilesDir(null), "calls-c3").apply { mkdirs() }
        automation.takeScreenshot()?.let { picture -> File(dir, "492-$name.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    private fun widthDp() = compose.activity.resources.configuration.screenWidthDp
    private fun heightDp() = compose.activity.resources.configuration.screenHeightDp
    private fun assumeUnfolded() = assumeTrue("needs the owner's unfolded size, this window is ${widthDp()} x ${heightDp()} dp", widthDp() in 700..760 && heightDp() >= 650)

    private fun sideways() {
        assumeTrue("needs a phone", compose.activity.resources.configuration.smallestScreenWidthDp < 480)
        compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        compose.waitUntil(15_000) { widthDp() > heightDp() && compose.activity.hasWindowFocus() }
        assertTrue("a low window: ${widthDp()} x ${heightDp()} dp", heightDp() < 480)
        prepareWindow()
    }

    @Suppress("UNCHECKED_CAST")
    private val calls get() = CallController::class.java.getDeclaredField("_state").apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>

    /** The whole app with a synthetic chat open and a call on in it. */
    private fun withCall(
        approvals: List<CallToolApproval> = emptyList(),
        language: String = "en",
        history: List<String> = emptyList(),
        block: () -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val priorPreferences = runBlocking { app.preferences.data.first() }
        val priorCall = app.calls.state.value
        val fixture = NativeExperienceFixture()
        // Saved in the test Hermes: rows only the page holds go with its next read.
        history.forEachIndexed { index, text -> fixture.sessions.getValue("chat-a").getJSONArray("messages").put(json("row_id" to 9100 + index, "role" to "user", "content" to text)) }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        var made: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            compose.runOnUiThread { made = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            val vm = checkNotNull(made)
            fun field(name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
            compose.runOnIdle {
                field("originGeneration", 100); field("client", fixture.client); field("sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                vm.appFlow.value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id") }
                vm.chatFlow.value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            compose.setContent {
                // Another theme is a new screen, as in the app: switched in place, a code block keeps the old one's colours.
                key(dark) { NativeLocalization(language) { BeaconTheme(dark = dark) { NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } } } } }
            }
            compose.runOnIdle { calls.value = CallState(active = true, state = "listening", callId = "row-492", conversationScope = scope, toolApprovals = approvals,
                startedAt = System.currentTimeMillis(), liveAt = System.currentTimeMillis()) }
            // Sideways at the largest text the strip has no line for the call's status.
            compose.waitUntil(15_000) { exists("beacon-live-call-surface") && buttons.all(::exists) }
            settle()
            block()
        } finally {
            compose.runOnUiThread { calls.value = priorCall; made?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { priorPreferences } }
        }
    }

    @Test fun returningFromChatPreferencesKeepsOnlyThisCallClosed() {
        assumeTrue(widthDp() < 700)
        withCall {
            fun caption(id: String) {
                compose.runOnIdle {
                    val line = dev.hermes.android.voice.CallTranscript("$id:user:1", "user", "Spoken $id", final = false, turnId = "1")
                    calls.value = calls.value.copy(callId = id, transcripts = listOf(line))
                }
            }
            fun view() {
                compose.waitUntil(10_000) { exists("beacon-view-conversation") }
                compose.onNodeWithTag("beacon-view-conversation").performClick()
                compose.waitUntil(10_000) { exists("beacon-conversation-toggle") }
            }
            caption("row-492")
            view()
            compose.onNodeWithTag("call-row-toggle:row-492").performClick()
            compose.onNodeWithContentDescription("Chat actions").performClick()
            compose.onNodeWithText("Chat preferences").performScrollTo().performClick()
            compose.waitUntil(10_000) { exists("beacon-call-pill-open") && !exists("conversation-transcript") }
            compose.onNodeWithTag("beacon-call-pill-open").performClick()
            view()
            compose.waitUntil(10_000) { exists("call-row-toggle:row-492") }
            compose.onNodeWithText("Spoken row-492").assertDoesNotExist()
            caption("next")
            compose.onNodeWithText("Spoken next").assertIsDisplayed()
        }
    }

    @Test fun shortViewChatLeavesRoomForApprovalAndEndAtDoubleText() = atTextSize(2f) {
        sideways()
        assumeTrue(widthDp() < 700)
        withCall {
            compose.onNodeWithTag("beacon-view-conversation").performClick()
            compose.waitUntil(10_000) { exists("beacon-conversation-toggle") }
            compose.runOnIdle { calls.value = calls.value.copy(screenSharing = true) }
            openKeyboard()
            val all = buttons + "beacon-share-screen"
            assertWhole("typing", all, "beacon-call-dock")
            compose.runOnIdle { calls.value = calls.value.copy(toolApprovals = listOf(approval)) }
            compose.waitUntil(10_000) { exists("beacon-tool-allow") && !keyboardUp() }
            settle()
            assertWhole("permission", all, "beacon-call-dock")
            assertWhole("permission", answers.take(2), "beacon-tool-approval")
            assertTrue(place("beacon-tool-approval").bottom <= place("beacon-call-dock").top)
            compose.touchCallControl("beacon-hang-up")
            compose.waitUntil(5_000) { !app.calls.state.value.active }
        }
    }

    @Test fun besideTheChatWithTheKeyboardOpenMuteAndEndCallStay() {
        assumeUnfolded()
        withCall {
            assertWhole("keyboard closed", buttons, "beacon-live-call-surface")
            shot("unfolded")
            openKeyboard()
            shot("unfolded-keyboard")
            assertTrue("the call is still on screen", exists("beacon-call-status") && exists("beacon-call-timer"))
            assertWhole("keyboard open", buttons, "beacon-live-call-surface")
            compose.touchCallControl("beacon-hang-up")
            compose.waitUntil(5_000) { !app.calls.state.value.active }
        }
    }

    @Test fun besideTheChatWithTheKeyboardOpenTheCardLeavesMuteAndEndCall() {
        assumeUnfolded()
        withCall(listOf(approval)) {
            openKeyboard()
            shot("unfolded-keyboard-card")
            assertTrue("the card is up", exists("beacon-tool-approval"))
            assertCardClearOfTheButtons("keyboard open")
            compose.touchCallControl("beacon-hang-up")
            compose.waitUntil(5_000) { !app.calls.state.value.active }
        }
    }

    @Test fun besideTheChatWithTheKeyboardOpenTheCardCoversNeitherSendNorTheCursor() {
        assumeUnfolded()
        withCall(listOf(approval)) {
            val box = compose.onNodeWithTag("message-input")
            try {
                box.performTextInput("Please keep the plan for the weekend and add the train times")
                openKeyboard()
                shot("unfolded-keyboard-card-draft")
                assertCardClearOfTheMessageBox("unfolded, keyboard open")
                assertCardClearOfTheButtons("unfolded, keyboard open")
            } finally { box.performTextClearance() }
        }
    }

    /** While he searches the chat its arrows take the message box's place, beside the card like that. */
    @Test fun sidewaysTheCardCoversNoneOfTheSearchsArrows() {
        sideways()
        withCall(listOf(approval)) {
            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.waitUntil(5_000) { exists("find-in-conversation") }
            openKeyboard("find-in-conversation")
            shot("sideways-keyboard-search")
            val card = place("beacon-tool-approval")
            for (tag in listOf("find-older", "find-newer")) assertFalse("the card covers $tag: $card over ${place(tag)}", card.overlaps(place(tag)))
        }
    }

    @Test fun latestInFindReturnsToTheLiveCallAtTheEnd() {
        sideways()
        withCall(history = List(24) { "Travel note $it" }) {
            val caption = "The last words of this call"
            compose.runOnIdle {
                val lines = List(24) { turn ->
                    val text = if (turn == 23) caption else "Spoken note $turn"
                    dev.hermes.android.voice.CallTranscript("row-492:user:$turn", "user", text, turnId = "$turn")
                }
                calls.value = calls.value.copy(transcripts = lines)
            }
            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.waitUntil(5_000) { exists("find-in-conversation") }
            val find = compose.onNodeWithTag("find-in-conversation")
            find.performTextInput("Travel note")
            closeKeyboard()
            val transcript = compose.onNodeWithTag("conversation-transcript")
            // Sideways the call beside the chat shows the same words: only the chat's own row counts.
            fun captionInChat() = compose.onAllNodes(hasText(caption) and hasAnyAncestor(hasTestTag("conversation-transcript"))).let { rows ->
                rows.fetchSemanticsNodes().indices.any { rows[it].isDisplayed() }
            }
            transcript.performTouchInput { swipeDown() }
            compose.waitUntil(5_000) { exists("scroll-to-latest") && !captionInChat() }
            compose.onNodeWithTag("scroll-to-latest").performClick()
            compose.waitUntil(5_000) { captionInChat() }
            assertEquals("Travel note", find.fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        }
    }

    @Test fun uprightTheCallAndTheCardLeaveMuteAndEndCall() {
        assumeTrue("needs a phone upright", widthDp() < 600)
        withCall {
            shot("upright")
            assertWhole("upright", buttons, "beacon-live-call-surface")
            compose.runOnIdle { calls.value = calls.value.copy(toolApprovals = listOf(approval)) }
            compose.waitUntil(5_000) { exists("beacon-tool-approval") }
            settle()
            shot("upright-card")
            assertCardClearOfTheButtons("upright")
        }
    }

    @Test fun sidewaysTheCallAndTheCardLeaveMuteAndEndCall() {
        sideways()
        withCall {
            shot("sideways")
            assertWhole("sideways", buttons, "beacon-live-call-surface")
            compose.runOnIdle { calls.value = calls.value.copy(toolApprovals = listOf(approval)) }
            compose.waitUntil(5_000) { exists("beacon-tool-approval") }
            settle()
            shot("sideways-card")
            assertCardClearOfTheButtons("sideways")
            compose.touchCallControl("beacon-hang-up")
            compose.waitUntil(5_000) { !app.calls.state.value.active }
        }
    }

    /**
     * The keyboard leaves about 150 dp of a phone held sideways. The action's line and both answers are whole in the card, the call's buttons are whole
     * beside it, and the message box ends before it. The chat's bar gives way for that, over a taller keyboard the status bar too, and both are back as
     * soon as the keyboard is closed.
     */
    private fun assertAllStaysOverTheKeyboardSideways(language: String, scale: Float) = atTextSize(scale) {
        sideways()
        withCall(listOf(approval), language) {
            awaitLanguage(language)
            val box = compose.onNodeWithTag("message-input")
            try {
                box.performTextInput("Please keep the plan")
                openKeyboard()
                val label = "sideways, keyboard open, $language, text $scale"
                shot("sideways-keyboard-card-$language-$scale")
                assertWhole(label, answers.take(2), "beacon-tool-approval")
                assertWords(label)
                assertActionOverTheAnswers(label)
                assertWhole(label, buttons, "beacon-live-call-surface")
                assertCardClearOfTheMessageBox(label)
                compose.onNodeWithTag("beacon-tool-allow-call").performScrollTo()
                settle()
                shot("sideways-keyboard-card-end-$language-$scale")
                compose.onNodeWithTag("beacon-tool-allow-call").assertIsDisplayed()
                assertActionOverTheAnswers("$label, the words scrolled to their end")
                closeKeyboard()
                shot("sideways-keyboard-closed-$language-$scale")
                compose.onNodeWithTag("navigation-toggle").assertIsDisplayed()
                assertTrue("$label: the status bar is back once it is closed", insets().isVisible(WindowInsetsCompat.Type.statusBars()))
                openKeyboard()
                shell("input text s")
                compose.waitUntil("a letter typed now arrives", 5_000) { (layoutOf("message-input")?.layoutInput?.text?.length ?: 0) > "Please keep the plan".length }
                compose.touchCallControl("beacon-hang-up")
                compose.waitUntil(5_000) { !app.calls.state.value.active }
            } finally { box.performTextClearance() }
        }
    }
    @Test fun sidewaysWithTheKeyboardOpenDenyAndAllowOnceStay() = assertAllStaysOverTheKeyboardSideways("en", 1f)
    @Test fun sidewaysWithTheKeyboardOpenDenyAndAllowOnceStayInGermanAtALargerText() = assertAllStaysOverTheKeyboardSideways("de", 1.3f)

    /** The largest text takes more for the message box: Mute and End call are drawn smaller there, and whole. */
    @Test fun sidewaysWithTheKeyboardOpenAtTheLargestTextMuteAndEndCallAreDrawnWhole() = atTextSize(2f) {
        sideways()
        withCall {
            openKeyboard()
            shot("sideways-keyboard-text-2.0")
            val strip = place("beacon-call-dock")
            for (tag in buttons) {
                val b = place(tag)
                android.util.Log.i("Row492", "sideways, keyboard open, text 2.0: $tag $b in $strip")
                assertEquals("$tag is a circle: $b", b.width, b.height, 1f)
                assertTrue("$tag is whole in the strip: $b in $strip", b.top >= strip.top - 1 && b.bottom <= strip.bottom + 1)
            }
        }
    }

    /** The card's going gives Send its old place back only a moment later: a finger on its way to an answer does not come down on Send. */
    @Test fun sidewaysSendMovesBackAMomentAfterTheCardHasGone() {
        sideways()
        withCall(listOf(approval)) {
            val box = compose.onNodeWithTag("message-input")
            val wait = PromptSettleWindow.ms
            try {
                box.performTextInput("Please keep the plan")
                openKeyboard()
                PromptSettleWindow.ms = 3_000
                val send = place("message-send")
                compose.runOnIdle { calls.value = calls.value.copy(toolApprovals = emptyList()) }
                compose.waitUntil(2_000) { !exists("beacon-tool-approval") }
                assertEquals("Send stays where it was as the card goes", send, place("message-send"))
                compose.waitUntil(10_000) { place("message-send").left > send.left }
            } finally { PromptSettleWindow.ms = wait; box.performTextClearance() }
        }
    }

    /** The cursor at the end of the typed words, on the screen: the field shows its last line over its own lower padding. */
    private fun cursor(): Rect {
        val field = place("message-input")
        val dp = compose.activity.resources.displayMetrics.density
        val at = checkNotNull(layoutOf("message-input")).let { it.getCursorRect(it.layoutInput.text.length) }
        val left = field.left + 16 * dp + at.left
        return Rect(left, field.bottom - 16 * dp - at.height, left + 2 * dp, field.bottom - 16 * dp)
    }

    /** Words typed before the card came keep their end, and the cursor, in sight beside a call held sideways. */
    @Test fun sidewaysTheCursorAfterALongDraftIsNotUnderTheCard() {
        sideways()
        withCall(listOf(approval)) {
            val box = compose.onNodeWithTag("message-input")
            try {
                box.performTextInput("Please keep the plan for the weekend as it is, and add the train times, the hotel's address and the two walks we")
                closeKeyboard()
                // On to a second line, and as far to its end as a word goes: with the keyboard closed, since the lines are shorter while it is up.
                val word = 96 * compose.activity.resources.displayMetrics.density
                var added = 0
                while ((checkNotNull(layoutOf("message-input")).lineCount < 2 || cursor().left < place("message-input").right - word) && added++ < 60) {
                    box.performTextInput(" talked")
                    if (keyboardUp()) closeKeyboard()
                }
                settle()
                shot("sideways-long-draft")
                assertCardClearOfTheMessageBox("sideways, a long draft")
                assertCardClearOfTheButtons("sideways, a long draft")
                openKeyboard()
                box.performTextInputSelection(TextRange(checkNotNull(layoutOf("message-input")).layoutInput.text.length))
                settle()
                shot("sideways-long-draft-keyboard")
                // The draft scrolls in its one line: the call's buttons keep their room.
                assertCardClearOfTheMessageBox("sideways, a long draft, keyboard open")
                assertWhole("sideways, a long draft, keyboard open", buttons, "beacon-live-call-surface")
            } finally { box.performTextClearance() }
        }
    }

    @Test fun uprightAtTheLargestTextDenyAndAllowOnceStayOnOneLine() {
        assumeTrue("needs a phone upright", widthDp() < 600)
        atTextSize(2f) {
            withCall(listOf(approval)) {
                shot("upright-card-text-2.0")
                assertCardClearOfTheButtons("upright, text 2.0")
            }
        }
    }

    private fun awaitLanguage(language: String) {
        val deny = if (language == "en") "Deny" else app.readTranslations(language).getString("deny")
        compose.waitUntil(10_000) { exists("beacon-tool-deny") && layoutOf("beacon-tool-deny")?.layoutInput?.text?.text == deny }
        settle()
    }

    /** Beside a call held sideways a short request is read whole, with its answers, and nothing has to be scrolled; a long one opens and closes its details. */
    private fun assertShortRequestWholeSideways(language: String, scale: Float) = atTextSize(scale) {
        sideways()
        withCall(listOf(shortNote), language) {
            awaitLanguage(language)
            shot("sideways-short-$language-$scale")
            assertCardClearOfTheButtons("sideways, $language, text $scale")
            val scroll = compose.onNodeWithTag("beacon-tool-approval-scroll").fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
            assertEquals("sideways, $language, text $scale: the request is whole", 0f, scroll.maxValue(), 0f)
            compose.runOnIdle { calls.value = calls.value.copy(toolApprovals = listOf(approval)) }
            compose.waitUntil(5_000) { exists(toggle) }
            settle()
            shot("sideways-details-$language-$scale")
            assertCardClearOfTheButtons("sideways, details, $language, text $scale")
            assertTrue("the details are open", exists("beacon-tool-approval-details"))
            compose.touchCallControl(toggle)
            compose.waitUntil(5_000) { !exists("beacon-tool-approval-details") }
        }
    }
    @Test fun sidewaysAShortRequestIsWhole() = assertShortRequestWholeSideways("en", 1f)
    @Test fun sidewaysAShortRequestIsWholeInGermanAtALargerText() = assertShortRequestWholeSideways("de", 1.3f)

    /** The card in its narrow shapes, in English and in languages with longer words, at three text sizes; a picture of each. */
    @Test fun noWordOfTheCardsAnswersBreaks() {
        assumeUnfolded()
        for (scale in listOf(1f, 1.3f, 1.5f)) atTextSize(scale) {
            var shape by mutableStateOf(360 to "en")
            compose.runOnUiThread { compose.activity.setContent { key(shape) {
                val (width, language) = shape
                if (width == 0) Shell(language)
                else NativeLocalization(language) { BeaconTheme(dark = false) { CallToolApprovalDialog(approval, widest = width.dp) {} } }
            } } }
            for (width in listOf(360, 411, 0)) for (language in listOf("en", "de", "ru", "cs")) {
                compose.runOnIdle { shape = width to language }
                awaitLanguage(language)
                val name = if (width == 0) "beside" else "$width"
                shot("card-$name-$language-$scale")
                assertWords("card $name, $language, text $scale", oneLine = false)
                assertWhole("card $name, $language, text $scale", answers.take(2), "beacon-tool-approval")
            }
        }
    }

    /** "On a call" as it is drawn, in both themes: beside the chat on an unfolded phone, over a call that fills the pane on any other. */
    @Test fun theWordsUnderTheNameReadOnTheBarDuringACall() = withCall {
        for (night in listOf(false, true)) {
            compose.runOnIdle { dark = night }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("chat-header-subtitle", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() && exists("beacon-call-status") }
            settle()
            val pixels = compose.onNodeWithTag("chat-header-subtitle", useUnmergedTree = true).captureToImage().toPixelMap()
            val drawn = (0 until pixels.width).flatMap { x -> (0 until pixels.height).map { y -> pixels[x, y] } }.sortedBy { it.luminance() }
            // The letters cover far less than half of their box: the middle pixel is the bar, the one furthest from it is ink.
            val bar = drawn[drawn.size / 2]
            val contrast = maxOf(nativeContrast(drawn.first(), bar), nativeContrast(drawn.last(), bar))
            android.util.Log.i("Row492", "bar dark=$night width=${widthDp()} contrast=$contrast bar=$bar")
            shot("bar-${if (night) "dark" else "light"}-${widthDp()}")
            assertTrue("dark=$night: the words on the bar $bar reach $contrast to 1", contrast >= 4.5f)
        }
    }

    private var mutes = 0
    private var ends = 0
    private val decisions = mutableListOf<String>()
    private val actions = CallUiActions(mute = { mutes++ }, camera = {}, flip = {}, allowBubble = {}, end = { ends++ }, route = {})
    private val listening = CallState(active = true, state = "listening", callId = "row-492")

    /** The app's own call pane and card in the shell's shape (the bar, the pane, the chat's column), so that every tap can be counted. */
    @Composable private fun Shell(language: String = "en") = NativeLocalization(language) { BeaconTheme(dark = false) {
        Column(Modifier.fillMaxSize().imePadding().windowInsetsPadding(WindowInsets.safeDrawing)) {
            Box(Modifier.fillMaxWidth().height(if (heightDp() < 480) 56.dp else 72.dp))
            Row(Modifier.weight(1f)) {
                LiveCallSurface(listening, actions, true, Modifier.weight(1f), onConversation = {}) { Box(it) }
                if (widthDp() >= 700) Column(Modifier.width(320.dp).fillMaxHeight(), verticalArrangement = Arrangement.Bottom) {
                    BasicTextField("", {}, Modifier.fillMaxWidth().height(56.dp).testTag("message-input"))
                }
            }
        }
        CallToolApprovalDialog(approval) { decisions += it }
    } }

    private fun assertEveryTouchArrives(label: String) {
        assertCardClearOfTheButtons(label)
        compose.touchCallControl("beacon-mute"); compose.touchCallControl("beacon-hang-up")
        compose.runOnIdle { assertEquals("$label: Mute and End call under the card", 1 to 1, mutes to ends) }
        for (tag in answers) compose.touchCallControl(tag)
        compose.runOnIdle { assertEquals("$label: every answer", listOf("deny", "approve", "approve_call"), decisions) }
    }

    @Test fun withTheKeyboardOpenEveryTouchArrivesWhileTheCardIsUp() {
        assumeUnfolded()
        compose.setContent { Shell() }
        openKeyboard()
        assertTrue("the card is up over a call", exists("beacon-tool-approval") && exists("beacon-call-status"))
        assertEveryTouchArrives("keyboard open")
    }

    @Test fun sidewaysEveryTouchArrivesWhileTheCardIsUp() {
        sideways()
        compose.setContent { Shell() }
        settle()
        assertTrue("the card is up over a call", exists("beacon-tool-approval") && exists("beacon-call-status"))
        assertEveryTouchArrives("sideways")
    }

    private fun send(action: Int, down: Long, at: Rect) {
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, at.center.x, at.center.y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
        try { assertTrue(automation.injectInputEvent(event, true)) } finally { event.recycle() }
    }

    /**
     * The keyboard moves the call's buttons, and the card's answers with them. A tap that falls within [PromptSettleWindow] of a move counts for none; the
     * same tap on a card that stands still is the answer. The test moves the buttons itself and taps as soon as the card has followed; a tap
     * the phone delivered too late to say anything is not counted; with none in time the test is skipped, not passed.
     */
    @Test fun aTapWhileTheCardMovesAnswersNothing() {
        var lift by mutableStateOf(120)
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = false) {
                Box(Modifier.fillMaxSize().padding(bottom = lift.dp), contentAlignment = Alignment.BottomCenter) {
                    Text("Synthetic pane", Modifier.align(Alignment.TopCenter))
                    LiveCallDock(listening, actions, false, compact = true)
                }
                CallToolApprovalDialog(approval) { decisions += it }
            } }
        }
        settle()
        assumeTrue("needs a window where the card ends above the buttons", widthDp() < 600)
        // Low enough for the buttons to hold the card's lower edge.
        compose.runOnIdle { lift = heightDp() - 380 }
        settle()
        val before = place("beacon-tool-allow")
        compose.runOnIdle { lift += 12 }
        settle()
        assertTrue("the card's answers move with the call's buttons: $before, ${place("beacon-tool-allow")}", place("beacon-tool-allow").top != before.top)
        val allow = compose.onNodeWithTag("beacon-tool-allow").fetchSemanticsNode()
        fun top() = compose.runOnUiThread { allow.positionOnScreen.y }
        var inTime = 0
        repeat(12) { step ->
            decisions.clear()
            val from = top()
            compose.mainClock.autoAdvance = false
            val moved = SystemClock.uptimeMillis()
            compose.runOnUiThread { lift += if (step % 2 == 0) -12 else 12 }
            while (top() == from && SystemClock.uptimeMillis() - moved < PromptSettleWindow.ms) { compose.mainClock.advanceTimeByFrame(); Thread.sleep(4) }
            // The middle of the button's place before is on it after a step of 12 dp too.
            val down = SystemClock.uptimeMillis()
            send(MotionEvent.ACTION_DOWN, down, before); send(MotionEvent.ACTION_UP, down, before)
            val late = SystemClock.uptimeMillis() - moved
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            if (late < PromptSettleWindow.ms) { inTime++; assertEquals("a tap $late ms after the move", emptyList<String>(), decisions.toList()) }
            settle()
        }
        android.util.Log.i("Row492", "taps in time: $inTime of 12")
        assumeTrue("this phone delivered no tap within the wait after a move", inTime > 0)
        decisions.clear()
        compose.touchCallControl("beacon-tool-allow")
        compose.runOnIdle { assertEquals("the same tap on a still card", listOf("approve"), decisions.toList()) }
    }
}
