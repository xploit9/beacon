package dev.hermes.android

import android.Manifest
import android.content.ClipData
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.SystemClock
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.app.UiAutomation
import android.view.DragEvent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.assist.DictationEngine
import dev.hermes.android.assist.DictationEvent
import dev.hermes.android.core.copy
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.AuthContext
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.ui.ChatDragExport
import dev.hermes.android.ui.DictationFactory
import dev.hermes.android.ui.LocalDictationFactory
import dev.hermes.android.ui.LockLeaveStore
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeWindowLayout
import dev.hermes.android.ui.TranscriptScrollProbe
import dev.hermes.android.ui.chatDragSource
import dev.hermes.android.ui.bitmapDragExport
import dev.hermes.android.ui.clipAcceptsComposerDrop
import dev.hermes.android.ui.composerDropTarget
import dev.hermes.android.ui.dropTextFromClip
import dev.hermes.android.ui.dropUrisFromClip
import dev.hermes.android.ui.embeddedPhotoPickerOnDevice
import dev.hermes.android.ui.writeChatDragExport
import dev.hermes.android.voice.CallController
import dev.hermes.android.voice.CallState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ComposerB3UiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    private class RecordingHaptic : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { types += hapticFeedbackType }
    }

    private class FakeDictation : DictationEngine {
        @Volatile var started = false
        var stopped = 0
        var onEvent: ((DictationEvent) -> Unit)? = null
        override val active get() = started
        override fun start(): Boolean { started = true; return true }
        override fun stop() { stopped++ }
        override fun cancel() { started = false }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(15_000, condition)

    private fun shotVariant() = InstrumentationRegistry.getArguments().getString("row61_shot").orEmpty()

    private fun showKeyboard() {
        compose.onNodeWithTag("message-input").performClick()
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            input.showSoftInput(compose.activity.currentFocus, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        runCatching { await { keyboardUp() } }.onFailure { throw AssertionError("this case needs the keyboard, and it did not open", it) }
        compose.waitForIdle()
    }

    private fun longDraft(label: String = "alpha") = "A synthetic long prompt for $label that earns the expand corner in the message box. ".repeat(2).trim()

    private fun composerHeight(): Float = compose.onNodeWithTag("composer-area").fetchSemanticsNode().boundsInRoot.height

    private fun fieldHeight(): Float = compose.onNodeWithTag("message-input").fetchSemanticsNode().boundsInRoot.height

    private fun expandedNow(): Boolean = compose.onAllNodesWithTag("composer-collapse").fetchSemanticsNodes().isNotEmpty()

    private fun expandPrompt() {
        await { compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-expand").performClick()
        await { expandedNow() }
        compose.waitForIdle()
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    @Suppress("UNCHECKED_CAST")
    private fun callFlow(app: BeaconApplication) = CallController::class.java.getDeclaredField("_state")
        .apply { isAccessible = true }.get(app.calls) as MutableStateFlow<CallState>

    private fun withFixture(
        haptic: HapticFeedback? = null,
        dictation: DictationFactory? = null,
        focus: ((FocusManager) -> Unit)? = null,
        configure: ((BeaconViewModel, NativeExperienceFixture) -> Unit)? = null,
        block: (BeaconViewModel, NativeExperienceFixture) -> Unit,
    ) = withFixtureContent(haptic, dictation, focus, configure) { vm, fixture, _ -> block(vm, fixture) }

    private fun withFixtureContent(
        haptic: HapticFeedback? = null,
        dictation: DictationFactory? = null,
        focus: ((FocusManager) -> Unit)? = null,
        configure: ((BeaconViewModel, NativeExperienceFixture) -> Unit)? = null,
        block: (BeaconViewModel, NativeExperienceFixture, (BeaconViewModel) -> Unit) -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}")
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = "" }
                app.auth.persist(fixture.client.auth)
            }
            compose.runOnUiThread { constructed = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            val vm = constructed!!
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "profileSwitchClientFactoryForTest", { auth: AuthContext -> fixture.freshClientFor(auth, app.auth) })
                field(vm, "sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
                configure?.invoke(vm, fixture)
            }
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            val variant = shotVariant()
            val language = if (variant.startsWith("arabic")) "ar" else "en"
            val fontScale = if (variant.endsWith("large-text")) 2f else 1f
            fun show(shown: BeaconViewModel) {
                // As BeaconActivity declares; the bare test activity is panned, which counts the keyboard twice.
                // The debug manifest says it too; also set here, because an older app under test has no such manifest entry.
                compose.runOnUiThread { compose.activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE) }
                compose.setContent {
                    val density = LocalDensity.current
                    CompositionLocalProvider(
                        LocalDensity provides Density(density.density, fontScale),
                        LocalLayoutDirection provides if (language == "ar") LayoutDirection.Rtl else LocalLayoutDirection.current,
                    ) { NativeLocalization(language) { BeaconTheme(dark = variant.endsWith("-dark")) {
                        val hapticNow = haptic ?: LocalHapticFeedback.current
                        val dictationNow = dictation ?: LocalDictationFactory.current
                        val focusManager = LocalFocusManager.current
                        SideEffect { focus?.invoke(focusManager) }
                        CompositionLocalProvider(LocalHapticFeedback provides hapticNow, LocalDictationFactory provides dictationNow) {
                            NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(shown) } }
                        }
                    } } }
                }
            }
            show(vm)
            compose.waitForIdle()
            block(vm, fixture, ::show)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    private fun firstComposeView(root: View): View? {
        if (root.javaClass.name.contains("AndroidComposeView")) return root
        if (root is ViewGroup) for (index in 0 until root.childCount) firstComposeView(root.getChildAt(index))?.let { return it }
        return null
    }

    private fun editorInfoNow(): EditorInfo {
        var read: EditorInfo? = null
        compose.runOnUiThread {
            val view = firstComposeView(compose.activity.window.decorView)
            val info = EditorInfo()
            view?.onCreateInputConnection(info)
            read = info
        }
        return requireNotNull(read)
    }

    @Test fun longPromptExpandsTheSameFieldAndCollapseKeepsTheEdits() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("expand")
        compose.onNodeWithTag("message-input").performTextInput(original)
        await { vm.composer.value.text == original && compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
        val smallArea = composerHeight()
        val smallField = fieldHeight()
        expandPrompt()
        compose.onNodeWithTag("message-input").assertExists().assertIsFocused()
        assertTrue("the message box itself grows (${smallField}px -> ${fieldHeight()}px, area ${smallArea}px -> ${composerHeight()}px)",
            fieldHeight() > smallField + with(compose.density) { 48.dp.toPx() } && composerHeight() > smallArea + with(compose.density) { 32.dp.toPx() })
        val added = " plus more words typed while expanded"
        compose.onNodeWithTag("message-input").performTextInput(added)
        val expandedText = original + added
        await { vm.composer.value.text == expandedText }
        compose.onNodeWithTag("message-input").assertTextContains(expandedText)
        compose.onNodeWithTag("composer-collapse").performClick()
        await { !expandedNow() && compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.runOnIdle {
            assertEquals(expandedText, vm.composer.value.text)
            assertEquals(TextRange(expandedText.length), vm.composer.value.selection)
        }
        compose.onNodeWithTag("message-input").assertIsFocused()
        assertTrue("small again", fieldHeight() < smallField + with(compose.density) { 24.dp.toPx() })
    }

    @Test fun backCollapsesTheExpandedFieldAndKeepsItsWords() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("back")
        compose.onNodeWithTag("message-input").performTextInput(original)
        expandPrompt()
        val added = " kept through back"
        compose.onNodeWithTag("message-input").performTextInput(added)
        val expected = original + added
        await { vm.composer.value.text == expected }
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.showSessions }
        compose.waitForIdle()
        // Folded, the list is home (row 147): Back there leaves Beacon, and the large box under it takes none of it.
        val home = vm.navigationLayout.value == dev.hermes.android.ui.NavigationLayout.Page
        if (home) {
            assertFalse("Back at home leaves Beacon", compose.runOnIdle { compose.activity.onBackPressedDispatcher.hasEnabledCallbacks() })
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            compose.runOnIdle { vm.toggleSessions(false) }
        } else androidx.test.espresso.Espresso.pressBackUnconditionally()
        await { !vm.ui.value.showSessions }
        compose.waitForIdle()
        assertTrue("Back at the list leaves the large box under it as it was", expandedNow())
        compose.runOnIdle { assertEquals(expected, vm.composer.value.text) }
        androidx.test.espresso.Espresso.pressBackUnconditionally()
        await { !expandedNow() && compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(expected, vm.composer.value.text) }
        // Home has put the keyboard away.
        compose.onNodeWithTag("message-input").assertTextContains(expected).also { if (!home) it.assertIsFocused() }
    }

    @Test fun sendCollapsesTheExpandedFieldAndClearsTheDraft() = withFixture { vm, fixture ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        val original = longDraft("send")
        compose.onNodeWithTag("message-input").performTextInput(original)
        expandPrompt()
        compose.onNodeWithTag("message-input").performTextInput(" and send")
        await { vm.composer.value.text == original + " and send" }
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        await { vm.composer.value.text.isEmpty() }
        await { !expandedNow() }
        compose.waitForIdle()
        assertTrue(compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty())
        assertTrue(compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isEmpty())
        assertTrue("the field is small again", fieldHeight() < with(compose.density) { 100.dp.toPx() })
    }

    @Test fun deletingTextWhileExpandedDoesNotCollapseTheField() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-input").performTextInput(longDraft("delete"))
        expandPrompt()
        compose.onNodeWithTag("message-input").assertIsFocused().performTextReplacement("short")
        await { vm.composer.value.text == "short" }
        compose.waitForIdle()
        assertTrue("deleting words keeps the field expanded", expandedNow())
        // Against the small box's own limit, so the keyboard's height does not decide it.
        assertTrue("and its height", fieldHeight() > with(compose.density) { 160.dp.toPx() })
        compose.onNodeWithTag("message-input").performTextReplacement("/queue")
        await { vm.composer.value.text == "/queue" }
        compose.onNodeWithTag("message-send").performClick()
        await { vm.ui.value.notice == "Type a message after /queue" }
        assertTrue("a refused Send keeps the field large", expandedNow())
        compose.onNodeWithTag("message-input").performTextReplacement("short")
        await { vm.composer.value.text == "short" }
        compose.onNodeWithTag("composer-collapse").performClick()
        await { !expandedNow() }
        compose.waitForIdle()
        assertTrue("short drafts have no expand corner", compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isEmpty())
        assertTrue(fieldHeight() < with(compose.density) { 100.dp.toPx() })
    }

    @Test fun expandedStateAndDraftStayWithEachChat() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val alpha = longDraft("alpha")
        compose.onNodeWithTag("message-input").performTextInput(alpha)
        expandPrompt()
        compose.onNodeWithTag("message-input").performTextInput(" alpha tail")
        val textA = alpha + " alpha tail"
        await { vm.composer.value.text == textA }
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        await { !expandedNow() }
        compose.runOnIdle { assertEquals("another chat opens small and with its own draft", "", vm.composer.value.text) }
        val beta = longDraft("beta")
        compose.onNodeWithTag("message-input").performTextInput(beta)
        expandPrompt()
        compose.onNodeWithTag("message-input").performTextInput(" beta tail")
        val textB = beta + " beta tail"
        await { vm.composer.value.text == textB }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.composer.value.text == textA }
        await { !expandedNow() }
        compose.waitForIdle()
        assertTrue("a chat opened anew opens small", fieldHeight() < with(compose.density) { 200.dp.toPx() })
        compose.onNodeWithTag("message-input").assertTextContains(textA)
        expandPrompt()
        compose.runOnIdle { vm.selectSession("chat-a", reopen = true) }
        compose.waitForIdle()
        await { expandedNow() }
        compose.runOnIdle { assertEquals("reloading the open chat keeps the draft and the size", textA, vm.composer.value.text) }
        compose.runOnIdle { vm.selectSession("chat-b") }
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady && vm.composer.value.text == textB }
        await { !expandedNow() }
        compose.onNodeWithTag("message-input").assertTextContains(textB)
    }

    @Test fun newChatFromTheMenuKeepsTheExpandedDraftInItsOwnChat() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("new-chat")
        compose.onNodeWithTag("message-input").performTextInput(original)
        expandPrompt()
        compose.onNodeWithTag("message-input").performTextInput(" stays with A")
        val textA = original + " stays with A"
        await { vm.composer.value.text == textA }
        compose.onNodeWithTag("chat-header-title").performClick()
        await { compose.onAllNodesWithTag("conversation-action:New conversation").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("conversation-action:New conversation").performClick()
        await { vm.chat.value.sessionId != "chat-a" }
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        await { !expandedNow() }
        compose.waitForIdle()
        assertTrue("the new chat opens small", fieldHeight() < with(compose.density) { 100.dp.toPx() })
        compose.runOnIdle { assertEquals("", vm.composer.value.text) }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.composer.value.text == textA }
        await { !expandedNow() }
        compose.onNodeWithTag("message-input").assertTextContains(textA)
    }

    /** An alert takes the owner to another chat and back, then the chat's own alert: the words stay, the box opens small. */
    @Test fun longExpandedPromptKeepsTypedWordsThroughAnAlertFromAnotherChat() = withFixture { vm, fixture ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("alert")
        compose.onNodeWithTag("message-input").performTextInput(original)
        expandPrompt()
        val added = " words typed after expanding"
        compose.onNodeWithTag("message-input").performTextInput(added)
        val expected = original + added
        await { vm.composer.value.text == expected }
        val scope = fixture.scope
        val source = "chat61-alert-source"
        val event = "chat61-alert-event"
        val prefs = app.getSharedPreferences("push-binding", android.content.Context.MODE_PRIVATE)
        val key = "source:${source.digest()}"
        val oldBinding = prefs.getString(key, null)
        val oldFactory = KeepConnectedService.clientFactoryForTest
        val pushClients = mutableListOf<dev.hermes.android.data.BeaconClient>()
        try {
            fixture.canonicalAuthority = true
            KeepConnectedService.clientFactoryForTest = { auth, store -> fixture.freshClientFor(auth, store).also(pushClients::add) }
            assertTrue("bind synthetic alert source", app.push.bindKeepConnectedSource(scope, source))
            fixture.incomingNotification = json(
                "seq" to 1, "event_id" to event, "owner_id" to scope.owner, "profile" to scope.profile,
                "kind" to "task_result", "state" to "pending", "source_ref" to source, "session_id" to "chat-b",
                "reason" to "Synthetic reply arrived", "preview" to json("title" to "Synthetic alert", "body" to "A reply arrived"),
                "expires_at" to System.currentTimeMillis() / 1000 + 120,
            )
            compose.runOnIdle { vm.handlePush(source, event) }
            await { vm.authenticatedScope()?.session == "chat-b" && vm.chat.value.sessionId == "chat-b" && vm.chat.value.projectionReady }
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            assertFalse("the alert's chat opens small", expandedNow())
            compose.runOnIdle { assertEquals("chat B keeps its own draft", "", vm.composer.value.text) }
            compose.runOnIdle { vm.selectSession("chat-a") }
            await { vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.composer.value.text == expected }
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            assertFalse("chat A opens small", expandedNow())
            expandPrompt()
            fixture.incomingNotification = json(
                "seq" to 2, "event_id" to "$event-own", "owner_id" to scope.owner, "profile" to scope.profile,
                "kind" to "task_result", "state" to "pending", "source_ref" to source, "session_id" to "chat-a",
                "reason" to "Synthetic reply arrived", "preview" to json("title" to "Synthetic alert", "body" to "A reply arrived"),
                "expires_at" to System.currentTimeMillis() / 1000 + 120,
            )
            compose.runOnIdle { vm.handlePush(source, "$event-own") }
            await { !expandedNow() && vm.chat.value.sessionId == "chat-a" && vm.chat.value.projectionReady && vm.composer.value.text == expected }
        } finally {
            fixture.releasePromptAcknowledgement()
            fixture.incomingNotification = null
            KeepConnectedService.clientFactoryForTest = oldFactory
            prefs.edit().apply { if (oldBinding == null) remove(key) else putString(key, oldBinding) }.commit()
            pushClients.forEach { it.closeNative() }
        }
    }

    @Test fun activeCallHidesAndRestoresTheExpandedDraft() = withFixture { vm, fixture ->
        // A phone's call takes the screen; a wide one keeps the box, small, beside it.
        val wide = compose.activity.resources.configuration.smallestScreenWidthDp >= 600
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("call")
        compose.onNodeWithTag("message-input").performTextInput(original)
        expandPrompt()
        compose.onNodeWithTag("message-input").performTextInput(" before call")
        val expected = original + " before call"
        await { vm.composer.value.text == expected }
        val priorCall = app.calls.state.value
        val priorOwner = app.calls.ownerScope
        try {
            compose.runOnIdle {
                app.calls.ownerScope = fixture.scope
                callFlow(app).value = CallState(active = true, state = "listening", callId = "chat61-call", conversationScope = fixture.scope.session("chat-a"))
            }
            await { !expandedNow() && compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isEmpty() != wide }
            compose.runOnIdle { callFlow(app).value = priorCall }
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            await { expandedNow() }
            compose.waitForIdle()
            compose.runOnIdle { assertEquals(expected, vm.composer.value.text) }
            compose.onNodeWithTag("message-input").assertTextContains(expected)
            assertTrue("the field is still large after the call", fieldHeight() > with(compose.density) { 180.dp.toPx() })
        } finally {
            compose.runOnIdle { callFlow(app).value = priorCall; app.calls.ownerScope = priorOwner }
        }
    }

    @Test fun expandedDraftAndCursorSurviveRotation() = withFixtureContent { vm, _, reapplyContent ->
        assumePhoneScreen() // A large screen ignores a requested orientation: no recreate comes. Fold is LayoutFoldStateTest's.
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("rotation")
        compose.onNodeWithTag("message-input").performTextInput(original)
        expandPrompt()
        compose.onNodeWithTag("message-input").performTextInput(" rotated words")
        val expected = original + " rotated words"
        await { vm.composer.value.text == expected }
        val before = compose.activity
        val orientation = before.resources.configuration.orientation
        val target = if (orientation == Configuration.ORIENTATION_LANDSCAPE) ActivityInfo.SCREEN_ORIENTATION_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        try {
            compose.runOnUiThread { before.requestedOrientation = target }
            await { compose.activity !== before && compose.activity.resources.configuration.orientation != orientation }
            reapplyContent(vm)
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            await { expandedNow() }
            compose.waitForIdle()
            compose.onNodeWithTag("message-input").assertTextContains(expected)
            compose.runOnIdle {
                assertEquals(expected, vm.composer.value.text)
                assertEquals(TextRange(expected.length), vm.composer.value.selection)
            }
        } finally {
            compose.runOnUiThread { compose.activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED }
        }
    }

    @Test fun expandedPromptTextRestoresInItsOwningChatFromAFreshViewModel() = withFixtureContent { vm, fixture, reapplyContent ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("restore")
        compose.onNodeWithTag("message-input").performTextInput(original)
        expandPrompt()
        compose.onNodeWithTag("message-input").performTextInput(" restored words")
        val expected = original + " restored words"
        await { vm.composer.value.text == expected }
        runBlocking { vm.checkpointNow() }
        compose.runOnUiThread { vm.viewModelScope.cancel() }
        val stores = mutableListOf<ViewModelStore>()
        fun fresh(chat: String): BeaconViewModel {
            val before = compose.activity
            compose.activityRule.scenario.recreate()
            await { compose.activity !== before }
            val store = ViewModelStore().also { stores += it }
            var constructed: BeaconViewModel? = null
            compose.runOnUiThread { constructed = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            val next = requireNotNull(constructed)
            compose.runOnIdle {
                field(next, "originGeneration", 100)
                field(next, "client", fixture.client)
                field(next, "profileSwitchClientFactoryForTest", { auth: AuthContext -> fixture.freshClientFor(auth, app.auth) })
                flow<AppState>(next, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
                    authenticated = true, connected = true, restoringSession = false, initialChatReady = true, tab = "Chat")
                next.storeData("profile-settings", json("send_key" to "enter"))
                next.selectSession(chat)
            }
            return next
        }
        try {
            val next = fresh("chat-b")
            await { next.chat.value.sessionId == "chat-b" && next.chat.value.projectionReady }
            compose.runOnIdle { assertEquals("the restored box does not take A's draft", "", next.composer.value.text) }
            compose.runOnIdle { next.selectSession("chat-a") }
            await { next.chat.value.sessionId == "chat-a" && next.chat.value.projectionReady && next.composer.value.text == expected }
            reapplyContent(next)
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            await { compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-input").assertTextContains(expected)
        } finally {
            compose.runOnUiThread { stores.forEach { it.clear() } }
        }
    }

    @Test fun expandedHeightMovesWithTheAppsMotionAndSnapsAtReducedMotion() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-input").performTextInput(longDraft("motion"))
        await { vm.composer.value.text.isNotEmpty() && compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
        val priorScale = shell("settings get global animator_duration_scale")
        try {
            shell("settings put global animator_duration_scale 1")
            Thread.sleep(400); compose.waitForIdle()
            val small = composerHeight()
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag("composer-expand").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeBy(100)
            val midway = composerHeight()
            compose.mainClock.advanceTimeBy(800)
            val settled = composerHeight()
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            assertTrue("motion moves the height (small $small, midway $midway, settled $settled)", midway > small + 5f && midway < settled - 5f && settled > small + with(compose.density) { 48.dp.toPx() })
            compose.onNodeWithTag("composer-collapse").performClick()
            await { !expandedNow() }
            shell("settings put global animator_duration_scale 0")
            Thread.sleep(400); compose.waitForIdle()
            val smallAgain = composerHeight()
            compose.mainClock.autoAdvance = false
            compose.onNodeWithTag("composer-expand").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.mainClock.advanceTimeByFrame()
            val snapped = composerHeight()
            compose.mainClock.advanceTimeBy(800)
            val finalHeight = composerHeight()
            compose.mainClock.autoAdvance = true
            compose.waitForIdle()
            assertEquals("reduced motion settles at once", finalHeight, snapped, 2f)
            assertTrue("reduced motion still grows the field (small $smallAgain, full $finalHeight)", finalHeight > smallAgain + with(compose.density) { 48.dp.toPx() })
        } finally {
            compose.mainClock.autoAdvance = true
            shell(if (priorScale == "null" || priorScale.isBlank()) "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $priorScale")
            Thread.sleep(200); compose.waitForIdle()
        }
    }

    @Test fun overLimitTextShowsTheWarningAtTheBoxAndKeepsTheDraft() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-input").performTextInput("Keep these words")
        await { vm.composer.value.text == "Keep these words" }
        compose.onNodeWithTag("message-input").performTextReplacement("x".repeat(50_001))
        await { compose.onAllNodesWithTag("composer-too-long").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-too-long").assertTextEquals("This message is too long. Shorten it.")
        compose.onNodeWithTag("message-input").assertTextContains("Keep these words")
        compose.runOnIdle { assertEquals("the refused paste keeps what was there", "Keep these words", vm.composer.value.text) }
        compose.onNodeWithTag("message-input").performTextInput("!")
        await { vm.composer.value.text == "Keep these words!" && compose.onAllNodesWithTag("composer-too-long").fetchSemanticsNodes().isEmpty() }
    }

    @Test fun theLimitCountsTheIncludedReplyQuoteAtTheBox() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val body = "b".repeat(49_900)
        compose.onNodeWithTag("message-input").performTextReplacement(body)
        await { vm.composer.value.text == body }
        compose.runOnIdle { vm.quoteInReply("q".repeat(240)) }
        await { compose.onAllNodesWithTag("composer-too-long").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-too-long").assertTextEquals("This message is too long. Shorten it.")
        compose.runOnIdle { assertEquals("the quote is refused as part of the whole draft", body, vm.composer.value.text) }
        compose.onNodeWithTag("message-input").assertTextContains(body)
    }

    @Test fun newChatWithoutALiveIdStillOffersTheExpandCorner() = withFixture(configure = { vm, fixture ->
        field(vm, "client", null)
        field(vm, "sourceScope", null)
        field(vm, "cachedOwnerScope", fixture.scope)
        flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner, profile = fixture.scope.profile,
            authenticated = true, connected = true, restoringSession = false, initialChatReady = true, tab = "Chat")
        flow<ChatState>(vm, "_chat").value = ChatState(projectionReady = true)
    }) { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-input").performTextInput(longDraft("no-id"))
        await { vm.composer.value.text == longDraft("no-id") && compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { assertTrue("still no live id", vm.chat.value.sessionId.isBlank()) }
        expandPrompt()
        compose.onNodeWithTag("message-input").assertTextContains(longDraft("no-id"))
        assertTrue(fieldHeight() > with(compose.density) { 160.dp.toPx() })
    }

    @Test fun refusedChatStillOffersTheExpandCornerAndKeepsTheDraft() = withFixture(configure = { vm, _ ->
        field(vm, "sourceScope", null)
        flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", status = ACCESS_DENIED_RETAINED, projectionReady = true)
    }) { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("refused")
        compose.onNodeWithTag("message-input").performTextInput(original)
        await { vm.composer.value.text == original && compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
        expandPrompt()
        compose.onNodeWithTag("message-input").performTextInput(" kept on refusal")
        await { vm.composer.value.text == original + " kept on refusal" }
        compose.onNodeWithTag("message-input").assertTextContains(original + " kept on refusal")
        assertTrue(fieldHeight() > with(compose.density) { 160.dp.toPx() })
    }

    @Test fun incognitoKeyboardCoversTheExpandedField() = withFixture(focus = { focusStore = it }) { vm, _ ->
        val previous = LockLeaveStore.incognitoKeyboard(app)
        try {
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { vm.setIncognitoKeyboard(true) }
            compose.onNodeWithTag("message-input").performTextInput(longDraft("incognito"))
            expandPrompt()
            compose.onNodeWithTag("message-input").performClick().assertIsFocused()
            compose.waitForIdle()
            assertTrue("the expanded field keeps the private-learning flag", editorInfoNow().imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
            compose.runOnIdle { vm.setIncognitoKeyboard(false); focusStore?.clearFocus() }
            compose.waitForIdle()
            compose.onNodeWithTag("message-input").performClick().assertIsFocused()
            compose.waitForIdle()
            assertEquals("off clears the private-learning flag while expanded", 0, editorInfoNow().imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        } finally {
            compose.runOnUiThread { vm.setIncognitoKeyboard(previous) }
        }
    }

    @Test fun expandedFieldKeepsQuoteAttachAndSlashControls() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val original = longDraft("controls")
        compose.onNodeWithTag("message-input").performTextInput(original)
        expandPrompt()
        compose.runOnIdle { vm.quoteInReply("Earlier synthetic reply for quoting") }
        await { compose.onAllNodesWithTag("reply-bar").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("reply-bar").assertIsDisplayed()
        compose.runOnIdle { assertTrue(vm.composer.value.text.startsWith("> Earlier synthetic reply for quoting\n\n") && vm.composer.value.text.endsWith(original)) }
        assertTrue("quote keeps the field expanded", expandedNow())
        compose.runOnIdle {
            flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("name" to "Synthetic notes.pdf", "mime" to "application/pdf"))
        }
        await { compose.onAllNodesWithTag("composer-attachments").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-attachments").assertIsDisplayed()
        assertTrue("an attachment stays in the expanded box", expandedNow())
        compose.onNodeWithTag("composer-attach").performClick()
        await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("attach-menu").assertIsDisplayed()
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        androidx.test.espresso.Espresso.pressBackUnconditionally()
        await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isEmpty() }
        assertTrue("Back closes the attach menu before the expanded field", expandedNow())
        compose.onNodeWithTag("message-input").performTextReplacement("/")
        await { compose.onAllNodesWithTag("slash-suggestions").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("slash-suggestions").assertIsDisplayed()
        assertTrue("slash suggestions stay in the expanded field", expandedNow())
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        androidx.test.espresso.Espresso.pressBackUnconditionally()
        await { compose.onAllNodesWithTag("slash-suggestions").fetchSemanticsNodes().isEmpty() }
        assertTrue("Back closes the slash list before the field", expandedNow())
        compose.onNodeWithTag("message-input").performTextReplacement(original + " end")
        await { vm.composer.value.text.endsWith(original + " end") }
        assertTrue(expandedNow())
    }

    @Test fun dictatedWordsStayInTheExpandedField() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        runCatching { instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO) }
        assumeTrue("microphone permission is not granted on this device", ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val fake = FakeDictation()
        val factory = DictationFactory { _, onEvent -> fake.onEvent = onEvent; fake }
        withFixture(dictation = factory) { vm, _ ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            val original = longDraft("dictation")
            compose.onNodeWithTag("message-input").performTextInput(original)
            expandPrompt()
            compose.onNodeWithTag("composer-dictate").performClick()
            compose.waitUntil(5_000) { fake.started }
            compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Heard("extra")) }
            compose.waitUntil(5_000) { vm.composer.value.text == "$original extra" }
            assertTrue("dictation keeps the expanded field", expandedNow())
            compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Heard("extra words")) }
            compose.waitUntil(5_000) { vm.composer.value.text == "$original extra words" }
            compose.onNodeWithTag("composer-dictate").performClick()
            compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Done("extra words")) }
            compose.waitUntil(5_000) { vm.composer.value.text == "$original extra words" && !fake.started }
            assertTrue("the dictated words stay in the expanded box", expandedNow())
        }
    }

    @Test fun sendUsesTheConfirmHaptic() {
        val haptic = RecordingHaptic()
        withFixture(haptic = haptic) { vm, fixture ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
            compose.onNodeWithTag("message-input").performTextInput("Haptic send")
            compose.onNodeWithTag("message-send").performClick()
            compose.waitUntil(15_000) { fixture.requests.any { it.optString("method") == "prompt.submit" } }
            compose.runOnIdle { assertTrue(haptic.types.contains(HapticFeedbackType.Confirm)) }
        }
    }

    @Test fun aCallOnAWideScreenShowsHangUpUnderALargeBox() {
        val before = compose.activity
        // A run with --unfolded is wide already: setting it changes nothing, and resetting it would fold the rest of the run.
        val narrow = before.resources.configuration.screenWidthDp < 600
        try {
            if (narrow) {
                shell("wm size 2172x2352"); shell("wm density 480")
                await { compose.activity !== before }
            }
            withFixture { vm, fixture ->
                await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("message-input").performTextInput(longDraft("wide-call"))
                expandPrompt()
                // Keyboard closed: with it open a wide phone has no room for the call's buttons, under the small box too.
                compose.waitForIdle()
                androidx.test.espresso.Espresso.closeSoftKeyboard()
                await { androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != true }
                val priorCall = app.calls.state.value
                val priorOwner = app.calls.ownerScope
                try {
                    compose.runOnIdle {
                        app.calls.ownerScope = fixture.scope
                        callFlow(app).value = CallState(active = true, state = "listening", callId = "chat61-wide", conversationScope = fixture.scope.session("chat-a"))
                    }
                    await { !expandedNow() && compose.onAllNodesWithTag("beacon-hang-up").fetchSemanticsNodes().isNotEmpty() }
                    compose.waitForIdle()
                    compose.onNodeWithTag("beacon-hang-up").assertIsDisplayed()
                    compose.runOnIdle { callFlow(app).value = priorCall }
                    await { expandedNow() }
                } finally {
                    compose.runOnIdle { callFlow(app).value = priorCall; app.calls.ownerScope = priorOwner }
                }
            }
        } finally {
            if (narrow) { shell("wm size reset"); shell("wm density reset") }
        }
    }

    private fun assumePhoneScreen() =
        assumeTrue("needs a phone's screen", compose.activity.resources.configuration.smallestScreenWidthDp < 600)

    private fun replyLines(count: Int) = (1..count).joinToString("\n") { "Synthetic reply line $it" }

    private fun followAtTail(what: String) {
        runCatching {
            compose.waitUntil(10_000) {
                TranscriptScrollProbe.state?.let { it.layoutInfo.viewportSize.height > 0 && !it.canScrollForward } == true &&
                    compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isEmpty()
            }
        }.onFailure { throw AssertionError(what, it) }
        compose.waitForIdle()
    }

    private fun longChat(vm: BeaconViewModel) = compose.runOnIdle {
        val chat = flow<ChatState>(vm, "_chat")
        chat.value = chat.value.copy(projectionReady = true, messages = (0..39).map { index ->
            Message.from(json("role" to if (index % 2 == 0) "user" else "assistant", "content" to "Synthetic line $index", "row_id" to index + 1), index, "chat-a")
        })
    }

    private fun reply(vm: BeaconViewModel, lines: Int) = compose.runOnIdle {
        val chat = flow<ChatState>(vm, "_chat")
        chat.value = chat.value.copy(streamId = "runtime-chat-a", liveText = replyLines(lines))
    }

    @Test fun theChatStillFollowsAReplyAfterTheLargeBoxGoesSmall() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        longChat(vm)
        followAtTail("the long chat starts at its end")
        compose.onNodeWithTag("message-input").performTextInput(longDraft("follow"))
        expandPrompt()
        reply(vm, 3)
        compose.waitForIdle()
        compose.onNodeWithTag("composer-collapse").performClick()
        await { !expandedNow() }
        followAtTail("small again, the reply is in sight")
        // The reading rule: the chat follows while the growth leaves the reply's first line in view.
        val list = TranscriptScrollProbe.state!!
        fun live() = list.layoutInfo.visibleItemsInfo.first { it.key == "live" }
        val top = list.layoutInfo.viewportStartOffset + list.layoutInfo.beforeContentPadding
        val room = live().offset - top
        val before = live().size
        reply(vm, 8)
        compose.waitForIdle()
        val grown = live().size - before
        if (grown > room) {
            await { compose.onAllNodesWithTag("scroll-to-latest").fetchSemanticsNodes().isNotEmpty() }
            assertTrue("the reply's first line stays in view", live().offset >= top)
            compose.onNodeWithTag("scroll-to-latest").performClick()
            followAtTail("Latest goes to the end")
        } else followAtTail("and the chat still follows it")
    }

    @Test fun theChatFollowsTheReplyAfterSendFromTheLargeBox() = withFixture { vm, fixture ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        longChat(vm)
        followAtTail("the long chat starts at its end")
        compose.onNodeWithTag("message-input").performTextInput(longDraft("follow-send"))
        expandPrompt()
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        await { !expandedNow() }
        reply(vm, 8)
        followAtTail("the reply to the sent message is followed")
    }

    private fun keyboardUp() = androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
        ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true

    private fun keyboard(open: Boolean) {
        compose.runOnIdle {
            val bars = androidx.core.view.WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView)
            if (open) bars.show(androidx.core.view.WindowInsetsCompat.Type.ime()) else bars.hide(androidx.core.view.WindowInsetsCompat.Type.ime())
        }
        await { keyboardUp() == open }
        SystemClock.sleep(800)
        compose.waitForIdle()
    }

    /** How many rows of the field's picture are crossed by a solid run of ink: the height of the block line that is in sight. */
    private fun blockRows(): Int {
        val image = compose.onNodeWithTag("message-input").captureToImage().asAndroidBitmap()
        val solid = with(compose.density) { 40.dp.toPx() }.toInt()
        val ground = android.graphics.Color.luminance(image.getPixel(image.width / 2, 2))
        var best = 0
        var rows = 0
        for (y in 0 until image.height) {
            var run = 0
            var longest = 0
            for (x in 0 until image.width) {
                run = if (kotlin.math.abs(android.graphics.Color.luminance(image.getPixel(x, y)) - ground) > .3f) run + 1 else 0
                longest = maxOf(longest, run)
            }
            rows = if (longest >= solid) rows + 1 else 0
            best = maxOf(best, rows)
        }
        return best
    }

    /** Lets the box come to rest: the follower waits for that on the app's own clock, which a sleep does not move. */
    private fun settle() {
        SystemClock.sleep(600)
        compose.waitForIdle()
        compose.mainClock.advanceTimeBy(500)
        compose.waitForIdle()
    }

    @Test fun theCursorLineStaysWholeThroughEveryChangeOfTheBoxAndKeyboard() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val prompt = (1..40).joinToString("\n") { "Synthetic line $it" } + "\n" + "\u2588".repeat(12)
        compose.onNodeWithTag("message-input").performTextInput(prompt)
        await { vm.composer.value.text == prompt }
        keyboard(open = false)
        val whole = blockRows()
        assertTrue("the block line is drawn while it is typed ($whole rows)", whole > with(compose.density) { 10.dp.toPx() })
        fun lineWhole(stage: String) {
            settle()
            val rows = blockRows()
            assertTrue("$stage: the cursor's line shows $rows of its $whole rows", rows >= whole - 2)
            compose.runOnIdle {
                assertEquals(stage, prompt, vm.composer.value.text)
                assertEquals(stage, TextRange(prompt.length), vm.composer.value.selection)
            }
        }
        expandPrompt()
        lineWhole("large")
        keyboard(open = true)
        lineWhole("large, the keyboard opens")
        compose.onNodeWithTag("composer-collapse").performClick()
        await { !expandedNow() }
        lineWhole("made small under the keyboard")
        keyboard(open = false)
        lineWhole("small, the keyboard closes")
        // The end of a marked range that moves is followed: marking back to the first line takes the field there.
        // The mark's highlight counts as ink for blockRows, so the field's own scroll says where it stands.
        fun scrolled() = compose.onNode(
            androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.hasTestTag("message-input")) and
                SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange),
            useUnmergedTree = true,
        ).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.VerticalScrollAxisRange].value()
        assertTrue("the draft's end is below its first lines", scrolled() > 0f)
        compose.onNodeWithTag("message-input").performTextInputSelection(TextRange(0, prompt.length))
        settle()
        assertEquals("the moved end of a range is followed to the top", 0f, scrolled(), 1f)
        compose.onNodeWithTag("message-input").performTextInputSelection(TextRange(prompt.length))
        lineWhole("the cursor back at the end")
        // A finger scroll moves no cursor and is not undone.
        compose.onNodeWithTag("message-input").performTouchInput { swipeDown() }
        SystemClock.sleep(600)
        compose.waitForIdle()
        assertTrue("a finger scroll is left alone", blockRows() < whole - 2)
    }

    @Test fun aFingerOnTheTextDoesNotEndTheFollowingOfTheCursor() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val prompt = (1..40).joinToString("\n") { "Synthetic line $it" } + "\n" + "\u2588".repeat(12)
        compose.onNodeWithTag("message-input").performTextInput(prompt)
        await { vm.composer.value.text == prompt }
        keyboard(open = false)
        val whole = blockRows()
        // The finger drags the text away from the cursor and stays down while words arrive and the keyboard changes the box.
        compose.onNodeWithTag("message-input").performTouchInput { down(center); repeat(8) { moveBy(Offset(0f, 40.dp.toPx())) } }
        settle()
        assertTrue("the finger took the cursor's line out of view", blockRows() < whole - 2)
        val heard = "$prompt heard"
        compose.runOnUiThread { vm.composer(TextFieldValue(heard, TextRange(heard.length))) }
        settle()
        keyboard(open = true)
        compose.onNodeWithTag("message-input").performTouchInput { advanceEventTime(500); moveBy(Offset.Zero); up() }
        settle()
        keyboard(open = false)
        settle()
        assertTrue("after the finger, a change of size shows the cursor's line again (${blockRows()} of $whole rows)", blockRows() >= whole - 2)
        // This drag starts in the box's top margin: it scrolls the text and leaves the cursor where it was.
        compose.onNodeWithTag("message-input").performTouchInput { swipeDown() }
        settle()
        assertTrue("a drag from the margin scrolls the text", blockRows() < whole - 2)
        compose.runOnIdle { assertEquals(TextRange(heard.length), vm.composer.value.selection) }
        compose.onNodeWithTag("message-input").performTextInput("!")
        await { vm.composer.value.text == "$heard!" }
        settle()
        assertTrue("after the finger, typing shows the cursor's line again (${blockRows()} of $whole rows)", blockRows() >= whole - 2)
    }

    /** The window, the keyboard and where the chat's parts stand, into the run's own output. No attach row means the composer is tight. */
    private fun reportScreen(stage: String) {
        val window = compose.activity.window
        val keyboard = androidx.core.view.ViewCompat.getRootWindowInsets(window.decorView)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom
        val parts = listOf("chat-header", "transcript-layer", "composer-area", "message-input", "message-send").joinToString { tag ->
            "$tag=${compose.onAllNodesWithTag(tag).fetchSemanticsNodes().firstOrNull()?.boundsInWindow}"
        }
        val tight = compose.onAllNodesWithTag("composer-attach").fetchSemanticsNodes().isEmpty()
        InstrumentationRegistry.getInstrumentation().sendStatus(2, android.os.Bundle().apply {
            putString("row61", "$stage: window=${window.decorView.width}x${window.decorView.height} keyboard=$keyboard density=${compose.density.density} " +
                "softInput=${window.attributes.softInputMode} tight=$tight $parts")
        })
    }

    /** Fails if the debug manifest's merge is lost: the classes that set nothing themselves would then run in a panned window. */
    @Test fun theTestWindowResizesForTheKeyboardAsTheAppsDoes() {
        val params = android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE, compose.activity.window.attributes.softInputMode and params)
    }

    @Test fun sidewaysWithTheKeyboardAWholeLineAndSendStayInView() {
        assumePhoneScreen() // Sideways, a wide screen is not low: nothing has to give way there.
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        try {
            val before = compose.activity
            assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            await { compose.activity !== before }
            withFixture { vm, _ ->
                await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
                val prompt = longDraft("sideways")
                compose.onNodeWithTag("message-input").performTextInput(prompt)
                await { vm.composer.value.text == prompt }
                val box = compose.onNodeWithTag("message-input").fetchSemanticsNode().id
                showKeyboard()
                SystemClock.sleep(800)
                compose.waitForIdle()
                // The low layout changes what stands around the box, never the box: a box built anew drops the cursor and the keyboard.
                assertEquals("the same box as before the keyboard", box, compose.onNodeWithTag("message-input").fetchSemanticsNode().id)
                compose.onNodeWithTag("message-input").assertIsFocused()
                // Sent as keys, not through the node: a node's own text input would take the focus back first.
                InstrumentationRegistry.getInstrumentation().sendStringSync("z")
                await { vm.composer.value.text.length == prompt.length + 1 }
                // Nothing stands left of the words but the box's own edge (the "/" button's place went with it).
                val area = compose.onNodeWithTag("composer-area").fetchSemanticsNode()
                val column = area.positionInWindow.x + maxOf(0f, (area.size.width - with(compose.density) { dev.hermes.android.ui.ChatReadingColumnWidth.toPx() }) / 2)
                val gap = compose.onNodeWithTag("message-input").fetchSemanticsNode().positionInWindow.x - column
                assertTrue("the field starts ${gap}px in", gap < with(compose.density) { 40.dp.toPx() })
                // Low and empty, the hint stands where the first letter will: nothing jumps when typing starts.
                compose.onNodeWithTag("message-input").performTextReplacement("")
                await { vm.composer.value.text.isEmpty() }
                compose.waitForIdle()
                val hint = compose.onNode(hasAnyAncestor(hasTestTag("message-input")) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                    .fetchSemanticsNode().positionInWindow.x
                InstrumentationRegistry.getInstrumentation().sendStringSync("M")
                await { vm.composer.value.text == "M" }
                compose.waitForIdle()
                // Material's field starts its words 16 dp in.
                val letter = compose.onNodeWithTag("message-input").fetchSemanticsNode().positionInWindow.x + with(compose.density) { 16.dp.toPx() }
                assertEquals("the hint's and the first letter's left edge", hint, letter, with(compose.density) { 2.dp.toPx() })
                compose.onNodeWithTag("message-input").performTextReplacement(prompt)
                await { vm.composer.value.text == prompt }
                // A line of the field and its 16 dp of padding above and below; less than that cuts the line.
                fun wholeLine(stage: String) {
                    reportScreen(stage)
                    val line = with(compose.density) { 56.dp.toPx() }
                    assertTrue("$stage: the field is ${fieldHeight()}px high, one whole line needs ${line}px", fieldHeight() >= line - 1f)
                    compose.onNodeWithTag("message-input").assertIsDisplayed()
                    compose.onNodeWithTag("message-send").assertIsDisplayed()
                }
                wholeLine("keyboard open")
                assertTrue("the button row gives way", compose.onAllNodesWithTag("composer-attach").fetchSemanticsNodes().isEmpty())
                compose.runOnUiThread {
                    flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("name" to "synthetic.txt", "filename" to "synthetic.txt"))
                    val quoted = "> synthetic quoted words\n\n$prompt"
                    vm.composer(TextFieldValue(quoted, TextRange(quoted.length)))
                }
                await { compose.onAllNodesWithTag("composer-tight-quote", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                wholeLine("with a file and a quote")
                compose.onNodeWithTag("composer-tight-files").assertIsDisplayed()
                compose.onNodeWithContentDescription("Approvals", substring = true).assertIsDisplayed()
                keyboard(open = false)
                await { compose.onAllNodesWithTag("composer-attach").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("message-input").assertIsFocused()
                compose.onNodeWithTag("reply-bar").assertExists()
            }
        } finally {
            automation.setRotation(UiAutomation.ROTATION_FREEZE_0)
            automation.setRotation(UiAutomation.ROTATION_UNFREEZE)
        }
    }

    /** Row 61, run only when asked for: each selection handle dragged past an edge of a long draft, then a long paste in its middle. */
    @Test fun handleDragAndPasteInALongDraft() {
        assumeTrue("run only when asked for", InstrumentationRegistry.getArguments().getString("row61_drag") == "1")
        withFixture { vm, _ ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            val draft = (1..40).joinToString("\n") { "Synthetic line $it" }
            compose.onNodeWithTag("message-input").performTextInput(draft)
            await { vm.composer.value.text == draft }
            keyboard(open = false)
            fun line(offset: Int) = vm.composer.value.text.take(offset).count { it == '\n' } + 1
            val directory = File(requireNotNull(app.getExternalFilesDir(null)), "row61-round2-shots").apply { mkdirs() }
            val report = File(directory, "row61-drag.txt").apply { writeText("") }
            fun note(words: String) = report.appendText(words + "\n")
            fun shot(name: String) {
                SystemClock.sleep(500)
                InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.recycle() // Can be the frame before.
                SystemClock.sleep(400)
                val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
                File(directory, "row61-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            // Marks a word in the middle of the box, then holds one of its handles past the top or the bottom edge, moving a little as a finger does.
            fun drag(top: Boolean) {
                // On a word: the lines are short, and the middle of the box is blank beside them.
                compose.onNodeWithTag("message-input").performTouchInput { longClick(Offset(120.dp.toPx(), height / 2f)) }
                await { !vm.composer.value.selection.collapsed }
                compose.waitForIdle()
                val before = vm.composer.value.selection
                val handles = compose.onAllNodes(SemanticsMatcher("selection handle") { node -> node.config.any { it.key.name == "SelectionHandleInfo" } })
                    .fetchSemanticsNodes().sortedWith(compareBy({ it.positionOnScreen.y }, { it.positionOnScreen.x }))
                assertEquals("two handles", 2, handles.size)
                val handle = if (top) handles.first() else handles.last()
                val field = compose.onNodeWithTag("message-input").fetchSemanticsNode()
                val x = handle.positionOnScreen.x + handle.size.width / 2f
                val y = handle.positionOnScreen.y + handle.size.height / 2f
                val margin = with(compose.density) { 40.dp.toPx() }
                val edge = if (top) field.positionOnScreen.y - margin else field.positionOnScreen.y + field.size.height + margin
                val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
                val downAt = SystemClock.uptimeMillis()
                fun send(action: Int, toY: Float) {
                    val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x, toY, 0).apply { setSource(InputDevice.SOURCE_TOUCHSCREEN) }
                    try { assertTrue("inject $action", automation.injectInputEvent(event, true)) } finally { event.recycle() }
                    SystemClock.sleep(40)
                    compose.waitForIdle()
                }
                send(MotionEvent.ACTION_DOWN, y)
                for (step in 1..10) send(MotionEvent.ACTION_MOVE, y + (edge - y) * step / 10)
                repeat(60) { send(MotionEvent.ACTION_MOVE, edge + if (it % 2 == 0) 12f else -12f) }
                send(MotionEvent.ACTION_UP, edge)
                val after = vm.composer.value.selection
                note((if (top) "top edge: " else "bottom edge: ") + "marked lines ${line(before.min)}-${line(before.max)} before, ${line(after.min)}-${line(after.max)} after")
                shot(if (top) "drag-top" else "drag-bottom")
            }
            drag(top = true)
            compose.onNodeWithTag("message-input").performTextInputSelection(TextRange(0))
            SystemClock.sleep(600)
            compose.waitForIdle()
            drag(top = false)
            val middle = draft.indexOf("Synthetic line 20")
            val pasted = (1..30).joinToString("\n") { "Pasted line $it" } + "\n" + "\u2588".repeat(12)
            compose.onNodeWithTag("message-input").performTextInputSelection(TextRange(middle))
            compose.runOnUiThread {
                (app.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(ClipData.newPlainText("synthetic", pasted))
            }
            compose.onNodeWithTag("message-input").performSemanticsAction(SemanticsActions.PasteText) { it() }
            val expected = draft.substring(0, middle) + pasted + draft.substring(middle)
            await { vm.composer.value.text == expected }
            SystemClock.sleep(600)
            compose.waitForIdle()
            note("paste: text right, cursor at ${vm.composer.value.selection.start} of expected ${middle + pasted.length}, rows of the block line in view ${blockRows()}")
            shot("paste")
        }
    }

    /** Row 61, measured only when asked for: the time one key press takes in a draft at the limit, written beside the pictures. */
    @Test fun typingAtTheLimitIsTimed() {
        assumeTrue("measured only when asked for", InstrumentationRegistry.getArguments().getString("row61_type") == "1")
        withFixture { vm, _ ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            val draft = (1..1800).joinToString("\n") { "Synthetic line $it of a long draft." }.take(49_800)
            compose.runOnUiThread { vm.composer(TextFieldValue(draft, TextRange(draft.length))) }
            await { compose.onAllNodesWithTag("composer-expand").fetchSemanticsNodes().isNotEmpty() }
            showKeyboard()
            fun press(): Double {
                val start = System.nanoTime()
                compose.onNodeWithTag("message-input").performTextInput("a")
                compose.waitForIdle()
                return (System.nanoTime() - start) / 1e6
            }
            fun median(): Double { repeat(5) { press() }; return List(30) { press() }.sorted()[15] }
            val small = median()
            expandPrompt()
            val large = median()
            compose.runOnIdle { assertEquals(draft.length + 70, vm.composer.value.text.length) }
            // The most lines the limit allows: the field must still lay them out.
            compose.runOnUiThread { vm.composer(TextFieldValue("x\n".repeat(24_000))) }
            compose.waitForIdle()
            compose.onNodeWithTag("message-input").assertIsDisplayed()
            val directory = File(requireNotNull(app.getExternalFilesDir(null)), "row61-round2-shots").apply { mkdirs() }
            File(directory, "row61-typing.txt").writeText("median ms per key press at ${draft.length} characters: small box $small, large box $large\n")
        }
    }

    /** Row 61, taken only when asked for: the screen is recorded while the corner is tapped with the keyboard open. */
    @Test fun recordCornerTapWithTheKeyboardOpen() {
        assumeTrue("recorded only when asked for", InstrumentationRegistry.getArguments().getString("row61_record") == "1")
        withFixture { vm, _ ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            val prompt = longDraft("record")
            compose.onNodeWithTag("message-input").performTextInput(prompt)
            await { vm.composer.value.text == prompt }
            showKeyboard()
            SystemClock.sleep(800)
            fun keyboard(): Int {
                var height = 0
                compose.runOnUiThread {
                    height = androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                        ?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
                }
                return height
            }
            val open = keyboard()
            var lowest = open
            val recording = InstrumentationRegistry.getInstrumentation().uiAutomation
                .executeShellCommand("screenrecord --time-limit 8 /data/local/tmp/row61-corner.mp4")
            compose.mainClock.autoAdvance = false
            fun play(frames: Int) = repeat(frames) {
                compose.mainClock.advanceTimeByFrame()
                SystemClock.sleep(16)
                lowest = minOf(lowest, keyboard())
            }
            play(60)
            compose.onNodeWithTag("composer-expand").performClick()
            play(90)
            compose.onNodeWithTag("composer-collapse").performClick()
            play(90)
            compose.mainClock.autoAdvance = true
            ParcelFileDescriptor.AutoCloseInputStream(recording).use { it.readBytes() }
            android.util.Log.i("Row61", "keyboard open=$open lowest=$lowest")
            assertTrue("the keyboard stays up through both corner taps ($open -> $lowest)", open > 0 && lowest * 10 >= open * 9)
        }
    }

    @Test fun theBoxWearsItsOutlineOnlyWhileItHasTheCursor() = withFixture { _, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        // Across the box's left edge at half height: the margin, then the outline or the glass's own pale rim.
        fun edge(): List<Float> {
            SystemClock.sleep(600)
            compose.waitForIdle()
            val image = compose.onNodeWithTag("composer-area").captureToImage().asAndroidBitmap()
            return (0 until with(compose.density) { 20.dp.roundToPx() }).map { android.graphics.Color.luminance(image.getPixel(it, image.height / 2)) }
        }
        fun apart(a: List<Float>, b: List<Float>) = a.zip(b).maxOf { (x, y) -> kotlin.math.abs(x - y) }
        compose.onNodeWithTag("message-input").assertIsNotFocused()
        val without = edge()
        compose.onNodeWithTag("message-input").performClick()
        compose.onNodeWithTag("message-input").assertIsFocused()
        val focused = edge()
        assertTrue("the focused box has its outline (${apart(focused, without)})", apart(focused, without) > .2f)
        compose.runOnIdle { compose.activity.currentFocus?.clearFocus() }
        compose.onNodeWithTag("message-input").assertIsNotFocused()
        val gone = apart(edge(), without)
        assertTrue("and loses it with the cursor ($gone)", gone < .1f)
    }

    @Test fun makingTheBoxSmallKeepsTheKeyboardAndTypingGoesOn() = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val draft = longDraft("small-again")
        compose.onNodeWithTag("message-input").performTextInput(draft)
        expandPrompt()
        showKeyboard()
        compose.onNodeWithTag("composer-collapse").performClick()
        await { !expandedNow() }
        compose.waitForIdle()
        compose.onNodeWithTag("message-input").assertIsFocused()
        assertTrue("this case needs the keyboard, and it closed as the box went small", keyboardUp())
        // Sent as keys, not through the node: a node's own text input would take the focus back first.
        InstrumentationRegistry.getInstrumentation().sendStringSync("z")
        await { vm.composer.value.text.length == draft.length + 1 && "z" in vm.composer.value.text }
    }

    @Test fun captureExpandedComposerOnAReviewVariant() {
        val variant = shotVariant()
        assumeTrue("pictures are taken only when asked for", variant.isNotBlank())
        val unfolded = variant == "unfolded"
        val sideways = variant.startsWith("sideways")
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        try {
            val before = compose.activity
            if (unfolded) { shell("wm size 2172x2352"); shell("wm density 480") }
            if (sideways) assertTrue(automation.setRotation(UiAutomation.ROTATION_FREEZE_90))
            if (unfolded || sideways) await { compose.activity !== before }
            captureExpandedComposer(variant)
        } finally {
            if (unfolded) { shell("wm size reset"); shell("wm density reset") }
            if (sideways) { automation.setRotation(UiAutomation.ROTATION_FREEZE_0); automation.setRotation(UiAutomation.ROTATION_UNFREEZE) }
        }
    }

    private fun captureExpandedComposer(variant: String) = withFixture { vm, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        val kind = variant.removeSuffix("-dark")
        val prompt = when (kind) {
            "cursor" -> (1..60).joinToString("\n") { "Synthetic line $it" }
            "empty", "arabic-empty" -> ""
            "word" -> "Synthetic"
            "one-line", "ring-small", "ring-steer", "ring-queue" -> "One synthetic line"
            "arabic" -> "هذا نص تجريبي طويل لصندوق الرسائل الموسع الذي يحفظ الكلمات لكل محادثة ويعمل من دون فقدان. ".repeat(3).trim()
            else -> (longDraft(variant) + " " + longDraft("second line for review")).trim()
        }
        if (prompt.isNotEmpty()) compose.onNodeWithTag("message-input").performTextInput(prompt)
        await { vm.composer.value.text == prompt }
        if (kind !in setOf("empty", "arabic-empty", "word", "one-line", "small-keyboard", "sideways-small", "sideways-extras", "sideways-reply", "ring-small", "ring-steer", "ring-queue")) expandPrompt()
        // A large box emptied again: "/" comes back under "make small".
        if (kind == "large-empty") { compose.onNodeWithTag("message-input").performTextReplacement(""); await { vm.composer.value.text.isEmpty() } }
        if (variant == "empty" || variant == "one-line") keyboard(open = false)
        if (kind == "ring-queue") compose.runOnIdle { flow<String?>(vm, "_busySendOverride").value = "queue" }
        if (kind in setOf("sideways-reply", "ring-steer", "ring-queue")) reply(vm, 3)
        if (variant in setOf("phone-keyboard", "unfolded", "small-keyboard") || variant.startsWith("sideways") || variant.startsWith("ring")) showKeyboard()
        if (variant == "sideways-extras") {
            compose.runOnUiThread {
                flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("name" to "synthetic.txt", "filename" to "synthetic.txt"))
                val quoted = "> synthetic quoted words\n\n$prompt"
                vm.composer(TextFieldValue(quoted, TextRange(quoted.length)))
            }
            await { compose.onAllNodesWithTag("composer-tight-quote", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-input").performTextReplacement("x".repeat(50_001))
            await { compose.onAllNodesWithTag("composer-tight-warning").fetchSemanticsNodes().isNotEmpty() }
        }
        if (variant == "cursor") {
            // Keyboard closed, a tap low in the large box, the keyboard opens: is the line with the cursor still in sight?
            androidx.test.espresso.Espresso.closeSoftKeyboard()
            fun keyboardUp() = androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)
                ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
            await { !keyboardUp() }
            SystemClock.sleep(600)
            compose.waitForIdle()
            compose.onNodeWithTag("message-input").performTouchInput { click(Offset(width / 2f, height - 24.dp.toPx())) }
            await { keyboardUp() }
            SystemClock.sleep(800)
        }
        SystemClock.sleep(500)
        compose.waitForIdle()
        val directory = File(requireNotNull(app.getExternalFilesDir(null)), "row61-round2-shots").apply { mkdirs() }
        // A screenshot can be the frame before: one is thrown away.
        InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()?.recycle()
        SystemClock.sleep(400)
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "no screenshot for $variant" }
        File(directory, "row61-$variant.png").outputStream().use {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
        if (variant == "cursor") File(directory, "row61-cursor.txt").writeText(
            "cursor on line " + (vm.composer.value.text.take(vm.composer.value.selection.start).count { it == '\n' } + 1))
    }

    @Test fun dictationShowsLivePartialsAndKeepsTheWordsOnFailure() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        runCatching { instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO) }
        assumeTrue("microphone permission is not granted on this device", ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val fake = FakeDictation()
        val factory = DictationFactory { _, onEvent -> fake.onEvent = onEvent; fake }
        withFixture(dictation = factory) { vm, _ ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("message-input").performTextInput("Hello")
            compose.onNodeWithTag("composer-dictate").performClick()
            compose.waitUntil(5_000) { fake.started }
            compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Heard("wor")) }
            compose.waitUntil(5_000) { vm.composer.value.text == "Hello wor" }
            compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Heard("world")) }
            compose.waitUntil(5_000) { vm.composer.value.text == "Hello world" }
            compose.onNodeWithTag("composer-dictate").assertContentDescriptionEquals("Stop dictation")
            compose.onNodeWithTag("composer-dictate").performClick()
            compose.runOnIdle { assertEquals(1, fake.stopped) }
            compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Done("world")) }
            compose.waitUntil(5_000) { vm.composer.value.text == "Hello world" && !fake.started }
            compose.onNodeWithTag("composer-dictate").performClick()
            compose.waitUntil(5_000) { fake.started }
            compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Heard("there")) }
            compose.waitUntil(5_000) { vm.composer.value.text == "Hello world there" }
            // The speech service drops, says so twice, and delivers late: the words he saw stay as they are.
            compose.runOnUiThread {
                fake.onEvent?.invoke(DictationEvent.Failed(android.speech.SpeechRecognizer.ERROR_NETWORK))
                fake.onEvent?.invoke(DictationEvent.Failed(android.speech.SpeechRecognizer.ERROR_CLIENT))
                fake.onEvent?.invoke(DictationEvent.Heard("late"))
                fake.onEvent?.invoke(DictationEvent.Done(""))
            }
            compose.waitForIdle()
            assertEquals("the words heard before the failure stay in the box", "Hello world there", vm.composer.value.text)
            assertFalse(fake.started)
            compose.onNodeWithText("Dictation stopped. No connection.").assertIsDisplayed()
            compose.onNodeWithTag("composer-dictate").performClick()
            compose.waitUntil(5_000) { fake.started }
            compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Heard("again")) }
            compose.waitForIdle()
            assertEquals("Hello world there again", vm.composer.value.text)
        }
    }

    private fun dictating(block: (BeaconViewModel, NativeExperienceFixture, FakeDictation) -> Unit) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        runCatching { instrumentation.uiAutomation.grantRuntimePermission(app.packageName, Manifest.permission.RECORD_AUDIO) }
        assumeTrue("microphone permission is not granted on this device", ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val fake = FakeDictation()
        withFixture(dictation = DictationFactory { _, onEvent -> fake.onEvent = onEvent; fake }) { vm, fixture ->
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            block(vm, fixture, fake)
        }
    }

    private fun FakeDictation.listen() {
        compose.onNodeWithTag("composer-dictate").performClick()
        compose.waitUntil(5_000) { started }
    }

    private fun FakeDictation.say(event: DictationEvent) {
        compose.runOnUiThread { onEvent?.invoke(event) }
        compose.waitForIdle()
    }

    @Test fun dictationKeepsWordsWithLockBeaconOn() {
        assumeTrue("microphone permission is required", ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
        val previous = LockLeaveStore.choice(app)
        val wasLocked = LockLeaveStore.locked
        val fake = FakeDictation()
        try {
            compose.runOnUiThread { LockLeaveStore.writeChoice(app, "now") }
            withFixture(dictation = DictationFactory { _, onEvent -> fake.onEvent = onEvent; fake }) { vm, _ ->
                val newChat = compose.onNodeWithTag("navigation-new-chat")
                if (!runCatching { newChat.isDisplayed() }.getOrDefault(false)) compose.onNodeWithTag("navigation-toggle").performClick()
                newChat.performClick()
                compose.waitUntil(20_000) { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
                compose.onNodeWithTag("message-input").performTextInput("Hello")
                compose.onNodeWithTag("composer-dictate").performClick()
                compose.waitUntil(20_000) { fake.started }
                fake.say(DictationEvent.Heard("wor"))
                fake.say(DictationEvent.Done("world"))
                compose.waitUntil(20_000) { vm.composer.value.text == "Hello world" }
                compose.onNodeWithTag("message-input").assertTextContains("Hello world")
            }
        } finally { compose.runOnUiThread { LockLeaveStore.writeChoice(app, previous); LockLeaveStore.locked = wasLocked } }
    }

    @Test fun wordsHeTypesWhileItListensAreNotWrittenOver() = dictating { vm, _, fake ->
        compose.onNodeWithTag("message-input").performTextInput("Hello")
        fake.listen()
        fake.say(DictationEvent.Heard("world"))
        assertEquals("Hello world", vm.composer.value.text)
        compose.onNodeWithTag("message-input").performTextReplacement("My own words")
        fake.say(DictationEvent.Heard("world again"))
        assertEquals("the box is his once he types", "My own words", vm.composer.value.text)
        assertFalse("the microphone is off", fake.started)
    }

    @Test fun dictatingRightAfterSendStartsAnEmptyMessage() = dictating { vm, fixture, fake ->
        fixture.holdPromptAcknowledgement = true
        try {
            compose.onNodeWithTag("message-input").performTextInput("First message")
            compose.onNodeWithTag("message-send").performClick()
            await { fixture.requests.any { it.optString("method") == "prompt.submit" } }
            fake.listen()
            fake.say(DictationEvent.Heard("second"))
            assertEquals("the sent words stay out of the box", "second", vm.composer.value.text)
            fixture.releasePromptAcknowledgement()
            await { vm.chat.value.uncertain.isBlank() }
            fake.say(DictationEvent.Done("second message"))
            assertEquals("second message", vm.composer.value.text)
        } finally { fixture.releasePromptAcknowledgement() }
    }

    @Test fun anAnswerBeforeTheFirstWordLeavesTheDictationOn() = dictating { vm, fixture, fake ->
        fixture.holdPromptAcknowledgement = true
        try {
            compose.onNodeWithTag("message-input").performTextInput("First message")
            compose.onNodeWithTag("message-send").performClick()
            fake.listen()
            await { fixture.requests.any { it.optString("method") == "prompt.submit" } }
            fixture.releasePromptAcknowledgement()
            await { compose.runOnUiThread { fake.onEvent?.invoke(DictationEvent.Level(.5f)) }; vm.chat.value.uncertain.isBlank() }
            assertTrue("it still listens", fake.started)
            fake.say(DictationEvent.Heard("second"))
            assertEquals("second", vm.composer.value.text)
        } finally { fixture.releasePromptAcknowledgement() }
    }

    @Test fun wordsThatLeftTheBoxBeforeHeSpokeDoNotComeBack() = dictating { vm, _, fake ->
        compose.onNodeWithTag("message-input").performTextInput("First message")
        fake.listen()
        compose.runOnUiThread { vm.composer(TextFieldValue()) }
        fake.say(DictationEvent.Level(.5f))
        assertTrue("it still listens", fake.started)
        fake.say(DictationEvent.Heard("second"))
        assertEquals("second", vm.composer.value.text)
    }

    @Test fun askingOnTheSideEndsTheDictation() = sendingEndsTheDictation { compose.onNodeWithTag("ask-on-side").performClick() }

    @Test fun runningInTheBackgroundEndsTheDictation() = sendingEndsTheDictation {
        compose.onNodeWithTag("message-send").performTouchInput { longClick() }
        compose.onNode(hasText("run in background", ignoreCase = true) and hasClickAction()).performClick()
    }

    /** The chat menu's "Queue as text" sends the box this way too. */
    @Test fun queueingTheBoxEndsTheDictation() = sendingEndsTheDictation { vm -> compose.runOnUiThread { vm.queue() } }

    private fun sendingEndsTheDictation(tap: (BeaconViewModel) -> Unit) = dictating { vm, _, fake ->
        reply(vm, 1)
        fake.listen()
        fake.say(DictationEvent.Heard("why"))
        tap(vm)
        compose.waitForIdle()
        assertFalse("the microphone is off", fake.started)
        fake.say(DictationEvent.Heard("why now"))
        assertFalse("nothing is written after the tap", vm.composer.value.text == "why now")
    }

    @Test fun wordsHeardAfterAReconnectStillReachTheBox() = dictating { vm, fixture, fake ->
        fake.listen()
        fake.say(DictationEvent.Heard("before"))
        compose.runOnUiThread { field(vm, "client", fixture.freshClientFor(fixture.client.auth, app.auth)) }
        fake.say(DictationEvent.Heard("before and after"))
        assertEquals("before and after", vm.composer.value.text)
    }

    @Test fun stoppingItHimselfSaysNothing() = dictating { vm, _, fake ->
        fake.listen()
        fake.say(DictationEvent.Heard("all said"))
        compose.onNodeWithTag("composer-dictate").performClick()
        fake.say(DictationEvent.Failed(android.speech.SpeechRecognizer.ERROR_NO_MATCH))
        assertEquals("all said", vm.composer.value.text)
        assertEquals("", vm.ui.value.notice)
    }

    @Test fun turningThePhoneWhileDictatingKeepsTheWordsAndSaysTheMicrophoneStopped() = dictating { vm, _, fake ->
        fake.listen()
        fake.say(DictationEvent.Heard("half a sentence"))
        val before = compose.activity
        compose.activityRule.scenario.recreate()
        await { compose.activity !== before }
        assertFalse(fake.started)
        assertEquals("half a sentence", vm.composer.value.text)
        assertEquals("The microphone stopped.", vm.ui.value.notice)
    }

    @Test fun thePrivateChatSwitchTicksInTheHand() {
        val haptic = RecordingHaptic()
        withFixture(haptic = haptic, configure = { vm, _ -> emptyChat(vm) }) { _, _ ->
            await { compose.onAllNodesWithTag("private-chat-toggle").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("private-chat-toggle").performClick()
            compose.runOnIdle { assertEquals(listOf(HapticFeedbackType.ToggleOn), haptic.types.toList()) }
        }
    }

    @Test fun theLastChatChipOpensThatChat() = withListedChats("chat-b" to "Reading list") { vm ->
        compose.onNodeWithTag("starter-chip:last-chat:chat-b").assertTextEquals("Reading list").performClick()
        compose.waitForIdle()
        assertEquals("the chip writes nothing into the box", "", vm.composer.value.text)
        await { vm.chat.value.sessionId == "chat-b" }
    }

    @Test fun theLastChatChipNeverNamesAPrivateChat() = withListedChats("chat-private" to "Private plans", "chat-b" to "Reading list") {
        assertTrue("the private chat is named", compose.onAllNodesWithTag("starter-chip:last-chat:chat-private").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("starter-chip:last-chat:chat-b").assertTextEquals("Reading list")
    }

    /** The box grows line by line over the keyboard: a row of chips without room for all of it goes, none is cut through. */
    @Test fun aGrowingBoxNeverCutsAStarterChip() = withListedChats("chat-b" to "Reading list") { vm ->
        val chip = SemanticsMatcher("is a starter chip") {
            it.config.getOrNull(androidx.compose.ui.semantics.SemanticsProperties.TestTag)?.startsWith("starter-chip:") == true
        }
        keyboard(open = true)
        var shown = 0
        for (lines in 1..8) {
            compose.runOnIdle { vm.composer(TextFieldValue((1..lines).joinToString("\n") { "Line $it" }), fromEditor = true) }
            settle()
            for (node in compose.onAllNodes(chip, useUnmergedTree = true).fetchSemanticsNodes().filter { it.layoutInfo.isPlaced }) {
                shown++
                assertEquals("$lines lines: ${node.config[androidx.compose.ui.semantics.SemanticsProperties.TestTag]} is whole",
                    node.size.height.toFloat(), node.boundsInRoot.height, 1f)
            }
        }
        assertTrue("some chips stood above the box", shown > 0)
    }

    /** A new chat's rows above the box leave less room: the menu is as high as that room, not cut off below it. */
    @Test fun theAttachMenuStandsWholeOverTheKeyboard() = withFixture { vm, _ ->
        compose.runOnIdle { vm.newChat() }
        await { compose.onAllNodesWithTag("composer-destination-open").fetchSemanticsNodes().isNotEmpty() }
        keyboard(open = true)
        compose.onNodeWithTag("composer-attach").performClick()
        settle()
        val menu = compose.onNodeWithTag("attach-menu").fetchSemanticsNode()
        assertEquals("the menu's height is all on the screen", menu.size.height.toFloat(), menu.boundsInRoot.height, 1f)
    }

    @Test fun anEmptyChatOffersNoBranch() = withListedChats("chat-b" to "Reading list") { _ ->
        compose.onNodeWithContentDescription("Chat actions").performClick()
        await { compose.onAllNodesWithTag("conversation-action:Rename").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("conversation-action:Branch").assertCountEquals(0)
    }

    /** An empty open chat with its starter chips; [chats] are the profile's other ones, newest first. */
    private fun withListedChats(vararg chats: Pair<String, String>, block: (BeaconViewModel) -> Unit) = withFixture(configure = { vm, fixture ->
        emptyChat(vm)
        runBlocking { app.privateChats.mark(fixture.scope.session("chat-private")) }
        val ui = flow<AppState>(vm, "_ui")
        val now = System.currentTimeMillis() / 1000.0
        ui.value = ui.value.copy(sessions = chats.mapIndexed { index, (id, title) ->
            // Hermes' own list says the same, for the refresh that replaces this one.
            fixture.addListedChat(id, title, now - index * 60)
            json("session_id" to id, "title" to title, "profile" to ui.value.profile, "last_active" to now - index * 60, "message_count" to 1)
        })
        // The open chat is empty there too; a listed chat with messages shows no chips.
        fixture.sessions.getValue("chat-a").put("messages", JSONArray())
    }) { vm, _ ->
        await { compose.onAllNodesWithTag("chat-starters").fetchSemanticsNodes().isNotEmpty() }
        block(vm)
    }

    private fun emptyChat(vm: BeaconViewModel) {
        val chat = flow<ChatState>(vm, "_chat")
        chat.value = chat.value.copy(messages = emptyList(), raw = chat.value.raw.copy().put("messages", JSONArray()))
    }

    @Test fun incognitoKeyboardFlagFollowsTheSwitch() = withFixture(focus = { focusStore = it }) { vm, _ ->
        val previous = LockLeaveStore.incognitoKeyboard(app)
        try {
            await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { vm.setIncognitoKeyboard(true) }
            compose.onNodeWithTag("message-input").performClick()
            compose.onNodeWithTag("message-input").assertIsFocused()
            compose.waitForIdle()
            assertTrue("incognito sets the private-learning flag", editorInfoNow().imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0)
            compose.runOnIdle { vm.setIncognitoKeyboard(false); focusStore?.clearFocus() }
            compose.waitForIdle()
            compose.onNodeWithTag("message-input").performClick()
            compose.onNodeWithTag("message-input").assertIsFocused()
            compose.waitForIdle()
            assertEquals("off clears the private-learning flag", 0, editorInfoNow().imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING)
        } finally {
            compose.runOnUiThread { vm.setIncognitoKeyboard(previous) }
        }
    }
    private var focusStore: FocusManager? = null

    @Test fun attachPhotosUsesTheEmbeddedPickerWhenTheDeviceSupportsIt() = withFixture { _, _ ->
        await { compose.onAllNodesWithTag("composer-attach").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-attach").performClick()
        await { compose.onAllNodesWithTag("attach-photos").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("attach-photos").performClick()
        await { compose.onAllNodesWithTag("attach-menu").fetchSemanticsNodes().isEmpty() }
        val extensionVersion = if (android.os.Build.VERSION.SDK_INT >= 34) runCatching {
            Class.forName("android.os.ext.SdkExtensions")
                .getMethod("getExtensionVersion", Int::class.javaPrimitiveType)
                .invoke(null, android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) as Int
        }.getOrDefault(0) else 0
        val supported = android.os.Build.VERSION.SDK_INT >= 34 && extensionVersion >= 15 &&
            app.packageManager.queryIntentServices(Intent("com.android.photopicker.core.embedded.EmbeddedService.BIND"), 0).isNotEmpty()
        assertEquals("the device capability is the embedded-picker decision", supported, embeddedPhotoPickerOnDevice(app))
        if (supported) {
            await { compose.onAllNodesWithTag("recent-photos-picker").fetchSemanticsNodes().isNotEmpty() }
            androidx.test.espresso.Espresso.pressBack()
            await { compose.onAllNodesWithTag("recent-photos-picker").fetchSemanticsNodes().isEmpty() }
        } else {
            compose.waitForIdle()
            runCatching { androidx.test.espresso.Espresso.pressBack() }
            compose.waitForIdle()
            assertTrue(compose.onAllNodesWithTag("recent-photos-picker").fetchSemanticsNodes().isEmpty())
        }
    }

    /** A touch in Android's picker gives the keys to the picker's own window: Back still closes the sheet, however slow the phone, and so does its Close. */
    @Test fun theRecentPhotosCloseWithBackAfterATouchInThemAndWithTheirClose() = withFixture { _, _ ->
        assumeTrue("this phone has no photo picker inside the app", embeddedPhotoPickerOnDevice(app))
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shown() = compose.onAllNodesWithTag("recent-photos-picker").fetchSemanticsNodes().isNotEmpty()
        fun open() {
            await { compose.onAllNodesWithTag("composer-attach").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("composer-attach").performClick()
            await { compose.onAllNodesWithTag("attach-photos").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("attach-photos").performClick()
            await { shown() }
        }
        fun surface(view: View): android.view.SurfaceView? = view as? android.view.SurfaceView
            ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { surface(group.getChildAt(it)) } }
        open()
        val photos = compose.runOnIdle { android.view.inspector.WindowInspector.getGlobalWindowViews().firstNotNullOf(::surface) }
        await { compose.runOnUiThread { photos.hasWindowFocus() } }
        // Touched until the picker has loaded and taken the keys from the sheet.
        await {
            val at = IntArray(2)
            compose.runOnUiThread { photos.getLocationOnScreen(at) }
            val now = SystemClock.uptimeMillis()
            for ((action, time) in listOf(MotionEvent.ACTION_DOWN to now, MotionEvent.ACTION_UP to now + 40)) {
                val touch = MotionEvent.obtain(now, time, action, at[0] + photos.width / 2f, at[1] + photos.height / 2f, 0)
                touch.source = InputDevice.SOURCE_TOUCHSCREEN
                automation.injectInputEvent(touch, true)
                touch.recycle()
            }
            SystemClock.sleep(300)
            compose.runOnUiThread { !photos.hasWindowFocus() }
        }
        // The sheet takes the keys back by itself; without that they stay in the picker's window.
        val until = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < until && !compose.runOnUiThread { photos.hasWindowFocus() }) SystemClock.sleep(100)
        // Back as it comes on a slow phone: half a second old. Android hands it from the picker to the sheet only when it is younger than 100 ms.
        val pressed = SystemClock.uptimeMillis() - 500
        for (action in listOf(android.view.KeyEvent.ACTION_DOWN, android.view.KeyEvent.ACTION_UP)) automation.injectInputEvent(
            android.view.KeyEvent(pressed, pressed, action, android.view.KeyEvent.KEYCODE_BACK, 0, 0, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD), true)
        runCatching { await { !shown() } }.onFailure { throw AssertionError("Back after a touch in the photos left them open", it) }
        open()
        compose.onNodeWithTag("recent-photos-close").assertIsDisplayed().assertContentDescriptionEquals("Close").performClick()
        await { !shown() }
    }

    @Test fun dragExportUsesAFileProviderUriAndClipsAcceptDrops() {
        val bytes = "fun main() = Unit".toByteArray()
        val file = writeChatDragExport(app.cacheDir, ChatDragExport("snippet-kotlin.txt", "Code", bytes))
        try {
            val uri = FileProvider.getUriForFile(app, app.packageName + ".files", file)
            assertEquals("content", uri.scheme)
            assertArrayEquals(bytes, app.contentResolver.openInputStream(uri)!!.use { it.readBytes() })
            val fileClip = ClipData.newUri(app.contentResolver, "Code", uri)
            assertEquals(listOf(uri), dropUrisFromClip(fileClip))
            assertTrue(clipAcceptsComposerDrop(fileClip))
            val textClip = ClipData.newPlainText("words", "drop these words")
            assertEquals("drop these words", dropTextFromClip(app, textClip))
            assertTrue(clipAcceptsComposerDrop(textClip))
            assertFalse(clipAcceptsComposerDrop(null))
        } finally {
            file.parentFile?.deleteRecursively()
            file.parentFile?.let { File(app.cacheDir, "export-owners/${it.name}").delete() }
        }
        val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
        val export = bitmapDragExport(bitmap, "photo.jpg") ?: error("bitmap export failed")
        bitmap.recycle()
        assertEquals("photo.png", export.fileName)
        assertEquals("Image", export.label)
        assertArrayEquals(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47), export.bytes.copyOfRange(0, 4))
    }

    private fun dragEvent(action: Int, clip: ClipData, x: Float = 0f, y: Float = 0f, result: Boolean = false): DragEvent {
        val parcel = Parcel.obtain()
        try {
            parcel.writeInt(action)
            parcel.writeFloat(x)
            parcel.writeFloat(y)
            parcel.writeFloat(0f)
            parcel.writeFloat(0f)
            parcel.writeInt(0)
            parcel.writeInt(if (result) 1 else 0)
            parcel.writeInt(1)
            clip.writeToParcel(parcel, 0)
            parcel.writeInt(1)
            clip.description.writeToParcel(parcel, 0)
            parcel.writeInt(0)
            parcel.writeInt(0)
            parcel.setDataPosition(0)
            return DragEvent.CREATOR.createFromParcel(parcel)
        } finally {
            parcel.recycle()
        }
    }

    @Test fun aCodeExportStartsFromItsWideDragSource() {
        val bytes = "fun main() = println(\"synthetic drag\")".toByteArray()
        val exported = AtomicInteger()
        val owners = File(app.cacheDir, "export-owners").apply { mkdirs() }
        val ownersBefore = owners.listFiles().orEmpty().map { it.name }.toSet()
        compose.setContent {
            BeaconTheme(dark = false) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.size(120.dp).align(Alignment.TopStart).testTag("drag-source")
                            .chatDragSource(enabled = true) {
                                exported.incrementAndGet()
                                ChatDragExport("snippet-kotlin.txt", "Code", bytes)
                            }
                    )
                }
            }
        }
        compose.waitForIdle()
        val source = compose.onNodeWithTag("drag-source").fetchSemanticsNode()
        val startX = source.positionOnScreen.x + source.size.width / 2f
        val startY = source.positionOnScreen.y + source.size.height / 2f
        val automation = InstrumentationRegistry.getInstrumentation().uiAutomation
        val downAt = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float, at: Long) {
            val event = MotionEvent.obtain(downAt, at, action, x, y, 0).apply { setSource(InputDevice.SOURCE_TOUCHSCREEN) }
            try {
                assertTrue("inject $action", automation.injectInputEvent(event, true))
            } finally {
                event.recycle()
            }
        }
        send(MotionEvent.ACTION_DOWN, startX, startY, downAt)
        compose.mainClock.advanceTimeBy(700)
        compose.waitForIdle()
        assertEquals("nothing is written before the finger moves", 0, exported.get())
        send(MotionEvent.ACTION_MOVE, startX + source.size.width / 3f, startY, SystemClock.uptimeMillis())
        var waited = 0
        while (exported.get() == 0 && waited < 2_000) {
            Thread.sleep(25)
            compose.waitForIdle()
            waited += 25
        }
        assertTrue("source did not start its transfer", exported.get() > 0)
        send(MotionEvent.ACTION_UP, startX, startY, SystemClock.uptimeMillis())
        var created: File? = null
        waited = 0
        while (created == null && waited < 2_000) {
            created = owners.listFiles().orEmpty().firstOrNull { it.name !in ownersBefore && it.readText() == "chat-drag:" }
            if (created == null) { Thread.sleep(25); waited += 25 }
        }
        val owner = requireNotNull(created) { "drag source did not write a private export" }
        val folder = File(File(app.cacheDir, "exports"), owner.name)
        try {
            var files= emptyList<File>()
            waited = 0
            while (files.isEmpty() && waited < 2_000) {
                files = folder.listFiles().orEmpty().toList()
                if (files.isEmpty()) { Thread.sleep(25); waited += 25 }
            }
            assertEquals(1, files.size)
            assertArrayEquals(bytes, files.single().readBytes())
        } finally {
            folder.deleteRecursively()
            owner.delete()
        }
    }

    @Test fun composerDropTargetAcceptsContentUrisAndTextThroughCompose() {
        assumeTrue("the injected DragEvent parcel layout is pinned to Android 16", android.os.Build.VERSION.SDK_INT >= 36)
        val bytes = "fun main() = Unit".toByteArray()
        val droppedUris = AtomicReference<List<android.net.Uri>>(emptyList())
        val droppedText = AtomicReference("")
        compose.setContent {
            BeaconTheme(dark = false) {
                Box(Modifier.fillMaxSize()) {
                    Box(
                        Modifier.fillMaxWidth().height(240.dp).align(Alignment.BottomCenter).testTag("drop-target")
                            .composerDropTarget(enabled = true, onFiles = { droppedUris.set(it) }, onText = { droppedText.set(it) })
                    )
                }
            }
        }
        compose.waitForIdle()
        val target = compose.onNodeWithTag("drop-target").fetchSemanticsNode().boundsInRoot.center
        val file = writeChatDragExport(app.cacheDir, ChatDragExport("snippet-kotlin.txt", "Code", bytes))
        try {
            val uri = FileProvider.getUriForFile(app, app.packageName + ".files", file)
            val fileClip = ClipData.newUri(app.contentResolver, "Code", uri)
            val fileResults = mutableListOf<Boolean>()
            compose.runOnUiThread {
                val view = requireNotNull(firstComposeView(compose.activity.window.decorView))
                fileResults += view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DRAG_STARTED, fileClip, target.x, target.y))
                fileResults += view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DRAG_ENTERED, fileClip, target.x, target.y))
                fileResults += view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DRAG_LOCATION, fileClip, target.x, target.y))
                fileResults += view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DROP, fileClip, target.x, target.y))
                view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DRAG_ENDED, fileClip, target.x, target.y, result = true))
            }
            assertTrue("drag started for ${fileClip.description}", fileResults[0])
            assertTrue("composer accepted the drop", fileResults[3])
            compose.waitUntil(15_000) { droppedUris.get().isNotEmpty() }
            val dropped = droppedUris.get().single()
            assertEquals(uri, dropped)
            assertArrayEquals(bytes, app.contentResolver.openInputStream(dropped)!!.use { it.readBytes() })

            val textClip = ClipData.newPlainText("words", "Dropped words")
            val textResults = mutableListOf<Boolean>()
            compose.runOnUiThread {
                val view = requireNotNull(firstComposeView(compose.activity.window.decorView))
                textResults += view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DRAG_STARTED, textClip, target.x, target.y))
                textResults += view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DRAG_ENTERED, textClip, target.x, target.y))
                textResults += view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DRAG_LOCATION, textClip, target.x, target.y))
                textResults += view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DROP, textClip, target.x, target.y))
                view.dispatchDragEvent(dragEvent(DragEvent.ACTION_DRAG_ENDED, textClip, target.x, target.y, result = true))
            }
            assertTrue("text drag started", textResults[0])
            assertTrue("composer accepted dropped text", textResults[3])
            assertEquals("Dropped words", droppedText.get())
        } finally {
            file.parentFile?.deleteRecursively()
            file.parentFile?.let { File(app.cacheDir, "export-owners/${it.name}").delete() }
        }
    }
}
