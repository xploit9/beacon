package dev.hermes.android

import dev.hermes.android.core.LiveAssistantBoundary
import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CHAT-N2: the line that says a reply was not saved goes when the truth does — the chat's own next turn that saved, both in the
 * chat and in the notes it keeps for the next open ([saveChatNotes] merges with what is stored, so the saved copy needs its own pass).
 */
class H110UnsavedReplyNotesTest {
    private val boundary = LiveAssistantBoundary()
    private fun turn(s: ChatState, payload: org.json.JSONObject) = turnEventState(s, "done", payload, boundary, boundary,
        now = { 1_780_000_000_000L })

    private fun lost() = turn(ChatState(sessionId = "stored", streamId = "runtime"),
        json("text" to "The reply.", "status" to "completed", "unsaved" to "disk"))

    private fun saved() = json("text" to "Saved this time.", "status" to "completed")

    @Test fun theNextTurnThatSavesDropsTheLine() {
        val back = turn(lost(), saved())
        assertTrue("the reply is in Hermes' history now, so the line is not true", back.learningNotes.isEmpty())
    }

    @Test fun everyOtherLineStaysWhenTheUnsavedOneGoes() {
        val state = lost().let { it.copy(learningNotes = it.learningNotes + LearningNote("skill:1", "Skill 'x' created", 1L, "skill")) }
        assertEquals(listOf("Skill 'x' created"), turn(state, saved()).learningNotes.map { it.text })
    }

    @Test fun theSavedCopyWithOneLessLineIsClean() {
        val notes = listOf(LearningNote("unsaved:s1", "This reply was not saved.", 5L, "unsaved"),
            LearningNote("skill:1", "Skill 'x' created", 4L, "skill"))
        assertEquals(listOf("skill:1"), withoutUnsavedNotes(notes).map { it.id })
        assertEquals(1, withoutUnsavedNotes(notes.drop(1)).size)
    }
}
