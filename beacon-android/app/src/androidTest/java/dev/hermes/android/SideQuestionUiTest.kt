package dev.hermes.android

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import dev.hermes.android.ui.AskOnSideButton
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** Row 232: the running-turn composer exposes a separate side-question action. */
class SideQuestionUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun askOnSideIsASeparateEnabledAction() {
        var asked = 0
        compose.setContent { AskOnSideButton(enabled = true, onClick = { asked++ }) }
        compose.onNodeWithTag("ask-on-side").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, asked) }
    }

    @Test fun askOnSideIsAbsentWithoutAUsableDraft() {
        compose.setContent { AskOnSideButton(enabled = false, onClick = {}) }
        compose.onNodeWithTag("ask-on-side").assertDoesNotExist()
    }
}
