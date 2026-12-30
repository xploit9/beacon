package dev.hermes.android

import dev.hermes.android.core.*
import dev.hermes.android.push.noticeReviewId
import dev.hermes.android.push.noticeReviewEnded
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class NotificationReviewAndOutboxTest {
    private val kind = "approval"
    private fun card(id: String) = json("id" to "frame-$id", "approval_id" to id)
    private val both = ChatState().promptsListed(kind, card("A"), listOf(card("B")), 10, 0)

    @Test fun reviewOfSecondApprovalShowsOnlyItsBoundCardFirst() {
        val id = noticeReviewId(json("request_id" to "frame-B"))
        val reviewed = requireNotNull(both.reviewPrompt(kind, id, 20))
        assertEquals("B", reviewed.approval?.string("approval_id"))
        assertEquals(listOf("A"), reviewed.waitingApprovals.map { it.string("approval_id") })
        val refreshed = reviewed.promptsListed(kind, card("A"), listOf(card("B")), 30, 25)
        assertEquals("B", refreshed.approval?.string("approval_id"))
        assertEquals("A", refreshed.promptEnded("B", 40).approval?.string("approval_id"))
        val legacy = noticeReviewId(json("request_id" to "srq-b", "review_request_id" to "B"))
        assertEquals("B", both.reviewPrompt(kind, legacy, 20)?.approval?.string("approval_id"))
    }

    @Test fun missingBoundApprovalHasNoReviewTarget() {
        val current = both.promptEnded("B", 20)
        assertNull(current.reviewPrompt(kind, noticeReviewId(json("request_id" to "B")), 30))
        assertTrue(noticeReviewEnded(json("request_id" to "A", "state" to "pending"), "B"))
        assertTrue(noticeReviewEnded(json("request_id" to "B", "state" to "settled"), null))
        assertTrue(noticeReviewEnded(json("state" to "answered"), null))
        assertFalse(noticeReviewEnded(json("state" to "pending"), null))
        assertFalse(noticeReviewEnded(json("request_id" to "B", "state" to "pending"), "B"))
        assertEquals("A", current.approval?.string("approval_id"))
    }

    @Test fun oldNoticeOpensTheCurrentCard() {
        for (route in listOf(JSONObject(), json("request_id" to JSONObject.NULL), json("request_id" to " "), json("review_request_id" to "B"))) {
            assertEquals("A", both.reviewPrompt(kind, noticeReviewId(route), 20)?.approval?.string("approval_id"))
        }
    }

    @Test fun closedChatReconnectPairsObservedTimeWithItsUndatedUserRow() {
        val scope = Scope("https://example.invalid", "synthetic", "default", "closed-chat")
        val queued = QueuedMessage("same words", id = "copy", createdAt = 100, outcome = OFFLINE_OUTCOME, submissionId = "submission-b")
        val draft = Draft.decode(Draft(queued = listOf(queued)).encode())
        val item = requireNotNull(nextOutboxToSend(draft))
        val record = PendingSend.create(scope, Draft(item.text), item).copy(sentAt = 1_800_000_000_000)
        val after = item.offlineAccepted(record, json("admission_id" to "admission"))
        // The outbox removes the accepted copy. Only the scoped time receipt survives reopening the chat.
        val times = buildMap { putOutboxSendTime(record, rowId = "") }
        fun row(id: Int, submission: String, role: String = "user") = json("row_id" to id, "role" to role, "content" to item.text,
            "display_metadata" to json("submission_id" to submission))
        val own = row(17, item.submissionId)
        assertEquals(record.sentAt, observedRowTime(own, times))
        assertEquals(0L, observedRowTime(row(16, "submission-a"), times))
        assertEquals(0L, observedRowTime(row(18, item.submissionId, "assistant"), times))
        assertEquals(record.sentAt, after.sentAt)
        val linkedTimes = buildMap { putOutboxSendTime(record, rowId = "17") }
        assertEquals(mapOf("message-time:user:17" to record.sentAt.toString()), linkedTimes)
        assertEquals(record.sentAt, observedRowTime(own, linkedTimes))
        assertTrue(buildMap { putOutboxSendTime(record.copy(sentAt = 0), rowId = "17") }.isEmpty())
    }
}
