package dev.hermes.android.ui

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.core.json
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.chatFlow
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlinx.coroutines.runBlocking

/**
 * Item 434 (owner, 15 Dec 2026; Images #8/#9): the assistant's own chat was open headed "hi" (Hermes' auto title) with a red "H"
 * letter avatar, after a call ended; the drawer card opens the same session headed with the assistant's name and mark. The routing
 * itself is JVM-proved ([AssistantChatRoutingTest]): a call that ends on the assistant's chat lands on the Beacon tab. This is that
 * screen — the Beacon tab [BeaconActivity] draws after the call — plus the plain header the plan asks to name after the assistant
 * too if it ever draws it, and one ordinary chat titled "hi" as the control that the name is not simply painted on every chat.
 *
 * The PNGs land in the app's external files `assistant-chat`, dark, for the report's captures.
 */
class AssistantChatShotTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as BeaconApplication
    private val shots by lazy { File(requireNotNull(app.getExternalFilesDir(null)), "assistant-chat").apply { mkdirs() } }

    /** The owner's phone calls their assistant Cypher; both chats carry Hermes' auto title, so the title is never the tell. */
    private val name = "Cypher"
    private val assistantChat = "s-assistant"
    private val otherChat = "s-other"

    /** 0 is the Beacon tab after the call ended; 1 the plain tab with the same chat; 2 the plain tab with another chat. */
    private val screen = mutableStateOf(0)

    @Before fun prepare() { runBlocking { app.readTranslations("ar") } }

    private fun seed(vm: BeaconViewModel, tab: String, session: String) {
        val profile = vm.preferences.value.assistantProfile
        vm.appFlow.value = AppState(
            origin = "https://beacon.example.com", owner = "maya", profile = profile, chatProfile = profile,
            authenticated = true, connected = true, loading = false, restoringSession = false, tab = tab, showSessions = false,
            assistantSessionId = assistantChat,
            bootstrap = json("optional_features" to json("plugin" to "available")),
            sessions = listOf(
                json("id" to assistantChat, "title" to "hi", "profile" to profile, "source" to "android", "updated_at" to 1_765_000_200_000L, "message_count" to 4),
                json("id" to otherChat, "title" to "hi", "profile" to profile, "source" to "android", "updated_at" to 1_765_000_100_000L, "message_count" to 2),
            ),
        )
        vm.chatFlow.value = ChatState(
            sessionId = session,
            title = "hi",
            raw = json("model" to "gpt-5.2", "model_provider" to "openai", "message_count" to 4),
            messages = listOf("Plan a quiet weekend in Lisbon.", "Two walks, one museum, and an early dinner by the river.")
                .mapIndexed { index, text ->
                    Message.from(json("role" to if (index == 1) "assistant" else "user", "content" to text, "row_id" to index + 1), index, session)
                },
        )
    }

    private fun screenshot(): Bitmap {
        InstrumentationRegistry.getInstrumentation().uiAutomation.waitForIdle(400, 4000)
        return requireNotNull(InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()) { "No screenshot" }
    }

    /** Two frames: the second one is the state this test set, not the one it replaced. */
    private fun capture(label: String) {
        compose.waitForIdle()
        screenshot().recycle()
        Thread.sleep(300)
        compose.waitForIdle()
        val bitmap = screenshot()
        File(shots, "$label.png").outputStream().use { assertTrue("$label was not written", bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
    }

    private fun drawn(text: String) = compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()

    /** The header's own avatar: its mark is the Beacon one, and it says the assistant's name to TalkBack. */
    private fun avatarSays(): String? = compose.onAllNodesWithTag("chat-avatar", useUnmergedTree = true).fetchSemanticsNodes()
        .firstOrNull()?.config?.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull()

    @Test fun theAssistantChatIsHeadedByTheAssistantAndTheOrdinaryChatKeepsItsTitle() = withClientlessVm(compose) { vm ->
        seed(vm, tab = "Beacon", session = assistantChat)
        compose.setContent {
            CompositionLocalProvider(LocalAssistantName provides name) {
                NativeLocalization("en") {
                    BeaconTheme(dark = true, skin = "default") {
                        Box(Modifier.fillMaxSize().statusBarsPadding()) {
                            if (screen.value == 0) ChatScreen(vm, beacon = true) else ChatScreen(vm)
                        }
                    }
                }
            }
        }
        compose.waitUntil(20_000) { drawn(name) }
        // The screen the call's end lands on: the assistant's chat, under the assistant's name, with nothing left saying "hi".
        assertFalse("Hermes' auto title heads it in the Beacon tab", drawn("hi"))
        capture("after-call-beacon")

        // The fallback: the same chat drawn in the plain tab is still the assistant's, not an ordinary chat called "hi".
        compose.runOnIdle { vm.appFlow.value = vm.appFlow.value.copy(tab = "Chat"); screen.value = 1 }
        compose.waitUntil(20_000) { avatarSays() == name }
        assertEquals("the plain header marks it as the assistant's", name, avatarSays())
        assertFalse("and never heads it with Hermes' auto title", drawn("hi"))
        capture("plain-tab-assistant-chat")

        // The control: an ordinary chat keeps its own title and its own initial, so the name is not painted on every chat.
        compose.runOnIdle { seed(vm, tab = "Chat", session = otherChat); screen.value = 2 }
        compose.waitUntil(20_000) { drawn("hi") }
        assertNull("an ordinary chat carries no assistant mark", avatarSays())
        capture("plain-tab-ordinary-chat")
    }
}
