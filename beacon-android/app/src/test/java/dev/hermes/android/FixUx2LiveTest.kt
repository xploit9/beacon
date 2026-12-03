package dev.hermes.android

import dev.hermes.android.core.LiveAssistantBoundary
import dev.hermes.android.core.json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** fix-ux2 (REVIEW-FIXUX-129 #3): Hermes' "(empty)" placeholder never reaches the live bubble, checked while the turn still runs. */
class FixUx2LiveTest {
    private fun done(chat: ChatState, payload: JSONObject): ChatState {
        val next = LiveAssistantBoundary().after("done", payload)
        return requireNotNull(liveAfterEvent(chat, "done", payload, false, next))
    }

    @Test fun anEmptyPlaceholderOnCompleteLeavesTheLiveBubbleBlankWhileTheTurnRuns() {
        val after = done(ChatState(sessionId = "s", streamId = "runtime-s", status = "Working"), json("text" to "(empty)", "status" to "completed"))
        assertEquals("the turn is still on screen", "runtime-s", after.streamId)
        assertEquals("", after.liveText)
    }

    @Test fun anEmptyPlaceholderKeepsTheWordsAlreadyStreamed() {
        val after = done(ChatState(sessionId = "s", streamId = "runtime-s", status = "Responding", liveText = "Here is the plan."), json("text" to " (empty)\n", "status" to "completed"))
        assertEquals("Here is the plan.", after.liveText)
    }

    @Test fun aReplyThatOnlyMentionsThePlaceholderStays() {
        val after = done(ChatState(sessionId = "s", streamId = "runtime-s", status = "Working"), json("text" to "It was (empty) before.", "status" to "completed"))
        assertEquals("It was (empty) before.", after.liveText)
    }
}
