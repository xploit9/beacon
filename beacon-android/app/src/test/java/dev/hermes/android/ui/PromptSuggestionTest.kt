package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.core.Scope
import dev.hermes.android.data.NativePromptSuggestion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptSuggestionTest {
    private val scope = Scope("https://beacon.example", "owner", "default", "")
    private val suggestion = NativePromptSuggestion(scope, "chat-a", "runtime-a", "Add Sofia to the invite?", "turn-a")

    private fun shown(
        text: String = "",
        hasQuote: Boolean = false,
        hasFiles: Boolean = false,
        readOnly: Boolean = false,
        replyRunning: Boolean = false,
        hasWaitingRow: Boolean = false,
        hasCard: Boolean = false,
        newestRowIsReply: Boolean = true,
        candidate: NativePromptSuggestion? = suggestion,
    ) = shownPromptSuggestion(
        suggestion = candidate, scope = scope, storedSessionId = "chat-a", runtimeSessionId = "runtime-a",
        draftText = text, hasQuote = hasQuote, hasFiles = hasFiles, readOnly = readOnly,
        replyRunning = replyRunning, hasWaitingRow = hasWaitingRow, hasCard = hasCard, newestRowIsReply = newestRowIsReply,
    )

    @Test fun theGuessIsShownOnlyInTheEmptyBoundIdleChatAfterAReply() {
        assertEquals("Add Sofia to the invite?", shown())
        assertNull("typing hides it", shown(text = "A"))
        assertNull("a quote hides it", shown(hasQuote = true))
        assertNull("attachments hide it", shown(hasFiles = true))
        assertNull("a read-only chat has no guess", shown(readOnly = true))
        assertNull("a running reply hides it", shown(replyRunning = true))
        assertNull("a waiting row hides it", shown(hasWaitingRow = true))
        assertNull("a card hides it", shown(hasCard = true))
        assertNull("the newest row must be a reply", shown(newestRowIsReply = false))
        assertNull("another chat never shows it", shown(candidate = suggestion.copy(storedSessionId = "chat-b")))
        assertNull("another profile never shows it", shown(candidate = suggestion.copy(scope = scope.copy(profile = "work"))))
        assertNull("another runtime never shows it", shown(candidate = suggestion.copy(runtimeSessionId = "runtime-b")))
        assertNull("a blank guess is no guess", shown(candidate = suggestion.copy(text = "  ")))
    }

    @Test fun theNewestVisibleRowIsAReplyOnlyWhenItIsARegularAssistantAnswer() {
        assertTrue(newestMessageIsReply(listOf(Message("1", "user", "Question"), Message("2", "assistant", "Answer"))))
        assertFalse(newestMessageIsReply(listOf(Message("1", "assistant", "Old"), Message("2", "user", "Question"))))
        assertTrue(newestMessageIsReply(listOf(Message("1", "assistant", "Answer"), Message("2", "assistant", "Hidden", displayKind = "hidden"))))
        assertFalse(newestMessageIsReply(listOf(Message("1", "assistant", "Tool row", displayKind = "tool"))))
        assertFalse(newestMessageIsReply(listOf(Message("1", "assistant", "Automatic", automatic = true))))
        assertFalse(newestMessageIsReply(listOf(Message("1", "assistant", " "))))
        assertFalse(newestMessageIsReply(emptyList()))
    }

    @Test fun thePairShowsOnlyWhenTheGuessFitsTheBox() {
        assertEquals(PromptSuggestionOffer.None, promptSuggestionOffer(null, true))
        assertEquals(PromptSuggestionOffer.Pair, promptSuggestionOffer("Book the table?", true))
        assertEquals(PromptSuggestionOffer.EditOnly, promptSuggestionOffer("Book the table?", false))
        assertEquals("a command runs only the way a typed one does", PromptSuggestionOffer.EditOnly, promptSuggestionOffer("/compress", true))
    }

    @Test fun aTapInTheFirstSevenTenthsDoesWhatStoodThereBefore() {
        assertTrue(promptSuggestionTapSettles(1000L, 1000L))
        assertTrue(promptSuggestionTapSettles(1000L, 1699L))
        assertFalse(promptSuggestionTapSettles(1000L, 1700L))
        assertFalse(promptSuggestionTapSettles(1000L, 2600L))
    }

    /** Without its entrance (motion off, or back after a lost line) the buttons stand at once, and the moments count from then; after typed words or a fold no call stood there. */
    @Test fun theFirstMomentsCountFromWhenTheButtonsStand() {
        assertEquals(5000L, PromptSuggestionFrameState("k", firstArrival = false, replacesWords = false, now = 5000L).readyAtMs)
        assertFalse(promptSuggestionTapSettles(PromptSuggestionFrameState("k", firstArrival = false, replacesWords = true, now = 5000L).readyAtMs, 5000L))
        assertTrue("not standing yet", promptSuggestionTapSettles(PromptSuggestionFrameState("k", firstArrival = true, replacesWords = true, now = 5000L).readyAtMs, 5000L))
    }

    @Test fun aGuessIsSentOncePerSuggestionKey() {
        val guard = PromptSuggestionSendGuard()
        assertTrue(guard.take("turn-a"))
        assertFalse("a double tap sends once", guard.take("turn-a"))
        assertTrue("the next reply's guess can be sent", guard.take("turn-b"))
        assertFalse(guard.take("turn-b"))
    }
}
