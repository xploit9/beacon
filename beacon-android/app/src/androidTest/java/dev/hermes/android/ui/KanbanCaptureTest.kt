package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * design-129 before/after pictures of the Kanban journey: the empty board, a board with tasks, a task's menu and the new-task dialog,
 * each in dark, light, Arabic (right to left) and large text (1.3). It finds controls only by what the board had before design-129
 * (its test tags, the card's own menu button), so the same test also pictures the app as it was. Every text on the board must fit:
 * its last line ends at the text's end and is not cut short (line ends, never hasVisualOverflow).
 */
class KanbanCaptureTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val board = KanbanBoardHarness(compose)
    private data class Look(val name: String, val dark: Boolean, val language: String, val fontScale: Float)
    private val looks = listOf(Look("dark", true, "en", 1f), Look("light", false, "en", 1f), Look("ar-dark", true, "ar", 1f), Look("large-light", false, "en", 1.3f))

    private fun shot(look: Look, name: String) {
        compose.waitForIdle(); Thread.sleep(600); compose.waitForIdle()
        val dir = File(compose.activity.filesDir, "kanban-shots/${look.name}").apply { mkdirs() }
        val image = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    private fun assertTextFits(look: Look, where: String) {
        val cut = compose.onAllNodes(hasAnyAncestor(hasTestTag("kanban-screen")), useUnmergedTree = true).fetchSemanticsNodes().mapNotNull { node ->
            val text = node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") ?: return@mapNotNull null
            val action = node.config.getOrNull(SemanticsActions.GetTextLayoutResult) ?: return@mapNotNull null
            val results = mutableListOf<TextLayoutResult>()
            action.action?.invoke(results)
            val layout = results.firstOrNull() ?: return@mapNotNull null
            val last = layout.lineCount - 1
            text.takeIf { last < 0 || layout.getLineEnd(last, visibleEnd = true) != layout.layoutInput.text.length || layout.isLineEllipsized(last) }
        }
        assertTrue("${look.name} $where: text cut short: $cut", cut.isEmpty())
    }

    @Test(timeout = 600_000) fun kanbanJourneyInEveryLook() = board.run { vm, fixture ->
        var look by mutableStateOf(looks.first())
        var open by mutableStateOf(true)
        compose.setContent {
            val current = look
            NativeLocalization(current.language) { BeaconTheme(dark = current.dark) {
                CompositionLocalProvider(LocalLayoutDirection provides if (current.language == "ar") LayoutDirection.Rtl else LayoutDirection.Ltr,
                    LocalDensity provides Density(LocalDensity.current.density, current.fontScale)) {
                    // The app's root paints the page; this bare test activity does not, so give the board the theme's page colour.
                    androidx.compose.material3.Surface(color = androidx.compose.material3.MaterialTheme.colorScheme.background) { if (open) KanbanScreen(vm) }
                }
            } }
        }
        // Reopening the board reads it again, in either build, without tapping a translated button.
        fun reopen() { compose.runOnIdle { open = false }; compose.runOnIdle { open = true } }
        for (current in looks) {
            compose.runOnIdle { look = current }
            fixture.boardTasks.clear(); reopen()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("kanban-empty").fetchSemanticsNodes().isNotEmpty() }
            shot(current, "1-empty"); assertTextFits(current, "empty board")
            listOf(syntheticTask("t_a", "Water the plants", "todo"), syntheticTask("t_b", "Plan the weekend trip", "ready", "default"),
                syntheticTask("t_c", "Sort the photos", "running", "coder")).forEach { fixture.boardTasks[it.getString("id")] = it }
            reopen()
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("kanban-edit:t_a").fetchSemanticsNodes().isNotEmpty() }
            shot(current, "2-board"); assertTextFits(current, "board")
            compose.onNode(hasAnyAncestor(hasTestTag("kanban-edit:t_a")) and hasClickAction()).performClick()
            compose.waitUntil(5_000) { compose.onAllNodes(isPopup()).fetchSemanticsNodes().isNotEmpty() }
            shot(current, "3-task-menu")
            Espresso.pressBack()
            compose.waitUntil(5_000) { compose.onAllNodes(isPopup()).fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("kanban-new-task").performClick()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("kanban-title").fetchSemanticsNodes().isNotEmpty() }
            shot(current, "4-new-task")
            Espresso.pressBack()
            compose.waitUntil(5_000) { compose.onAllNodesWithTag("kanban-title").fetchSemanticsNodes().isEmpty() }
        }
    }
}
