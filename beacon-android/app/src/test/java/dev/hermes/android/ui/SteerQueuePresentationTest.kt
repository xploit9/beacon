package dev.hermes.android.ui

import androidx.compose.ui.geometry.Rect
import dev.hermes.android.CHAT_GONE_OUTCOME
import dev.hermes.android.FILE_NOT_SENT_OUTCOME
import dev.hermes.android.Message
import dev.hermes.android.localCopies
import dev.hermes.android.OFFLINE_OUTCOME
import dev.hermes.android.core.QueuedMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** queue-design-129: the rules behind how Steer and Queue look and move (no Compose needed). Synthetic words only. */
class SteerQueuePresentationTest {
    private val row = Rect(10f, 900f, 300f, 960f)
    private val field = Rect(10f, 1000f, 400f, 1050f)

    @Test fun theIntentFollowsTheOwnersChoiceUnlessFilesACommandOrAQueueCommandDecide() {
        assertEquals(BusyIntent.Steer, busyIntent(slash = false, hasFiles = false, busyAction = "steer", explicitQueue = false))
        assertEquals(BusyIntent.Queue, busyIntent(slash = false, hasFiles = false, busyAction = "queue", explicitQueue = false))
        assertEquals("files can only wait", BusyIntent.Queue, busyIntent(slash = false, hasFiles = true, busyAction = "steer", explicitQueue = false))
        assertEquals(BusyIntent.Command, busyIntent(slash = true, hasFiles = false, busyAction = "steer", explicitQueue = false))
        assertEquals("a typed /queue queues even though it starts with a slash", BusyIntent.Queue, busyIntent(slash = true, hasFiles = false, busyAction = "steer", explicitQueue = true))
    }

    @Test fun theChipFlipsOnlyWhenBothChoicesArePossible() {
        assertTrue(busyIntentFlips(slash = false, hasFiles = false, explicitQueue = false))
        assertFalse(busyIntentFlips(slash = true, hasFiles = false, explicitQueue = false))
        assertFalse(busyIntentFlips(slash = false, hasFiles = true, explicitQueue = false))
        assertFalse(busyIntentFlips(slash = true, hasFiles = false, explicitQueue = true))
    }

    @Test fun whileHermesAsksAQuestionTheComposerQueuesAndTheBoxOffersNoSteer() {
        assertEquals(BusyIntent.Queue, busyIntent(slash = false, hasFiles = false, busyAction = "steer", explicitQueue = false, question = true))
        assertEquals("a command is still a command", BusyIntent.Command, busyIntent(slash = true, hasFiles = false, busyAction = "steer", explicitQueue = false, question = true))
        assertFalse(busyIntentFlips(slash = false, hasFiles = false, explicitQueue = false, question = true))
        val waiting = QueuedMessage("Compare hotels")
        assertEquals(dev.hermes.android.QueueBoxAction.Steer, queueRowAction(waiting, replying = true, question = false))
        assertEquals(dev.hermes.android.QueueBoxAction.None, queueRowAction(waiting, replying = true, question = true))
        assertEquals("Retry stays", dev.hermes.android.QueueBoxAction.Retry, queueRowAction(QueuedMessage("x", state = "settled", outcome = "cancelled"), replying = true, question = true))
    }

    @Test fun anIneligibleRunningTurnDoesNotOfferSteerOrSend() {
        val item = QueuedMessage("Waiting in the box", state = "queued")
        assertEquals(dev.hermes.android.QueueBoxAction.None, queueRowAction(item, replying = true, question = false, maySteer = false))
        assertEquals(dev.hermes.android.QueueBoxAction.Steer, queueRowAction(item, replying = true, question = false, maySteer = true))
    }

