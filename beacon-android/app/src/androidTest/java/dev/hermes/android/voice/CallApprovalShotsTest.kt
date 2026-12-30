package dev.hermes.android.voice

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.CallToolApprovalDialog
import dev.hermes.android.assist.AssistApprovalCard
import dev.hermes.android.assist.ProvideGlass
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativePaletteTheme
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Rows 32, 161, 415 and 420 on the device: the app's call card and the overlay's card, drawn from the shipped composables,
 * English and Arabic, phone and unfolded width, light and dark. The overlay is drawn with the real palette, glass and
 * background surface. One Gmail request is drawn on the card and the overlay so the lines can be compared; the partial
 * mcp__k8s__patch and the direction-character command prove the raw block. Synthetic data only; needs --arg native_ui_probe=1.
 */
class CallApprovalShotsTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BeaconApplication

    /** These captures are of synthetic requests, so they run only when the run says it wants them. */
    @Before fun prepare() {
        check(InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1") { "Explicit synthetic probe flag required" }
        shell("wm size reset"); shell("wm density reset"); shell("settings put system font_scale 1.0")
        Thread.sleep(400)
    }

    /** Everything the summary reads, so the cards need no raw arguments block. */
    private val full = CallToolApproval("calls-notices-fix-approval", "p".repeat(40), "mcp__gmail__send_message",
        JSONObject().put("to", "fixture@example.com").put("subject", "Q4 · budget").put("body", "Synthetic body").toString(2))

    /** Nothing but a body, so the summary cannot show all of it and the arguments have to be on the card. */
    private val partial = CallToolApproval("calls-notices-fix-partial", "q".repeat(40), "mcp__k8s__patch",
        JSONObject().put("body", "Synthetic patch").toString(2))

    /** A command with a right-to-left override, so the raw block must replace it as the shown lines do. */
    private val unsafe = CallToolApproval("calls-notices-fix-unsafe", "r".repeat(40), "terminal",
        JSONObject().put("command", "echo \u202Egnp.exe").toString(2))

    private fun shell(command: String) = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).bufferedReader().use { it.readText() }

    /** True when the screenshot has only the window background, for example before the first Compose frame is presented. */
    private fun blankShot(shot: Bitmap): Boolean {
        val first = shot.getPixel((shot.width * .5f).toInt(), (shot.height * .5f).toInt())
        var varied = 0
        var total = 0
        for (y in (shot.height * .12f).toInt() until (shot.height * .92f).toInt() step 37) {
            for (x in (shot.width * .05f).toInt() until (shot.width * .95f).toInt() step 37) {
                val pixel = shot.getPixel(x, y)
                val delta = Math.abs(((first shr 16) and 255) - ((pixel shr 16) and 255)) +
                    Math.abs(((first shr 8) and 255) - ((pixel shr 8) and 255)) + Math.abs((first and 255) - (pixel and 255))
                if (delta > 36) varied++
                total++
            }
        }
        return varied < total * .04
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        Thread.sleep(200)
        var shot = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "no screenshot for $name" }
        var retries = 0
        while (blankShot(shot) && retries < 12) {
            shot.recycle()
            compose.activityRule.scenario.onActivity { it.window.decorView.requestLayout(); it.window.decorView.invalidate() }
            compose.waitForIdle()
            Thread.sleep(250)
            shot = requireNotNull(instrumentation.uiAutomation.takeScreenshot()) { "no screenshot for $name" }
            retries++
        }
        assertFalse("$name is still blank after ${retries + 1} captures", blankShot(shot))
        val file = File(File(requireNotNull(app.getExternalFilesDir(null)), "alive-calls-s4").apply { mkdirs() }, "$name.png")
        file.outputStream().use { assertTrue("$name was not written", shot.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        shot.recycle()
        instrumentation.sendStatus(2, android.os.Bundle().apply { putString("beacon_capture", file.absolutePath) })
        assertTrue("the $name shot is empty", file.length() > 0)
    }

    private fun unfold() {
        shell("wm size 2172x2352"); shell("wm density 440")
        Thread.sleep(1500)
        compose.activityRule.scenario.recreate()
        val shape = compose.activity.resources.configuration
        assertTrue("unfolded width is ${shape.screenWidthDp} dp", shape.screenWidthDp >= 700)
    }

    private fun bounds(tag: String): Rect {
        val node = compose.onNodeWithTag(tag).fetchSemanticsNode()
        return Rect(node.positionOnScreen, Size(node.size.width.toFloat(), node.size.height.toFloat()))
    }

    private fun textOf(tag: String): String = compose.onNodeWithTag(tag).fetchSemanticsNode().config
        .getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()

    private fun textsOf(tag: String): List<String> = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().map { node ->
        node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    }

    private fun scrollMax(prefix: String): Float = compose.onNodeWithTag("$prefix-scroll").fetchSemanticsNode().config
        .getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.maxValue?.invoke() ?: -1f

    /** Every line of the Gmail request is inside the card and its scroll area, not just in the tree. */
    private fun assertEveryLineInside(prefix: String, buttonPrefix: String = prefix) {
        val card = bounds(prefix)
        val scroll = bounds("$prefix-scroll")
        fun inside(name: String, r: Rect) {
            assertTrue("$name is above or below the scroll area: $r vs $scroll", r.top >= scroll.top - 1f && r.bottom <= scroll.bottom + 1f)
            assertTrue("$name is outside the card: $r vs $card", r.top >= card.top - 1f && r.bottom <= card.bottom + 1f && r.height > 0f)
        }
        inside("$prefix-preview", bounds("$prefix-preview"))
        // The action's own line stands over what scrolls.
        val action = bounds("$prefix-action")
        assertTrue("the action is not over the scroll area: $action vs $scroll in $card", action.top >= card.top - 1f && action.bottom <= scroll.top + 1f && action.height > 0f)
        compose.onAllNodesWithTag("$prefix-fields").fetchSemanticsNodes().forEachIndexed { index, node ->
            inside("field $index", Rect(node.positionOnScreen, Size(node.size.width.toFloat(), node.size.height.toFloat())))
        }
        assertTrue("Allow once is below the card", bounds("$buttonPrefix-allow").bottom <= card.bottom + 1f)
        assertTrue("Deny is below the card", bounds("$buttonPrefix-deny").bottom <= card.bottom + 1f)
    }

    private fun waitForTagText(tag: String, expected: String, substring: Boolean = true) {
        compose.waitUntil(10_000) {
            runCatching { textsOf(tag).any { if (substring) it.contains(expected) else it == expected } }.getOrDefault(false)
        }
        compose.waitForIdle()
    }

    private fun textColor(tag: String): Color {
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        return layouts.single().layoutInput.style.color
    }

    @Composable
    private fun CardSurface(dark: Boolean, language: String, fontScale: Float = 1f, content: @Composable () -> Unit) {
        val direction = if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr
        val density = LocalDensity.current
        CompositionLocalProvider(LocalLayoutDirection provides direction, LocalDensity provides Density(density.density, fontScale)) {
            NativeLocalization(language) {
                NativePaletteTheme(dark = dark, skin = "default") {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background), contentAlignment = Alignment.TopCenter) { content() }
                }
            }
        }
    }

    /** The real overlay's own palette, glass and theme background, at the bottom of the screen as the live overlay is. */
    @Composable
    private fun OverlaySurface(dark: Boolean, language: String, content: @Composable () -> Unit) {
        val direction = if (language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr
        CompositionLocalProvider(LocalLayoutDirection provides direction) {
            NativeLocalization(language) {
                NativePaletteTheme(dark = dark, skin = "default") {
                    ProvideGlass { OverlayBackground(content) }
                }
            }
        }
    }

    @Composable
    private fun OverlayBackground(content: @Composable () -> Unit) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp), contentAlignment = Alignment.BottomCenter) {
            content()
        }
    }

    @Test fun theCallCardShowsTheTitleAndItsLines() {
        var fontScale by mutableFloatStateOf(1f)
        compose.setContent {
            CardSurface(dark = true, language = "en", fontScale = fontScale) { CallToolApprovalDialog(full, onDecision = {}) }
        }
        compose.onNodeWithTag("beacon-tool-approval").assertIsDisplayed()
        // The action's words are the phone's language, the separator and the server are not: only those are pinned here.
        compose.onNodeWithTag("beacon-tool-approval-action").assertTextContains(" · Gmail", substring = true)
        compose.onAllNodesWithTag("beacon-tool-approval-fields").assertCountEquals(2)
        compose.onAllNodes(hasText("fixture@example.com", substring = true)).assertCountEquals(1)
        compose.onAllNodes(hasText("Q4 · budget", substring = true)).assertCountEquals(1)
        compose.onNodeWithTag("beacon-tool-approval-preview").assertTextContains("Synthetic body", substring = true)
        // Every argument is shown, so there is nothing behind Details and nothing to scroll at text size 1.0.
        compose.onNodeWithTag("beacon-tool-approval-details-toggle").assertDoesNotExist()
        assertEquals("the Gmail request needs no scroll at text size 1.0", 0f, scrollMax("beacon-tool-approval"), 0f)
        assertEveryLineInside("beacon-tool-approval", "beacon-tool")
        shot("420-approval-card-en-phone")

        // At text size 2.0 every line is still laid out inside the card, not under the fade or the buttons.
        fontScale = 2f
        compose.waitForIdle()
        assertEveryLineInside("beacon-tool-approval", "beacon-tool")
        assertEquals("the grown card still shows the Gmail request whole", 0f, scrollMax("beacon-tool-approval"), 0f)
    }

    @Test fun theCallCardInArabicOnThePhone() {
        compose.setContent { CardSurface(dark = true, language = "ar") { CallToolApprovalDialog(full, onDecision = {}) } }
        waitForTagText("beacon-tool-approval-action", "إرسال الرسالة · Gmail")
        compose.onAllNodesWithTag("beacon-tool-approval-fields").assertCountEquals(2)
        val fields = textsOf("beacon-tool-approval-fields")
        assertTrue(fields.toString(), fields.any { it.startsWith("إلى:") && it.contains("fixture@example.com") })
        assertTrue(fields.toString(), fields.any { it.startsWith("الموضوع:") && it.contains("Q4 · budget") })
        compose.onNodeWithTag("beacon-tool-approval-details-toggle").assertDoesNotExist()
        assertEquals(0f, scrollMax("beacon-tool-approval"), 0f)
        assertEveryLineInside("beacon-tool-approval", "beacon-tool")
        shot("420-approval-card-ar-phone")
    }

    @Test fun unfoldedEnglishCallCard() {
        try {
            unfold()
            compose.setContent { CardSurface(dark = true, language = "en") { CallToolApprovalDialog(full, onDecision = {}) } }
            compose.onNodeWithTag("beacon-tool-approval-action").assertTextContains(" · Gmail", substring = true)
            compose.onNodeWithTag("beacon-tool-approval-details-toggle").assertDoesNotExist()
            assertEquals(0f, scrollMax("beacon-tool-approval"), 0f)
            assertEveryLineInside("beacon-tool-approval", "beacon-tool")
            shot("420-approval-card-en-unfolded")
        } finally {
            shell("wm size reset"); shell("wm density reset")
        }
    }

    @Test fun unfoldedArabicCallCard() {
        try {
            unfold()
            compose.setContent { CardSurface(dark = true, language = "ar") { CallToolApprovalDialog(full, onDecision = {}) } }
            waitForTagText("beacon-tool-approval-action", "إرسال الرسالة · Gmail")
            compose.onNodeWithTag("beacon-tool-approval-details-toggle").assertDoesNotExist()
            assertEquals(0f, scrollMax("beacon-tool-approval"), 0f)
            assertEveryLineInside("beacon-tool-approval", "beacon-tool")
            shot("420-approval-card-ar-unfolded")
        } finally {
            shell("wm size reset"); shell("wm density reset")
        }
    }

    @Test fun theOverlayCardShowsTheSameRequestAsTheNotice() {
        var dark by mutableStateOf(true)
        compose.setContent { OverlaySurface(dark = dark, language = "en") { AssistApprovalCard(full, {}) } }
        compose.onNodeWithTag("assist-approval-action").assertTextContains(" · Gmail", substring = true)
        // To and Subject as fields, the mail's own body as the preview, exactly the notice's three lines.
        compose.onAllNodesWithTag("assist-approval-fields").assertCountEquals(2)
        compose.onAllNodes(hasText("fixture@example.com", substring = true)).assertCountEquals(1)
        compose.onAllNodes(hasText("Q4 · budget", substring = true)).assertCountEquals(1)
        compose.onNodeWithTag("assist-approval-preview").assertTextContains("Synthetic body", substring = true)
        // The summary reads this request whole, so the card asks its question with nothing left in a raw block.
        compose.onNodeWithTag("assist-approval-details").assertDoesNotExist()
        // On the real palette and glass the words are light on dark and dark on light, never grey on white.
        assertTrue("dark overlay words are light", textColor("assist-approval-action").luminance() > .5f)
        assertEveryLineInside("assist-approval")
        shot("420-approval-overlay-en-phone-dark")
        dark = false
        compose.waitForIdle()
        assertTrue("light overlay words are dark", textColor("assist-approval-action").luminance() < .5f)
        assertEveryLineInside("assist-approval")
        shot("420-approval-overlay-en-phone-light")
    }

    @Test fun theOverlayCardInArabicOnThePhone() {
        var dark by mutableStateOf(true)
        compose.setContent { OverlaySurface(dark = dark, language = "ar") { AssistApprovalCard(full, {}) } }
        waitForTagText("assist-approval-action", "إرسال الرسالة · Gmail")
        val fields = textsOf("assist-approval-fields")
        assertTrue(fields.toString(), fields.any { it.startsWith("إلى:") && it.contains("fixture@example.com") })
        assertTrue(fields.toString(), fields.any { it.startsWith("الموضوع:") && it.contains("Q4 · budget") })
        compose.onNodeWithTag("assist-approval-details").assertDoesNotExist()
        assertTrue("dark Arabic overlay words are light", textColor("assist-approval-action").luminance() > .5f)
        assertEveryLineInside("assist-approval")
        shot("420-approval-overlay-ar-phone-dark")
        dark = false
        compose.waitForIdle()
        assertTrue("light Arabic overlay words are dark", textColor("assist-approval-action").luminance() < .5f)
        shot("420-approval-overlay-ar-phone-light")
    }

    @Test fun unfoldedEnglishOverlayCardOnItsRealSurface() {
        try {
            unfold()
            var dark by mutableStateOf(true)
            compose.setContent { OverlaySurface(dark = dark, language = "en") { AssistApprovalCard(full, {}) } }
            compose.onNodeWithTag("assist-approval-action").assertTextContains(" · Gmail", substring = true)
            assertEveryLineInside("assist-approval")
            shot("420-approval-overlay-en-unfolded-dark")
            dark = false
            compose.waitForIdle()
            assertEveryLineInside("assist-approval")
            shot("420-approval-overlay-en-unfolded-light")
        } finally {
            shell("wm size reset"); shell("wm density reset")
        }
    }

    @Test fun unfoldedArabicOverlayCardOnItsRealSurface() {
        try {
            unfold()
            var dark by mutableStateOf(true)
            compose.setContent { OverlaySurface(dark = dark, language = "ar") { AssistApprovalCard(full, {}) } }
            waitForTagText("assist-approval-action", "إرسال الرسالة · Gmail")
            assertEveryLineInside("assist-approval")
            shot("420-approval-overlay-ar-unfolded-dark")
            dark = false
            compose.waitForIdle()
            assertEveryLineInside("assist-approval")
            shot("420-approval-overlay-ar-unfolded-light")
        } finally {
            shell("wm size reset"); shell("wm density reset")
        }
    }

    @Test fun theOverlayCardShowsTheArgumentsItCannotReadWhole() {
        compose.setContent { OverlaySurface(dark = true, language = "en") { AssistApprovalCard(partial, {}) } }
        compose.onNodeWithTag("assist-approval-action").assertTextContains(" · K8s", substring = true)
        compose.onNodeWithTag("assist-approval-details-toggle").assertIsDisplayed()
        compose.onNodeWithTag("assist-approval-details").assertIsDisplayed()
        assertEquals(partial.arguments, textOf("assist-approval-details"))
        shot("420-approval-overlay-partial-en-phone")
    }

    @Test fun aRequestTheLinesCannotTellShowsItsArgumentsBeforeAllowOnBothCards() {
        val delete = CallToolApproval("request-delete", "p".repeat(32), "mcp__k8s__delete_namespace", JSONObject().put("namespace", "prod").toString(2))
        var overlay by mutableStateOf(false)
        compose.setContent {
            if (overlay) OverlaySurface(dark = true, language = "en") { AssistApprovalCard(delete, {}) }
            else CardSurface(dark = true, language = "en") { CallToolApprovalDialog(delete, onDecision = {}) }
        }
        compose.onNodeWithText("prod", substring = true).assertIsDisplayed()
        overlay = true
        compose.waitForIdle()
        compose.onNodeWithText("prod", substring = true).assertIsDisplayed()
    }

    @Test fun theRawArgumentsBlockReplacesDirectionCharactersOnBothCards() {
        assertTrue("the fixture keeps the direction character literal", unsafe.arguments.contains('\u202E'))
        var overlay by mutableStateOf(false)
        compose.setContent {
            if (overlay) OverlaySurface(dark = true, language = "en") { AssistApprovalCard(unsafe, {}) }
            else CardSurface(dark = true, language = "en") { CallToolApprovalDialog(unsafe, onDecision = {}) }
        }
        // The call card: the clean line marks the character, and the raw block marks it too.
        val cardRaw = textOf("beacon-tool-approval-details")
        assertTrue("the raw block hides the direction character: $cardRaw", cardRaw.contains('\uFFFD'))
        assertFalse("the raw block still draws a direction character: $cardRaw", cardRaw.contains('\u202E'))
        val cardPreview = textOf("beacon-tool-approval-preview")
        assertTrue(cardPreview, cardPreview.contains('\uFFFD'))
        assertFalse(cardPreview, cardPreview.contains('\u202E'))
        shot("420-approval-card-unsafe-en-phone")

        // The overlay's block marks the same character.
        overlay = true
        compose.waitForIdle()
        val overlayRaw = textOf("assist-approval-details")
        assertTrue("the raw block hides the direction character: $overlayRaw", overlayRaw.contains('\uFFFD'))
        assertFalse("the raw block still draws a direction character: $overlayRaw", overlayRaw.contains('\u202E'))
        val overlayPreview = textOf("assist-approval-preview")
        assertTrue(overlayPreview, overlayPreview.contains('\uFFFD'))
        assertFalse(overlayPreview, overlayPreview.contains('\u202E'))
        shot("420-approval-overlay-unsafe-en-phone")
    }
}
