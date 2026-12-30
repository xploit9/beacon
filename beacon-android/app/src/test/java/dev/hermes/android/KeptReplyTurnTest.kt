package dev.hermes.android

import dev.hermes.android.ui.placeKeptReplies
import dev.hermes.android.core.*
import dev.hermes.android.ui.messageTimeLabel
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONArray

/** A streamed reply Beacon keeps because it could not prove its turn belongs to that turn alone (review N1). Synthetic ids only. */
class KeptReplyTurnTest {
    @Test fun noKeptRepliesLeavesTheTranscriptUntouched() {
        val shown = listOf(user(10, "First"), assistant(11, "Reply"))
        assertSame(shown, placeKeptReplies(shown, emptyList()))
    }

    @Test fun liveAndKeptToolsUseTheSameWordBoundariesEvenAfterAnOlderToolCompletes() {
        val first = json("tool_call_id" to "first", "name" to "read_file")
        val second = json("tool_call_id" to "second", "name" to "write_file")
        var chat = ChatState(sessionId = "chat", streamId = "runtime-1")
        fun event(type: String, data: org.json.JSONObject, closed: Boolean = false) {
            chat = requireNotNull(liveAfterEvent(chat, type, data, closed, LiveAssistantBoundary(), clock = { 0L }))
        }
        fun places() = toolsByWord(chat.liveTools, chat.liveSealed.size - if (chat.liveText.isBlank()) 1 else 0)
            .mapValues { (_, tools) -> tools.map(::toolIdentity) }
        event("token", json("text" to "Before"))
        event("tool", first)
        assertEquals(mapOf(0 to listOf("first")), places())
        event("tool", first.copy().put("tool_call_id", "another-first"))
        event("tool_complete", first.copy().put("result", "Read"))
        event("token", json("text" to "Between"), closed = true)
        event("tool", second)
        assertEquals(mapOf(0 to listOf("first", "another-first"), 1 to listOf("second")), places())
        event("token", json("text" to "After"), closed = true)
        val kept = retainUnconfirmedReply(chat).raw.rows(UNCONFIRMED_REPLIES)
        assertEquals(listOf("Before", "Between", "After"), kept.map { it.string("text") })
        assertEquals(listOf(listOf("first", "another-first"), listOf("second"), emptyList()), kept.map { it.rows("live_tools").map(::toolIdentity) })
        assertEquals(mapOf(0 to listOf("first", "another-first"), 1 to listOf("second")), places())
    }

    @Test fun onlyAQuestionAfterTheEndedTurnsSavedAnswerCanPromptAFollow() {
        val first = row(10, "user", "First question")
        val final = row(11, "assistant", "First answer")
        val next = row(12, "user", "Next question")
        assertTrue(nextPromptAfterTurn(listOf(first, final, next), "11", ""))
        assertTrue(nextPromptAfterTurn(listOf(first, final, next), "", "10"))
        assertFalse(nextPromptAfterTurn(listOf(first, final), "11", "10"))
        assertFalse(nextPromptAfterTurn(listOf(first, next), "", "10"))
        assertTrue("a stopped turn has no answer to wait for", nextPromptAfterTurn(listOf(first, next), "", "10", cut = true))
        assertFalse("nothing was asked after the stop", nextPromptAfterTurn(listOf(first), "", "10", cut = true))
        val steer = row(13, "user", "Not a new question").put("display_kind", "steer")
        assertFalse(nextPromptAfterTurn(listOf(first, final, steer), "11", "10"))
    }

    @Test fun aStoppedTurnCanBeFollowedAfterItsProvedFinalRowDisappears() {
        val first = row(10, "user", "First question")
        val next = row(12, "user", "Next question")
        assertTrue(nextPromptAfterTurn(listOf(first, next), "11", "10", cut = true))
        assertFalse(nextPromptAfterTurn(listOf(first, next), "11", "10"))
        assertFalse(nextPromptAfterTurn(listOf(first, next), "11", "9", cut = true))
        assertFalse(nextPromptAfterTurn(listOf(first, next), "11", "12", cut = true))
        assertFalse(nextPromptAfterTurn(listOf(first.put("display_kind", "steer"), next), "11", "10", cut = true))
    }

