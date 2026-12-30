package dev.hermes.android.chatqa

import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.json
import dev.hermes.android.interruptedCopySettledBy
import dev.hermes.android.interruptedFrameAdmission
import dev.hermes.android.openRunCopyAwaitingSettlement
import dev.hermes.android.core.SseEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REVIEW-DELTA6-129 NIT 2: settleOpenRun runs from noteOutboxFrame only on a closed chat's done frame with status interrupted, and it settles the
 * accepted copy an admission left behind. The shared body was covered by the reopen case; this covers the call site's inputs and the copy it settles,
 * so a frame that is not an interrupted done, or a copy already settled, never reaches it.
 */
class SettleOpenRunCallSiteTest {
    private fun frame(type: String, payload: org.json.JSONObject) = SseEvent(type, payload.toString())

    @Test fun onlyAnInterruptedDoneFrameNamesAnAdmission() {
        assertEquals("admission-a", interruptedFrameAdmission(frame("done", json("status" to "interrupted", "turn_admission_id" to "admission-a"))))
        assertEquals("the named stamp alone answers", "admission-b", interruptedFrameAdmission(frame("done", json("status" to "interrupted", "admission_id" to "admission-b"))))
        assertEquals("both stamps agreeing is one admission", "admission-c",
            interruptedFrameAdmission(frame("done", json("status" to "interrupted", "turn_admission_id" to "admission-c", "admission_id" to "admission-c"))))
        assertEquals("no admission named at all", "", interruptedFrameAdmission(frame("done", json("status" to "interrupted"))))
        assertEquals("two different admissions settle none", "", interruptedFrameAdmission(
            frame("done", json("status" to "interrupted", "turn_admission_id" to "admission-a", "admission_id" to "admission-z"))))
        assertNull("a completed frame is not a Stop", interruptedFrameAdmission(frame("done", json("status" to "completed", "turn_admission_id" to "admission-a"))))
        assertNull("a token is not a frame", interruptedFrameAdmission(frame("token", json("status" to "interrupted", "turn_admission_id" to "admission-a"))))
        assertNull("a cancel is not the done frame", interruptedFrameAdmission(frame("cancel", json("status" to "interrupted", "turn_admission_id" to "admission-a"))))
    }

    @Test fun aStopBelongsToItsExecutionEvenWhenTheRuntimeIsReused() {
        val stop = dev.hermes.android.TurnStop(100, 2, "own")
        val same = json("turn_generation" to 2, "turn_admission_id" to "own", "status" to "interrupted")
        val next = json("turn_generation" to 3, "turn_admission_id" to "desktop", "status" to "interrupted")
        assertTrue(stop.matches(same))
        assertFalse(stop.matches(next))
        assertFalse(stop.endsAt(frame("server_turn_started", same)))
        assertTrue(stop.endsAt(frame("server_turn_started", next)))
        assertTrue(stop.endsAt(frame("done", same)))
        assertTrue(stop.endsAt(frame("done", same.put("status", "completed"))))
        assertTrue(stop.endsAt(frame("error", same)))
        val legacy = dev.hermes.android.TurnStop(100, null, "")
        assertFalse(legacy.endsAt(frame("server_turn_started", json("_replayed" to true))))
        assertTrue(legacy.endsAt(frame("server_turn_started", json())))
        assertTrue(legacy.endsAt(frame("done", json())))
    }

    @Test fun theAcceptedCopyOfThatAdmissionIsTheOneSettled() {
        val accepted = QueuedMessage("The turn the owner stopped", state = "accepted", admissionId = "admission-a")
        assertTrue(interruptedCopySettledBy(accepted, "admission-a"))
        assertFalse("another admission is left alone", interruptedCopySettledBy(accepted, "admission-z"))
        assertFalse("nothing named settles nothing", interruptedCopySettledBy(accepted, ""))
        assertFalse("a steer is not the open run", interruptedCopySettledBy(accepted.copy(kind = "steer"), "admission-a"))
        assertFalse("an already settled copy is not settled again", interruptedCopySettledBy(accepted.copy(state = "settled"), "admission-a"))
        assertFalse("a queued copy was never accepted", interruptedCopySettledBy(accepted.copy(state = "queued"), "admission-a"))
        assertFalse("a copy with no admission is not matched by name", interruptedCopySettledBy(accepted.copy(admissionId = ""), "admission-a"))
    }

    @Test fun settleOpenRunReadsOnlyTheCopyStillWaitingForItsRow() {
        val waiting = QueuedMessage("Waiting for its saved row", state = "accepted", admissionId = "admission-a")
        assertTrue(openRunCopyAwaitingSettlement(waiting))
        assertTrue("an unconfirmed copy is read again too", openRunCopyAwaitingSettlement(waiting.copy(state = "unknown")))
        assertFalse("a copy with its row needs no re-read", openRunCopyAwaitingSettlement(waiting.copy(rowId = "41")))
        assertFalse("no admission, nothing to read", openRunCopyAwaitingSettlement(waiting.copy(admissionId = "")))
        assertFalse("a steer is not the open run", openRunCopyAwaitingSettlement(waiting.copy(kind = "steer")))
        assertFalse("a queued copy has no admission yet", openRunCopyAwaitingSettlement(waiting.copy(state = "queued")))
    }
}
