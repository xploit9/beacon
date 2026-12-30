package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.core.json
import dev.hermes.android.ui.NativePaletteTheme
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.catalogFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * The glass-spec review set: real ChatScreen, the real drawer and the model picker, in a synthetic clientless chat.
 * PNGs are written under the app's external files `glass-spec-shots`; no network or Hermes connection is touched.
 */
class GlassSpecShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "glass-spec-shots").apply { mkdirs() } }
    // The open chat is the pinned History row, so the header and the drawer draw one avatar in one colour.
    private var session = "s-lisbon"

    private enum class Look(val key: String, val dark: Boolean, val arabic: Boolean) {
        Dark("dark", true, false), Light("light", false, false), ArabicDark("ar", true, true),
        GermanLarge("de-x13", false, false), ArabicLarge("ar-x13", false, true)
    }
    private enum class Screen(val key: String) { Chat("chat"), Drawer("drawer"), Sheet("sheet"), Menu("menu"), Welcome("welcome") }

    private val look = mutableStateOf(Look.Dark)
    private val screen = mutableStateOf(Screen.Chat)
    @Before fun prepare() {
        runBlocking { app.readTranslations("ar") }
    }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
    }

    /** [language] picks the synthetic content's language: the app's own labels come from [NativeLocalization] at the call site. */
    private fun seed(vm: dev.hermes.android.BeaconViewModel, language: String = "en") {
        val emptyChat = session.isEmpty()
        val owner = "synthetic"
        val profile = vm.preferences.value.assistantProfile
        val titles = when (language) {
            "ar" -> listOf("بيكون", "عطلة نهاية الأسبوع", "مراجعة التصميم", "حديقة المنزل")
            "de" -> listOf("Beacon", "Wochenende in Lissabon", "Überprüfung der Gestaltung", "Gartenbaupläne")
            else -> listOf("Beacon", "Weekend in Lisbon", "Design review notes", "Garden plans")
        }
        val lines = when (language) {
            "ar" -> listOf("خطّط لعطلة هادئة في لشبونة.", "مشتان، متحف واحد، وعشاء مبكر بجانب النهر. سأرسل الخريطة صباح الغد.", "أضف مقهى هادئًا قريبًا من الفندق.")
            "de" -> listOf("Plane ein ruhiges Wochenende in Lissabon.", "Zwei Spaziergänge, ein Museum und ein frühes Abendessen am Fluss. Ich schicke die Karte am Morgen.", "Füge ein ruhiges Café in der Nähe des Hotels hinzu.")
            else -> listOf("Plan a quiet weekend in Lisbon.", "Two walks, one museum, and an early dinner by the river. I'll send the map in the morning.", "Add a quiet cafe near the hotel.")
        }
        vm.appFlow.value = AppState(
            origin = "https://glass.example.com", owner = owner, profile = profile, chatProfile = profile,
            authenticated = true, connected = true, loading = false, restoringSession = false, tab = "Chat",
            assistantSessionId = "s-beacon", showSessions = false,
            bootstrap = json("optional_features" to json("plugin" to "available")),
            sessions = listOf(
                json("id" to "s-beacon", "title" to titles[0], "profile" to profile, "source" to "android", "updated_at" to 1_765_000_200_000L, "message_count" to 4),
                json("id" to "s-lisbon", "title" to titles[1], "profile" to profile, "source" to "android", "updated_at" to 1_765_000_100_000L, "message_count" to 6, "pinned" to true),
                json("id" to "s-review", "title" to titles[2], "profile" to profile, "source" to "android", "updated_at" to 1_765_000_000_000L, "message_count" to 12),
                json("id" to "s-garden", "title" to titles[3], "profile" to profile, "source" to "android", "updated_at" to 1_764_999_000_000L, "message_count" to 3),
            ),
        )
        vm.chatFlow.value = ChatState(
            sessionId = session,
            title = titles[1],
            raw = json("model" to "gpt-5.2", "model_provider" to "openai", "message_count" to 4),
            messages = if (emptyChat) emptyList() else lines.mapIndexed { index, text ->
                Message.from(json("role" to if (index == 1) "assistant" else "user", "content" to text, "row_id" to index + 1), index, session)
            },
        )
        vm.storeData("picker:models", json(
            "groups" to JSONArray()
                .put(json("provider_id" to "openai", "provider" to "OpenAI", "models" to JSONArray()
                    .put(json("id" to "gpt-5.2", "label" to "GPT-5.2"))
                    .put(json("id" to "gpt-5.2-mini", "label" to "GPT-5.2 mini"))))
                .put(json("provider_id" to "anthropic", "provider" to "Anthropic", "models" to JSONArray()
                    .put(json("id" to "claude-sonnet-5", "label" to "Claude Sonnet 5"))))
        ))
        vm.storeData("picker:reasoning", json("options" to JSONArray(listOf("low", "medium", "high")), "value" to "medium", "known" to true))
    }

    /** Cut strings across this test's shots, reported together at the end. */
    private val clipped = mutableListOf<String>()

    /** The last frame written this run: a capture that repeats it is the display lagging behind the state change. */
    private var previous: Bitmap? = null

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    /** The window under the status bar: the clock ticks between captures and the bars are not the app's own frame. */
    private fun appFrame(bitmap: Bitmap): Bitmap = Bitmap.createBitmap(bitmap, 0, 140, bitmap.width, bitmap.height - 140)

    private fun reachedTheDisplay(bitmap: Bitmap): Boolean {
        val before = previous ?: return true
        val now = appFrame(bitmap)
        val was = appFrame(before)
        return try {
            !now.sameAs(was)
        } finally {
            now.recycle(); was.recycle()
        }
    }

    /**
     * Waits until this screen is the one composed. A capture only compares the frame with the one before it, which is
     * not enough across screens: the previous screen's own animation makes a stale frame look new (two 9 Dec captures
     * showed the sheet and an empty chat instead of the welcome card and the German chat).
     */
    private fun awaitTag(tag: String) = compose.waitUntil(20_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }

    private fun capture(name: String) {
        compose.waitForIdle()
        // The display's own screenshot, as the other shots tests take it: captureToImage waits for a forced redraw,
        // which Lavapipe does not deliver (9 Dec: ComposeTimeoutException after 2000 ms on emulator-5582).
        var bitmap = screenshot()
        var waited = 0
        while (waited < 40 && !reachedTheDisplay(bitmap)) {
            Thread.sleep(250)
            compose.waitForIdle()
            bitmap.recycle()
            bitmap = screenshot()
            waited++
        }
        assertTrue("$name did not reach the display: still the frame before it", reachedTheDisplay(bitmap))
        previous?.recycle()
        previous = bitmap
        File(shots, "$name.png").outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        everyTextIsWhole(name)
    }

    /**
     * The house no-cut rule the tour uses (AgentPhoneTourUiTest): on every drawn text, the last line ends at the text's
     * own end and no line is ellipsized. It is checked on every glass shot, so a locale or a text size that clips the
     * pane fails here rather than in a picture someone has to notice.
     */
    private fun everyTextIsWhole(label: String) {
        val drawn = compose.onAllNodes(SemanticsMatcher("has text") { it.config.getOrNull(SemanticsActions.GetTextLayoutResult) != null }, useUnmergedTree = true)
            .fetchSemanticsNodes().mapNotNull { node ->
                val results = mutableListOf<TextLayoutResult>()
                node.config[SemanticsActions.GetTextLayoutResult].action?.invoke(results)
                // A node whose own text is not a single string cannot be judged line by line, so it is skipped.
                val text = node.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text ?: return@mapNotNull null
                // The chat's own title is one line by design (19 December) and ends in "…" when it is long.
                results.firstOrNull()?.takeUnless { SemanticsProperties.Heading in node.config && it.layoutInput.maxLines == 1 }?.let { text to it }
            }
        assertTrue("$label: nothing was drawn", drawn.isNotEmpty())
        val cut = drawn.mapNotNull { (text, layout) ->
            val last = layout.lineCount - 1
            val ends = layout.getLineEnd(last, visibleEnd = true)
            val whole = text.trimEnd().length
            if (layout.isLineEllipsized(last) || ends < whole) "\"$text\" ends at $ends of $whole on line ${last + 1} of ${layout.lineCount}"
            else null
        }
        clipped += cut.map { "$label: $it" }
    }

    /** Every cut string from this test's shots, asserted once at the end so one run reports all of them. */
    private fun assertNothingClipped() = assertTrue("text is cut: ${clipped.joinToString(" | ")}", clipped.isEmpty())

    @Test fun glassScreensInDarkLightAndArabic() = withClientlessVm(compose) { vm ->
        seed(vm, "en")
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, 1f),
                LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (current.arabic) "ar" else "en") {
                    BeaconTheme(dark = current.dark, skin = "default") {
                        Box(Modifier.fillMaxSize().statusBarsPadding().testTag("glass-shot-host")) {
                            when (screen.value) {
                                Screen.Chat -> ChatScreen(vm)
                                Screen.Drawer -> AdaptiveCallNavigation(
                                    drawer = rememberDrawerState(DrawerValue.Open),
                                    showNavigation = true,
                                    navigation = { SessionList(vm, Modifier.fillMaxSize(), beforeHistory = { SidebarNavigation(vm) }) },
                                    content = { ChatScreen(vm) },
                                )
                                Screen.Sheet -> ChatScreen(vm)
                                Screen.Menu -> ChatScreen(vm)
                                Screen.Welcome -> ChatScreen(vm)
                            }
                        }
                    }
                }
            }
        }
        compose.waitForIdle()

        for (next in listOf(Look.Dark, Look.Light, Look.ArabicDark)) {
            compose.runOnIdle {
                look.value = next
                screen.value = Screen.Chat
                vm.catalogFlow.value = ""
                seed(vm, if (next.arabic) "ar" else "en")
            }
            compose.waitForIdle()
            awaitTag("chat-header-title")
            capture("${Screen.Chat.key}-${next.key}")
        }
        for (next in listOf(Look.Dark, Look.Light)) {
            compose.runOnIdle {
                look.value = next
                screen.value = Screen.Drawer
                vm.catalogFlow.value = ""
                seed(vm, "en")
            }
            compose.waitForIdle()
            awaitTag("history-row:$session")
            capture("${Screen.Drawer.key}-${next.key}")
        }
        compose.runOnIdle {
            look.value = Look.ArabicDark
            screen.value = Screen.Drawer
            vm.catalogFlow.value = ""
            seed(vm, "ar")
        }
        awaitTag("history-row:$session")
        capture("drawer-ar")

        for (next in listOf(Look.Dark, Look.Light)) {
            compose.runOnIdle {
                look.value = next
                screen.value = Screen.Sheet
                seed(vm, "en")
                vm.catalogFlow.value = "Model & provider"
            }
            compose.waitForIdle()
            awaitTag("glass-model-sheet")
            capture("sheet-${next.key}")
        }
        compose.runOnIdle {
            look.value = Look.ArabicDark
            screen.value = Screen.Sheet
            seed(vm, "ar")
            vm.catalogFlow.value = "Model & provider"
        }
        awaitTag("glass-model-sheet")
        capture("sheet-ar")

        // A new chat's one welcoming card: the spec's Thin glass over the sphere.
        for (next in listOf(Look.Dark, Look.Light)) {
            compose.runOnIdle {
                look.value = next
                screen.value = Screen.Welcome
                vm.catalogFlow.value = ""
                session = ""
                seed(vm, "en")
            }
            compose.waitForIdle()
            awaitTag("chat-sphere-empty")
            capture("welcome-${next.key}")
        }
        session = "s-lisbon"

        // The chat actions menu last: a menu is its own window, and this is the shot that shows the glass pane it gets.
        for (next in listOf(Look.Dark, Look.Light)) {
            compose.runOnIdle {
                look.value = next
                screen.value = Screen.Menu
                vm.catalogFlow.value = ""
                seed(vm, "en")
            }
            compose.waitForIdle()
            compose.onNodeWithTag("chat-header-title").performClick()
            awaitTag("conversation-actions-menu")
            capture("menu-${next.key}")
        }
        assertNothingClipped()
    }

    /**
     * The long-word locales at large text: German is the widest house locale and Arabic the one that reads right to left. Every
     * shot in this class is checked line by line ([everyTextIsWhole]), so these two passes are the no-cut check at 1.3x text.
     */
    @Test fun glassTextInGermanAndArabicAtLargeText() = withClientlessVm(compose) { vm ->
        compose.setContent {
            val current = look.value
            val density = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(density.density, 1.3f),
                LocalLayoutDirection provides if (current.arabic) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                NativeLocalization(if (current.arabic) "ar" else if (current == Look.GermanLarge) "de" else "en") {
                    BeaconTheme(dark = current.dark, skin = "default") {
                        Box(Modifier.fillMaxSize().statusBarsPadding().testTag("glass-shot-host")) {
                            if (screen.value == Screen.Drawer) AdaptiveCallNavigation(
                                drawer = rememberDrawerState(DrawerValue.Open),
                                showNavigation = true,
                                navigation = { SessionList(vm, Modifier.fillMaxSize(), beforeHistory = { SidebarNavigation(vm) }) },
                                content = { ChatScreen(vm) },
                            ) else ChatScreen(vm)
                        }
                    }
                }
            }
        }
        compose.waitForIdle()
        for (next in listOf(Look.GermanLarge, Look.ArabicLarge)) {
            session = "s-lisbon"
            for (nextScreen in listOf(Screen.Chat, Screen.Drawer)) {
                compose.runOnIdle {
                    look.value = next
                    screen.value = nextScreen
                    vm.catalogFlow.value = ""
                    seed(vm, if (next.arabic) "ar" else "de")
                }
                compose.waitForIdle()
                awaitTag(if (nextScreen == Screen.Drawer) "history-row:$session" else "chat-header-title")
                capture("${nextScreen.key}-${next.key}")
            }
        }
        assertNothingClipped()
    }
}

