package dev.hermes.android

import dev.hermes.android.core.LiveAssistantBoundary
import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * CHAT-N2: a reply Hermes could not save arrives on message.complete with `unsaved` set to the storage cause
 * (agent/turn_finalizer.py:125-137) or, on the settlement frame that waits for space, with `failure_reason` `disk_full`
 * (gateway/session_settlement_recovery.py:126-136). Hermes' `warning` slot is not evidence of a lost reply: restarts, shutdowns,
 * automation and history notes fill it too, and its sentence carries paths and commands in English only.
 */
class H110UnsavedReplyTest {
    private val warning = "This reply was not saved, so resuming this session later would not bring it back. Hermes could not write to " +
        "the session history (disk). Run `hermes doctor`."

    private fun done(payload: org.json.JSONObject) = turnEventState(ChatState(sessionId = "stored", streamId = "runtime"), "done", payload,
        LiveAssistantBoundary(), LiveAssistantBoundary(), now = { 1_780_000_000_000L })

    @Test fun aSavedReplyKeepsTheChatClean() {
        val state = done(json("text" to "All good.", "status" to "completed"))
        assertTrue("a turn that saved draws no line of its own", state.learningNotes.isEmpty())
    }

    @Test fun hermesOwnWarningIsNotEvidenceThatTheReplyWasLost() {
        val state = done(json("text" to "The reply.", "status" to "completed", "warning" to warning))
        assertTrue("a restart or shutdown notice is not an unsaved reply", state.learningNotes.isEmpty())
    }

    @Test fun aFlagThatIsNeverSentDrawsNothing() {
        val state = done(json("text" to "The reply.", "status" to "completed", "unsaved" to true))
        assertTrue("Hermes sends the cause as a string, never `true`", state.learningNotes.isEmpty())
    }

    @Test fun theLineIsTheAppsOwnWordsAndNotHermesEnglish() {
        val state = done(json("text" to "The reply.", "status" to "completed", "unsaved" to "disk", "warning" to warning))
        val note = state.learningNotes.single()
        assertEquals("This reply was not saved.", note.text)
        assertEquals("unsaved", note.kind)
        assertTrue("a disk cause also says the disk is full", note.detail.optBoolean("disk"))
    }

    @Test fun theSettlementFramesDiskFullMarkSaysBothLines() {
        val state = done(json("text" to "The reply.", "status" to "completed", "failure_reason" to "disk_full"))
        val note = state.learningNotes.single()
        assertEquals("This reply was not saved.", note.text)
        assertTrue("disk_full is the disk cause", note.detail.optBoolean("disk"))
    }

    @Test fun theSameEndReadTwiceDrawsOneLineAndAnotherReplyItsOwn() {
        fun end(state: ChatState, text: String, at: Long) = turnEventState(state, "done", json("text" to text, "unsaved" to "disk"),
            LiveAssistantBoundary(), LiveAssistantBoundary(), now = { at })
        val once = end(ChatState(sessionId = "stored", streamId = "runtime"), "The reply.", 1_780_000_000_000L)
        val twice = end(once, "The reply.", 1_780_000_009_000L)
        assertEquals("a frame sent again after a reconnect", 1, twice.learningNotes.size)
        assertEquals("the next reply was not saved either", 2, end(twice, "Another reply.", 1_780_000_020_000L).learningNotes.size)
    }

    @Test fun onlyATurnThatSavedTakesTheLineAway() {
        fun next(payload: org.json.JSONObject) = turnEventState(done(json("text" to "The reply.", "unsaved" to "disk")), "done", payload,
            LiveAssistantBoundary(), LiveAssistantBoundary(), now = { 1_780_000_010_000L })
        val failed = next(json("text" to "", "status" to "error", "failure_reason" to "session_persistence_failed:disk"))
        assertEquals("this turn saved nothing, so the reply before it is still not in the history", 1, failed.learningNotes.size)
        assertTrue(next(json("text" to "Saved.", "status" to "completed")).learningNotes.isEmpty())
    }

    @Test fun anotherCauseSaysOnlyThePlainLine() {
        val state = done(json("text" to "The reply.", "status" to "completed", "unsaved" to "unknown"))
        val note = state.learningNotes.single()
        assertEquals("This reply was not saved.", note.text)
        assertFalse("only a full disk earns the second sentence", note.detail.optBoolean("disk"))
    }
}
