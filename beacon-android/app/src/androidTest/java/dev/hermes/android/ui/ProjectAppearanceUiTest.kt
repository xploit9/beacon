package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.hermes.android.BeaconTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/**
 * Edit project's appearance (round 3, row 369; Root review, 15 Dec): every icon and every swatch names itself, so TalkBack reads a
 * choice instead of "radio button, not checked" thirty-six times, and a pick that is made is the pick that comes back.
 */
class ProjectAppearanceUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun show() {
        var icon by mutableStateOf("")
        var color by mutableStateOf("")
        compose.setContent {
            BeaconTheme(dark = true, skin = "default") {
                Surface {
                    Column {
                        ProjectAppearancePicker(icon, color, onIcon = { icon = it }, onColor = { color = it })
                        Text("icon=$icon", Modifier.testTag("picked-icon"))
                        Text("color=$color", Modifier.testTag("picked-color"))
                    }
                }
            }
        }
    }

    /** Twenty-eight icons, each named in words a language can carry, never by the id Hermes stores (Root review, 15 Dec). */
    @Test fun everyIconIsNamedInWordsNotById() {
        show()
        assertEquals(28, projectIconChoices.size)
        projectIconChoices.forEach { name -> compose.onNodeWithContentDescription(projectIconName(name)).assertExists("$name names its icon") }
        compose.onAllNodesWithContentDescription("rocket").assertCountEquals(0)
    }

    /** Twelve swatches, each named by the colour a person sees, never by an unreadable CSS value. */
    @Test fun everySwatchIsNamedByItsColour() {
        show()
        assertEquals(12, projectColorChoices.size)
        projectColorChoices.forEachIndexed { index, _ ->
            val word = projectColorName(index)
            compose.onNodeWithContentDescription(word).assertExists("$word names its swatch")
        }
    }

    /** A tap picks, the pick shows where it was made and comes back out, and a second tap clears it. */
    @Test fun aPickIsMadeShownAndCleared() {
        show()
        compose.onNodeWithContentDescription(projectIconName("rocket")).performClick()
        compose.onNodeWithContentDescription("Teal").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("picked-icon").assertTextEquals("icon=rocket")
        compose.onNodeWithTag("picked-color").assertTextEquals("color=hsl(180 68% 58%)")
        compose.onNodeWithContentDescription(projectIconName("rocket")).assertIsSelected()
        compose.onNodeWithContentDescription(projectIconName("rocket")).performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("picked-icon").assertTextEquals("icon=")
    }
}
