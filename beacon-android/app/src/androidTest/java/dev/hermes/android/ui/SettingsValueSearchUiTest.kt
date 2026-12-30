package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performClick
import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SettingsValueSearchUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun searchFindsTheCurrentValueAsWellAsPageNames() {
        compose.setContent { SettingsOverview(mapOf("Profiles" to SettingsRowSummary(value = "Synthetic Arctic")), {}) }
        compose.onNodeWithTag("settings-search").performTextReplacement("Arctic")
        compose.onNodeWithText("Profiles").assertExists()
    }

    @Test fun searchCanChangeASettingDirectly() {
        var changed: Pair<String, Boolean>? = null
        compose.setContent {
            SettingsOverview(emptyMap(), {}, toggles = settingsToggles(json("render_user_markdown" to false, "send_key" to "enter")), onToggle = { key, value -> changed = key to value })
        }
        compose.onNodeWithTag("settings-search").performTextReplacement("thinking")
        compose.onNodeWithTag("settings-result:show_thinking").performClick()
        compose.runOnIdle { assertEquals("show_thinking" to false, changed) }
    }

    @Test fun searchFindsSkillsModelsAndCommands() {
        val entries = listOf(SettingsSearchEntry("sample-skill", "sample skill", "Skills"), SettingsSearchEntry("sample-model", "provider", "Providers & models"), SettingsSearchEntry("/sample-command", "sample command", "Commands"))
        compose.setContent { SettingsOverview(emptyMap(), {}, entries = entries) }
        for (name in listOf("sample-skill", "sample-model", "/sample-command")) {
            compose.onNodeWithTag("settings-search").performTextReplacement(name)
            compose.onAllNodesWithText(name).assertCountEquals(2)
        }
    }
}
