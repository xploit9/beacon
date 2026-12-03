package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.NativeBoardCard
import dev.hermes.android.data.NativeRefusal
import dev.hermes.android.data.chatFolderMissing
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** fix-ux: the small helpers the fixes added (no base to fail on; FixUx129Test holds the red cases). */
class FixUx129NewTest {
    // P1-5: only Hermes' own refusal of the chat's working folder reads as a missing folder.
    @Test fun onlyHermesRefusalOfTheChatsFolderReadsAsAMissingFolder() {
        assertTrue(chatFolderMissing(NativeRefusal(4001, "invalid_params", "cwd")))
        assertTrue("found through a wrapper", chatFolderMissing(IllegalStateException("read failed", NativeRefusal(4001, "invalid_params", "cwd"))))
        assertFalse(chatFolderMissing(NativeRefusal(4001, "invalid_params", "model")))
        assertFalse(chatFolderMissing(NativeRefusal(4001, "not_found", "cwd")))
        assertFalse(chatFolderMissing(NativeRefusal(4000, "invalid_params", "cwd")))
        assertFalse("no field named", chatFolderMissing(ApiFailure(4001, "invalid_params")))
    }

    // P2-1: the header says what the status line says while Hermes waits for the owner.
    @Test fun theHeaderSaysItIsWaitingForYourAnswer() {
        assertEquals("Waiting for your answer", chatHeaderSubtitle(streaming = true, hasReplyText = false, inCall = false, model = "", assistantChat = false, liveLine = "Waiting for your answer"))
        assertEquals("Waiting for your answer", chatHeaderSubtitle(streaming = true, hasReplyText = true, inCall = false, model = "", assistantChat = false, liveLine = "Waiting for your answer"))
        assertEquals("thinking…", chatHeaderSubtitle(streaming = true, hasReplyText = false, inCall = false, model = "", assistantChat = false))
        assertEquals("a finished turn never waits", "Chat and calls", chatHeaderSubtitle(streaming = false, hasReplyText = false, inCall = false, model = "", assistantChat = true, liveLine = "Waiting for your answer"))
        assertEquals("Waiting for your answer", chatHeaderLine(streaming = true, hasReplyText = false, inCall = false, model = "", assistantChat = false, project = "Travel", liveLine = "Waiting for your answer").text)
    }

    // P1-3: the folded card's line lists what the owner answered, in question order.
    @Test fun theAnsweredLineListsEachAnswer() {
        assertEquals("Mango", clarifyAnswerSummary(listOf("Question" to "Which fruit?", "Your answer" to "Mango")))
        assertEquals("Mango · Monday, Friday", clarifyAnswerSummary(listOf("Question" to "a", "Your answer" to "Mango", "Question" to "b", "Your answer" to "Monday, Friday", "Question" to "c")))
        assertNull("nothing answered", clarifyAnswerSummary(listOf("Question" to "Anything else?")))
        assertNull(clarifyAnswerSummary(null))
    }

    // P2-4: the hand-off waits the Undo time it is given (the screen passes Android's recommended time for the person's settings).
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aHandOffWaitsTheUndoTimeItIsGiven() = runTest {
        val handOff = KanbanHandOff()
        val card = NativeBoardCard("t_a", "Water the plants", "", "todo", "", 0)
        var sent = 0
        assertTrue(handOff.give(this, card, "default", undoMs = 20_000) { sent++; card.copy(assignee = "default") })
        advanceTimeBy(KANBAN_GIVE_UNDO_MS + 1); runCurrent()
        assertEquals("still inside the longer window", 0, sent)
        assertNotNull(handOff.pending)
        advanceTimeBy(15_000); runCurrent()
        assertEquals(1, sent)
        assertNull(handOff.pending)
    }
}
