package dev.hermes.android.voice

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** The verified retire a prepared call uses when it fails before it became active: an empty chat goes, one with words stays. */
class FreshConversationRetireTest {
    private fun row(messages: Int, hidden: Boolean) = JSONObject().put("message_count", messages).put("hidden", hidden)

    @Test fun aFailedStartRetiresTheEmptyChatItPrepared() {
        assertTrue(freshConversationCanBeRetired(row(0, hidden = false), mustStayHidden = false))
    }

    @Test fun aCallThatBecameActiveKeepsTheChatWithItsWords() {
        assertFalse(freshConversationCanBeRetired(row(2, hidden = false), mustStayHidden = false))
    }

    @Test fun theViewerStillOnlyRetiresTheChatItLeftHidden() {
        assertFalse(freshConversationCanBeRetired(row(0, hidden = false), mustStayHidden = true))
        assertTrue(freshConversationCanBeRetired(row(0, hidden = true), mustStayHidden = true))
    }
}
