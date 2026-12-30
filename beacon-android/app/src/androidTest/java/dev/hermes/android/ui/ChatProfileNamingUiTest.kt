package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconTheme
import dev.hermes.android.data.currentAssistantName
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallTranscript
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The chat/call naming surfaces follow the chat's profile name, while the assistant's own profile keeps its name. */
@RunWith(AndroidJUnit4::class)
class ChatProfileNamingUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun withGlobalAssistantName(name: String, block: () -> Unit) {
        val previous = currentAssistantName
        currentAssistantName = name
        try { block() } finally { currentAssistantName = previous }
    }

    private fun captureShot(name: String) {
        compose.waitForIdle()
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        Thread.sleep(500)
        val directory = File(compose.activity.filesDir, "native-experience/chat-profile-naming").apply { mkdirs() }
        val bitmap = requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
        File(directory, "$name.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    @Test fun aCallTranscriptRowDefaultsToTheChatLocalName() = withGlobalAssistantName("Beacon") {
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                CompositionLocalProvider(LocalAssistantName provides "Academic") {
                    CallTranscriptRow("call-1", listOf(CallTranscript("call-1:assistant:1", "assistant", "Synthetic reply")), state = "completed")
                }
            } }
        }
        compose.onNodeWithTag("call-row-toggle:call-1").performClick()
        compose.onNodeWithText("Academic").assertExists()
        compose.onNodeWithText("Beacon").assertDoesNotExist()
        captureShot("call-transcript-local-name")
    }

    @Test fun liveCallCaptionsUseTheChatLocalName() = withGlobalAssistantName("Beacon") {
        val call = CallState(active = true, state = "speaking", callId = "caps", transcripts = listOf(
            CallTranscript("caps:assistant:1", "assistant", "Synthetic reply"),
        ))
        compose.setContent {
            NativeLocalization("en") { BeaconTheme(dark = true) {
                CompositionLocalProvider(LocalAssistantName provides "Academic") {
                    Box(Modifier.requiredSize(360.dp, 800.dp)) { LiveCallCaptions(call, compact = true) }
                }
            } }
        }
        compose.onNodeWithText("Academic").assertExists()
        compose.onNodeWithText("Beacon").assertDoesNotExist()
        captureShot("live-call-captions-local-name")
    }
}