    @Test fun aRowThatJustLeftTheBoxStaysInTheTrayUntilItsFlight() {
        val steering = QueuedMessage("Only direct flights", state = "sending", kind = "steer")
        // fixrev-queue2: a fast Hermes answers within the frame the row leaves (queued -> accepted); it departs too, its copy still drawn by the phone.
        val drained = QueuedMessage("Compare hotels", state = "accepted")
        val removed = QueuedMessage("Gone")
        val waiting = QueuedMessage("Still waiting")
        val refused = QueuedMessage("Not taken", state = "settled", outcome = "cancelled")
        // fixrev-queue2: the box's Send on a Hermes that stamps its row at once: the chat shows Hermes' saved row, no bubble takes a flight, so the
        // tray does not keep it (the green run drew it there and in the tray for 140 frames).
        val sent = QueuedMessage("Book the window seat", state = "sent")
        val saved = Message("41", "user", "Book the window seat", submissions = listOf(sent.submissionId))
        val copies = localCopies(listOf(saved), listOf(steering, drained, waiting, refused, sent)).mapTo(HashSet()) { it.id }
        assertEquals("the phone draws its own copy of these two only", setOf(steering.id, drained.id), copies)
        assertEquals(listOf(steering.id, drained.id), departingRows(listOf(steering.id, drained.id, removed.id, waiting.id, refused.id, sent.id), setOf(waiting.id, refused.id), copies))
        assertEquals("nothing left the box", emptyList<String>(), departingRows(listOf(waiting.id), setOf(waiting.id), copies))
        assertFalse("still sending", holdEnds("sending", 300))
        assertTrue("Hermes answered", holdEnds("accepted", 300))
        assertTrue("it went back unconfirmed", holdEnds("unknown", 300))
        assertTrue("waited long enough: it flies, its bubble keeps one grey tick", holdEnds("sending", HOLD_MAX_MS))
        assertTrue("back in the box: no flight", handOffCancelled("queued"))
        assertFalse(handOffCancelled("accepted"))
    }

    @Test fun aRowSaysNotSentOnlyWhenThatIsProven_andOfflineJustSaysOffline() {
        assertEquals(listOf("Not sent"), queueRowNote(QueuedMessage("x", state = "settled", outcome = "cancelled")))
        // 214: only a row with a file can blame an upload; QueueRowNoteTest holds the text-only case.
        assertEquals(listOf("Not sent", "Upload failed"), queueRowNote(QueuedMessage("x",
            listOf(dev.hermes.android.core.json("name" to "Synthetic report.pdf")), state = "queued", outcome = FILE_NOT_SENT_OUTCOME)))
        assertEquals(listOf("Not sent", "Its chat was deleted"), queueRowNote(QueuedMessage("x", state = "settled", outcome = CHAT_GONE_OUTCOME)))
        assertEquals(listOf("Offline"), queueRowNote(QueuedMessage("x", state = "queued", outcome = OFFLINE_OUTCOME)))
        assertEquals("waiting says nothing", emptyList<String>(), queueRowNote(QueuedMessage("x")))
        assertEquals("held says nothing (its reason is the line above)", emptyList<String>(), queueRowNote(QueuedMessage("x", held = "Stopped.")))
        assertEquals("one Hermes holds is not 'not sent'", emptyList<String>(), queueRowNote(QueuedMessage("x", state = "settled", outcome = "cancelled", rowId = "7")))
        assertEquals("offline goes by itself: no Retry", dev.hermes.android.QueueBoxAction.None, queueRowAction(QueuedMessage("x", state = "queued", outcome = OFFLINE_OUTCOME), replying = false, question = false))
        assertEquals("proven not sent keeps Retry", dev.hermes.android.QueueBoxAction.Retry, queueRowAction(QueuedMessage("x", state = "settled", outcome = "cancelled"), replying = false, question = false))
    }

    @Test fun eachBoxRowReadsAsItsState() {
        assertEquals(QueueRowLook.Waiting, queueRowLook(QueuedMessage("Compare hotels")))
        assertEquals(QueueRowLook.Held, queueRowLook(QueuedMessage("Compare hotels", held = "Stopped.")))
        assertEquals(QueueRowLook.NotSent, queueRowLook(QueuedMessage("Compare hotels", state = "settled", outcome = "cancelled")))
        assertEquals(QueueRowLook.NotSent, queueRowLook(QueuedMessage("Compare hotels", state = "settled", outcome = CHAT_GONE_OUTCOME)))
        assertEquals(QueueRowLook.NotSent, queueRowLook(QueuedMessage("Report", state = "queued", outcome = FILE_NOT_SENT_OUTCOME)))
        assertEquals(QueueRowLook.Offline, queueRowLook(QueuedMessage("Running late", state = "queued", outcome = OFFLINE_OUTCOME)))
    }

