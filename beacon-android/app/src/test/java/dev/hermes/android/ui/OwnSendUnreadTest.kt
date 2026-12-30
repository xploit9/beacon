package dev.hermes.android.ui

import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.finishSendWait
import dev.hermes.android.settledByRead
import org.junit.Assert.assertEquals
import org.junit.Test

/** The unread line skips his own send on its way and after, also with another message waiting behind it. */
class OwnSendUnreadTest {
    private fun queued(text: String, id: String, submission: String = id, state: String = "queued") =
        QueuedMessage(text, id = id, state = state, submissionId = submission)

    @Test fun waitingLastsThroughTheReceiptAndEndsWithItsOwnLook() {
        val first = ChatState(uncertain = "tap", status = "Sending", projectionReady = false)
        assertEquals(true, chatTranscriptShown(first))
        assertEquals(true, waitingForReply(first))
        assertEquals(false, sendReceived(first))
        val item = queued("Hello", "tap", "sub", "accepted").copy(admissionStatus = "queued")
        val receipt = first.copy(raw = json("_display_submission_id" to "sub"), queued = listOf(item))
        assertEquals(false, chatSendInFlight(receipt))
        assertEquals(true, waitingForReply(receipt))
        assertEquals(true, sendReceived(receipt))
        assertEquals(BeaconPresence.Thinking, chatPresenceOf(receipt, false))
        assertEquals("thinking…", chatHeaderSubtitle(true, false, false, "", false, liveStatusLine(receipt)))
        assertEquals(receipt, receipt.finishSendWait("another"))
        assertEquals(false, waitingForReply(receipt.finishSendWait("tap")))
        assertEquals(false, sendReceived(receipt.finishSendWait("tap")))
        assertEquals("Working", receipt.copy(status = "Working", streamId = "live").finishSendWait("tap").status)
        assertEquals(false, waitingForReply(receipt.copy(approval = json())))
        assertEquals(false, waitingForReply(receipt.copy(clarification = json())))
        assertEquals(false, waitingForReply(receipt.copy(queued = listOf(item.copy(kind = "steer")))))
        assertEquals(false, waitingForReply(receipt.copy(status = "Failed")))
    }

    @Test fun ownSendIsTheOneOnItsWayBeforeAndAfterHermesSaysYes() {
        val onItsWay = queued("A", "send-a", "sub-a", state = "sending")
        val waiting = queued("B", "send-b", "sub-b")
        val before = ChatState(raw = json("_display_submission_id" to "old-turn"), uncertain = "send-a", queued = listOf(onItsWay, waiting))
        assertEquals("his send on its way counts before the waiting one", "sub-a", ownSendSubmissionId(before))
        val after = ChatState(raw = json("_display_submission_id" to "sub-a"), queued = listOf(waiting))
        assertEquals("the acknowledged send counts after Hermes' yes", "sub-a", ownSendSubmissionId(after))
        val stillMarked = ChatState(raw = json("_display_submission_id" to "sub-a"), uncertain = "send-a",
            queued = listOf(queued("A", "send-a", "sub-a", state = "sent"), waiting))
        assertEquals("the accepted send counts while the next one waits", "sub-a", ownSendSubmissionId(stillMarked))
    }

    @Test fun aPendingDirectSendCountsBeforeHermesSaysYesEvenWithAQueuedRow() {
        val waiting = queued("B", "send-b", "sub-b")
        val pending = queued("A", "send-a", "sub-a", state = "sending")
        val chat = ChatState(raw = json("_display_submission_id" to "old-turn"), uncertain = "send-a", queued = listOf(waiting, pending))
        assertEquals("the pending copy is the send on its way, not the old display id", "sub-a", ownSendSubmissionId(chat))
        val alone = ChatState(raw = json("_display_submission_id" to "old-turn"), uncertain = "send-a", queued = listOf(pending))
        assertEquals("a single send on its way counts too", "sub-a", ownSendSubmissionId(alone))
    }

    /**
     * Red before the repair: a plain send on its way has nothing queued behind it and no `_display_submission_id` until Hermes' yes, so it named no
     * send at all. Hermes writes its row from the admission's own event while that yes is still held, and the "New messages" line stood over it.
     */
    @Test fun aDirectSendOnItsWayNamesItselfBeforeHermesSaysYes() {
        // PendingSend.create gives a send nothing queued its own id as its submission id.
        val chat = ChatState(uncertain = "send-a")
        assertEquals("the send on its way names its own id", "send-a", ownSendSubmissionId(chat))
        assertEquals("the send on its way wins over the turn displayed before it", "send-a",
            ownSendSubmissionId(chat.copy(raw = json("_display_submission_id" to "old-turn"))))
        val rows = listOf(Message.from(json("role" to "user", "text" to "Book the train", "row_id" to 900, "id" to 900,
            "timestamp" to 1_780_000_090.0, "display_metadata" to json("submission_id" to "send-a")), 0, "chat-a"))
        val seenThrough = 1_780_000_020_000L
        val own = ownSendRowIndex(rows.withIndex().toList(), ownSendSubmissionId(chat), null, seenThrough)
        assertEquals("his own row is the send on its way", 0, own)
        val shown = (if (own < 0) rows else rows.take(own)).map { RenderedUnreadRow(it.id, listOf(it)) }
        assertEquals("his own words are marked as missed", null, firstUnreadRowKey(shown, unread = true, seenThrough = seenThrough))
    }

