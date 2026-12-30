package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.core.messageContentText
import dev.hermes.android.core.promptWire
import dev.hermes.android.core.savedRowContent
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AskBeaconTest {
    @Test fun thinkingCommandIsExplicitAndOtherQuestionsGoToChat() {
        assertEquals("show_thinking" to false, askBeaconSetting("turn off show thinking"))
        assertEquals("show_thinking" to false, askBeaconSetting("turning off show thinking"))
        assertEquals("show_thinking" to false, askBeaconSetting("please stop showing thinking"))
        assertEquals("show_thinking" to false, askBeaconSetting("disabling show thinking"))
        assertEquals("show_thinking" to false, askBeaconSetting("stopping thinking"))
        assertEquals("show_thinking" to true, askBeaconSetting("Turn thinking on"))
        assertEquals("show_thinking" to true, askBeaconSetting("show thinking"))
        assertNull("without an owner the request opens the assistant", askBeaconSetting("turn off show thinking", hasOwner = false))
        assertNull(askBeaconSetting("Why are calls amber?"))
        assertNull(askBeaconSetting("Why turn off thinking?"))
    }

    @Test fun aQuestionCarriesWhatSettingsShowsAmberAndNoAccount() {
        val status = askBeaconStatus(SettingsSnapshot(connected = true, account = "owner${'@'}example.com", voiceProviderId = "gemini", voiceKeySaved = false))
        assertTrue(status, "Connection: Connected" in status)
        assertTrue(status, "Voice & calls: Add key (amber)" in status)
        assertFalse(status, "example.com" in status)
        assertEquals("Why are calls amber?\n\nBeacon status on this phone:\n$status", askBeaconWire("Why are calls amber?", status))
        assertEquals("", askBeaconWire("/status", status))
        assertEquals("", askBeaconWire("Why are calls amber?", ""))
    }

    @Test fun theChatShowsTheQuestionOnlyAlsoFromSavedHistory() {
        val question = "Why are calls amber?"
        val wire = askBeaconWire(question, "Voice & calls: Add key (amber)")
        // Hermes keeps what it was sent: the saved row is the whole wire, under either field name.
        for (field in listOf("content", "text")) {
            val row = JSONObject().put("row_id", 7).put("role", "user").put(field, wire)
            assertEquals(question, Message.from(row, 0).text)
        }
        assertEquals("a reply that quotes it stays whole", wire, Message.from(JSONObject().put("role", "assistant").put("content", wire), 0).text)
    }

    @Test fun tryAgainSendsTheStateOfNowWithTheQuestionUnlessItWasEdited() {
        val question = "Why are calls amber?"
        val wire = askBeaconWire(question, "Voice & calls: Add key (amber)")
        fun saved(content: String) = messageContentText("user", savedRowContent(JSONObject().put("role", "user").put("content", content)))
        val now = "Voice & calls: Key saved"
        assertEquals(askBeaconWire(question, now), promptWire(saved(wire), question, now))
        assertEquals("with no state to give, the saved one", wire, promptWire(saved(wire), question))
        assertEquals("", promptWire(saved(wire), "Why are calls red?", now))
        assertEquals("", promptWire(saved(question), question, now))
    }

    @Test fun whatHermesMergedInAfterTheStateStaysInTheBubble() {
        val first = askBeaconWire("Why are calls amber?", "Connection: Connected\nVoice & calls: Add key (amber)")
        val second = askBeaconWire("And notifications?", "Notifications: Off (amber)")
        fun shown(content: String) = Message.from(JSONObject().put("row_id", 7).put("role", "user").put("content", content), 0).text
        assertEquals("Why are calls amber?\n\nAnd one more thing", shown("$first\n\nAnd one more thing"))
        assertEquals("Why are calls amber?\n\nAnd notifications?", shown("$first\n\n$second"))
        assertEquals("$first\n\nAnd one more thing", promptWire("$first\n\nAnd one more thing", "Why are calls amber?\n\nAnd one more thing"))
        // The state of now stands once, at the first question; what was merged in stays without its old state.
        assertEquals("${askBeaconWire("Why are calls amber?", "Now")}\n\nAnd notifications?", promptWire("$first\n\n$second", "Why are calls amber?\n\nAnd notifications?", "Now"))
    }

    @Test fun historyLinesAndSearchHitsNeverShowTheState() {
        val question = "Why are calls amber?"
        // Hermes' list preview is one line cut at 60 characters; a search snippet keeps the lines and may be cut anywhere.
        for (line in listOf(
            "$question  Beacon status on this phone: Connection: Conn...",
            "$question  Beacon status on th...",
            "$question\n\nBeacon status on this phone:\nConnection: Connected",
            "$question\n\nBeacon sta",
        )) assertEquals(line, question, chatPreviewText(line))
        assertEquals("Is the Beacon status on this phone: wrong?", chatPreviewText("Is the Beacon status on this phone: wrong?"))
    }

    @Test fun queryAppendsWithoutReplacingOrDuplicatingTheDraft() {
        assertEquals("Existing draft\n\nWhy are calls amber?", askBeaconDraft("Existing draft", "Why are calls amber?"))
        assertEquals("Existing draft\n\nWhy are calls amber?", askBeaconDraft("Existing draft\n\nWhy are calls amber?", "Why are calls amber?"))
        assertEquals("question", askBeaconDraft("", " question "))
    }
}
