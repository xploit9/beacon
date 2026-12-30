package dev.hermes.android

import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** A message typed while a reply runs (a steer) is saved by Hermes as its own user row with no submission identity. Synthetic ids only. */
class SteeredTurnTest {
    private val identity = TurnIdentity("submission-1", "admission-1")
    private val prompt = 13430L
    private val steer = 13441L
    private val reply = 13442L

    private fun rows() = listOf(
        json("row_id" to prompt, "role" to "user", "content" to "Use your search tool"),
        json("row_id" to 13435L, "role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-1"))),
        json("row_id" to 13436L, "role" to "tool", "content" to "result", "tool_call_id" to "call-1"),
        json("row_id" to steer, "role" to "user", "display_kind" to "steer", "content" to "[OUT-OF-BAND USER MESSAGE note] Only reply with the word REDIRECTED [/OUT-OF-BAND USER MESSAGE]"),
        json("row_id" to reply, "role" to "assistant", "content" to "REDIRECTED"),
    )
    private fun steeredTurn() = json("complete" to false, "submission_id" to identity.submission, "user_row_id" to prompt,
        "user_row_ids" to JSONArray(listOf(prompt, steer)), "final_assistant_row_id" to reply, "row_ids" to JSONArray(listOf(prompt, 13435L, 13436L, steer, reply)))
    private fun done(turn: JSONObject = steeredTurn()) = json("admission_id" to identity.admission, "status" to "complete", "persisted_turn" to turn)
    private fun steerCopy(text: String = "Only reply with the word REDIRECTED", at: Long = 1, state: String = "accepted") =
        QueuedMessage(text, id = "steer-$at", createdAt = at, state = state, kind = "steer")

    @Test fun aSteeredTurnsDoneEventStillProvesTheOneReply() {
        val receipt = requireNotNull(doneEventReceipt(done(), identity, "runtime-1"))
        assertTrue(replyShownInHistory(receipt, rows()))
        assertEquals("the proof lists the steer row after the prompt", listOf(prompt, steer),
            receipt.getJSONObject("_confirmed_persisted_turn").getJSONArray("user_row_ids").let { list -> (0 until list.length()).map { list.getLong(it) } })
        // The streamed copy of that reply is then dropped, never kept beside the saved one.
        val ended = releaseTerminalChat(ChatState(sessionId = "chat", streamId = "runtime-1", liveText = "REDIRECTED"), "runtime-1", replyConfirmed = replyShownInHistory(receipt, rows()), terminalStatus = "")
        assertTrue(ended.raw.optJSONArray("_unconfirmed_replies") == null || ended.raw.getJSONArray("_unconfirmed_replies").length() == 0)
    }

    @Test fun onlyAFullyListedCommittedSteeredTurnIsProof() {
        fun proof(change: (JSONObject) -> Unit) = doneEventReceipt(done(steeredTurn().also(change)), identity, "runtime-1")
        assertNull("a single user row that is not complete is a partial turn", proof { it.put("user_row_ids", JSONArray(listOf(prompt))) })
        assertNull("the list must start with the prompt", proof { it.put("user_row_ids", JSONArray(listOf(steer, prompt))) })
        assertNull("the final reply must be one of the turn's rows", proof { it.put("final_assistant_row_id", 99999L) })
        assertNull("the final reply is not a user row", proof { it.put("final_assistant_row_id", steer) })
        assertNull("no final reply, no proof", proof { it.remove("final_assistant_row_id") })
        assertNull("a user row outside the turn's rows", proof { it.put("user_row_ids", JSONArray(listOf(prompt, 777L))) })
        assertNull("another submission", proof { it.put("submission_id", "someone-else") })
        assertNull("repeated rows", proof { it.put("user_row_ids", JSONArray(listOf(prompt, steer, steer))) })
    }

    @Test fun theSteerBubblePairsWithTheSavedRowTheTurnReceiptListsAfterThePrompt() {
        val pairs = steerRowPairs(listOf(steerCopy()), listOf(prompt, steer), rows())
        assertEquals(mapOf("steer-1" to steer.toString()), pairs)
        // The paired copy is hidden behind the saved row: one bubble for the steer.
        val paired = steerCopy().copy(rowId = steer.toString(), state = "sent")
        val shown = chatTimelineMessages(rows().mapIndexed { i, row -> Message.from(row, i, "chat") }, listOf(paired))
        assertEquals("the prompt and the steer, once each", 2, shown.count { it.role == "user" })
    }

    @Test fun twoSteersPairInTheOrderTheyWereSent() {
        val second = 13450L
        val saved = rows() + json("row_id" to second, "role" to "user", "display_kind" to "steer", "content" to "Another change")
        val pairs = steerRowPairs(listOf(steerCopy("Another change", at = 2), steerCopy(at = 1)), listOf(prompt, steer, second), saved)
        assertEquals(mapOf("steer-1" to steer.toString(), "steer-2" to second.toString()), pairs)
    }

    @Test fun withoutAReceiptASteerRowIsToldByItsKindAndWordsAndPairsOnce() {
        assertEquals(mapOf("steer-1" to steer.toString()), steerRowPairs(listOf(steerCopy()), emptyList(), rows()))
        assertTrue("other words are another message", steerRowPairs(listOf(steerCopy("Something else")), emptyList(), rows()).isEmpty())
        assertTrue("a plain user row is never a steer", steerRowPairs(listOf(steerCopy("Use your search tool")), emptyList(), rows()).isEmpty())
        assertEquals("one row for one copy", 1, steerRowPairs(listOf(steerCopy(at = 1), steerCopy(at = 2)), emptyList(), rows()).size)
        val settled = steerCopy().copy(rowId = steer.toString(), state = "sent")
        assertTrue("a row that is already claimed stays claimed", steerRowPairs(listOf(settled, steerCopy(at = 2)), emptyList(), rows()).isEmpty())
        assertTrue("a plain queued message is not a steer", steerRowPairs(listOf(steerCopy().copy(kind = "queue")), listOf(prompt, steer), rows()).isEmpty())
    }

    @Test fun compressionQueuesAPlainUserRowOnlyWithoutAuthorityAndOnlyAsTheFirstFreeMatch() {
        val copy = steerCopy("Compress while queued", at = 3).copy(afterRowId = prompt.toString())
        val saved = json("row_id" to 13443, "role" to "user", "content" to copy.text)
        assertTrue("authority pairs only Hermes steer rows", steerRowPairs(listOf(copy), emptyList(), rows() + saved).isEmpty())
        assertEquals(mapOf(copy.id to "13443"), steerRowPairs(listOf(copy), emptyList(), rows() + saved, allowPlainUserRow = true))

        val stamped = saved.copy().put("row_id", 13444).put("display_metadata", json("submission_id" to "another-send"))
        assertTrue(steerRowPairs(listOf(copy), emptyList(), listOf(rows()[0], stamped), allowPlainUserRow = true).isEmpty())
        val another = json("row_id" to 13443, "role" to "user", "content" to "Someone else's message")
        val later = saved.copy().put("row_id", 13444)
        assertTrue("a different first row is never skipped", steerRowPairs(listOf(copy), emptyList(), listOf(rows()[0], another, later), allowPlainUserRow = true).isEmpty())
        assertTrue("a stamped first row is never skipped", steerRowPairs(listOf(copy), emptyList(), listOf(rows()[0], stamped, another.copy().put("row_id", 13445).put("content", copy.text)), allowPlainUserRow = true).isEmpty())
        assertTrue("a window without the boundary is never searched past", steerRowPairs(listOf(copy), emptyList(), listOf(another, later), allowPlainUserRow = true).isEmpty())
        assertTrue("the row at the boundary is before this steer", steerRowPairs(listOf(copy), emptyList(), listOf(json("row_id" to prompt, "role" to "user", "content" to copy.text)), allowPlainUserRow = true).isEmpty())
    }

    @Test fun anUnknownFinishedTurnStillSettlesTheSteersOpenAgainstIt() {
        val copy = steerCopy(state = "accepted").copy(steeredTurn = "admission-a")
        assertFalse(copy.steerWaitsForAnotherTurn(TurnIdentity("", "")))
        assertFalse(copy.steerWaitsForAnotherTurn(TurnIdentity("", "admission-a")))
        assertTrue(copy.steerWaitsForAnotherTurn(TurnIdentity("", "admission-b")))
    }

    @Test fun theNoteHermesWrapsAroundASteerIsNotShownOrCompared() {
        assertEquals("Only reply with the word REDIRECTED", steerRowText(rows()[3]))
        assertEquals("plain", steerRowText(json("role" to "user", "content" to "plain")))
        assertEquals("shown text", steerRowText(json("role" to "user", "display_text" to "shown text", "content" to "[OUT-OF-BAND USER MESSAGE x] hidden [/OUT-OF-BAND USER MESSAGE]")))
    }

    /** UX review P0-2: a chat opened again after its turn ended has no end event and no display ids; the one send Hermes accepted names the turn. */
    @Test fun aReopenedChatNamesItsTurnByThePhonesOneAcceptedSend() {
        val accepted = QueuedMessage("Begin", id = "a", state = "accepted", submissionId = "submission-1", admissionId = "admission-1")
        val waiting = QueuedMessage("Next", id = "b", submissionId = "submission-2")
        val (item, identity) = finishedTurnIdentity(listOf(accepted, waiting), null, "", "", alreadyEnded = true)
        assertSame(accepted, item)
        assertEquals(TurnIdentity("submission-1", "admission-1"), identity)
        assertNull("a stream that saw its turn run is not named by an older send", finishedTurnIdentity(listOf(accepted, waiting), null, "", "").first)
        assertNull("two accepted sends name no turn", finishedTurnIdentity(listOf(accepted, accepted.copy(id = "c", submissionId = "submission-3", admissionId = "admission-3")), null, "", "", true).first)
        assertNull("a steer never names the turn", finishedTurnIdentity(listOf(accepted.copy(kind = "steer")), null, "", "", true).first)
        assertNull("a send with no admission names none", finishedTurnIdentity(listOf(accepted.copy(admissionId = "")), null, "", "", true).first)
        assertNull("an end event names its own turn", finishedTurnIdentity(listOf(accepted), done(json("submission_id" to "submission-9")).put("admission_id", "admission-9"), "", "", true).first)
        assertNull("the displayed turn is named by its ids", finishedTurnIdentity(listOf(accepted), null, "submission-9", "admission-9", true).first)
    }

    @Test fun aTurnSettledWithoutTheDoneEventStillFindsItsCopyByTheDisplayedIds() {
        val queued = listOf(QueuedMessage("Hello", id = "local-1", state = "accepted", submissionId = "submission-1", admissionId = "admission-1"))
        val (item, identity) = finishedTurnIdentity(queued, completion = null, displaySubmission = "submission-1", displayAdmission = "admission-1")
        assertEquals("local-1", item?.id)
        assertEquals(TurnIdentity("submission-1", "admission-1"), identity)
        val (none, plain) = finishedTurnIdentity(emptyList(), null, "submission-1", "admission-1")
        assertNull(none)
        assertEquals("a send with no copy is the displayed turn", TurnIdentity("submission-1", "admission-1"), plain)
        assertEquals(TurnIdentity("", ""), finishedTurnIdentity(emptyList(), null, "", "").second)
        assertEquals("another admission is not this turn", TurnIdentity("", ""), finishedTurnIdentity(emptyList(), done(json("submission_id" to "submission-1")).put("admission_id", "other"), "submission-1", "admission-1").second)
        assertNull("a blank admission never matches a copy with a blank admission", finishedTurnIdentity(listOf(QueuedMessage("x", id = "s", submissionId = "submission-1")), null, "submission-1", "").first)
    }

    @Test fun aQuietRunningReplyIsAskedAboutQuicklyEnoughToNotLinger() {
        assertTrue("first check after the reply goes quiet", STREAM_QUIET_START_MS <= 20_000L)
        assertTrue("how often it is looked at", STREAM_QUIET_CHECK_MS <= 5_000L)
    }

    @Test fun aSteeredTurnProvesByDoneEventWithoutAskingForAReceiptWhenThereIsNoQueuedCopy() = runBlocking {
        val proven = proveFinishedTurn(identity, "runtime-1", done(), true, "", rows(), lookup = null, retry = null, failed = { _, _ -> fail("no lookup is made") })
        assertEquals("done_event", proven.step)
    }

    // R3-F5: a steer sent while Beacon wrote a plain-text reply never reached the turn, and the phone showed it delivered.
    @Test fun aSteerHermesHandedBackGoesAsTheNextTurnByItself() {
        val copy = steerCopy("  Make it shorter ")
        val next = steerAfterTurn(copy, json("pending_steer" to "Make it shorter"))
        assertEquals("queue" to "queued", next.kind to next.state)
        assertTrue("a send of its own", next.submissionId != copy.submissionId && next.admissionId.isBlank())
        assertEquals("Make it shorter", next.text.trim())
        // Hermes joins every leftover steer with a newline; each copy is found as a whole line, never inside other words.
        assertEquals("queued", steerAfterTurn(steerCopy("Second"), json("pending_steer" to "First\nSecond")).state)
        assertTrue(steerAfterTurn(steerCopy("ok"), json("pending_steer" to "look at this")).unconfirmedSteer())
    }

    @Test fun aReplyReceiptWithoutSteerEvidenceLeavesTheCopyPending() {
        for (state in listOf("accepted", "unknown")) {
            for (receipt in listOf(json("pending_steer" to ""), JSONObject())) {
                val after = steerAfterTurn(steerCopy(state = state), receipt)
                assertTrue(after.unconfirmedSteer())
                assertFalse(after.inBox())
                assertEquals(QueueBoxAction.None, queueBoxAction(after, replying = false))
            }
        }
    }

    /**
     * steer-129 part 3 (review MUST 4): the turn's receipt could not be read (it timed out, failed, or the turn's identity is unknown). Hermes may
     * hold the steer as a follow-up whose row is not saved yet, so it is not "not sent": it stays in the chat, may have arrived (one grey tick), and
     * nothing offers to send it again, which would run it twice.
     */
    @Test fun aSteerWhoseReceiptCouldNotBeReadMayHaveArrivedAndIsNeverOfferedAgain() {
        for (copy in listOf(steerCopy(), steerCopy(state = "unknown"))) {
            val after = steerAfterTurn(copy, null)
            assertEquals("settled" to UNCONFIRMED_OUTCOME, after.state to after.outcome)
            assertEquals("still the steer, under its own identity", copy.copy(state = after.state, outcome = after.outcome), after)
            assertFalse("not proven not sent", after.notSent())
            assertFalse("not back in the box", after.inBox())
            assertFalse("never settled again by a later turn", after.openSteer())
            assertEquals("no Retry", QueueBoxAction.None, queueBoxAction(after, replying = false))
            assertEquals("one grey tick", dev.hermes.android.ui.SendTick.Pending, dev.hermes.android.ui.localSendTick(after, answered = false))
        }
        // A saved steer row with its words still wins over an unreadable receipt.
        val joined = listOf("13450" to "Only reply with the word REDIRECTED")
        assertEquals("sent" to "13450", steerAfterTurn(steerCopy(), null, joined).let { it.state to it.rowId })
    }

    /**
     * steer-129 part 4 (delta3 MUST 5): a steer that may have arrived is settled again once the receipt of the turn it went into can be read, with that
     * turn's saved steer rows. A handback becomes a queue row, a saved row replaces the copy, and an inconclusive receipt leaves it pending.
     */
    @Test fun aSteerThatMayHaveArrivedIsSettledByItsOwnTurnsReceiptOnceItCanBeRead() {
        val unread = steerAfterTurn(steerCopy(), null).copy(steeredTurn = "admission-a")
        assertTrue(unread.unconfirmedSteer())
        val back = recheckedSteer(unread, json("pending_steer" to unread.text), emptyList(), historyReached = false)
        assertEquals("queue" to "queued", back.kind to back.state)
        assertFalse("one row of its own", back.unconfirmedSteer())
        assertEquals("sent" to "13450", recheckedSteer(unread, json("pending_steer" to ""), listOf("13450" to unread.text), historyReached = false).let { it.state to it.rowId })
        assertEquals(unread, recheckedSteer(unread, json("pending_steer" to ""), emptyList(), historyReached = false))
        val unnamed = unread.copy(steeredTurn = "")
        assertSame("only a steer that names its turn and has authority", unnamed, recheckedSteer(unnamed, json("pending_steer" to unread.text), emptyList(), historyReached = false))
        // Saved and read back with the turn it went into.
        assertEquals("admission-a", QueuedMessage.decode(unread.encode()).steeredTurn)
    }

    @Test fun aQueuedAcknowledgementAfterTheReplyEndsSettlesForReceiptAndHistoryLookup() {
        val sending = steerCopy(state = "sending").copy(steeredTurn = "admission-a")
        val late = sending.afterSteerReply(accepted = true, replyRunning = false, sentAt = 77)
        assertTrue(late.unconfirmedSteer())
        assertFalse(late.inBox())
        assertEquals("admission-a", late.steeredTurn)
        assertTrue(sending.afterSteerReply(accepted = false, replyRunning = false, sentAt = 77).unconfirmedSteer())
        val running = sending.afterSteerReply(accepted = true, replyRunning = true, sentAt = 77)
        assertTrue(running.openSteer())
        assertEquals("accepted", running.state)
    }

    // An ordinary Stop leaves a pending steer unconfirmed: nothing claims it sent, nothing gets a Retry, nothing blocks the box.
    @Test fun aStoppedTurnLeavesAPendingSteerUnconfirmedWithoutRetry() {
        val late = steerCopy().afterSteerReply(accepted = true, replyRunning = false, sentAt = 7)
        for (copy in listOf(steerCopy(), steerCopy(state = "unknown"), late)) {
            val after = steerAfterTurn(copy, null, emptyList())
            assertEquals("steer" to "settled", after.kind to after.state)
            assertTrue(after.unconfirmedSteer())
            assertFalse("a stop alone is not proof", after.notSent())
            assertFalse(after.inBox())
            assertEquals(QueueBoxAction.None, queueBoxAction(after, replying = false))
        }
    }

    /** Without session authority Hermes saves a steer as its next plain user row, and the steers it took as one row joined by newlines. */
    @Test fun twoSteersJoinedInOnePlainRowAreThatRow() {
        val joined = json("row_id" to 13443, "role" to "user", "content" to "First ask\nSecond ask")
        fun copy(text: String, at: Long) = steerCopy(text, at = at).copy(afterRowId = prompt.toString())
        val first = copy("First ask", 3)
        val second = copy("Second ask", 4)
        val window = listOf(rows()[0], joined)
        assertEquals("both copies are the one joined row", mapOf(first.id to "13443", second.id to "13443"),
            steerRowPairs(listOf(first, second), emptyList(), window, allowPlainUserRow = true))
        assertTrue("a part of a line is not the message",
            steerRowPairs(listOf(copy("First", 3)), emptyList(), window, allowPlainUserRow = true).isEmpty())
        assertEquals("one row is two copies, never three",
            mapOf(first.id to "13443", second.id to "13443"),
            steerRowPairs(listOf(first, second, copy("First ask", 5)), emptyList(), window, allowPlainUserRow = true))
    }

    // Two Send now during one tool step: Hermes saves them as ONE steer row, joined with a newline. Both copies are that row, never Not sent.
    @Test fun twoSteersHermesSavedAsOneRowAreThatRow() {
        val joined = listOf("13450" to "Only reply with the word REDIRECTED\nAnd keep it short")
        val first = steerAfterTurn(steerCopy(), json("pending_steer" to ""), joined)
        val second = steerAfterTurn(steerCopy("And keep it short", at = 2), json("pending_steer" to ""), joined)
        listOf(first, second).forEach { assertEquals("sent" to "13450", it.state to it.rowId) }
        assertTrue("a part of a line is not the message", steerAfterTurn(steerCopy("keep it"), json("pending_steer" to ""), joined).unconfirmedSteer())
        // The row's own words, as the chat reads them from the saved marker.
        val row = json("row_id" to 13450L, "role" to "user", "display_kind" to "steer",
            "content" to "[OUT-OF-BAND USER MESSAGE — a direct message from the user, delivered once at this position]\nFirst ask\nSecond ask\n[/OUT-OF-BAND USER MESSAGE]")
        assertTrue(steerLine(steerRowText(row), "Second ask"))
    }

    // The same words steered in an earlier turn are that turn's row, never this copy: only this turn's steer rows count, and a leftover wins.
    @Test fun aReceiptNamesTheFoldedSteerEvenWhenItsPromptAgedOutOfHistory() {
        val copy = steerCopy()
        val rows = listOf(
            json("row_id" to 13401L, "role" to "user", "display_kind" to "steer", "content" to copy.text),
            json("row_id" to 13441L, "role" to "user", "display_kind" to "steer", "content" to copy.text),
        )
        val receipt = json("pending_steer" to "")
        val saved = turnSteerRows(rows, listOf(13420L, 13441L))
        assertEquals("sent" to "13441", steerAfterTurn(copy, receipt, saved).let { it.state to it.rowId })
        val afterPrompt = turnSteerRows(rows, listOf(13420L))
        assertEquals(listOf("13441"), afterPrompt.map { it.first })
        assertEquals("sent" to "13441", steerAfterTurn(copy, receipt, afterPrompt).let { it.state to it.rowId })
        assertTrue(steerAfterTurn(copy, receipt, turnSteerRows(rows.take(1), listOf(13420L))).unconfirmedSteer())
    }

    @Test fun anEarlierTurnsSteerWithTheSameWordsNeverSwallowsALeftover() {
        val older = listOf(
            json("row_id" to 13400L, "role" to "user", "content" to "Earlier ask"),
            json("row_id" to 13401L, "role" to "user", "display_kind" to "steer", "content" to "[OUT-OF-BAND USER MESSAGE note]\nOnly reply with the word REDIRECTED\n[/OUT-OF-BAND USER MESSAGE]"),
            json("row_id" to 13402L, "role" to "assistant", "content" to "REDIRECTED"))
        val thisTurn = listOf(json("row_id" to 13460L, "role" to "user", "content" to "Write a story"), json("row_id" to 13461L, "role" to "assistant", "content" to "Once"))
        assertEquals("only this turn's steer rows", emptyList<Pair<String, String>>(), turnSteerRows(older + thisTurn, emptyList()))
        assertEquals(listOf("13441"), turnSteerRows(rows(), listOf(prompt, steer)).map { it.first })
        val leftover = steerAfterTurn(steerCopy(), json("pending_steer" to "Only reply with the word REDIRECTED"), listOf("13401" to "Only reply with the word REDIRECTED"))
        assertEquals("queued", leftover.state)
    }

    @Test fun anOpenSteerNeedsARowToLeaveTheOpenState() {
        val copy = steerCopy()
        assertTrue(copy.openSteer())
        assertFalse(copy.copy(rowId = "13441").openSteer())
    }
}