    @Test fun theDisplayedSendCountsWithNothingWaitingAndAfterTheTurnEnded() {
        val idle = ChatState(raw = json("_display_submission_id" to "sub-a"), status = "Working")
        assertEquals("after the yes", "sub-a", ownSendSubmissionId(idle))
        val ended = idle.copy(status = "")
        assertEquals("after the turn ended", "sub-a", ownSendSubmissionId(ended))
        assertEquals("a queued copy is the fallback when nothing was displayed", "sub-a",
            ownSendSubmissionId(ChatState(queued = listOf(queued("A", "send-a", "sub-a")))))
    }

    /**
     * F2 part 2 (25 Dec): on a phone in use — a base stored for the profile, so a row newer than it reads unread — the first send of a new chat leaves
     * the page's send-before-read flag under the blank page it was tapped on, and the id its create brings resets it (ChatScreen.kt:2445). Nothing names
     * the send then. His own words are no news with or without a name; the name still keeps the reply to them out of what he missed.
     */
    @Test fun aUsedPhoneNeverReadsHisFirstRowAsMissed() {
        val base = 1_779_999_960_000L
        val at = 1_780_000_040_000L
        val seenThrough = chatSeenThrough(null, base, null)
        val rows = listOf(
            Message.from(json("role" to "user", "text" to "Book the train", "row_id" to 700, "id" to 700,
                "timestamp" to 1_780_000_040.0, "display_metadata" to json("submission_id" to "send-a")), 0, "new-1"),
            Message.from(json("role" to "assistant", "text" to "Booked.", "row_id" to 701, "id" to 701, "timestamp" to 1_780_000_050.0), 1, "new-1"))
        assertEquals("a base and no glance: the chat's row is unread", true, chatUnread(at, null, base, open = false))
        val unnamed = ownSendRowIndex(rows.withIndex().toList(), ownSendSubmissionId(ChatState()), null, seenThrough)
        assertEquals("the id its create brought left nothing naming his send", -1, unnamed)
        assertEquals("so the line stands on the reply, never on his own words", "701",
            firstUnreadRowKey(rows.map { RenderedUnreadRow(it.id, listOf(it)) }, unread = true, seenThrough = seenThrough))
        val named = ownSendRowIndex(rows.withIndex().toList(), ownSendSubmissionId(ChatState(uncertain = "send-a")), null, seenThrough)
        assertEquals("the page naming his send is what skips it", 0, named)
        assertEquals("and then the line has nothing to stand on", null,
            firstUnreadRowKey(rows.take(named).map { RenderedUnreadRow(it.id, listOf(it)) }, unread = true, seenThrough = seenThrough))
    }

    /**
     * F2 (25 Dec): the read that found his send's row settled the page with no id at all, so that row stood under "New messages" until Hermes' own yes
     * came. A settled read now names the send that made it, as `accepted()` does, so the line covers another's rows only.
     */
    @Test fun aReadThatFoundHisSendRowNamesItBeforeHermesSaysYes() {
        val scope = Scope("https://ui-fixture.invalid", "owner", "profile", "chat-a")
        val words = "Synthetic words the row was saved with"
        val send = PendingSend("send-a", scope, Draft(words), admissionId = "adm-1")
        val rows = listOf(Message.from(json("role" to "user", "text" to words, "row_id" to 900, "id" to 900,
            "timestamp" to 1_780_000_090.0, "display_metadata" to json("submission_id" to "send-a")), 0, "chat-a"))
        val seenThrough = 1_780_000_020_000L
        // Before the repair the read cleared the send and named nothing, so nothing could skip his own row: it was offered as missed.
        val unsaid = ChatState(uncertain = "", status = "")
        assertEquals("nothing named the send, so his row looked like another's", -1,
            ownSendRowIndex(rows.withIndex().toList(), ownSendSubmissionId(unsaid), null, seenThrough))
        val settled = ChatState(uncertain = "send-a", status = "Working").settledByRead(send,
            json("status" to "started", "user_row_id" to 900, "admission_id" to "adm-1"))
        assertEquals("the settled page says nothing is unconfirmed", "" to "", settled.uncertain to settled.status)
        assertEquals("and names the send that made the row", "send-a", ownSendSubmissionId(settled))
        assertEquals("under the admission it went in", "adm-1", settled.raw.string("_display_admission_id"))
        val own = ownSendRowIndex(rows.withIndex().toList(), ownSendSubmissionId(settled), null, seenThrough)
        assertEquals("his own row is the one it names", 0, own)
        val shown = (if (own < 0) rows else rows.take(own)).map { RenderedUnreadRow(it.id, listOf(it)) }
        assertEquals("so the line never stands over his own words", null, firstUnreadRowKey(shown, unread = true, seenThrough = seenThrough))
    }
}