    @Test fun aSuccessorRetryIsKeyedToTheLastUnansweredRowNotItsWords() {
        val old = row(10, "user", "Same question")
        val reply = row(11, "assistant", "First answer")
        val next = row(12, "user", "Same question")
        val rows = listOf(old, reply, next)
        assertEquals("12", nextUnansweredPrompt(rows))
        assertEquals("12", nextUnansweredPrompt(rows + row(13, "system", "Internal metadata")))
        assertEquals("", nextUnansweredPrompt(rows + row(13, "assistant", "Second answer")))
        assertEquals("", nextUnansweredPrompt(rows + row(13, "tool", "A tool follows the question")))
        assertEquals("14", nextUnansweredPrompt(rows + row(14, "user", "Same question")))
    }

    @Test fun anAwaitingOrDueLoopCanReadAfterAnyTerminalProof() {
        val now = 10_000L
        fun plan(status: String, due: Long, waiting: Boolean = false) = ChatPlan(loop =
            json("status" to status, "prompt" to "Say pear", "next_due_at" to due, "awaiting_response" to waiting))
        assertTrue(loopNeedsEndRead(plan("active", 11, waiting = true), now))
        assertTrue(loopNeedsEndRead(plan("active", 10), now))
        assertFalse(loopNeedsEndRead(plan("active", 11), now))
        assertFalse(loopNeedsEndRead(plan("paused", 9, waiting = true), now))
        assertFalse(loopNeedsEndRead(ChatPlan(), now))
    }

    @Test fun aKeptReplyRemembersThePromptRowItAnswers() {
        val chat = ChatState(sessionId = "chat", streamId = "runtime-1", liveText = "Streamed answer",
            messages = listOf(Message("10", "user", "First"), Message("11", "assistant", "Old"), Message("20", "user", "Second"), Message("21", "user", "Change course", displayKind = "steer")))
        val kept = retainUnconfirmedReply(chat).raw.getJSONArray("_unconfirmed_replies").getJSONObject(0)
        assertEquals("a steer is not the prompt", "20", kept.optString("_history_user_row_id"))
    }

    @Test fun aKeptReplyWithNoStableRowIdIsLeftUnbound() {
        val chat = ChatState(sessionId = "chat", streamId = "runtime-1", liveText = "Streamed answer", messages = listOf(Message("user:0", "user", "First")))
        assertEquals("", retainUnconfirmedReply(chat).raw.getJSONArray("_unconfirmed_replies").getJSONObject(0).optString("_history_user_row_id"))
    }

    @Test fun theSameWordsInALaterTurnDoNotEraseTheStoppedReplyOrItsCard() {
        val stopped = row(11, "assistant", "").put("display_kind", "hidden").put("finish_reason", "interrupted")
        val card = json("tool_id" to "call-unsaved", "name" to "terminal")
        val partial = json("id" to "unconfirmed:turn:x0", "text" to "Yes", "_segment" to 1, "_history_user_row_id" to "10",
            "live_tools" to JSONArray(listOf(card)))
        val history = listOf(row(10, "user", "Mine"), stopped, row(12, "user", "Another question"), row(13, "assistant", "Yes"))
        assertSame(partial, keptRowsNotSaved(history, listOf(partial)).single())
    }

