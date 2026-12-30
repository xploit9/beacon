package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Rule
import org.junit.Test
import org.junit.Assert.assertNotEquals

class AppearancePreviewUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun previewShowsChatAndStaysVisibleWhenThemeChanges() {
        val theme = mutableStateOf("dark")
        compose.setContent {
            MaterialTheme(colorScheme = if (theme.value == "dark") darkColorScheme().copy(surfaceContainerLow = Color.Red) else lightColorScheme().copy(surfaceContainerLow = Color.Blue)) {
                AppearanceContent(theme.value, "default", emptyList(), { theme.value = it }, {})
            }
        }
        compose.onNodeWithTag("appearance-preview").assertExists()
        compose.onNodeWithTag("appearance-preview-bubble").assertExists()
        compose.onNodeWithTag("appearance-preview-composer").assertExists()
        compose.onNodeWithTag("appearance-preview-chip").assertExists()
        val before = compose.onNodeWithTag("appearance-preview-bubble").captureToImage().toPixelMap()
        val beforeColor = before[before.width / 2, before.height - 6]
        // 135: the reply bubble is the chat's own fill.
        assertEquals(Color.Red, beforeColor)
        compose.runOnIdle { theme.value = "light" }
        compose.onNodeWithTag("appearance-preview").assertExists()
        val after = compose.onNodeWithTag("appearance-preview-bubble").captureToImage().toPixelMap()
        assertNotEquals(beforeColor, after[after.width / 2, after.height - 6])
    }
}
