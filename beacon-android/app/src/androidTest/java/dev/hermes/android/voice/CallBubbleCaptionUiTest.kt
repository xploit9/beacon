package dev.hermes.android.voice

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test

/** Row 284 on the floating bubble: the owner's final words announce and a reply or unfinished line stays quiet. */
class CallBubbleCaptionUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Test fun theBubbleAnnouncesOnlyTheOwnersFinalLine() {
        compose.setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Column {
                    BubbleCaption(CallTranscript("b:user:1", "user", "Call Sam", final = true), "Call Sam", italic = true,
                        modifier = Modifier.testTag("bubble-user"))
                    BubbleCaption(CallTranscript("b:assistant:1", "assistant", "Calling Sam", final = true), "Calling Sam",
                        modifier = Modifier.testTag("bubble-assistant"))
                    BubbleCaption(CallTranscript("b:user:2", "user", "Call", final = false), "Call",
                        modifier = Modifier.testTag("bubble-user-partial"))
                }
            }
        }
        assertEquals(LiveRegionMode.Polite, compose.onNodeWithTag("bubble-user").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion))
        assertNull(compose.onNodeWithTag("bubble-assistant").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion))
        assertNull(compose.onNodeWithTag("bubble-user-partial").fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion))
    }
}
