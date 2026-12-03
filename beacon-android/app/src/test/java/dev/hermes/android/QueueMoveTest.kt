package dev.hermes.android

import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * queue-design-129 (Root msg_738748c33d3f): the rules behind dragging a waiting message to another place in line and Undo of a Remove.
 * The view model applies them through moveQueued / restoreQueued (rewriteQueue saves the draft; nothing is posted). Synthetic words only.
 * The next to go is read with the production selector ([queueHead], the drain's phoneQueueHead): an older message Hermes already has
 * (accepted) is the head and blocks the line until it settles (REVIEW-5LANES-129 #7; the drain itself is covered on a device, QueueDesignUiTest).
 */
class QueueMoveTest {
    private val sent = QueuedMessage("Already with Hermes", state = "accepted", createdAt = 100)
    private val a = QueuedMessage("Compare hotels", createdAt = 200)
    private val b = QueuedMessage("Pack a charger", createdAt = 300)
    private val refused = QueuedMessage("Only direct flights", state = "settled", outcome = "cancelled", createdAt = 400)
    private val c = QueuedMessage("Under 300 euros", createdAt = 500)
    private val queue = listOf(sent, a, b, refused, c)

    /** Hermes' row for the accepted one is saved: it settles, and the line moves on. */
    private fun settled(queued: List<QueuedMessage>) = queued.map { if (it.id == sent.id) it.copy(state = "sent", rowId = "4") else it }

    @Test fun movingAMessageToTheFrontMakesItTheNextToGo_andKeepsTheSetOfTimes() {
        val moved = movedQueue(queue, c.id, 0)!!
        assertEquals(listOf(c.id, a.id, b.id, refused.id), queueBoxItems(moved).map { it.id })
        assertEquals("the box keeps its set of times", listOf(200L, 300L, 400L, 500L), queueBoxItems(moved).map { it.createdAt })
        assertEquals("the one Hermes already has blocks first", sent.id, queueHead(moved)?.id)
        assertEquals("once it settles, the moved one goes next", c.id, queueHead(settled(moved))?.id)
        assertEquals("what Hermes has is untouched", sent, moved.first())
        assertEquals("words, ids and states are untouched", queue.map { it.id to it.text }.toSet(), moved.map { it.id to it.text }.toSet())
    }

    @Test fun theNewOrderSurvivesARestart() {
        val moved = movedQueue(queue, a.id, 2)!!
        val reopened = Draft.decode(Draft(queued = moved).encode()).queued
        assertEquals(listOf(b.id, refused.id, a.id, c.id), queueBoxItems(reopened).map { it.id })
        assertEquals(sent.id, queueHead(reopened)?.id)
        assertEquals(b.id, queueHead(settled(reopened))?.id)
    }

    @Test fun aMoveOfARowThatLeftTheBoxOrOfOneNotWaitingDoesNothing() {
        assertNull("it left the box (sending)", movedQueue(queue.map { if (it.id == b.id) it.copy(state = "sending") else it }, b.id, 0))
        assertNull("a message not sent is not dragged", movedQueue(queue, refused.id, 0))
        assertNull("not in the queue", movedQueue(queue, "gone", 0))
        assertNull("to its own place", movedQueue(queue, a.id, 0))
    }

    @Test fun anOutOfRangePlaceMeansTheEnd() {
        assertEquals(listOf(b.id, refused.id, c.id, a.id), queueBoxItems(movedQueue(queue, a.id, 99)!!).map { it.id })
        assertEquals(listOf(c.id, a.id, b.id, refused.id), queueBoxItems(movedQueue(queue, c.id, -3)!!).map { it.id })
    }

    @Test fun undoPutsTheRemovedMessageBackExactlyAndAtItsPlace() {
        val withFile = b.copy(attachments = listOf(dev.hermes.android.core.json("name" to "passport-scan.jpg", "staged_file" to true)), held = "Stopped.")
        val restored = restoredQueue(queue.filterNot { it.id == b.id }, withFile)!!
        assertEquals(withFile, restored.single { it.id == b.id })
        assertEquals(listOf(a.id, b.id, refused.id, c.id), queueBoxItems(restored).map { it.id })
        assertEquals("the list itself keeps creation order", listOf(sent.id, a.id, b.id, refused.id, c.id), restored.map { it.id })
    }

    @Test fun undoIsRefusedWhenTheMessageIsAlreadyThere() {
        assertNull(restoredQueue(queue, b))
    }
}
