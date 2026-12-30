package dev.hermes.android

import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompressedSteerTest {
    @Test fun queuedSteerSettlesFromCompressedHistory() = settlesFromCompressedHistory("accepted")

    @Test fun steerWithSocketClosedBeforeAcknowledgementSettlesFromCompressedHistory() = settlesFromCompressedHistory("unknown")

    @Test fun anEmptyReceiptKeepsTheCopyPendingUntilCompactedHistoryShowsIt() {
        val copy = QueuedMessage("Use the shorter answer", id = "steer-455", state = "unknown", kind = "steer", afterRowId = "40")
        val pending = steerAfterTurn(copy, json("pending_steer" to ""))
        assertTrue(pending.unconfirmedSteer())
        assertFalse(pending.inBox())
        val older = json("row_id" to 39, "role" to "user", "display_kind" to "steer", "content" to copy.text)
        val delivered = json("row_id" to 51, "role" to "user", "display_kind" to "steer", "content" to "Another request\n${copy.text}")
        assertEquals(pending, steersPairedOnRender(listOf(pending), listOf(older)).single())
        val settled = steersPairedOnRender(listOf(pending), listOf(older, delivered)).single()
        assertEquals("sent" to "51", settled.state to settled.rowId)
    }

    @Test fun aSavedFalseFailureOnlyBecomesSentWhenHistoryPairsItsRow() {
        val copy = QueuedMessage("Use the shorter answer", id = "steer-455", state = "settled", outcome = "cancelled", steeredTurn = "admission-a")
        val prompt = json("row_id" to 40, "role" to "user", "content" to "Start the answer")
        val unpaired = steersPairedOnRender(listOf(copy), listOf(prompt)).single()
        assertEquals(copy, unpaired)
        assertTrue(unpaired.inBox())
        assertEquals(QueueBoxAction.Retry, queueBoxAction(unpaired, replying = false))

        val saved = json("row_id" to 51, "role" to "user", "display_kind" to "steer", "content" to copy.text)
        val paired = steersPairedOnRender(listOf(copy), listOf(prompt, saved)).single()
        assertEquals("steer" to "sent", paired.kind to paired.state)
        assertEquals("51", paired.rowId)
        assertFalse(paired.inBox())
        assertEquals(copy.submissionId, paired.submissionId)
    }

    @Test fun aDroppedSteerWithoutItsCompactedHistoryRowEndsNotSentAndRetryable() {
        val copy = QueuedMessage("Stop before the next step", id = "steer-455", state = "settled", kind = "steer",
            outcome = UNCONFIRMED_OUTCOME, afterRowId = "40", steeredTurn = "admission-a")
        val pending = recheckedSteer(copy, json("pending_steer" to ""), emptyList(), historyReached = false)
        assertTrue(pending.unconfirmedSteer())
        assertFalse(pending.inBox())
        val settled = recheckedSteer(copy, json("pending_steer" to ""), emptyList(), historyReached = true)
        assertEquals("queue" to "settled", settled.kind to settled.state)
        assertEquals(NOT_SENT_OUTCOMES.first(), settled.outcome)
        assertEquals("", settled.steeredTurn)
        assertEquals(QueueBoxAction.Retry, queueBoxAction(settled, replying = false))
    }

    @Test fun compactedHistoryCoversOnlyACompletePageOrARowAtTheCopysBoundary() {
        val copy = QueuedMessage("Dropped after Stop", id = "steer-455", state = "settled", kind = "steer", afterRowId = "40")
        assertTrue(compactedHistoryCovers(copy, emptyList(), historyTruncated = false))
        assertFalse(compactedHistoryCovers(copy, emptyList(), historyTruncated = true))
        assertFalse(compactedHistoryCovers(copy, listOf(json("row_id" to 41, "role" to "assistant")), historyTruncated = true))
        assertTrue(compactedHistoryCovers(copy, listOf(json("row_id" to 40, "role" to "assistant")), historyTruncated = true))
    }

    private fun settlesFromCompressedHistory(state: String) {
        val copy = QueuedMessage("Please make it shorter", id = "steer-455", state = state, kind = "steer")
        // Hermes delivered the steer as a standalone user row. The History window has moved past
        // the original prompt, and the turn receipt only names that prompt.
        val rows = listOf(
            json("row_id" to 51, "role" to "user", "display_kind" to "steer", "content" to copy.text),
            json("row_id" to 52, "role" to "assistant", "content" to "Synthetic answer"),
        )
        val saved = turnSteerRows(rows, listOf(40L))
        val settled = steerAfterTurn(copy, json("pending_steer" to ""), saved)
        assertFalse("A delivered steer must never offer Retry or Remove", settled.inBox())
        assertEquals("sent" to "51", settled.state to settled.rowId)
    }
}