    @Test fun aScheduledSendIsHeldWithoutAnActionUntilItsResetThenWaitsForTheDrain() {
        val scheduled = QueuedMessage("Later prompt", sendAtMs = 5_000L)
        assertEquals(QueueRowLook.Held, queueRowLook(scheduled, nowMs = 4_999L))
        assertTrue(dev.hermes.android.passiveDrainSkips(scheduled, explicit = true, nowMs = 4_999L))
        assertEquals(dev.hermes.android.QueueBoxAction.None, queueRowAction(scheduled, replying = false, question = false))
        assertEquals(dev.hermes.android.QueueBoxAction.None, queueRowAction(scheduled, replying = true, question = false))
        assertEquals(QueueRowLook.Waiting, queueRowLook(scheduled, nowMs = 5_000L))
        assertFalse(dev.hermes.android.passiveDrainSkips(scheduled, explicit = false, nowMs = 5_000L))
        assertEquals("the drain sends it; the row offers no duplicate Send", dev.hermes.android.QueueBoxAction.None,
            queueRowAction(scheduled, replying = false, question = false))
    }

    /** fixrev-queue2 (UX-REVIEW-FINAL-129 P0-1): a row on its way to the chat is the owner's message going, never "Not sent" (only proof is red). */
    @Test fun aRowOnItsWayReadsAsGoing_neverAsNotSent() {
        for (state in listOf("sending", "accepted", "unknown", "sent")) {
            assertEquals(state, QueueRowLook.Waiting, queueRowLook(QueuedMessage("Only direct flights", state = state, kind = "steer")))
            assertEquals(state, QueueRowLook.Waiting, queueRowLook(QueuedMessage("Compare hotels", state = state)))
        }
        assertEquals("even one that was held when it went", QueueRowLook.Waiting, queueRowLook(QueuedMessage("Compare hotels", state = "sending", held = "Stopped.")))
    }

    /** Root msg_3131d7be908c: a message a Stop held waits for the owner's Send, and its row says so; other hold lines keep their own words. */
    @Test fun aMessageHeldByStopWaitsForYou() {
        assertTrue(heldForYou(dev.hermes.android.TURN_STOPPED))
        assertFalse("a restart's line already says what to do", heldForYou(dev.hermes.android.data.LOST_REPLY_HELD_ERROR))
        assertFalse(heldForYou(""))
        val held = dev.hermes.android.holdFollowUps(listOf(QueuedMessage("Then book the airport hotel")), dev.hermes.android.TURN_STOPPED).single()
        assertEquals(QueueRowLook.Held, queueRowLook(held))
        assertTrue("it never goes by itself", dev.hermes.android.passiveDrainSkips(held, explicit = false))
        assertFalse("the owner's Send sends it", dev.hermes.android.passiveDrainSkips(held, explicit = true))
    }

    @Test fun waitingRowsAreNumberedInSendOrder_andNotSentOrHeldOnesAreNot() {
        val a = QueuedMessage("first", createdAt = 1)
        val failed = QueuedMessage("failed", state = "settled", outcome = "cancelled", createdAt = 2)
        val b = QueuedMessage("second", createdAt = 3)
        val held = QueuedMessage("held", held = "Stopped.", createdAt = 4)
        val c = QueuedMessage("third", createdAt = 5)
        assertEquals(mapOf(a.id to 1, b.id to 2, c.id to 3), queueOrder(listOf(a, failed, b, held, c)))
    }

    @Test fun aMessageThatJustLeftTheBoxFliesFromItsRow() {
        val sent = QueuedMessage("Compare hotels", state = "sending", kind = "steer", createdAt = 0)
        assertEquals(row, handOffFrom(sent, nowMs = 10_000, row = row to 9_500, field = field, claimed = false))
        val drained = QueuedMessage("Compare hotels", state = "accepted", createdAt = 0)
        assertEquals(row, handOffFrom(drained, nowMs = 10_000, row = row to 9_000, field = null, claimed = false))
    }

