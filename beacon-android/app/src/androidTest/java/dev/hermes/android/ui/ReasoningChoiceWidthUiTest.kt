package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconTheme
import org.junit.Rule
import org.junit.Test

/** device-3: segments or chips is decided by whether the words fit the width, not by their count and length. */
class ReasoningChoiceWidthUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun levelsAreSegmentsOnlyWhereTheirWordsFit() {
        var width by mutableStateOf(900.dp)
        var levels by mutableStateOf(listOf("minimal", "medium", "high", "xhigh", "ultra"))
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme {
                    Box(Modifier.requiredWidth(width)) {
                        ReasoningChoice(reasoningLevelStops(levels, declared = true, canDisable = true), selected = "medium", enabled = true, onPick = {})
                    }
                }
            }
        }
        // A segment is a radio button to TalkBack; a chip is not.
        fun segments() = compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton))
        // Six short words on a wide page: the old rule made them chips for being more than four.
        segments().assertCountEquals(6)
        // Three words in a narrow column: the old rule kept segments and cut them.
        levels = listOf("minimal", "medium")
        width = 180.dp
        compose.waitForIdle()
        segments().assertCountEquals(0)
        width = 900.dp
        compose.waitForIdle()
        segments().assertCountEquals(3)
    }
}
