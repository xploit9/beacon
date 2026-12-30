package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import dev.hermes.android.LearningNote
import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class CardEyebrowUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** 331: the small gold line above a card's words. */
    @Test fun aPluginCardIsHeadedByASmallGoldLine() {
        var gold = Color.Unspecified
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                gold = MaterialTheme.colorScheme.primary
                PluginCardView(LearningNote("plugin-1", "Synthetic weather line", 1, "plugin", json("plugin_id" to "weather", "card_id" to "card-1")))
            }
        }
        val layouts = mutableListOf<TextLayoutResult>()
        compose.onNodeWithText("Plugin card", useUnmergedTree = true).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        compose.runOnIdle { assertEquals(gold, layouts.single().layoutInput.style.color) }
    }
}
