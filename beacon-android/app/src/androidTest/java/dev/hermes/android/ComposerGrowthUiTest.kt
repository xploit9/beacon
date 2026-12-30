package dev.hermes.android

import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.requiredWidth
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

    /** A look set while the screen is up: width, text size, language, light or dark. Null leaves what the case started with. */
    private data class Shape(val widthDp: Int, val font: Float, val language: String, val dark: Boolean)
    private val shape = androidx.compose.runtime.mutableStateOf<Shape?>(null)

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
                val textScale = shape.value?.font ?: font
                val words = shape.value?.language ?: lang
                val width = shape.value?.widthDp ?: widthDp
                CompositionLocalProvider(LocalDensity provides Density(density.density, textScale), LocalLayoutDirection provides if (words == "ar") LayoutDirection.Rtl else LocalLayoutDirection.current) {
                    NativeLocalization(words) { BeaconTheme(dark = shape.value?.dark ?: androidx.compose.foundation.isSystemInDarkTheme()) {
                        val lineHeight = MaterialTheme.typography.bodyLarge.lineHeight
                        val fieldPadding = OutlinedTextFieldDefaults.contentPadding()
                        val safe = WindowInsets.safeDrawing
                        val ime = WindowInsets.ime
                        SideEffect {
                            with(Density(density.density, textScale)) {
                                lineHeightPx = lineHeight.toPx()
                                fieldPaddingPx = (fieldPadding.calculateTopPadding() + fieldPadding.calculateBottomPadding()).toPx()
                            }
                            println("COMPOSER-INSETS host=$hostDp safeTop=${safe.getTop(density)} safeBottom=${safe.getBottom(density)} imeBottom=${ime.getBottom(density)} density=${density.density}")
                        }
                        val window: @androidx.compose.runtime.Composable () -> Unit = {
                            NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { BeaconRoot(vm) } }
                        }
                        if (hostDp > 0) Box(Modifier.fillMaxSize()) { Box(Modifier.fillMaxWidth().height(hostDp.dp).testTag("experience-viewport")) { window() } }
                        // requiredWidth, not width: a device narrower than the unfolded screen would clamp the viewport and the row would never have its room.
                        else if (width > 0) Box(Modifier.fillMaxSize()) { Box(Modifier.requiredWidth(width.dp).fillMaxHeight().testTag("experience-viewport")) { window() } }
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

    private fun hideKeyboard() {
        compose.runOnIdle {
            val input = compose.activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
            input.hideSoftInputFromWindow(compose.activity.window.decorView.windowToken, 0)
            androidx.core.view.WindowCompat.getInsetsController(compose.activity.window, compose.activity.window.decorView)
                .hide(androidx.core.view.WindowInsetsCompat.Type.ime())
        }
        await { androidx.core.view.ViewCompat.getRootWindowInsets(compose.activity.window.decorView)?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) != true }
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

    /** 60: at the largest text the arrow yields first and then the level's word; the name keeps its room and the needle shows the level. */
    @Test fun theModelNameIsOneLineAtTheLargestText() = assertModelNameIsOneLine(2f, wantArrow = null)

    @Test fun theModelNameIsOneLineInArabic() = assertModelNameIsOneLine(1f, language = "ar")

    /** 1225: without an effort word the arrow stands only while the whole name fits beside it, so no fixed arrow is asserted (look() checks the rule). */
    @Test fun theModelNameIsOneLineWithoutAnEffort() = assertModelNameIsOneLine(1f, effort = "")

    /** Row 481: the unfolded screen has the room, so the owner's model name is there whole rather than cut at the chip's old margin. */
    @Test fun theModelNameIsWholeOnTheUnfoldedScreen() = assertModelNameIsOneLine(1f, widthDp = 720)

    private fun assertModelNameIsOneLine(fontScale: Float, widthDp: Int = 0, language: String? = null, effort: String = "xhigh",
        goal: Boolean = false, wantArrow: Boolean? = if (widthDp >= 600) true else null) =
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
        if (goal) {
            compose.runOnIdle { vm.editGoal(fixture.scope.session("chat-a"), "Synthetic goal title") }
            compose.waitUntil(15_000) { compose.onAllNodesWithTag("goal-draft").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
        }
        val chip = hasTestTag("composer-model-effort")
        // Every model is shown and captured before anything is asserted, so a build that fails still leaves all three looks (the before captures).
        val problems = mutableListOf<String>()
        fun expect(ok: Boolean, what: String) { if (!ok) problems += what }
        // One model on the chip: its name is one line and readable, the effort shows when there is one, the spoken label has the whole name. Returns the composer's height.
        fun look(model: String, named: String, full: String, whole: Boolean = false): Float {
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
            val effortNodes = compose.onAllNodes(hasAnyAncestor(chip) and hasTestTag("composer-model-effort-label"), useUnmergedTree = true)
            val others = effortNodes.fetchSemanticsNodes()
            val effortLayouts = mutableListOf<TextLayoutResult>()
            if (others.isNotEmpty()) effortNodes[0].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(effortLayouts) }
            val arrows = compose.onAllNodes(hasAnyAncestor(chip) and hasTestTag("composer-model-arrow"), useUnmergedTree = true)
                .fetchSemanticsNodes().size
            // The empty composer shows Call, not Send, at its end; Dictate is always there.
            val partNodes = listOf("message-input", "composer-attach", "composer-model-effort", "composer-dictate").map { compose.onNodeWithTag(it).fetchSemanticsNode() }
            val chipNode = compose.onNode(chip).fetchSemanticsNode()
            // Bounds are read on the main thread: read here they can work out a node's semantics while the main thread does, which Compose refuses (W10 on p48).
            val parts = compose.runOnUiThread { partNodes.map { it.boundsInWindow } }
            val height = parts.maxOf { it.bottom } - parts.minOf { it.top }
            val chipHeight = compose.runOnUiThread { chipNode.boundsInWindow.height }
            val dp = compose.density.density
            // The part's own size: a page laid out wider than the screen is cut at its edges, and boundsInWindow with it.
            val nameDp = name.size.width / dp
            // Shortened by more than a pixel's rounding, the slack the level's word is read with in the yield cases.
            val cutName = nameDp + 1f < layouts.single().multiParagraph.maxIntrinsicWidth / dp
            val effortDp = others.map { it.size.width / dp }
            println("COMPOSER-CHIP $case model=$model lines=${layouts.single().lineCount} ellipsized=${layouts.single().isLineEllipsized(0)} nameDp=$nameDp " +
                "effortDp=$effortDp effortEllipsized=${effortLayouts.firstOrNull()?.isLineEllipsized(0)} arrow=$arrows chip=${chipHeight}px composer=${height}px")
            expect(layouts.single().lineCount == 1, "$case $model: the name is one line (${layouts.single().lineCount} lines)")
            // One line must still say which model: a name squeezed to a letter or two would pass the line count and tell the owner nothing.
            expect(nameDp >= 48f, "$case $model: the name keeps room to be read (${nameDp}dp)")
            // Row 481: where the row has the room, the name is there whole instead of being cut at the chip's old 64dp margin.
            expect(!whole || !layouts.single().isLineEllipsized(0), "$case $model: the name is whole in the room the row has (${layouts.single().isLineEllipsized(0)})")
            // Row 1225: the name comes first — the level's word stands only while the whole name fits beside it, so at default text a long word
            // beside a name the chip cannot show whole gives way too. A name longer than the chip's 112dp stays cut with the word beside it.
            expect(others.isEmpty() || !cutName || nameDp >= 111f,
                "$case $model: the word stands only beside a whole name (${others.size} texts, ${nameDp}dp name, cut=$cutName)")
            val needles = compose.onAllNodes(hasAnyAncestor(chip) and hasTestTag("composer-effort-needle:${dev.hermes.android.ui.reasoningMeterLevel(effort)}"), useUnmergedTree = true)
                .fetchSemanticsNodes().size
            expect(needles == (if (effort.isBlank()) 0 else 1), "$case $model: the needle shows the level at every width ($needles)")
            expect(effort.isBlank() || arrows == 0 || others.size == 1, "$case $model: the arrow yields before the word (${others.size} word, $arrows arrow)")
            expect(arrows == 0 || !cutName || nameDp >= 111f,
                "$case $model: the arrow stands only beside a whole name ($arrows arrow, ${nameDp}dp name, cut=$cutName)")
            expect(effortDp.all { it >= 24f }, "$case $model: the effort keeps room to be read (${effortDp.firstOrNull() ?: 0f}dp)")
            expect(effortLayouts.none { it.isLineEllipsized(0) }, "$case $model: the effort label is whole")
            expect(wantArrow == null || arrows == (if (wantArrow) 1 else 0),
                "$case $model: the menu arrow is ${if (wantArrow == true) "shown" else "omitted"} ($arrows)")
            expect(runCatching { compose.onNode(chip).assertContentDescriptionContains(full, substring = true) }.isSuccess, "$case $model: the spoken label has the whole name")
            expect(chipHeight <= with(compose.density) { 48.dp.toPx() } + 1f, "$case $model: the chip is one row high (${chipHeight}px)")
            return height
        }
        val short = look("gpt-6-luna", "GPT", "GPT 6 Luna")
        val owners = look("command-code/deepseek-deepseek-v4.1-flash", "Deepseek", "Deepseek V4.1 Flash", whole = widthDp >= 600)
        val longest = look("claude-cli/claude-opus-5-5", "Claude Opus", long)
        expect(kotlin.math.abs(short - owners) <= 1f, "$case: the owner's model keeps the composer's height ($short vs $owners px)")
        expect(kotlin.math.abs(short - longest) <= 1f, "$case: a long name keeps the composer's height ($short vs $longest px)")
        assertTrue(problems.joinToString("; "), problems.isEmpty())
        if (goal) hideKeyboard()
        compose.onNodeWithTag("composer-approvals").assertWidthIsEqualTo(48.dp)
        // Moved from the deleted fullModelNameFitsBesideTheApprovalShieldOnAPhone: the shield beside a whole name still speaks Arabic.
        if (language == "ar") compose.onNodeWithTag("composer-approvals").assertContentDescriptionContains("يقرّر Hermes", substring = true)
    }

    /**
     * 60 and the ring: a tight chip gives up its arrow first, then the level's word; the needle stays and shows the level, and the ring yields last.
     * So the ring stands on a 353 dp phone as it did before the needle. What gave way in each look is in the run log (composer_yield).
     * 1225: the name comes first — the arrow stands only while the whole name fits beside word and arrow, and the word only while the whole
     * name fits beside it; the name is shortened after both.
     */
    @Test fun theNeedleNeverCostsTheRingItsPlace() = withFixture(fontScale = 1f, widthDp = 411) { vm, fixture ->
        compose.runOnIdle {
            vm.storeData("picker:approvals", json("scope_key" to fixture.scope.key, "session_id" to vm.chat.value.sessionId,
                "profile_mode" to "smart", "session_status_known" to true, "session_bypass" to false))
        }
        // The ring is composed again when its row widens and reads Hermes once more: that read answers with the same figures.
        fixture.usageAnswers["chat-a"] = json("input_tokens" to 1_500, "output_tokens" to 500, "context_used" to 20_000, "context_max" to 100_000)
        contextUsage(vm, used = 20_000)
        val chip = hasTestTag("composer-model-effort")
        val label = hasTestTag("composer-model-effort-label")
        val named = mapOf("en low" to "Low", "en medium" to "Medium", "en high" to "High", "en xhigh" to "XHigh",
            "de high" to "Hoch", "de medium" to "Mittel", "de xhigh" to "Sehr hoch")
        val problems = mutableListOf<String>()
        fun count(matcher: androidx.compose.ui.test.SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size
        fun needleOf(level: String) = hasAnyAncestor(chip) and hasTestTag("composer-effort-needle:${dev.hermes.android.ui.reasoningMeterLevel(level)}")
        fun show(look: Shape, level: String) {
            compose.runOnIdle {
                shape.value = look
                val chat = vm.chat.value
                // Hermes holds the same level, in the row it lists and in what it answers a read of the chat, so the read this shape sets off says it too
                // (config.get answers sessionReasoning before the profile's default, which is why the row alone left the read saying "medium").
                fixture.sessions.getValue(chat.sessionId).let { row -> synchronized(row) { row.getJSONObject("info").put("reasoning_effort", level) } }
                fixture.sessionReasoning[chat.sessionId] = level
                flow<ChatState>(vm, "_chat").value = chat.copy(sessionReasoningEffort = level,
                    raw = chat.raw.copy().put("model", "gpt-6-luna").put("reasoning_effort", level).apply { remove("reasoning") })
            }
            runCatching { await { count(needleOf(level)) == 1 } }
            compose.waitForIdle()
            assertEquals("the needle stands at $level in $look: chat ${vm.chat.value.sessionId} says '${vm.chat.value.sessionReasoningEffort}', " +
                "Hermes' row '${vm.chat.value.raw.string("reasoning_effort")}', needles ${(0..8).filter { count(hasTestTag("composer-effort-needle:$it")) > 0 }}", 1, count(needleOf(level)))
        }
        for (width in listOf(353, 360, 384, 411, 724)) for (font in listOf(1f, 1.3f, 2f)) for (language in listOf("en", "de"))
            for (level in listOf(if (language == "en") "low" else "high", "medium", "xhigh")) {
                show(Shape(width, font, language, dark = true), level)
                val case = "w$width font$font $language $level"
                val dp = compose.density.density
                val word = compose.onAllNodes(label, useUnmergedTree = true)
                val shown = word.fetchSemanticsNodes().size == 1
                if (shown) {
                    val layouts = mutableListOf<TextLayoutResult>()
                    word[0].performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                    if (layouts.single().isLineEllipsized(0) || word[0].fetchSemanticsNode().size.width + 1 < layouts.single().multiParagraph.maxIntrinsicWidth)
                        problems += "$case: the level's word is cut"
                }
                val nameNode = compose.onNode(hasAnyAncestor(chip) and hasText("GPT", substring = true), useUnmergedTree = true)
                val name = nameNode.fetchSemanticsNode()
                if (name.size.width / dp < 47.5f) problems += "$case: the name is under its floor (${name.size.width / dp}dp)"
                val nameLayouts = mutableListOf<TextLayoutResult>()
                nameNode.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(nameLayouts) }
                // Shortened by more than a pixel's rounding, the same 1dp slack the level's word is read with just above.
                val cut = name.size.width + dp < nameLayouts.single().multiParagraph.maxIntrinsicWidth
                // The group beside the chip reaches from Attach to Dictate. Read on the main thread, as the other cases here do.
                val attach = compose.onNodeWithTag("composer-attach").fetchSemanticsNode()
                val dictate = compose.onNodeWithTag("composer-dictate").fetchSemanticsNode()
                val room = compose.runOnUiThread { (dictate.positionInRoot.x - attach.positionInRoot.x - attach.size.width) / dp }
                val ring = count(hasTestTag("composer-context")) == 1
                val arrow = count(hasAnyAncestor(chip) and hasTestTag("composer-model-arrow")) == 1
                InstrumentationRegistry.getInstrumentation().sendStatus(0, android.os.Bundle().apply {
                    putString("composer_yield", "$case room=${room.toInt()} name=${(name.size.width / dp).toInt()} ring=$ring word=$shown arrow=$arrow cut=$cut")
                })
                if (!ring) problems += "$case: the ring is gone (${room.toInt()}dp)"
                if (arrow && !shown) problems += "$case: the word yielded before the arrow"
                // 1225: the name comes first — while it is shortened neither the level's word nor the arrow may stand (a plan's number is
                // not the word, so it keeps its place: NativeApprovalMenuUiTest).
                if (cut && (shown || arrow)) problems += "$case: the name is shortened beside the word or the arrow"
                if (width == 411 && font == 1f && level == "low" && language == "en" && !shown) problems += "$case: the level's word is gone on an ordinary phone"
                // 1225: and there the name is whole at every level: a longer word ("Medium") gives its place to it.
                if (width == 411 && font == 1f && language == "en" && cut)
                    problems += "$case: the name is shortened on an ordinary phone (${(name.size.width / dp).toInt()}dp)"
                // TalkBack says the level whether or not its word fits.
                if (runCatching { compose.onNode(chip).assertContentDescriptionContains(named.getValue("$language $level"), substring = true) }.isFailure)
                    problems += "$case: the chip no longer says the level"
            }
        // Pulled after the run from the app's own folder (context-129/). Rendered by Compose: a screen grab can give the frame before.
        val directory = File(requireNotNull(app.getExternalFilesDir(null)), "context-129").apply { mkdirs() }
        fun picture(name: String, node: androidx.compose.ui.test.SemanticsNodeInteraction = compose.onRoot()) {
            compose.waitForIdle()
            File(directory, "$name.png").outputStream().use { assertTrue(node.captureToImage().asAndroidBitmap().compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)) }
        }
        for (dark in listOf(true, false)) for (level in listOf("none", "low", "medium", "high", "xhigh", "max")) {
            show(Shape(353, 1f, "en", dark), level)
            picture("ring-353-${if (dark) "dark" else "light"}-$level")
        }
        for (font in listOf(1.3f, 2f)) { show(Shape(353, font, "de", dark = true), "xhigh"); picture("ring-353-text$font") }
        for (width in listOf(411, 724)) { show(Shape(width, 1f, "en", dark = true), "medium"); picture("ring-$width") }
        show(Shape(353, 1f, "ar", dark = true), "medium"); picture("ring-353-arabic")
        // A model pick, Undo and Compress remove the figures and nothing reads again: no place is held for them.
        show(Shape(353, 1f, "en", dark = true), "low")
        compose.runOnIdle { flow<Map<String, org.json.JSONObject>>(vm, "_data").let { it.value = it.value - "native-usage:${vm.ui.value.profile}:chat-a" } }
        compose.waitForIdle()
        if (count(hasTestTag("composer-context")) != 0) problems += "the ring shows without Hermes' figures"
        if (count(label) != 1) problems += "the ring's place stays empty after the figures were removed"
        // Another chat, its figures still on their way: the place is held, so the chip shows no word the ring would then take away.
        // Only a chat with a reply has figures to come.
        fixture.answerListedChat("chat-b", "A short synthetic answer.", 1_766_000_200.0)
        // With session authority, as on his Hermes: without it a chat just opened has no figures to wait for.
        fixture.canonicalAuthority = true
        fixture.holdUsageReads = true
        compose.runOnIdle { vm.openById("chat-b") }
        runBlocking { vm.awaitSelection() }
        await { vm.chat.value.sessionId == "chat-b" && vm.chat.value.messages.any { it.role == "assistant" } && fixture.requests.any { it.string("method") == "session.stats" } }
        show(Shape(353, 1f, "en", dark = true), "low")
        if (count(label) != 0) problems += "the word takes the ring's place while the figures are coming"
        compose.runOnIdle { flow<AppState>(vm, "_ui").let { it.value = it.value.copy(connected = false) } }
        compose.waitForIdle()
        if (count(label) != 1) problems += "a phone that cannot ask keeps the ring's place empty"
        compose.runOnIdle { flow<AppState>(vm, "_ui").let { it.value = it.value.copy(connected = true) } }
        fixture.holdUsageReads = false
        fixture.releaseHeldOnly()
        show(Shape(353, 1f, "en", dark = true), "high")
        compose.onNode(chip).performClick()
        await { count(hasTestTag("composer-model-menu")) == 1 }
        picture("ring-353-sheet", compose.onNodeWithTag("composer-model-menu"))
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }

    /**
     * 1225: the name comes first. The owner's own model, titled as the picker titles it, keeps the room the level's word and the arrow gave
     * up: on a 411 dp phone at default text the chip draws at least 100 dp of it, the needle still shows the level, and the ring keeps its
     * place. c81c43214 drew 48 dp of it, with "Medium" and the arrow whole beside it.
     */
    @Test fun theModelNameKeepsTheRoomTheWordAndTheArrowLeave() = withFixture(fontScale = 1f, widthDp = 411) { vm, fixture ->
        compose.runOnIdle {
            vm.storeData("picker:approvals", json("scope_key" to fixture.scope.key, "session_id" to vm.chat.value.sessionId,
                "profile_mode" to "smart", "session_status_known" to true, "session_bypass" to false))
        }
        // The ring is composed again when its row widens and reads Hermes once more: that read answers with the same figures.
        fixture.usageAnswers["chat-a"] = json("input_tokens" to 1_500, "output_tokens" to 500, "context_used" to 20_000, "context_max" to 100_000)
        contextUsage(vm, used = 20_000)
        compose.runOnIdle {
            val chat = vm.chat.value
            // Hermes holds the level in its own row too, so the read this sets off says it as well (the yield cases do the same).
            fixture.sessions.getValue(chat.sessionId).let { row -> synchronized(row) { row.getJSONObject("info").put("reasoning_effort", "medium") } }
            fixture.sessionReasoning[chat.sessionId] = "medium"
            flow<ChatState>(vm, "_chat").value = chat.copy(sessionReasoningEffort = "medium",
                raw = chat.raw.copy().put("model", "command-code/deepseek-deepseek-v4.1-flash").put("reasoning_effort", "medium").apply { remove("reasoning") })
        }
        val chip = hasTestTag("composer-model-effort")
        val needle = hasTestTag("composer-effort-needle:${dev.hermes.android.ui.reasoningMeterLevel("medium")}")
        runCatching { await { compose.onAllNodes(needle, useUnmergedTree = true).fetchSemanticsNodes().size == 1 } }
        compose.waitForIdle()
        val name = compose.onNode(hasAnyAncestor(chip) and hasText("Deepseek", substring = true), useUnmergedTree = true).fetchSemanticsNode()
        val dp = compose.density.density
        val drawn = compose.runOnUiThread { name.size.width / dp }
        val problems = mutableListOf<String>()
        if (drawn < 100f) problems += "the name keeps the room the word and the arrow leave (${drawn.toInt()}dp of it drawn)"
        if (compose.onAllNodes(needle, useUnmergedTree = true).fetchSemanticsNodes().size != 1) problems += "the needle shows the level"
        if (compose.onAllNodes(hasTestTag("composer-context"), useUnmergedTree = true).fetchSemanticsNodes().size != 1) problems += "the ring keeps its place"
        assertTrue(problems.joinToString("; "), problems.isEmpty())
    }

    /** With a Goal draft armed on a compact phone a label the chip shows is whole, and the name still has its 48dp floor. */
    @Test fun theModelChipKeepsBothLabelsWithAGoalDraftOnACompactPhone() = assertModelNameIsOneLine(1.3f, widthDp = 411, goal = true)

    @Test fun theModelChipKeepsBothLabelsWithAGoalDraftAtDefaultText() = assertModelNameIsOneLine(1f, widthDp = 411, goal = true)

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
