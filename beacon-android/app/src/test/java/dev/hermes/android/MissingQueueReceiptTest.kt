package dev.hermes.android

import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A closed chat's claimed row whose pending receipt was lost: only proof or a canonical server without files lets its words go. */
class MissingQueueReceiptTest {
    private val claimed = QueuedMessage("First synthetic outbox entry", state = "sending", outcome = OFFLINE_OUTCOME)

    @Test fun aCanonicalClaimWithoutReceiptOrHistoryRowContinuesUnderItsSavedId() {
        val recovered = recoverMissingQueueRow(claimed, found = null, proved = null, canonical = true)!!
        assertEquals("queued", recovered.state)
        assertEquals(claimed.submissionId, recovered.submissionId)
        assertEquals(claimed.text, recovered.text)
    }

    @Test fun aRowAlreadyInHermesHistoryIsRetired() {
        assertNull(recoverMissingQueueRow(claimed, found = "43", proved = null, canonical = true))
    }

    @Test fun aCompletedTurnReceiptProvesTheRowWasSent() {
        val proved = recoverMissingQueueRow(claimed, found = null, proved = "43", canonical = true)!!
        assertEquals("sent", proved.state)
        assertEquals("43", proved.rowId)
        assertEquals("started", proved.admissionStatus)
    }

    @Test fun aClaimWithFilesOrWithoutNativeAuthorityIsNeverReplayed() {
        val withFile = claimed.copy(attachments = listOf(json("id" to "synthetic-file")))
        listOf(
            recoverMissingQueueRow(withFile, found = null, proved = null, canonical = true)!!,
            recoverMissingQueueRow(claimed, found = null, proved = null, canonical = false)!!,
        ).forEach {
            assertEquals("settled", it.state)
            assertEquals(UNCONFIRMED_OUTCOME, it.outcome)
        }
    }
}