    @Test fun aSteerTypedStraightInFliesFromTheComposer() {
        val steer = QueuedMessage("Only direct flights", state = "sending", kind = "steer", createdAt = 9_800)
        assertEquals(field, handOffFrom(steer, nowMs = 10_000, row = null, field = field, claimed = false))
        assertEquals("a busy phone that draws it 2.5 s later still flies it", field, handOffFrom(steer, nowMs = 12_300, row = null, field = field, claimed = false))
        assertNull("not once it is older than that", handOffFrom(steer, nowMs = 13_000, row = null, field = field, claimed = false))
    }

    @Test fun nothingFliesTwiceOrFromAnOldPlaceOrForAnOldMessage() {
        val steer = QueuedMessage("Only direct flights", state = "sending", kind = "steer", createdAt = 9_800)
        assertNull("claimed already", handOffFrom(steer, 10_000, row to 9_900, field, claimed = true))
        assertNull("the row left too long ago", handOffFrom(QueuedMessage("x", state = "accepted", createdAt = 0), 10_000, row to 8_000, field, claimed = false))
        assertNull("an older steer scrolled back into view", handOffFrom(steer.copy(createdAt = 1_000, state = "accepted"), 10_000, null, field, claimed = false))
        assertNull("a waiting message is not a bubble", handOffFrom(QueuedMessage("x"), 10_000, row to 9_900, field, claimed = false))
        assertNull("a queued message typed in does not fly from the composer into the chat", handOffFrom(QueuedMessage("x", state = "sending", createdAt = 9_900), 10_000, null, field, claimed = false))
    }

    @Test fun theReplyQuotesTheNewestSteerItTookAndNotYetSaved() {
        val older = QueuedMessage("Only direct flights", state = "accepted", kind = "steer", createdAt = 1)
        val newer = QueuedMessage("Under 300 euros", state = "accepted", kind = "steer", createdAt = 2)
        val sending = QueuedMessage("Window seat", state = "sending", kind = "steer", createdAt = 3)
        val saved = QueuedMessage("Morning only", state = "accepted", kind = "steer", rowId = "42", createdAt = 4)
        val queued = QueuedMessage("Compare hotels", createdAt = 5)
        assertEquals(newer, joinedSteer(listOf(older, newer, sending, saved, queued), emptyList(), replying = true))
        assertNull("no reply runs", joinedSteer(listOf(older, newer), emptyList(), replying = false))
        assertNull("nothing taken yet", joinedSteer(listOf(sending, queued), emptyList(), replying = true))
    }

    @Test fun aSteerThatOutlivedItsTurnIsNeverQuotedInALaterReply() {
        val steerAt = 1_780_000_000_000L
        val stale = QueuedMessage("use the other browser window instead", state = "accepted", kind = "steer", createdAt = steerAt, sentAt = steerAt)
        val laterPrompt = dev.hermes.android.Message("905", "user", "continue", sessionId = "chat-a", recordedAt = steerAt + 7_450_000)
        assertNull("a saved prompt after it started a newer turn", joinedSteer(listOf(stale), listOf(laterPrompt), replying = true))
        val drained = QueuedMessage("Compare hotels", state = "sending", createdAt = steerAt + 60_000)
        assertNull("a message of the owner's that went after it started a newer turn", joinedSteer(listOf(stale, drained), emptyList(), replying = true))
        val earlierPrompt = dev.hermes.android.Message("901", "user", "Fix the stray section", sessionId = "chat-a", recordedAt = steerAt - 60_000)
        val steerRow = dev.hermes.android.Message("903", "user", "an older steer", sessionId = "chat-a", recordedAt = steerAt + 5_000, displayKind = "steer")
        assertEquals("prompts before it, and other steers, keep it", stale, joinedSteer(listOf(stale), listOf(earlierPrompt, steerRow), replying = true))
    }

    @Test fun theGhostMovesInAStraightLineBetweenItsTwoPlaces() {
        val to = Rect(110f, 300f, 400f, 360f)
        assertEquals(row, lerpRect(row, to, 0f))
        assertEquals(to, lerpRect(row, to, 1f))
        assertEquals(Rect(60f, 600f, 350f, 660f), lerpRect(row, to, .5f))
    }
}
