package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * fix-ux before/after pictures (UX-REVIEW-129). The same test runs on the frozen before and after pairs; it finds things only by what
 * `4c14601c` already had. The light card (P1-2) and the Kanban Undo snackbar (P1-6) are also measured from their pixels.
 */
class FixUxCaptureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private data class Look(val name: String, val dark: Boolean, val language: String)
    private val dark = Look("dark", true, "en")
    private val light = Look("light", false, "en")
    private val arabicDark = Look("ar-dark", true, "ar")

    @androidx.compose.runtime.Composable private fun page(look: Look, content: @androidx.compose.runtime.Composable () -> Unit) {
        NativeLocalization(look.language) { BeaconTheme(dark = look.dark) {
            CompositionLocalProvider(LocalLayoutDirection provides if (look.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { content() }
            }
        } }
    }

    private fun channels(c: Color) = listOf(c.red, c.green, c.blue).map { (it * 255).roundToInt() }
    private fun distance(a: Color, b: Color) = channels(a).zip(channels(b)).maxOf { (x, y) -> abs(x - y) }

    /** P1-2: a light card is one even tone from its rounded edge to its centre (no lighter box inside it). */
    @Test fun aLightCardIsOneEvenTone() {
        compose.setContent { page(light) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                Glass(Modifier.size(320.dp, 180.dp).testTag("fixux-glass")) { Box(Modifier.fillMaxSize()) }
                Glass(Modifier.fillMaxWidth()) { Text("Appearance", Modifier.padding(20.dp)) }
                Glass(Modifier.fillMaxWidth()) { Text("Chat usage", Modifier.padding(20.dp)) }
            }
        } }
        compose.waitForIdle()
        fixUxShot("p1-2-light-cards")
        val pixels = compose.onNodeWithTag("fixux-glass").captureToImage().toPixelMap()
        val centre = pixels[pixels.width / 2, pixels.height / 2]
        val px = compose.activity.resources.displayMetrics.density
        val band = (3 until (40 * px).toInt()).flatMap { d -> listOf(pixels[d, pixels.height / 2], pixels[pixels.width / 2, d], pixels[pixels.width - 1 - d, pixels.height / 2]) }
        val worst = band.maxOf { distance(it, centre) }
        println("FIXUX_GLASS centre=${channels(centre)} worst=$worst")
        assertTrue("the card's edge band differs from its centre by $worst levels", worst <= 1)
    }

    /** P1-6: the Kanban Undo snackbar is the app's own (Lantern) snackbar, not Material's lavender. */
    @Test fun theKanbanUndoSnackbarUsesTheAppsOwnColoursInDark() = kanbanUndo(dark)
    @Test fun theKanbanUndoSnackbarUsesTheAppsOwnColoursInLight() = kanbanUndo(light)

    private fun kanbanUndo(look: Look) = KanbanBoardHarness(compose).run(listOf(syntheticTask("t_seed", "Water the plants", "todo"))) { vm, _ ->
        var expected = Color.Unspecified
        compose.setContent { page(look) { expected = MaterialTheme.colorScheme.surfaceContainerHighest; KanbanScreen(vm) } }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Water the plants").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasContentDescription("Task actions") and hasClickAction()).onFirst().performClick()
        compose.onNode(hasText("Give to Beacon") and hasAnyAncestor(isPopup())).performClick()
        compose.waitUntil(3_000) { compose.onAllNodesWithText("Given to Beacon").fetchSemanticsNodes().isNotEmpty() }
        Thread.sleep(400); compose.waitForIdle()
        fixUxShot("p1-6-kanban-undo-${look.name}")
        val pixels = compose.onNodeWithTag("kanban-undo").captureToImage().toPixelMap()
        val px = compose.activity.resources.displayMetrics.density
        val container = pixels[(18 * px).toInt(), pixels.height / 2]
        val off = distance(container, expected)
        println("FIXUX_SNACKBAR ${look.name} container=${channels(container)} expected=${channels(expected)} off=$off")
        assertTrue("${look.name}: the Undo snackbar is ${channels(container)}, the app's snackbar ${channels(expected)}", off <= 6)
    }

    private val fruit = "Which fruit do you prefer?"
    private val clarify = json("name" to "clarify", "status" to "completed", "tool_call_id" to "call-clarify-1",
        "args" to json("questions" to JSONArray().put(json("question" to fruit, "choices" to JSONArray(listOf("Apple", "Mango"))))),
        "result" to json("responses" to JSONArray().put(json("question" to fruit, "choices_offered" to JSONArray(listOf("Apple", "Mango")), "status" to "answered", "user_response" to "Mango")),
            "outcome" to "submitted").toString())

    /** P1-3: the answered question, folded and opened (before: "Ask you" over JSON). */
    @Test fun anAnsweredQuestionCard() {
        var look by mutableStateOf(dark)
        compose.setContent { page(look) { Box(Modifier.padding(16.dp).widthIn(max = 420.dp)) { ToolCard(clarify) } } }
        for (current in listOf(dark, arabicDark)) {
            compose.runOnIdle { look = current }
            compose.waitForIdle()
            fixUxShot("p1-3-question-folded-${current.name}")
            compose.onNodeWithTag("tool-card-toggle").performClick()
            compose.waitForIdle()
            fixUxShot("p1-3-question-open-${current.name}")
            compose.onNodeWithTag("tool-card-toggle").performClick()
        }
    }

    // P1-1: the review's own five lines, with "Format your messages" on.
    private val typed = "Plan for Saturday 🌿\nهل نلتقي في المكتبة غدًا؟\nBring the **blue** folder\n- bread\n- milk"

    /** P1-1: an own bubble's formatted text keeps each typed line, and the Arabic line reads right to left on its own line. */
    @Test fun anOwnFormattedBubble() = withClientlessVm(compose) { vm ->
        var look by mutableStateOf(dark)
        compose.setContent { page(look) {
            val outer = MaterialTheme.colorScheme
            Box(Modifier.padding(16.dp)) {
                Surface(Modifier.widthIn(max = 320.dp), shape = RoundedCornerShape(20.dp), color = outer.primary) {
                    MaterialTheme(colorScheme = ownBubbleScheme(outer)) {
                        CompositionLocalProvider(LocalFileTags provides FileTags.Typed) { Box(Modifier.padding(12.dp)) { Markdown(typed, vm) } }
                    }
                }
            }
        } }
        for (current in listOf(dark, light, arabicDark)) {
            compose.runOnIdle { look = current }
            compose.waitUntil(5_000) { compose.onAllNodesWithText("bread", substring = true).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            fixUxShot("p1-1-own-bubble-${current.name}")
        }
    }

    /** P1-4: Usage after a restart, when the resumed runtime reports 0 and no window (before: a large "0 Context used"). */
    @Test fun usageAfterARestart() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.openSyntheticChat("synthetic-chat", title = "Weekend plans", raw = json("model" to "synthetic-model", "model_provider" to "example")) }
        compose.setContent { page(dark) { NativeAdministration(vm, "Session usage") } }
        compose.waitForIdle()
        compose.runOnIdle { vm.storeData("native-usage:${vm.ui.value.profile}:synthetic-chat", json("input_tokens" to 12_000, "output_tokens" to 63, "context_used" to 0, "model" to "synthetic-model")) }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("usage-figures").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        fixUxShot("p1-4-usage-after-restart")
    }
}
