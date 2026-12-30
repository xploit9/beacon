package dev.hermes.android.ui

import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.unit.TextUnit
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class MessageTextSizeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    /** 286: one slider with five steps, saved where the thumb is let go. */
    @Test fun messageTextSizeIsASliderWithFiveSteps() {
        val saved = mutableListOf<String>()
        compose.setContent { MaterialTheme { AppearanceContent("system", "default", emptyList(), {}, {}, messageTextSize = "normal", onMessageTextSize = saved::add) } }
        compose.onNodeWithTag("appearance-settings").performScrollToNode(hasTestTag("message-text-size"))
        val slider = compose.onNodeWithTag("message-text-size")
        assertEquals(ProgressBarRangeInfo(1f, 0f..4f, 3), slider.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo])
        slider.performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        compose.runOnIdle { assertEquals(listOf("xlarge"), saved) }
    }

    @Test fun bubbleTypographyScalesWithoutChangingTheOuterHeader() {
        var header = TextUnit.Unspecified
        var bubble = TextUnit.Unspecified
        var after = TextUnit.Unspecified
        compose.setContent {
            MaterialTheme {
                header = MaterialTheme.typography.bodyLarge.fontSize
                CompositionLocalProvider(LocalMessageTextScale provides 1.25f) {
                    MessageTextTypography { bubble = MaterialTheme.typography.bodyLarge.fontSize }
                }
                after = MaterialTheme.typography.bodyLarge.fontSize
            }
        }
        compose.runOnIdle { assertEquals(header * 1.25f, bubble); assertEquals(header, after) }
    }
}