    @Test fun anUnreadOutsidePromptDoesNotLendItsReplyToTheNextQuestion() {
        val earlier = row(10, "user", "Earlier").put("timestamp", 1_700_000_000)
        val next = row(20, "user", "Different question").put("timestamp", 1_700_000_200)
        val saved = row(21, "assistant", "Different answer").put("timestamp", 1_700_000_220)
        val chat = ChatState(sessionId = "chat", streamId = "runtime-1", liveText = "Unread question's answer", liveOrdinal = 1,
            raw = json("messages" to JSONArray(listOf(earlier)), "_outside_before_prompt" to "10", "_outside_generation" to 7))
        val kept = retainUnconfirmedReply(chat, 1_700_000_100_000L).raw.rows(UNCONFIRMED_REPLIES).single()
        val history = listOf(earlier, next, saved)
        assertEquals("position is not proof of the question", "", keptTurnPrompt(kept, history))
        assertSame(kept, keptRowsNotSaved(history, listOf(kept)).single())
        val placed = placeKeptReplies(history.mapIndexed { i, row -> Message.from(row, i, "chat") }, listOf(Message.from(kept, 0, "chat") to ""))
        assertEquals(listOf("Earlier", "Unread question's answer", "Different question", "Different answer"), placed.map { it.text })
    }

    @Test fun replayResetKeepsOldWordsButDropsTheirLiveOutsideIdentity() {
        val first = row(10, "user", "First question").put("platform_message_id", "desktop-1")
        val next = row(20, "user", "Next question").put("platform_message_id", "desktop-2")
        val before = ChatState(sessionId = "chat", streamId = "runtime", liveText = "First words", liveOrdinal = 1,
            raw = json("session_id" to "chat", "messages" to JSONArray(listOf(first)), "_outside_generation" to 7, "_outside_admission_id" to "desktop-1"))
        val after = requireNotNull(liveAfterEvent(before, "state_saved", json("replay_reset" to true, "session" to json(
            "session_id" to "chat", "active_stream_id" to "runtime", "messages" to JSONArray(listOf(first, next)))), false, LiveAssistantBoundary()))
        assertEquals("desktop-1", after.raw.rows(UNCONFIRMED_REPLIES).single().string("admission_id"))
        assertEquals("20", keptPromptRow(after))
        assertFalse(after.raw.has("_outside_generation"))
    }

    @Test fun theKeptOutsideAnswerGivesWayOnlyToThePromptWithItsAdmission() {
        val started = json("turn_admission_id" to "desktop-turn", "turn_generation" to 7, "turn_authority_epoch" to 1)
        val earlier = row(10, "user", "Same question")
        val chat = ChatState(sessionId = "chat", streamId = "runtime-1", liveText = "Same answer", liveOrdinal = 1,
            raw = json("session_id" to "chat", "messages" to JSONArray(listOf(earlier)), "_outside_before_prompt" to "10",
                "_outside_generation" to started.opt("turn_generation"), "_outside_admission_id" to started.opt("turn_admission_id")))
        val kept = retainUnconfirmedReply(chat, 1_700_000_100_000L).raw.rows(UNCONFIRMED_REPLIES).single()
        val unrelated = row(30, "user", "Same question").put("platform_message_id", "another-turn")
        val unrelatedAnswer = row(31, "assistant", "Same answer")
        assertSame(kept, keptRowsNotSaved(listOf(earlier, unrelated, unrelatedAnswer), listOf(kept)).single())
        val own = row(20, "user", "Same question").put("platform_message_id", "desktop-turn")
        val history = listOf(earlier, own, row(21, "assistant", "Saved with different words"), unrelated, unrelatedAnswer)
        assertEquals("20", keptTurnPrompt(kept, history))
        assertTrue(keptRowsNotSaved(history, listOf(kept)).isEmpty())
    }

    @Test fun theWinningAwayCopyKeepsOnlyThePhoneWordsFromTheLosingCopy() {
        val older = json("session_id" to "chat", "profile" to "work", "messages" to JSONArray(listOf(row(10, "user", "Question"), row(11, "assistant", "Removed row"))))
        val finished = retainUnconfirmedReply(ChatState(sessionId = "chat", streamId = "runtime-1", raw = older, liveOrdinal = 2,
            liveText = "Tail only on the phone"), 1_700_000_100_000L).raw
        val latest = json("session_id" to "chat", "profile" to "work", "messages" to JSONArray(listOf(row(10, "user", "Question"),
            row(20, "assistant", "Saved opening"), row(30, "user", "Next question"), row(31, "assistant", "Next answer"))))
        val winner = keepPhoneOnly(finished, latest)
        assertEquals(listOf(10L, 20L, 30L, 31L), winner.rows("messages").map { it.getLong("row_id") })
        assertEquals("Tail only on the phone", winner.rows(UNCONFIRMED_REPLIES).single().getString("text"))
    }

