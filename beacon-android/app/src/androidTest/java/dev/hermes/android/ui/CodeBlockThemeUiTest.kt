package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class CodeBlockThemeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** Unfolded (the drag source is on), a code block takes a theme switched while it is shown. */
    @Test fun aShownCodeBlockTurnsDarkWithTheTheme() {
        var dark by mutableStateOf(false)
        compose.setContent {
            CompositionLocalProvider(LocalWideDragDrop provides true) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                    Box(Modifier.testTag("code")) { CodeBlock("kotlin", "val ready = true") }
                }
            }
        }
        // The bottom padding under the code: the block's own fill and nothing drawn on it.
        fun fill() = compose.onNodeWithTag("code").captureToImage().toPixelMap().let { it[it.width / 2, it.height - 6].luminance() }
        assertTrue(fill() > .5f)
        compose.runOnIdle { dark = true }
        compose.waitForIdle()
        assertTrue("the fill follows the theme", fill() < .5f)
    }

    /** So does anything else that can be dragged out of a chat: what is on screen is the block as it is now, not as it was first drawn. */
    @Test fun whateverCanBeDraggedOutTurnsDarkWithTheTheme() {
        var dark by mutableStateOf(false)
        compose.setContent {
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                Box(Modifier.size(120.dp).testTag("block").chatDragSource(enabled = true) { null }.background(MaterialTheme.colorScheme.surfaceContainer))
            }
        }
        fun fill() = compose.onNodeWithTag("block").captureToImage().toPixelMap().let { it[it.width / 2, it.height / 2].luminance() }
        assertTrue(fill() > .5f)
        compose.runOnIdle { dark = true }
        compose.waitForIdle()
        assertTrue("the fill follows the theme", fill() < .5f)
    }
}
