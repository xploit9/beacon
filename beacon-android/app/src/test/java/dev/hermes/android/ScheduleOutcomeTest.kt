package dev.hermes.android

import dev.hermes.android.core.LiveAssistantBoundary
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ROW 523: what became of a schedule's card is the chat's own line, one of them.
 *
 * Hermes settles a turn-end card at the end of the turn and says what it saved in one line
 * (tools/cronjob_turn_proposals.py::_tell_user, OUTCOME_STATUS_KIND = "schedule_outcome"): status.update
 * {kind: "schedule_outcome", text} and, from a gateway that runs the turn in a worker, the same text as
 * agent.print first (gateway/session_managed_worker.py::_schedule_outcome_frame). Its five English sentences
 * are locales/en.yaml display.notice.jobs_saved, jobs_unregistered, jobs_left_out, jobs_none_saved,
 * jobs_not_saved; a Hermes in another language says the same thing in its own words.
 *
 * The receipt the answer wrote for that card takes the line into its detail, so the chat keeps one line about
 * the card: our short words where the app has them, Hermes' own sentence otherwise. A turn whose card nobody
 * had to answer (the standing "always allow new jobs") has no receipt, so the line stands alone.
 */
class ScheduleOutcomeTest {
    private val saved = "Saved: \"Lime\""
    private val unregistered = "Saved, but the scheduler has not accepted it yet (pause and resume it to retry): \"Lime\""
    private val notSaved = "Could not be saved (its first run passed, or it was refused): \"Lime\""
    private val leftOut = "Left out: \"Lime\", \"B\""
    private val noneSaved = "Nothing was saved: \"B\""
    // Hermes' own words in another language (its it.yaml holds the same keys, translated).
    private val anotherLanguage = "Impossibile salvare (prima esecuzione già passata o rifiutato): \"Lime\""

    private fun receipt(id: String = "approval-receipt:wire-1", target: String = "\"Lime\"", at: Long = 1_000, choice: String = "once") =
        LearningNote(id, "Allowed once", at, "approval-receipt", json("choice" to choice, "target" to target, "kind" to "schedule"))

    private fun note(detail: JSONObject) = LearningNote("approval-receipt:wire-1", "Allowed once", 1_000, "approval-receipt", detail)

    /** The chat with the card answered: the owner asked at 900 ms, and its receipt is the only line it holds. */
    private fun answeredCard(notes: List<LearningNote> = listOf(receipt())) = ChatState(sessionId = "chat-1", streamId = "stream-1",
        messages = listOf(Message("u1", "user", "a schedule for Lime", recordedAt = 900)), learningNotes = notes)

    private fun outcome(chat: ChatState, line: String) =
        turnEventState(chat, "schedule_outcome", json("message" to line), LiveAssistantBoundary(), LiveAssistantBoundary(), now = { 7_000L })

    @Test fun aMissingMiddleGroupCannotTurnAnOversizedReceiptGold() {
        val line = "$saved, " + "x".repeat(20_000) + " \u00b7 $notSaved, " + "y".repeat(20_000)
        val first = outcome(answeredCard(), line)
        val kept = decodeLearningNotes(encodeLearningNotes(outcome(first, line).learningNotes)).single()
        val shown = kept.detail.string("outcome")
        assertTrue(shown.length <= 32_768)
        assertTrue(shown.startsWith(saved) && shown.contains("\n\u2026\n") && shown.endsWith("y".repeat(16_000)))
        assertEquals(null, approvalReceiptSaved(kept))
        assertEquals(shown, approvalReceiptText(kept) { it })
    }

    @Test fun theEndOfAWaitClearsTheLineBesideANoteWithoutAnOutcome() {
        val waiting = answeredCard().copy(status = "Hermes is waiting for the network")
        val after = turnEventState(waiting, "warning", json("message" to ""), LiveAssistantBoundary(), LiveAssistantBoundary(), now = { 7_000L })
        assertEquals("", after.status)
    }

