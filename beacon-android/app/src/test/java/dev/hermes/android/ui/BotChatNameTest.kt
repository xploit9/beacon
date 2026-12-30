package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class BotChatNameTest {
    private val profiles = listOf(json("name" to "beacon-qa", "display_name" to "QA Bot"), json("name" to "plain"))

    private fun source(name: String): String {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
            "Run from the Beacon app, Android project or repository root."
        }
        return File(app, "src/main/java/dev/hermes/android/ui/$name").readText().replace("\r\n", "\n")
    }

    @Test fun aBotChatSpeaksAsItsBot() {
        assertEquals("QA Bot", botChatName("beacon-qa", "bot-chat", "bot-chat", profiles))
        assertEquals("a bot without a name of its own reads as words", "Plain", botChatName("plain", "bot-chat", "bot-chat", profiles))
    }

    @Test fun everyOtherChatKeepsTheAssistantsName() {
        assertNull(botChatName(null, "bot-chat", "bot-chat", profiles))
        assertNull(botChatName("beacon-qa", "bot-chat", "other-chat", profiles))
        assertNull(botChatName("beacon-qa", "", "", profiles))
    }

    @Test fun aRegularChatAndItsHistoryCardNameTheirProfile() {
        val catalog = profiles + json("name" to "coder", "display_name" to "Academic")
        assertEquals("Academic", chatAgentName("coder", catalog, "Cypher", "default"))
        assertEquals("Field work", chatAgentName("field-work", catalog, "Cypher", "default"))
        assertEquals("Cypher", chatAgentName("default", catalog + json("name" to "default", "display_name" to "Home"), "Cypher", "default"))
    }

    @Test fun aProfileChatNamesTheMessageBoxAfterItsProfileAndKeepsTheAssistantNameForItsOwnProfile() {
        val catalog = profiles + json("name" to "coder", "display_name" to "Academic") + json("name" to "default", "display_name" to "Home")
        assertEquals("Message Academic", assistantName("Message Beacon", chatAgentName("coder", catalog, "Cypher", "default")))
        assertEquals("Message Cypher", assistantName("Message Beacon", chatAgentName("default", catalog, "Cypher", "default")))
    }

    @Test fun chatAndCallNamingSurfacesUseTheChatLocalName() {
        val chat = source("ChatScreen.kt")
        val live = source("LiveCallUi.kt")
        val row = source("CallTranscriptRow.kt")
        assertFalse("ChatScreen must not use the global assistant name", chat.contains("dev.hermes.android.data.currentAssistantName"))
        assertFalse("LiveCallUi must not use the global assistant name", live.contains("dev.hermes.android.data.currentAssistantName"))
        assertFalse("CallTranscriptRow must not default to the global assistant name", row.contains("dev.hermes.android.data.currentAssistantName"))
        assertTrue("CallTranscriptRow defaults to the chat local name", row.contains("assistantName: String = LocalAssistantName.current"))
        val pending = "Beacon is still working. Refresh the chat to check."
        assertEquals("Academic is still working. Refresh the chat to check.",
            assistantName(pending, chatAgentName("coder", profiles + json("name" to "coder", "display_name" to "Academic"), "Cypher", "default")))
    }

    @Test fun aMatchedBotUsesItsRosterTitleWhenHermesHasNoDisplayName() {
        assertEquals("Lab Partner", botChatName("plain", "bot-chat", "bot-chat", profiles, "Lab Partner"))
        assertEquals("QA Bot", botChatName("beacon-qa", "bot-chat", "bot-chat", profiles, "Roster fallback"))
        assertNull(botChatName("plain", "bot-chat", "other-chat", profiles, "Lab Partner"))
    }
}