    private fun followed(own: QueuedMessage, vararg rows: org.json.JSONObject) = ChatState(sessionId = "chat", streamId = "runtime-1", queued = listOf(own),
        raw = json("_display_submission_id" to "own", "messages" to JSONArray(rows.toList())))
    private fun row(id: Long, role: String, text: String) = json("row_id" to id, "role" to role, "text" to text)

    @Test fun aFrameOfAnotherMessageEndsOnlyASendThatIsOver() {
        val own = QueuedMessage("Mine", submissionId = "own", admissionId = "a1", rowId = "10")
        val other = json("turn_admission_id" to "a2", "turn_generation" to 7)
        val asked = row(10, "user", "Mine"); val newer = row(12, "user", "From the computer")
        assertFalse("settled is not proof of direction", ownSendOver(followed(own.copy(state = "settled", outcome = "interrupted"), asked), other))
        assertTrue("a newer question is saved after it", ownSendOver(followed(own.copy(state = "accepted"), asked, newer), other))
        assertFalse("the message before one that still waits", ownSendOver(followed(own.copy(state = "accepted", rowId = "")), other))
        assertFalse("nobody knows yet whether it arrived", ownSendOver(followed(own.copy(state = "settled", outcome = UNCONFIRMED_OUTCOME), asked), other))
        assertFalse("its own frame", ownSendOver(followed(own.copy(state = "settled", outcome = "interrupted"), asked), json("turn_admission_id" to "a1", "turn_generation" to 7)))
        assertFalse("a message taken back before it ran", ownSendOver(followed(own.copy(state = "settled", outcome = "interrupted"), asked), json("turn_admission_id" to "a2")))
    }

    @Test fun aDifferentAdmissionNeedsALaterExecutionNotJustAnotherName() {
        val own = QueuedMessage("Mine", submissionId = "own", admissionId = "a1", state = "accepted")
        val chat = followed(own).let { it.copy(raw = it.raw.put("_display_turn_generation", 7).put("_display_turn_epoch", 1)) }
        fun frame(generation: Long, epoch: Long = 1) = json("turn_admission_id" to "other", "turn_generation" to generation, "turn_authority_epoch" to epoch)
        assertFalse(ownSendOver(chat, frame(6)))
        assertFalse("another member's head", ownSendOver(chat, frame(7)))
        assertTrue(ownSendOver(chat, frame(8)))
        assertFalse("another authority epoch proves no order", ownSendOver(chat, frame(8, 2)))
    }

    @Test fun theJoinedExecutionEndsItsMemberButIdleAloneDoesNotEndAWaitingSend() {
        val own = QueuedMessage("Mine", submissionId = "own", admissionId = "a1", state = "accepted", admissionStatus = "queued")
        val waiting = followed(own)
        val started = waiting.copy(raw = waiting.raw.copy().put("_display_turn_generation", 7).put("_display_turn_epoch", 1))
        val end = json("turn_admission_id" to "batch-head", "turn_generation" to 7, "turn_authority_epoch" to 1, "outcome" to "completed")
        assertTrue(ownExecutionEnded(started, end))
        assertFalse(ownExecutionEnded(started, end.copy().put("turn_authority_epoch", 2)))
        assertFalse(ownExecutionEnded(started, json("turn_admission_id" to "a1")))
        assertFalse(ownEndedAtIdle(waiting, emptyList()))
        assertTrue(ownEndedAtIdle(started, emptyList()))
        val prompt = row(10, "user", "Joined input").put("display_metadata", json("submission_ids" to JSONArray(listOf("head", "own"))))
        assertTrue(ownEndedAtIdle(waiting, listOf(prompt, row(11, "assistant", "Answer"))))
    }