    @Test fun mixedAndUnknownOutcomesKeepTheStandingPermission() {
        for (line in listOf("$saved \u00b7 $notSaved", anotherLanguage)) {
            val kept = outcome(answeredCard(listOf(receipt(choice = "always"))), line).learningNotes.single()
            assertEquals(line, approvalReceiptText(kept) { it })
            assertEquals("New jobs allowed", approvalReceiptDetail(kept) { it })
        }
    }

    @Test fun receiptDrawingDoesNotRepeatTheOutcomeScan() {
        val source = java.io.File("src/main/java/dev/hermes/android/AliveChatModels.kt").readText()
        assertTrue(source.substringAfter("fun approvalReceiptText(").substringBefore("fun plainApprovalTarget(")
            .split("scheduleOutcomeKind(").size <= 2)
    }

    @Test fun theReceiptBoundaryPreservesWholeCharactersAndTheSavedVerdict() {
        val exact = saved.padEnd(32_768, 'x')
        assertEquals(exact, scheduleOutcomeNotes(emptyList(), exact, 1000).single().detail.string("outcome"))
        val longer = saved.padEnd(16_381, 'x') + "\uD83C\uDF31" + "y".repeat(16_386)
        val first = scheduleOutcomeNotes(emptyList(), longer, 1000)
        val kept = scheduleReceiptNotes(first, receipt(at = 1100)).last()
        assertEquals(true, approvalReceiptSaved(kept))
        val text = kept.detail.string("outcome")
        assertTrue(text.length <= 32_768)
        assertEquals(text, text.toByteArray().decodeToString())
        val old = receipt().let { it.copy(detail = it.detail.put("outcome", longer)) }
        assertEquals(text, decodeLearningNotes(encodeLearningNotes(listOf(old))).single().detail.string("outcome"))
    }

    @Test fun aLateRefusalSurvivesTheRowLimitAndReopening() {
        val many = (1..40).joinToString { "\"Morning update $it\"" }
        val line = "$saved, $many \u00b7 $notSaved"
        val notes = outcome(answeredCard(), line).learningNotes
        val kept = decodeLearningNotes(encodeLearningNotes(notes)).single()
        assertEquals(null, approvalReceiptSaved(kept))
        assertEquals(line, approvalReceiptText(kept) { it })
        val always = outcome(answeredCard(listOf(receipt(choice = "always"))), line)
        assertEquals(line, approvalReceiptText(always.learningNotes.single()) { it })
        assertEquals(anotherLanguage, approvalReceiptText(outcome(answeredCard(listOf(receipt(choice = "always"))), anotherLanguage).learningNotes.single()) { it })
        val alone = outcome(answeredCard(emptyList()), line)
        assertEquals(line, approvalReceiptText(outcome(alone, line).learningNotes.single()) { it })
    }

