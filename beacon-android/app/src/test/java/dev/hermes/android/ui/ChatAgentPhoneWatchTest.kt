package dev.hermes.android.ui

import dev.hermes.android.agentphone.AgentPhoneActivity
import dev.hermes.android.core.Scope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * R2 #244, the owner's words: "You can't watch Beacon's phone from the chat that is using it." A running `agent_phone` row shows
 * Watch, and what it opens is the live view, watching, for that chat. Afterwards the same slot reads "What it did" and opens the
 * activity list, so the owner has a route from the chat to what the agent did on their phone.
 */
class ChatAgentPhoneWatchTest {
    private val chat = Scope("https://beacon.example.com", "owner-1", "default", "session-9")
    private val app = generateSequence(File("").absoluteFile) { it.parentFile }
        .first { File(it, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").isFile }
    private val chatScreen by lazy { File(app, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText().replace("\r\n", "\n") }

    @Test fun aRunningAgentPhoneRowShowsWatchAndAFinishedOneShowsWhatItDid() {
        assertEquals(AgentPhoneChip.Watch, agentPhoneChip("agent_phone", running = true))
        assertEquals(AgentPhoneChip.Did, agentPhoneChip("agent_phone", running = false))
        assertNull("another tool has no chip", agentPhoneChip("web_search", running = true))
        assertNull(agentPhoneChip("tool_call", running = false))
    }

    @Test fun theTwoChipsOpenTheDifferentlyPlacedScreens() {
        // Watch is the live view for this chat; What it did is the activity list itself, which needs no chat and takes no control.
        val watch = chatScreen.substringAfter("AgentPhoneChip.Watch ->").substringBefore("AgentPhoneChip.Did ->")
        val did = chatScreen.substringAfter("AgentPhoneChip.Did ->").substringBefore("null -> Unit")
        assertTrue(watch, watch.contains("AgentPhoneLiveView.intent(chip, scope)"))
        assertTrue(did, did.contains("AgentPhoneLogActivity.intent(chip, null)"))
        assertTrue("each chip says what it is", watch.contains("uiText(\"Watch\")") && did.contains("uiText(\"What it did\")"))
        assertEquals("one click each", 1, Regex("testTag\\(\"tool-card-watch\"\\)").findAll(chatScreen).count())
        assertEquals(1, Regex("testTag\\(\"tool-card-what\"\\)").findAll(chatScreen).count())
    }

    @Test fun watchOpensTheLiveViewWatchingForThatChat() {
        val extras = AgentPhoneLiveView.watchExtras(chat)
        assertEquals("session-9", extras[AgentPhoneActivity.EXTRA_CONVERSATION])
        assertEquals(chat.key, extras[AgentPhoneActivity.EXTRA_SCOPE])
        // Watch never takes control: the control extra is what opens the phone to the owner's finger.
        assertEquals(setOf(AgentPhoneActivity.EXTRA_CONVERSATION, AgentPhoneActivity.EXTRA_SCOPE), extras.keys)
    }

    @Test fun watchFromAChatWithNoSessionStillWatches() {
        val extras = AgentPhoneLiveView.watchExtras(null)
        assertNull(extras[AgentPhoneActivity.EXTRA_CONVERSATION])
        assertNull(extras[AgentPhoneActivity.EXTRA_SCOPE])
        assertFalse(AgentPhoneActivity.EXTRA_CONTROL in extras.keys)
    }

    @Test fun settingsWatchesThePhoneProfileAndOnlyReusesItsConversation() {
        val viewer = chat.copy(profile = "second", session = "")
        val otherProfile = AgentPhoneLiveView.watchExtras(chat, viewer)
        assertEquals("second", otherProfile[AgentPhoneActivity.EXTRA_PROFILE])
        assertEquals(viewer.key, otherProfile[AgentPhoneActivity.EXTRA_SCOPE])
        assertNull(otherProfile[AgentPhoneActivity.EXTRA_CONVERSATION])

        val sameProfile = viewer.session("same-profile-chat")
        val extras = AgentPhoneLiveView.watchExtras(sameProfile, viewer)
        assertEquals(sameProfile.session, extras[AgentPhoneActivity.EXTRA_CONVERSATION])
        assertEquals(sameProfile.key, extras[AgentPhoneActivity.EXTRA_SCOPE])
    }
}