    @Test fun onlyAQuestionTheChatLacksIsReadForARunningMessage() {
        val stopped = row(11, "assistant", "").put("display_kind", "hidden").put("finish_reason", "interrupted")
        val elsewhere = followed(QueuedMessage("Other", submissionId = "x", admissionId = "a9", state = "settled"), row(10, "user", "Mine"), stopped)
        assertFalse("an outside admission does not start the phone's repeated reads", turnLacksRow(elsewhere, "a2"))
        assertFalse("held", turnLacksRow(elsewhere.copy(raw = json("messages" to JSONArray(listOf(row(10, "user", "Mine"), stopped, row(12, "user", "New"))))), "a2"))
        val own = QueuedMessage("Mine", submissionId = "own", admissionId = "a1", state = "accepted")
        assertTrue("its copy has no row yet", turnLacksRow(followed(own), "a1"))
        assertFalse("its copy has its row", turnLacksRow(followed(own.copy(rowId = "10"), row(10, "user", "Mine")), "a1"))
        assertFalse("a new chat", turnLacksRow(ChatState(sessionId = "chat"), "a2"))
    }

    private fun user(id: Long, text: String, kind: String = "") = Message("$id", "user", text, displayKind = kind)
    private fun assistant(id: Long, text: String) = Message("$id", "assistant", text)
    private fun kept(text: String) = Message("unconfirmed:$text", "assistant", text, displayKind = "unconfirmed_reply")
    private fun ids(list: List<Message>) = list.map { it.id }

    @Test fun anOlderKeptReplyStaysHiddenOnceItsTurnsSavedReplyIsInHistoryEvenAfterTheNextQuestion() {
        val shown = listOf(user(10, "First"), assistant(11, "Done."), user(30, "Second"), assistant(31, "Another answer"))
        assertEquals(ids(shown), ids(placeKeptReplies(shown, listOf(kept("Done.") to "10"))))
    }

    @Test fun anUnsavedKeptReplySitsAtTheEndOfItsOwnTurnAboveALaterQuestion() {
        val shown = listOf(user(10, "First"), assistant(11, "Part"), user(30, "Second"), assistant(31, "Answer"))
        val placed = placeKeptReplies(shown, listOf(kept("Lost reply") to "10"))
        assertEquals(listOf("10", "11", "unconfirmed:Lost reply", "30", "31"), ids(placed))
    }

    @Test fun theKeptReplyOfTheNewestTurnStaysAtTheEndAndAbovePendingQuestions() {
        val shown = listOf(user(10, "First"), assistant(11, "Part"))
        assertEquals(listOf("10", "11", "unconfirmed:Streamed"), ids(placeKeptReplies(shown, listOf(kept("Streamed") to "10"))))
        val withPending = shown + Message("queued:local", "user", "Next", displayKind = "local_input")
        assertEquals(listOf("10", "11", "unconfirmed:Streamed", "queued:local"), ids(placeKeptReplies(withPending, listOf(kept("Streamed") to "10"))))
    }

    @Test fun anOlderIdenticalReplyStillDoesNotHideANewReplyThatWasNotSaved() {
        val shown = listOf(user(10, "First"), assistant(11, "Done."), user(30, "Second"))
        assertEquals(listOf("10", "11", "30", "unconfirmed:Done."), ids(placeKeptReplies(shown, listOf(kept("Done.") to "30"))))
        val saved = shown + assistant(31, "Done.")
        assertEquals("its own turn's saved reply does hide it", ids(saved), ids(placeKeptReplies(saved, listOf(kept("Done.") to "30"))))
    }

    @Test fun aSteerDoesNotEndTheTurnItIsPartOf() {
        val shown = listOf(user(10, "First"), assistant(11, "Looking"), user(12, "Change course", "steer"), assistant(13, "The answer"))
        assertEquals(ids(shown), ids(placeKeptReplies(shown, listOf(kept("The answer") to "10"))))
    }

