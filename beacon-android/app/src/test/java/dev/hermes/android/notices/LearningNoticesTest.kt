package dev.hermes.android.notices

import dev.hermes.android.ChatState
import dev.hermes.android.learningNoticeLine
import dev.hermes.android.learningWarning
import dev.hermes.android.releaseTerminalChat
import dev.hermes.android.revealLearning
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LearningNoticesTest {
    private val line = "Self-improvement review: Skill 'email-operations' patched (SKILL.md)"
    private val sent = "💾 $line"

    @Test fun hermesLearningLineKeepsItsWordsWithoutTheEmojiTheStatusRowDraws() {
        assertEquals(line, learningNoticeLine(sent))
        assertEquals("Self-improvement review: Memory updated", learningNoticeLine("💾 Self-improvement review: Memory updated"))
        assertNull("An ordinary warning stays a warning", learningNoticeLine("Retrying with another model."))
        assertNull(learningNoticeLine(""))
    }

    @Test fun aLearningNoticeWaitsWhileTheReplyStreamsAndShowsOnceWhenItSettles() {
        val holding = ChatState(sessionId = "chat-a", streamId = "runtime-a").learningWarning("chat-a", "chat-a", sent)!!
        assertEquals("Streaming text keeps its own status row", "", holding.status)
        assertEquals(line, holding.heldLearning)

        val settled = releaseTerminalChat(holding, "runtime-a", replyConfirmed = true, terminalStatus = "")
        assertEquals(line, settled.status)
        assertEquals("", settled.streamId)
        assertEquals("", settled.heldLearning)
        assertEquals(listOf(line), settled.shownLearning)
    }

    @Test fun theSameNoticeTwiceShowsOnce() {
        val first = ChatState(sessionId = "chat-a").learningWarning("chat-a", "chat-a", sent)!!
        assertEquals(line, first.status)
        val second = first.learningWarning("chat-a", "chat-a", sent)!!
        assertEquals(line, second.status)
        assertEquals(listOf(line), second.shownLearning)
        assertEquals("No second line is added", first, second)
    }

    @Test fun aNoticeForAnotherChatDoesNotAppearInThisOne() {
        val chat = ChatState(sessionId = "chat-a", streamId = "runtime-a")
        val other = chat.learningWarning("chat-b", "chat-a", sent)!!
        assertEquals(chat, other)
        assertEquals("", other.status)
        assertEquals("", other.heldLearning)
    }

    @Test fun aRepeatedHeldNoticeIsNotShownAgainAfterItSettles() {
        val holding = ChatState(sessionId = "chat-a", streamId = "runtime-a").learningWarning("chat-a", "chat-a", sent)!!
        val settled = releaseTerminalChat(holding, "runtime-a", replyConfirmed = true, terminalStatus = "")
        val cleared = settled.copy(status = "")
        val repeated = cleared.learningWarning("chat-a", "chat-a", sent)!!
        assertEquals(line, settled.status)
        assertEquals("", repeated.status)
        assertTrue("Only the shown copy is kept", repeated.shownLearning == listOf(line))
    }
}
