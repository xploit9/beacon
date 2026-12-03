package dev.hermes.android

import dev.hermes.android.core.*
import dev.hermes.android.ui.placeKeptReplies
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * qafix-a row 3 (NativeExperienceUiTest backgroundCompletedTurnSettlesOnResumeBeforeQueuedSend): Hermes saves a turn's messages before it emits
 * message.complete (tui_gateway/prompt_turn.py: _invoke_agent, _absorb_turn_result, then _emit("message.complete")), so a history read can hold the
 * final reply before its whole `done` frame is handled. Only when the end rendered its own read of the saved chat (Root msg_466d68da0de1) does a kept
 * copy take the saved final's place; contended or failed, the copy stays drawn. Synthetic ids only.
 */
class KeptFinalPlaceTest {
    private fun row(id: Long, role: String, text: String) = json("row_id" to id, "role" to role, "content" to text)
    private val call = json("id" to "call-1", "type" to "function", "function" to json("name" to "search", "arguments" to "{}"))
    private val earlier = listOf(row(3, "user", "First prompt"), row(30, "assistant", "Completed while backgrounded"), row(4, "user", "Queued follow-up"))
    private fun chat(rows: List<JSONObject>) = ChatState(sessionId = "chat", streamId = "runtime-1", status = "Working",
        raw = json("session_id" to "chat", "messages" to JSONArray(rows), "_display_submission_id" to "sub-follow"),
        messages = rows.mapIndexed { i, r -> Message.from(r, i, "chat") },
        queued = listOf(QueuedMessage("Queued follow-up", id = "sub-follow", submissionId = "sub-follow", state = "sent", rowId = "4")))
    private fun done(state: ChatState, text: String) = requireNotNull(liveAfterEvent(state, "done", json("text" to text), false, LiveAssistantBoundary()))
    /** The end's own read of the saved chat, rendered (a `state_saved` merge stands in for renderSession). */
    private fun read(state: ChatState, rows: List<JSONObject>) =
        requireNotNull(liveAfterEvent(state, "state_saved", json("session" to json("session_id" to "chat", "messages" to JSONArray(rows))), false, LiveAssistantBoundary()))
    private fun release(state: ChatState, rendered: Boolean) =
        releaseTerminalChat(state, "runtime-1", replyConfirmed = false, terminalStatus = "", submission = "sub-follow", savedChatRead = rendered)
    private fun kept(state: ChatState) = state.raw.rows(UNCONFIRMED_REPLIES).map { it.string("text") }
    /** What the chat draws: its rows with the kept copies placed among them, as ChatScreen does. */
    private fun drawn(state: ChatState): List<String> = placeKeptReplies(state.messages, state.raw.rows(UNCONFIRMED_REPLIES).mapIndexed { i, r ->
        Message.from(r, i, "chat") to keptTurnPrompt(r, state.raw.rows("messages")).takeIf { r.string("_history_row_id").isBlank() }.orEmpty()
    }).map { it.text }

    @Test fun aWholeFinalReplyTheEndsOwnReadHoldsIsNotKeptAgain() {
        val rows = earlier + row(40, "assistant", "Queued follow-up completed")
        val ended = release(read(done(chat(rows), "Queued follow-up completed"), rows), rendered = true)
        assertEquals("the saved row is the reply; no second copy is kept", emptyList<String>(), kept(ended))
        assertEquals(1, drawn(ended).count { it == "Queued follow-up completed" })
        // The same rows without the end's own render keep the copy (bef89ca0's behaviour): the flag decides, not the read.
        assertEquals(listOf("Queued follow-up completed"), kept(release(read(done(chat(rows), "Queued follow-up completed"), rows), rendered = false)))
    }

    /** Contended: other renders landed during the end's reads, so it did not render its own; the copy keeps its place and stays drawn. */
    @Test fun onAContendedEndTheCopyStaysDrawn() {
        val rows = earlier + row(40, "assistant", "Queued follow-up completed")
        val ended = release(done(chat(rows), "Queued follow-up completed"), rendered = false)
        assertEquals(listOf("Queued follow-up completed"), kept(ended))
        assertTrue("drawn", drawn(ended).count { it == "Queued follow-up completed" } >= 1)
    }