/** Relative frame comparison only: the CI emulators use Lavapipe software rendering, so these are not phone predictions. */
class GlassFrameTimeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "glass-spec-shots").apply { mkdirs() } }

    private fun shell(command: String): String = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
        java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText()
    }

    private fun seed(vm: dev.hermes.android.BeaconViewModel) {
        val profile = vm.preferences.value.assistantProfile
        vm.appFlow.value = AppState(origin = "https://glass.example.com", owner = "synthetic", profile = profile, authenticated = true, connected = true, loading = false, restoringSession = false, tab = "Chat")
        vm.chatFlow.value = ChatState(
            sessionId = "glass-scroll", title = "Scroll", raw = json("model" to "gpt-5.2", "model_provider" to "openai"),
            messages = (0 until 40).map { index ->
                val text = if (index % 2 == 0) "A short synthetic message for scrolling, number $index. The quick brown fox jumps over the lazy dog." else "Synthetic reply $index with a little more text so the transcript has enough rows to fling through."
                Message.from(json("role" to if (index % 2 == 0) "user" else "assistant", "content" to text, "row_id" to index + 1), index, "glass-scroll")
            },
        )
    }

    @Test fun glassChatScroll() = measure(glass = true, name = "glass")
    @Test fun solidChatScroll() = measure(glass = false, name = "solid")

    private fun measure(glass: Boolean, name: String) = withClientlessVm(compose) { vm ->
        seed(vm)
        compose.setContent {
            // Default is the glass look now; the solid side of the A/B is the palette Default used to draw, which
            // only the theme can still reach. Both sides run the same screen and fixture, so the cost stays comparable.
            if (glass) BeaconTheme(dark = true) {
                Box(Modifier.fillMaxSize()) { ChatScreen(vm) }
            } else NativePaletteTheme(dark = true, skin = "default") {
                Box(Modifier.fillMaxSize()) { ChatScreen(vm) }
            }
        }
        compose.waitForIdle()
        shell("dumpsys gfxinfo dev.hermes.android.debug reset")
        repeat(12) {
            compose.onNodeWithTag("conversation-transcript").performTouchInput { swipeUp() }
        }
        compose.waitForIdle()
        val raw = shell("dumpsys gfxinfo dev.hermes.android.debug framestats")
        File(shots, "gfxinfo-$name.txt").writeText(raw)
        val summary = raw.lineSequence().filter { it.contains("Janky frames") || it.contains("percentile") || it.contains("Total frames") }.joinToString("\n")
        File(shots, "frames-$name.txt").writeText(summary)
        assertTrue("$name: gfxinfo has a frame summary", summary.isNotBlank())
    }
}
