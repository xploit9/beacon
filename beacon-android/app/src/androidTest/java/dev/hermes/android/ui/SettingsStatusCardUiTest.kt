package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsStatusCardUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun overviewShowsAStatusCardAboveItsSettings() {
        compose.setContent { SettingsOverview(mapOf("Connection" to SettingsRowSummary(value = "Example profile")), {}) }
        compose.onNodeWithTag("settings-status-card").assertExists()
    }

    @Test fun needsListOpensTheRelevantPage() {
        var opened = ""
        compose.setContent {
            SettingsOverview(mapOf("Connection" to SettingsRowSummary("Example profile", SettingsStatus.Error, "Offline")), { opened = it }, model = "Example model", profile = "Example profile")
        }
        compose.onNode(hasText("Example profile") and hasAnyAncestor(hasTestTag("settings-status-card"))).assertExists()
        compose.onNode(hasText("Example model") and hasAnyAncestor(hasTestTag("settings-status-card"))).assertExists()
        compose.onNodeWithTag("settings-need:Connection").performClick()
        compose.runOnIdle { assertEquals("Connection", opened) }
    }
}
