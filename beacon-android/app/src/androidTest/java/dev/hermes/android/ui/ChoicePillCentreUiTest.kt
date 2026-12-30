package dev.hermes.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconTheme
import dev.hermes.android.tasks.BlueprintCard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * A5 (AUDIT 50, 25 Dec): a Hermes question's answer pill and a one-line template card hand their 48 dp minimum height to the words, which then draw at the
 * top - about 6 dp too high on a one-line pill, as seen on a film. The words stand in the middle of the button, in one line and in two, and the button keeps
 * its size.
 */
class ChoicePillCentreUiTest {
    @get:Rule val compose = createComposeRule()

    /** The middle of the lines as drawn: a text given the button's whole height reports that height as its own and still draws at the top. */
    private fun drawnMiddle(words: String): Float {
        val node = compose.onNodeWithText(words, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts)
        return node.boundsInRoot.top + layouts.single().multiParagraph.height / 2
    }

    @Test fun aChoicePillsWordsStandInTheMiddleOfItOneLineAndTwoLines() {
        val wrapped = "A longer answer of his own, which the pill draws on two lines"
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    Column(Modifier.width(200.dp).padding(16.dp)) {
                        ClarifyChoice("Amber") {}
                        ClarifyChoice(wrapped) {}
                    }
                }
            }
        }
        compose.waitForIdle()
        val dp = compose.density.density
        val labels = listOf("Amber", wrapped)
        val pills = compose.onAllNodesWithTag("clarify-choice").fetchSemanticsNodes().map { it.boundsInRoot }
        assertEquals("one pill per answer", 2, pills.size)
        for ((index, label) in labels.withIndex()) {
            assertEquals("'$label' stands in the middle of its pill", pills[index].center.y / dp, drawnMiddle(label) / dp, 1f)
        }
        assertTrue("the pill keeps its touch size: ${pills.map { it.height / dp }}", pills.all { it.height / dp >= SettingsKit.TouchMin.value - 1 })
    }

    @Test fun aOneLineTemplateCardsWordsStandInTheMiddleOfIt() {
        val card = BlueprintCard("synthetic-one-line", "Morning brief", "", null)
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { BlueprintStrip(listOf(card to "")) {} } } }
        compose.waitForIdle()
        val dp = compose.density.density
        val button = compose.onNodeWithTag("schedule-blueprint:synthetic-one-line").fetchSemanticsNode().boundsInRoot
        assertEquals("the words stand in the middle of the card", button.center.y / dp, drawnMiddle("Morning brief") / dp, 1f)
        assertTrue("the card keeps its touch size: ${button.height / dp}", button.height / dp >= SettingsKit.TouchMin.value - 1)
    }
}