    @Test fun aReplyKeptByAnOlderBuildIsJudgedAgainstTheNewestTurnOnly() {
        val shown = listOf(user(10, "First"), assistant(11, "Done."), user(30, "Second"), assistant(31, "Done."))
        assertEquals(ids(shown), ids(placeKeptReplies(shown, listOf(kept("Done.") to ""))))
        val unsaved = listOf(user(10, "First"), assistant(11, "Done."), user(30, "Second"))
        assertEquals(listOf("10", "11", "30", "unconfirmed:Done."), ids(placeKeptReplies(unsaved, listOf(kept("Done.") to ""))))
    }

    @Test fun aReplyWhoseTurnIsGoneFromTheLoadedHistoryIsNotShownButAnEmptyHistoryKeepsIt() {
        val shown = listOf(user(50, "Later"), assistant(51, "Answer"))
        assertEquals(ids(shown), ids(placeKeptReplies(shown, listOf(kept("Old") to "10"))))
        assertEquals(listOf("unconfirmed:Old"), ids(placeKeptReplies(emptyList(), listOf(kept("Old") to "10"))))
    }

    @Test fun severalKeptRepliesKeepTheirOrderWithinOneTurn() {
        val shown = listOf(user(10, "First"), user(30, "Second"))
        assertEquals(listOf("10", "unconfirmed:a", "unconfirmed:b", "30"), ids(placeKeptReplies(shown, listOf(kept("a") to "10", kept("b") to "10"))))
    }

    // Owner, 29 Nov: place the reply by its turn and show only the row's own timestamp or its observed completion.
    @Test fun anUndatedKeptReplyStaysAboveANewerMessage() {
        val shown = listOf(user(10, "First").at(1_700_000_000_000L), assistant(11, "Part").at(1_700_000_020_000L),
            user(30, "Second").at(1_700_000_600_000L), assistant(31, "Answer").at(1_700_000_620_000L))
        // The row Hermes saved was dropped from a partial read, so Beacon kept it as unconfirmed-history:21 with no time (1.2.4 and earlier).
        val lost = Message("unconfirmed-history:21", "assistant", "Part", displayKind = "unconfirmed_reply")
        val placed = placeKeptReplies(shown, listOf(lost to ""))
        assertEquals("it stays with its own turn, never under the newer answer",
            listOf("10", "11", "unconfirmed-history:21", "30", "31"), ids(placed))
        val reply = placed.single { it.id == "unconfirmed-history:21" }
        assertEquals(0L, reply.recordedAt)
        assertEquals(null, messageTimeLabel(reply.recordedAt, java.util.TimeZone.getDefault(), java.util.Locale.US))
    }

    @Test fun aBoundKeptReplyWithNoClockKeepsItsPlace() {
        val shown = listOf(user(10, "First").at(1_700_000_000_000L), assistant(11, "Part").at(1_700_000_020_000L),
            user(30, "Second").at(1_700_000_600_000L), assistant(31, "Answer").at(1_700_000_620_000L))
        val placed = placeKeptReplies(shown, listOf(kept("Lost reply") to "10"))
        assertEquals(listOf("10", "11", "unconfirmed:Lost reply", "30", "31"), ids(placed))
        assertEquals(0L, placed.single { it.id == "unconfirmed:Lost reply" }.recordedAt)
    }

    @Test fun aKeptReplyRebuiltFromASavedRowWithNoTimeStaysWithThatRowNotAtTheBottom() {
        val shown = listOf(user(10, "First").at(1_700_000_000_000L), assistant(11, "Part").at(1_700_000_020_000L),
            user(30, "Second").at(1_700_000_600_000L), assistant(31, "Answer").at(1_700_000_620_000L))
        val history = Message("unconfirmed-history:21", "assistant", "Part", displayKind = "unconfirmed_reply")
        val placed = placeKeptReplies(shown, listOf(history to ""))
        assertEquals("20 is gone from this window, so its saved row sits after 11, never under 31", listOf("10", "11", "unconfirmed-history:21", "30", "31"), ids(placed))
        assertEquals(0L, placed.single { it.id == "unconfirmed-history:21" }.recordedAt)
    }

