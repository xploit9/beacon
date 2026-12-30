package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class AskBeaconUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun searchOffersAskBeaconForAQuestion() {
        var asked = ""
        compose.setContent { SettingsOverview(emptyMap(), {}, onAsk = { asked = it }) }
        compose.onNodeWithTag("settings-search").performTextReplacement("Why are calls amber?")
        compose.onNodeWithTag("settings-ask-beacon").performScrollTo().performClick()
        compose.runOnIdle { assertEquals("Why are calls amber?", asked) }
    }
}