    /** Failed read: the end's read threw, so the phone still holds rows from before the save; the copy stays drawn, never hidden. */
    @Test fun afterAFailedEndReadTheCopyStaysDrawn() {
        val ended = release(done(chat(earlier), "Queued follow-up completed"), rendered = false)
        assertEquals(listOf("Queued follow-up completed"), kept(ended))
        assertEquals(1, drawn(ended).count { it == "Queued follow-up completed" })
    }

    /** The end's read came before Hermes saved the final answer: the turn's rows end in a tool step, so the copy stays until its own row is saved. */
    @Test fun aWholeFinalReplyAfterAnEarlierSavedSegmentStaysKeptUntilItsOwnRowIsSaved() {
        val rows = earlier + row(40, "assistant", "Looking into it").put("tool_calls", JSONArray().put(call)) +
            json("row_id" to 41, "role" to "tool", "content" to "synthetic result", "tool_call_id" to "call-1")
        val ended = release(read(done(chat(rows), "Queued follow-up completed"), rows), rendered = true)
        assertEquals(listOf("Queued follow-up completed"), kept(ended))
        val merged = mergeChatProjection(ended.raw, json("session_id" to "chat", "messages" to JSONArray(rows + row(42, "assistant", "Queued follow-up completed"))))
        assertTrue("its own saved row retires it", merged.rows(UNCONFIRMED_REPLIES).isEmpty())
    }

    /**
     * Root's steer condition, as Hermes saves a steer: a standalone user row (display_kind "steer") after the newest tool result
     * (agent/agent_runtime_helpers.py apply_pending_steer_to_tool_results, agent/prompt_builder.py steer_user_row). The turn goes on after it,
     * so the words after the steer keep their own place and are not retired as already saved.
     */
    @Test fun wordsAfterASteerKeepTheirOwnPlace() {
        val rows = earlier + row(40, "assistant", "Looking into it").put("tool_calls", JSONArray().put(call)) +
            json("row_id" to 41, "role" to "tool", "content" to "synthetic result", "tool_call_id" to "call-1") +
            json("row_id" to 42, "role" to "user", "content" to "Synthetic steer", "display_kind" to "steer")
        val ended = release(read(done(chat(rows), "Answer after the steer"), rows), rendered = true)
        assertEquals(listOf("Answer after the steer"), kept(ended))
        assertEquals(2, ended.raw.rows(UNCONFIRMED_REPLIES).single().optInt("_segment"))
    }

    /**
     * A steer that found no tool result is delivered as the next turn's own prompt (tui_gateway/prompt_turn.py _run_post_turn_followups). Its words,
     * streamed or whole, reach a phone that still holds only the earlier turn, ending in its answer. The end's own read then holds the steer's prompt
     * and answer: the words are drawn from that saved row, and the copy is never retired as the earlier answer (a second copy, never a hidden one).
     */
    @Test fun aLeftoverSteerTurnsWordsAreNeverRetiredAsTheEarlierAnswer() {
        val stale = earlier + row(40, "assistant", "Queued follow-up completed")
        val fresh = stale + row(50, "user", "Synthetic leftover steer") + row(51, "assistant", "Answer to the steer")
        val streamed = requireNotNull(liveAfterEvent(chat(stale), "token", json("text" to "Answer to the steer"), false, LiveAssistantBoundary()))
        for (ending in listOf(done(streamed, "Answer to the steer"), done(chat(stale), "Answer to the steer"))) {
            val ended = release(read(ending, fresh), rendered = true)
            assertEquals("drawn from its saved row", listOf("51"), ended.messages.filter { it.text == "Answer to the steer" }.map { it.id })
            assertEquals("the copy stays", listOf("Answer to the steer"), kept(ended))
        }
    }
}
