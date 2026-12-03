package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.core.*
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeWindowLayout
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName

/**
 * The composer grows with a long draft: three lines or more while the keyboard is open, then it scrolls.
 * The owner reported the field staying on one line (28 Nov 2026).
 */
class ComposerGrowthUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val testName = TestName()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private var lineHeightPx = 0f
    private var fieldPaddingPx = 0f

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(hostDp: Int = 0, fontScale: Float? = null, widthDp: Int = 0, language: String? = null, reasoning: String? = null, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture()
        reasoning?.let { fixture.reasoningEffort = it }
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
                field(vm, "sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile, authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
            }
            val args = InstrumentationRegistry.getArguments()
            val lang = language ?: args.getString("composer_language", "en").orEmpty()
            val font = fontScale ?: args.getString("composer_font", "1.0").orEmpty().toFloatOrNull() ?: 1f
            compose.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, font), LocalLayoutDirection provides if (lang == "ar") LayoutDirection.Rtl else LocalLayoutDirection.current) {
                    NativeLocalization(lang) { BeaconTheme {
                        val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
                        val fieldPadding = OutlinedTextFieldDefaults.contentPadding()
                        val safe = WindowInsets.safeDrawing
                        val ime = WindowInsets.ime
                        SideEffect {
                            with(Density(density.density, font)) {
                                lineHeightPx = lineHeight.toPx()
                                fieldPaddingPx = (fieldPadding.calculateTopPadding() + fieldPadding.calculateBottomPadding()).toPx()
                            }
                            println("COMPOSER-INSETS host=$hostDp safeTop=${safe.getTop(density)} safeBottom=${safe.getBottom(density)} imeBottom=${ime.getBottom(density)} density=${density.density}")
                        }
                        val window: @androidx.compose.runtime.Composable () -> Unit = {
                            NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } }
                        }
                        if (hostDp > 0) Box(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth().height(hostDp.dp).testTag("experience-viewport")) { window() } }
                        else if (widthDp > 0) Box(Modifier.fillMaxSize()) { Box(Modifier.width(widthDp.dp).fillMaxHeight().testTag("experience-viewport")) { window() } }
                        else Box(Modifier.fillMaxSize().testTag("experience-viewport")) { window() }
                    } }
                }
            }
            compose.waitForIdle()
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(15_000, condition)

    private fun showKeyboard() {
        compose.onNodeWithTag("message-input").performClick()
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            input.showSoftInput(compose.activity.currentFocus, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        await { androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true }
        compose.waitForIdle()
    }

    private fun keyboardTop(): Int {
        val decor = compose.activity.window.decorView
        val bottom = androidx.core.view.ViewCompat.getRootWindowInsets(decor)?.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())?.bottom ?: 0
        return decor.height - bottom
    }

    private fun longDraft() = (1..9).joinToString(" ") { "Line $it keeps this draft long enough to wrap on a phone." }

    private fun capture(name: String) {
        val case = InstrumentationRegistry.getArguments().getString("composer_capture") ?: return
        compose.waitForIdle()
        val directory = File(app.filesDir, "composer-growth/$case").apply { mkdirs() }
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use {
            assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it))
        }
        bitmap.recycle()
    }

    private fun contextUsage(vm: BeaconViewModel, used: Int) {
        compose.runOnIdle {
            vm.storeData("native-usage:${vm.ui.value.profile}:${vm.chat.value.sessionId}", json(
                "input_tokens" to 1_500, "output_tokens" to 500,
                "context_tokens" to used, "context_length" to 100_000,
            ))
        }
    }

    private fun assertThreeLinesAndReachable() {
        compose.waitForIdle()
        val input = compose.onNodeWithTag("message-input").fetchSemanticsNode().boundsInWindow
        val send = compose.onNodeWithTag("message-send").fetchSemanticsNode().boundsInWindow
        val header = compose.onNodeWithTag("chat-header-title").fetchSemanticsNode().boundsInWindow
        val viewport = compose.onNodeWithTag("experience-viewport").fetchSemanticsNode().boundsInRoot
        val visibleTextHeight = input.height - fieldPaddingPx
        println("COMPOSER-MEASURE ${testName.methodName} field=${input.width}x${input.height}px textViewport=${visibleTextHeight}px line=${lineHeightPx}px keyboardTop=${keyboardTop()} sendBottom=${send.bottom} headerBottom=${header.bottom} viewportBottom=${viewport.bottom}")
        assertTrue("A long draft shows at least three lines: text viewport was ${visibleTextHeight}px, three lines are ${lineHeightPx * 3f}px",
            visibleTextHeight >= lineHeightPx * 3f - 1f)
        assertTrue("Send stays above the keyboard", send.bottom <= keyboardTop() + 2)
        assertTrue("Send stays inside the window", send.bottom <= viewport.bottom)
    }

    @Test fun longDraftGrowsWithKeyboardOpen() = withFixture { _, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        showKeyboard()
        compose.onNodeWithTag("message-input").performTextInput(longDraft())
        assertThreeLinesAndReachable()
    }

    @Test fun longDraftGrowsWhileStreaming() = withFixture { vm, fixture ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(15_000) { vm.preferences.value.busySendLoaded }
        compose.onNodeWithTag("message-input").performTextInput("Begin a synthetic turn")
        compose.onNodeWithTag("message-send").performClick()
        compose.waitUntil(15_000) { fixture.requests.any { it.string("method") == "prompt.submit" } }
        compose.waitUntil(15_000) { vm.chat.value.streamId == "runtime-chat-a" }
        showKeyboard()
        capture("streaming-placeholder")
        compose.onNodeWithTag("message-input").performTextInput(longDraft())
        assertThreeLinesAndReachable()
    }

    /** A split-screen or small-window height with the keyboard open: the field still keeps three lines and the row. */
    @Test fun longDraftKeepsThreeLinesInAShortWindow() = withFixture(hostDp = 600) { _, _ ->
        await { compose.onAllNodesWithTag("message-input").fetchSemanticsNodes().isNotEmpty() }
        showKeyboard()
        compose.onNodeWithTag("message-input").performTextInput(longDraft())
        assertThreeLinesAndReachable()
        capture("short-window")
    }

    /**
     * Owner, 30 Nov: "please shorten the model name to one line so it doesnt bulk up the chat box". At any text size, width and language the name is
     * one line without its route, still wide enough to read, the chip stays one row high, and the composer is as tall as with a short name. The chip's
     * spoken label keeps the whole name. (Before, a long name took two lines with the effort under it, and the composer grew.)
     */
    @Test fun theModelNameIsOneLineAtDefaultText() = assertModelNameIsOneLine(1f)

    @Test fun theModelNameIsOneLineAtLargeText() = assertModelNameIsOneLine(1.3f)

    @Test fun theModelNameIsOneLineAtLargeTextInACompactWidth() = assertModelNameIsOneLine(1.3f, widthDp = 340)

    @Test fun theModelNameIsOneLineInArabic() = assertModelNameIsOneLine(1f, language = "ar")

    @Test fun theModelNameIsOneLineWithoutAnEffort() = assertModelNameIsOneLine(1f, effort = "")

    private fun assertModelNameIsOneLine(fontScale: Float, widthDp: Int = 0, language: String? = null, effort: String = "xhigh") =
        withFixture(fontScale = fontScale, widthDp = widthDp, language = language, reasoning = effort) { vm, fixture ->
        val case = "scale$fontScale-w$widthDp-${language ?: "en"}-${effort.ifBlank { "none" }}"
        // Real ids from the demo's and the owner's model lists (synthetic copies; Hermes sends each id as its label), and a long label with a route and a note.
        val long = "custom:opencodex/Claude Opus 5.5 Extended Thinking Preview (claude-cli)"
        val models = listOf("gpt-6-luna", "command-code/deepseek-deepseek-v4.1-flash").map { json("id" to it, "label" to it) } +
            json("id" to "claude-cli/claude-opus-5-5", "label" to long)
        compose.runOnIdle {
            vm.storeData("picker:models", json("groups" to org.json.JSONArray().put(json("provider_id" to "opencodex", "provider" to "OpenCodex", "models" to org.json.JSONArray(models)))))
            vm.storeData("picker:approvals", json("scope_key" to fixture.scope.key, "session_id" to vm.chat.value.sessionId,
                "profile_mode" to "smart", "session_status_known" to true, "session_bypass" to false))
        }
        contextUsage(vm, used = 20_000)
        val chip = hasTestTag("composer-model-effort")
        // Every model is shown and captured before anything is asserted, so a build that fails still leaves all three looks (the before captures).
        val problems = mutableListOf<String>()
        fun expect(ok: Boolean, what: String) { if (!ok) problems += what }
        // One model on the chip: its name is one line and readable, the effort shows when there is one, the spoken label has the whole name. Returns the composer's height.
        fun look(model: String, named: String, full: String): Float {
            compose.runOnIdle {
                val chat = vm.chat.value
                flow<ChatState>(vm, "_chat").value = chat.copy(sessionReasoningEffort = effort,
                    raw = chat.raw.copy().put("model", model).put("reasoning_effort", effort).apply { remove("reasoning") })
            }
            compose.waitUntil(15_000) { compose.onAllNodes(hasAnyAncestor(chip) and hasText(named, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            shot("model-chip-$case-${model.substringAfterLast('/')}")
            val nameNode = compose.onNode(hasAnyAncestor(chip) and hasText(named, substring = true), useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            nameNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val name = nameNode.fetchSemanticsNode()
            val others = compose.onAllNodes(hasAnyAncestor(chip) and SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true)
                .fetchSemanticsNodes().filter { it.id != name.id }
            // The empty composer shows Call, not Send, at its end; Dictate is always there.
            val partNodes = listOf("message-input", "composer-attach", "composer-model-effort", "composer-dictate").map { compose.onNodeWithTag(it).fetchSemanticsNode() }
            val chipNode = compose.onNode(chip).fetchSemanticsNode()
            // Bounds are read on the main thread: read here they can work out a node's semantics while the main thread does, which Compose refuses (W10 on p48).
            val parts = compose.runOnUiThread { partNodes.map { it.boundsInWindow } }
            val height = parts.maxOf { it.bottom } - parts.minOf { it.top }
            val chipHeight = compose.runOnUiThread { chipNode.boundsInWindow.height }
            val dp = compose.density.density
            val nameDp = compose.runOnUiThread { name.boundsInWindow.width / dp }
            val effortDp = compose.runOnUiThread { others.map { it.boundsInWindow.width / dp } }
            println("COMPOSER-CHIP $case model=$model lines=${layouts.single().lineCount} ellipsized=${layouts.single().isLineEllipsized(0)} nameDp=$nameDp " +
                "effortDp=$effortDp chip=${chipHeight}px composer=${height}px")
            expect(layouts.single().lineCount == 1, "$case $model: the name is one line (${layouts.single().lineCount} lines)")
            // One line must still say which model: a name squeezed to a letter or two would pass the line count and tell the owner nothing.
            expect(nameDp >= 48f, "$case $model: the name keeps room to be read (${nameDp}dp)")
            expect(others.size == (if (effort.isBlank()) 0 else 1), "$case $model: the effort shows when there is one (${others.size} texts beside the name)")
            expect(runCatching { compose.onNode(chip).assertContentDescriptionContains(full, substring = true) }.isSuccess, "$case $model: the spoken label has the whole name")
            expect(chipHeight <= with(compose.density) { 48.dp.toPx() } + 1f, "$case $model: the chip is one row high (${chipHeight}px)")
            return height
        }
        val short = look("gpt-6-luna", "GPT", "GPT 6 Luna")
        val owners = look("command-code/deepseek-deepseek-v4.1-flash", "Deepseek", "Deepseek V4.1 Flash")
        val longest = look("claude-cli/claude-opus-5-5", "Claude Opus", long)
        expect(kotlin.math.abs(short - owners) <= 1f, "$case: the owner's model keeps the composer's height ($short vs $owners px)")
        expect(kotlin.math.abs(short - longest) <= 1f, "$case: a long name keeps the composer's height ($short vs $longest px)")
        assertTrue(problems.joinToString("; "), problems.isEmpty())
        compose.onNodeWithTag("composer-approvals").assertWidthIsEqualTo(48.dp)
    }

    /** Pulled after the run from the app's own folder (context-129/), like the other context-129 captures. */
    private fun shot(name: String) {
        runCatching { InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000) }
        val directory = File(requireNotNull(app.getExternalFilesDir(null)), "context-129").apply { mkdirs() }
        val bitmap = checkNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { assertTrue(bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    @Test fun lowContextUsageHidesTheNumberAndKeepsTheUsageLabel() = withFixture(fontScale = 1f) { vm, _ ->
        contextUsage(vm, used = 2_000)
        compose.onNodeWithTag("composer-context")
            .assertContentDescriptionContains("Context 2% used", substring = true)
            .assertHasClickAction()
        capture("low-context")
        compose.onNodeWithTag("composer-context-percent", useUnmergedTree = true).assertDoesNotExist()
        contextUsage(vm, used = 10_000)
        compose.onNodeWithTag("composer-context-percent", useUnmergedTree = true).assertIsDisplayed()
    }

    @Test fun aTallQueueAndLostReplyLeaveRoomForTheDraft() = withFixture(hostDp = 720, fontScale = 1.3f) { vm, _ ->
        showKeyboard()
        compose.onNodeWithTag("message-input").performTextInput(longDraft())
        compose.runOnIdle {
            val queued = (1..6).map { index ->
                QueuedMessage("Waiting message $index has enough words to wrap.", id = "queue-$index",
                    createdAt = index.toLong(), held = LOST_REPLY_STATUS)
            }
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = queued, lostWaiting = true)
        }
        capture("queued-recovery")
        compose.onNodeWithTag("lost-reply-send").assertIsDisplayed()
        assertThreeLinesAndReachable()
        val panels = compose.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("lost-reply-choice")), useUnmergedTree = true)
        val viewport = panels.fetchSemanticsNode().boundsInRoot.height
        panels.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> assertTrue(scroll(0f, viewport)) }
        compose.onNodeWithTag("queue-box").assertIsDisplayed()
        capture("queued-recovery-scrolled")
        compose.runOnIdle {
            flow<List<JSONObject>>(vm, "_attachments").value =
                listOf(json("name" to "Synthetic notes.pdf", "mime" to "application/pdf"))
        }
        compose.onNodeWithTag("composer-attachments").assertIsDisplayed()
        val send = compose.onNodeWithTag("message-send").assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        assertTrue("Send stays clear of the keyboard with attachments and a waiting queue", send.bottom <= keyboardTop() + 2)
    }
}
