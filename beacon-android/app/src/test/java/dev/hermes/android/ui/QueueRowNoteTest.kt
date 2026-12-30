package dev.hermes.android.ui

import dev.hermes.android.FILE_NOT_SENT_OUTCOME
import dev.hermes.android.OFFLINE_OUTCOME
import dev.hermes.android.QueueBoxAction
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import dev.hermes.android.queueHead
import dev.hermes.android.waitingForConnection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 214 (UX-IDEAS-R2): a row whose file could not get through says what it can still do, and a row with no file is never blamed on an upload.
 * Synthetic ids only.
 */
class QueueRowNoteTest {
    @Test fun aHoldTakesPrecedenceOverTheSavedOfflineOutcome() {
        val held = QueuedMessage("Waiting", outcome = OFFLINE_OUTCOME, held = "Answer the request first.")
        assertEquals(emptyList<String>(), queueRowNote(held, offline = true))
        assertEquals(QueueRowLook.Held, queueRowLook(held))
        assertEquals(QueueBoxAction.Send, queueRowAction(held, replying = false, question = false))
    }

    @Test fun theQueueReadsTheLiveBarWhenItPaintsTheOfflineNote() {
        val waiting = QueuedMessage("Waiting", state = "queued", outcome = OFFLINE_OUTCOME)
        assertEquals(listOf("Offline"), queueRowNote(waiting, offline = true))
        assertEquals(listOf("Waiting"), queueRowNote(waiting, offline = false))
        assertTrue(waiting.waitingForConnection())
        assertEquals(listOf("Not sent yet. Hermes refuses the connection."), queueRowNote(waiting, refused = true, offline = false))
        assertEquals(listOf("Not sent"), queueRowNote(spent(), offline = false))
    }

    private val file = json("name" to "Synthetic report.pdf", "size" to 2048)
    private fun spent(text: String = "Thoughts on the plan", vararg attachments: org.json.JSONObject) =
        QueuedMessage(text, attachments.toList(), state = "queued", outcome = FILE_NOT_SENT_OUTCOME)

    @Test fun aTextOnlyRowWhoseLinkWasSpentIsPlainlyNotSent() {
        assertEquals("an upload cannot fail for a row with no file", listOf("Not sent"), queueRowNote(spent()))
        assertEquals("and it reads as not sent, not as waiting", QueueRowLook.NotSent, queueRowLook(spent()))
    }

    @Test fun aRowWhoseFileDidNotGetThroughStillSaysWhy() {
        assertEquals(listOf("Not sent", "Upload failed"), queueRowNote(spent("Here it is", file)))
        assertEquals(QueueRowLook.NotSent, queueRowLook(spent("Here it is", file)))
    }

    @Test fun aWaitingRowAndAHeldOneStillSayNothing() {
        assertEquals("nothing has failed yet", emptyList<String>(), queueRowNote(QueuedMessage("Here it is", listOf(file))))
        assertEquals("its reason is the line above the box", emptyList<String>(),
            queueRowNote(QueuedMessage("Here it is", listOf(file), held = "Stopped.")))
    }

    @Test fun aFailedFileRowWithWordsOffersSendingThemAlone() {
        assertEquals(QueueFileAction.SendWithoutFile, queueFileAction(spent("Here it is", file)))
    }

    @Test fun aFailedFileRowWithNoWordsOffersRemovingTheFile() {
        assertEquals(QueueFileAction.RemoveFile, queueFileAction(spent("", file)))
    }

    @Test fun nothingElseOffersAFileAction() {
        assertEquals("a waiting row's file has not failed yet", QueueFileAction.None,
            queueFileAction(QueuedMessage("Here it is", listOf(file))))
        assertEquals("a row with no file has none to send without or remove", QueueFileAction.None, queueFileAction(spent()))
        assertEquals("a cancelled row was not stopped by its file", QueueFileAction.None,
            queueFileAction(QueuedMessage("Here it is", listOf(file), state = "settled", outcome = "cancelled")))
        assertEquals("a row Hermes already holds", QueueFileAction.None,
            queueFileAction(QueuedMessage("Here it is", listOf(file), state = "settled", outcome = "completed", rowId = "41")))
    }

    /** Row 512: a message Hermes refused at the door says why instead of "Offline", and it still waits on the path that sends it by itself. */
    @Test fun aWaitingRowHermesRefusedAtTheDoorSaysWhyAndStillGoesByItself() {
        val waiting = QueuedMessage("Here it is", outcome = OFFLINE_OUTCOME)
        assertEquals("nothing was refused: the phone's own offline line", listOf("Offline"), queueRowNote(waiting))
        assertEquals("the refusal replaces the offline line, it does not stand beside it",
            listOf("Not sent yet. Hermes refuses the connection."), queueRowNote(waiting, refused = true))
        assertTrue("it waits on the box's own path, so it goes once Hermes takes it", waiting.waitingForConnection())
        assertEquals("no Send or Retry: the row's own button is the connection check",
            QueueBoxAction.None, queueRowAction(waiting, replying = false, question = false))
        assertEquals("that button, while it waits on the refusal",
            QueueBoxAction.CheckConnection, queueRowAction(waiting, replying = false, question = false, refused = true))
        assertEquals("a row that was really not sent keeps its own words",
            listOf("Not sent"), queueRowNote(QueuedMessage("Here it is", state = "settled", outcome = "cancelled"), refused = true))
        assertEquals("and its Retry: the reason is for a row that still waits",
            QueueBoxAction.Retry, queueRowAction(QueuedMessage("Here it is", state = "settled", outcome = "cancelled"),
                replying = false, question = false, refused = true))
    }

    /** Row 512 repair: two messages wait behind one refusal; only the head says Hermes refuses, and the one behind it never says Offline beside it. */
    @Test fun theRowBehindARefusalSaysNothingRatherThanOffline() {
        val waiting = QueuedMessage("Here it is", outcome = OFFLINE_OUTCOME)
        assertEquals("nothing beside the first row's reason", emptyList<String>(), queueRowNote(waiting, behindRefusal = true))
        assertEquals("a row that is itself refused still says so", listOf("Not sent yet. Hermes refuses the connection."),
            queueRowNote(waiting, refused = true, behindRefusal = true))
        assertEquals("one that waits for its chat to reopen keeps its own words", listOf("Not sent"),
            queueRowNote(QueuedMessage("Here it is", state = "settled", outcome = "cancelled"), behindRefusal = true))
    }

    @Test fun twoMessagesRefusedAtTheDoorStillGoOneAfterTheOther() {
        val first = QueuedMessage("One", createdAt = 1L, outcome = OFFLINE_OUTCOME)
        val second = QueuedMessage("Two", createdAt = 2L, outcome = OFFLINE_OUTCOME)
        assertEquals("a refusal never makes a row Not sent, so the older one is still the head", first, queueHead(listOf(second, first)))
        assertEquals("and the next one follows once the first has gone", second, queueHead(listOf(second, first.copy(state = "sent"))))
    }
}