    @Test fun theTurnsReceiptTakesTheOutcomeInPlace() {
        val after = outcome(answeredCard(), notSaved)
        assertEquals("one line about the card, not two", 1, after.learningNotes.size)
        val line = after.learningNotes.single()
        assertEquals("the receipt keeps its identity", "approval-receipt:wire-1", line.id)
        assertEquals("the receipt keeps its place", 1_000L, line.at)
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(line) { it })
    }

    @Test fun everyKindOfOutcomeReadsInTheAppsOwnWords() {
        assertEquals("Saved · \"Lime\"", approvalReceiptText(note(json("choice" to "once", "target" to "\"Lime\"", "kind" to "schedule",
            "outcome" to saved))) { it })
        assertEquals("Saved, not started yet · \"Lime\"", approvalReceiptText(note(json("choice" to "once", "target" to "\"Lime\"",
            "kind" to "schedule", "outcome" to unregistered))) { it })
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(note(json("choice" to "once", "target" to "\"Lime\"", "kind" to "schedule",
            "outcome" to notSaved))) { it })
        // Hermes' own names stand: the card asked one job, the line names them all.
        assertEquals("Left out · \"Lime\", \"B\"", approvalReceiptText(note(json("choice" to "once", "target" to "\"Lime\"", "kind" to "schedule",
            "outcome" to leftOut))) { it })
        // Nothing was saved has no short form of the app's: Hermes' sentence stands as it came.
        assertEquals(noneSaved, approvalReceiptText(note(json("choice" to "once", "target" to "\"B\"", "kind" to "schedule",
            "outcome" to noneSaved))) { it })
        // A language the app cannot read is shown as Hermes said it, never guessed from its shape.
        assertEquals(anotherLanguage, approvalReceiptText(note(json("choice" to "once", "target" to "\"Lime\"", "kind" to "schedule",
            "outcome" to anotherLanguage))) { it })
        // Several kinds of job in one line are Hermes' sentence too: one card's line in our words would say only one of them.
        val mixed = "Saved: \"A\" · Left out: \"B\""
        assertEquals(mixed, approvalReceiptText(note(json("choice" to "once", "target" to "\"A\"", "kind" to "schedule",
            "outcome" to mixed))) { it })
        assertEquals("a dot in a job's own name is no second kind", "Saved · \"A · B\"", approvalReceiptText(note(json("choice" to "once",
            "target" to "\"A · B\"", "kind" to "schedule", "outcome" to "Saved: \"A · B\""))) { it })
    }

    @Test fun aSecondCardOfTheSameNameGetsItsOwnOutcome() {
        val first = outcome(answeredCard(), saved).learningNotes
        val second = receipt("approval-receipt:wire-2", at = 8_000)
        val after = scheduleOutcomeNotes(scheduleOutcomeNotes(first + second, saved, 9_000), saved, 9_010)
        assertEquals(listOf("Saved · \"Lime\"", "Saved · \"Lime\""), after.map { approvalReceiptText(it) { word -> word } })
    }

    @Test fun anAmbiguousOutcomeStaysOnItsOwnLine() {
        val older = receipt("approval-receipt:old", at = 1_000)
        val newer = receipt("approval-receipt:new", at = 1_100)
        val after = scheduleOutcomeNotes(listOf(older, newer), notSaved, 1_300)
        assertEquals("both", 2, after.count { it.detail.string("choice") == "once" && it.detail.string("outcome").isBlank() })
        assertEquals(notSaved, after.single { it.detail.string("choice").isBlank() }.detail.string("outcome"))
    }

    @Test fun anOlderTurnsOpenReceiptDoesNotTakeTheNewTurnsOutcome() {
        val older = receipt("approval-receipt:old", at = 1_000)
        val newer = receipt("approval-receipt:new", at = 2_000)
        val after = scheduleOutcomeNotes(listOf(older, newer), notSaved, 2_100, turnStarted = 1_500)
        assertEquals("", after.first().detail.string("outcome"))
        assertEquals(notSaved, after.last().detail.string("outcome"))
        assertEquals(after, scheduleOutcomeNotes(after, notSaved, 2_110, turnStarted = 1_500))
    }

    @Test fun aTakenStandaloneOutcomeCannotJudgeAnotherCard() {
        val alone = scheduleOutcomeNotes(emptyList(), notSaved, 1_000)
        val first = mergeLearningNotes(alone, listOf(receipt(at = 1_200)))
        val second = mergeLearningNotes(first, listOf(receipt("approval-receipt:wire-2", at = 1_400)))
        assertEquals("", second.single { it.id == "approval-receipt:wire-2" }.detail.string("outcome"))
    }

    @Test fun theAlwaysGrantKeepsTheWordsItWasAnsweredWith() {
        // PLUGIN-S3: an always on a new-job card granted new jobs, and the outcome does not take that away.
        assertEquals("New jobs allowed · \"Lime\"", approvalReceiptText(note(json("choice" to "always", "target" to "\"Lime\"",
            "kind" to "schedule", "outcome" to saved))) { it })
        // It never covers a job Hermes did not save.
        val lost = note(json("choice" to "always", "target" to "\"Lime\"", "kind" to "schedule", "outcome" to notSaved))
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(lost) { it })
        assertEquals("Its time had passed, or Hermes refused it.", approvalReceiptDetail(lost) { it })
    }

    @Test fun aCardWithNoOutcomeReadsExactlyAsToday() {
        assertEquals("Allowed once · \"Lime\"", approvalReceiptText(receipt()) { it })
        assertEquals("New jobs allowed · \"Lime\"", approvalReceiptText(note(json("choice" to "always", "target" to "\"Lime\"",
            "kind" to "schedule"))) { it })
    }

    @Test fun anOutcomeWithNoCardKeepsItsOwnLine() {
        // The standing "always allow new jobs" covered the jobs with no card, so no receipt was written for it.
        val chat = ChatState(sessionId = "chat-1", streamId = "stream-1",
            messages = listOf(Message("u1", "user", "a schedule for Lime", recordedAt = 900)))
        val after = outcome(chat, saved)
        assertEquals("the line stands on its own", 1, after.learningNotes.size)
        assertEquals("Saved · \"Lime\"", approvalReceiptText(after.learningNotes.single()) { it })
    }

    @Test fun theAgentPrintsTwinNeverStaysAsAPassingStatusLine() {
        // gateway/session_managed_worker.py publishes the same text as agent.print just before the status.update:
        // whichever the phone turns into a status line first, the outcome leaves none behind.
        val flashed = turnEventState(answeredCard(), "warning", json("message" to notSaved), LiveAssistantBoundary(), LiveAssistantBoundary())
        assertEquals("today the twin flashes", notSaved, flashed.status)
        val after = outcome(flashed, notSaved)
        assertEquals("the status line the twin set is gone", "", after.status)
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(after.learningNotes.single()) { it })
    }

    @Test fun theSmallLineSaysWhyTheCardWasNotKept() {
        val said = { line: String -> approvalReceiptDetail(note(json("choice" to "once", "target" to "\"Lime\"", "kind" to "schedule", "outcome" to line))) { it } }
        assertEquals("Its time had passed, or Hermes refused it.", said(notSaved))
        assertEquals("Pause and resume it to try again.", said(unregistered))
        assertEquals("", said(saved))
        assertEquals("", said(noneSaved))
        assertEquals("a sentence the app cannot read says nothing it cannot read", "", said(anotherLanguage))
    }

    @Test fun theGoldCheckIsGoneOnceHermesSaysItWasNotSaved() {
        val card = { line: String -> note(json("choice" to "once", "target" to "\"Lime\"", "kind" to "schedule", "outcome" to line)) }
        assertEquals("no outcome yet, the answer still stands", true, approvalReceiptSaved(receipt()))
        assertEquals(true, approvalReceiptSaved(card(saved)))
        assertEquals(false, approvalReceiptSaved(card(notSaved)))
        assertEquals(false, approvalReceiptSaved(card(unregistered)))
        assertEquals("a sentence the app cannot read claims nothing", null, approvalReceiptSaved(card(anotherLanguage)))
        assertEquals("a job they left out themselves is no failure", null, approvalReceiptSaved(card(leftOut)))
    }

    @Test fun theOutcomeArrivingBeforeTheReceiptStillLeavesOneLine() {
        // The card was answered at 1 000 ms, and the answer's own reply can reach the phone after the event it carries.
        val alone = scheduleOutcomeNotes(emptyList(), notSaved, 1_000)
        assertEquals("the line stands while there is no receipt", 1, alone.size)
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(alone.single()) { it })
        val receipt = receipt(at = 1_400)
        val after = mergeLearningNotes(alone, scheduleReceiptNotes(alone, receipt))
        val drawn = after.filter { noteDecision(it) != "dismissed" }
        assertEquals("one line about the card", 1, drawn.size)
        assertEquals("the receipt itself took the outcome", "approval-receipt:wire-1", drawn.single().id)
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(drawn.single()) { it })
    }

    @Test fun aCardAnsweredOnAnotherPhoneTakesTheLineTheCacheBrought() {
        // The outcome reached this phone, and the receipt of the card comes later with the chat's cache: still one line about the card.
        val alone = scheduleOutcomeNotes(emptyList(), notSaved, 1_000)
        val after = mergeLearningNotes(alone, listOf(receipt(at = 1_400)))
        val drawn = after.filter { noteDecision(it) != "dismissed" }
        assertEquals("one line about the card", 1, drawn.size)
        assertEquals("the receipt itself took the outcome", "approval-receipt:wire-1", drawn.single().id)
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(drawn.single()) { it })
    }

    @Test fun theTwoFramesOfOneLineStayOneLine() {
        // A gateway that runs the turn in a worker publishes agent.print {text}, then status.update {kind, text} with the same words.
        val printed = scheduleOutcomeNotes(listOf(receipt()), notSaved, 1_000)
        val updated = scheduleOutcomeNotes(printed, notSaved, 1_010)
        assertEquals("one line, whichever frame came first", 1, updated.size)
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(updated.single()) { it })
        // With no card the same: the twins are one note, and the second says nothing new.
        val alone = scheduleOutcomeNotes(emptyList(), saved, 1_000)
        assertEquals(1, scheduleOutcomeNotes(alone, saved, 1_010).filter { noteDecision(it) != "dismissed" }.size)
    }

    @Test fun theLineIsKeptAsTheReceiptIs() {
        // The chat's cache is what a reopen, a restart and another phone read: the outcome travels in the note's own detail.
        val written = scheduleOutcomeNotes(listOf(receipt()), notSaved, 1_000).single()
        val read = decodeLearningNotes(encodeLearningNotes(listOf(written))).single()
        assertEquals("Not saved · \"Lime\"", approvalReceiptText(read) { it })
        assertEquals("Its time had passed, or Hermes refused it.", approvalReceiptDetail(read) { it })
        assertEquals(false, approvalReceiptSaved(read))
    }

    @Test fun thePlaceFollowsWhetherTheTurnsReplyIsStored() {
        val asked = listOf(0 to Message("u1", "user", "a schedule for Lime", recordedAt = 900))
        assertTrue("the reply still streams: the line stands under it", replyStillLive(asked, 1_000))
        val stored = asked + (1 to Message("a1", "assistant", "Done.", recordedAt = 1_500))
        assertFalse("the reply is stored: the line follows it", replyStillLive(stored, 1_000))
        val steered = asked + (1 to Message("s1", "user", "make it nine", displayKind = "steer", recordedAt = 950))
        assertTrue("a word put in while it streams begins no turn: the line stays under the reply", replyStillLive(steered, 1_000))
        val laterTurn = asked + (1 to Message("u2", "user", "and B too", recordedAt = 2_000))
        assertFalse("a later turn asked: this line's turn is not the open one", replyStillLive(laterTurn, 1_000))
    }

    @Test fun theTwoCardsOfOneTurnStandTogetherUnderItsReply() {
        val first = receipt("approval-receipt:a", at = 1_000)
        val second = receipt("approval-receipt:b", at = 1_200)
        val asked = listOf(0 to Message("u1", "user", "two schedules", recordedAt = 900))
        // While the reply streams nothing of the turn is stored, so both stand right after the asking row and the live row is drawn below them:
        // the chat moves both lines under that row together, in the order they were answered.
        assertEquals(listOf("u1", "learning:approval-receipt:a", "learning:approval-receipt:b"),
            interleaveLearningNotes(asked, listOf(first, second)).map { it.second.id })
        assertTrue(replyStillLive(asked, first.at) && replyStillLive(asked, second.at))
        // The reply is stored: the same two lines follow it, still in that order, so the place does not change either.
        val stored = asked + (1 to Message("a1", "assistant", "Done.", recordedAt = 1_500))
        assertEquals(listOf("u1", "a1", "learning:approval-receipt:a", "learning:approval-receipt:b"),
            interleaveLearningNotes(stored, listOf(first, second)).map { it.second.id })
        assertFalse(replyStillLive(stored, first.at) || replyStillLive(stored, second.at))
    }

    @Test fun aTwinArrivingAfterTheLineLeavesNoStatus() {
        val noted = outcome(answeredCard(), notSaved)
        val flashed = turnEventState(noted, "warning", json("message" to notSaved), LiveAssistantBoundary(), LiveAssistantBoundary())
        assertEquals("the words are the chat's line already", "", flashed.status)
        assertEquals("and still one line", 1, flashed.learningNotes.size)
    }
}