    @Test fun timedKeptRepliesKeepTodayOrder() {
        val shown = listOf(user(10, "First").at(1_700_000_000_000L), user(30, "Second").at(1_700_000_600_000L))
        val early = kept("early").at(1_700_000_100_000L)
        val late = kept("late").at(1_700_000_700_000L)
        // A copy with a time is placed by that time, exactly as before: it interleaves, it is not collected at the end.
        assertEquals(listOf("10", "unconfirmed:early", "30", "unconfirmed:late"), ids(placeKeptReplies(shown, listOf(late to "", early to ""))))
    }

    private fun Message.at(millis: Long) = copy(recordedAt = millis)

    @Test fun aRetainedReplyUsesItsObservedCompletionTime() {
        val asked = json("row_id" to 10, "role" to "user", "content" to "First", "timestamp" to 1_700_000_000.0)
        val chat = ChatState(sessionId = "chat", streamId = "runtime-1", liveText = "Streamed answer",
            raw = json("messages" to JSONArray().put(asked)))
        val kept = retainUnconfirmedReply(chat, 1_700_000_020_123L).raw.getJSONArray("_unconfirmed_replies").getJSONObject(0)
        assertEquals(1_700_000_020_123L, Message.from(kept, 0, "chat").recordedAt)
    }

    @Test fun aRetainedReplyKeepsItsOwnTimeWhenKeptAgain() {
        val asked = json("row_id" to 10, "role" to "user", "content" to "First", "timestamp" to 1_700_000_000.0)
        val first = retainUnconfirmedReply(ChatState(sessionId = "chat", streamId = "runtime-1", liveText = "Streamed answer",
            raw = json("messages" to JSONArray().put(asked))), 1_700_000_020_123L)
        val keptAt = first.raw.rows("_unconfirmed_replies").single().getLong("_observed_at")
        // A second keep of the same words, with the clock far ahead, leaves that copy's time alone.
        val again = retainUnconfirmedReply(first.copy(liveText = "Streamed answer"))
        val kept = again.raw.rows("_unconfirmed_replies").single()
        assertEquals(1, again.raw.rows("_unconfirmed_replies").size)
        assertEquals(keptAt, kept.getLong("_observed_at"))
    }

    @Test fun anUndatedReplyDoesNotBorrowTheLocalSendTime() {
        // The phone's own send is already accepted but its question is not a held row yet: the send's own boundary keeps the time.
        val chat = ChatState(sessionId = "chat", streamId = "runtime-1", liveText = "Streamed answer",
            queued = listOf(QueuedMessage("First", id = "local", submissionId = "sub-1", createdAt = 1_700_000_500_000L)),
            raw = json("_display_submission_id" to "sub-1"))
        val kept = retainUnconfirmedReply(chat).raw.rows("_unconfirmed_replies").single()
        assertEquals(0L, Message.from(kept, 0, "chat").recordedAt)
    }

    @Test fun aSavedReplyWithNoTimeKeepsItsIdentityWithoutAcquiringAClock() {
        val asked = json("row_id" to 10, "role" to "user", "content" to "First", "timestamp" to 1_700_000_000.0)
        val reply = json("row_id" to 11, "role" to "assistant", "content" to "Answer")
        val before = json("session_id" to "chat", "profile" to "default", "messages" to JSONArray().put(asked).put(reply))
        val after = mergeChatProjection(before, json("session_id" to "chat", "profile" to "default",
            "messages" to JSONArray().put(asked)))
        val kept = after.rows("_unconfirmed_replies").single()
        assertEquals("No clock was recorded for this reply", 0L, kept.optLong("timestamp"))
        assertEquals(Message.from(kept, 0, "chat").recordedAt, kept.optLong("timestamp"))
    }
}
