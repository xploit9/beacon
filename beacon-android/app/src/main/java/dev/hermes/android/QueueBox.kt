package dev.hermes.android

import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.data.historyRowId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.UUID

/**
 * Only what was sent to the agent is in the chat. A message the phone still holds waits in the box above the composer; a message Hermes
 * never started goes back to that box as "Not sent". These rules decide which of the two places a held message belongs to,
 * and the chat timeline and the box both read them, so a message is never in both places and never in neither.
 *
 * The phone has proof Hermes never took a message from one receipt only: outcome `cancelled`. Hermes settles `completed`, `interrupted`,
 * `rejected` and `failed` only for an admission it had started (settle_session_input), so those messages reached the agent, stay in the
 * chat and show two blue ticks. `cancelled` is reached only by cancelling a queued admission that never started (cancel_session_input). A refusal before any admission
 * can also be marked here when the phone has proof that Hermes refused the message before admission.
 */
internal val NOT_SENT_OUTCOMES = setOf("cancelled", CHAT_GONE_OUTCOME)

/**
 * H1b P0-1 (Root msg_f2774c2f5936): a box message carried from a chat Hermes deleted into the chat that replaces it. It is Not sent until the
 * owner's Retry sends it there: nothing goes into a new conversation by itself.
 */
internal const val CHAT_GONE_OUTCOME = "not_sent_chat_gone"

/** The outcomes Hermes settles only for a turn it started (settle_session_input): the message was started, whether the turn went well or not. */
internal val STARTED_OUTCOMES = setOf("completed", "interrupted", "rejected", "failed")

/**
 * Hermes cancelled this message before it started. A row id from Hermes means Hermes holds the message, whatever its turn did afterwards,
 * so only a message with no row id can be "not sent"; one with a row is shown as itself, in the chat.
 */
internal fun QueuedMessage.notSent(): Boolean = state == "settled" && outcome in NOT_SENT_OUTCOMES && rowId.isBlank()

/**
 * fixrev-send-129 (REVIEW-5LANES-129 MUST 1): a send Hermes can never name (a legacy route's lost answer), kept in the chat once its turn was over.
 * It may have arrived, so it keeps one grey tick and nothing offers to send it again; history shows it as its row when its words are found.
 */
internal const val UNCONFIRMED_OUTCOME = "unconfirmed"

/** D6: a message that never left the phone (Hermes was out of reach). It waits in the box as "Not sent" and goes by itself once Hermes answers again. */
internal const val OFFLINE_OUTCOME = "not_sent_offline"
internal fun QueuedMessage.waitingForConnection(): Boolean = state == "queued" && outcome == OFFLINE_OUTCOME
/** P2-3: the saved list (per account and profile) of chats holding messages that wait for Hermes. */
internal const val OFFLINE_OUTBOX_KIND = "offline-outbox"
internal const val QUEUED_OUTBOX_KIND = "queued-outbox"
internal fun QueuedMessage.waitsBehindTurn(): Boolean = kind == "queue" && state == "queued" && outcome.isBlank()

internal fun QueuedMessage.supersededGoalKickoff(kickoffTap: Long, mutationTap: Long): Boolean =
    sentAsGoal && goalResume.isBlank() && kind == "queue" && state == "queued" && admissionId.isBlank() &&
        rowId.isBlank() && deletedRetryChat.isBlank() && kickoffTap < mutationTap
/**
 * Row 512's last point: a look that answered reached Hermes, so a message it once refused is an ordinary one waiting behind the turn it found, not one
 * the link refused. Nothing else changes: a row on its way and a file that could not get through are no message waiting for the connection.
 */
internal fun QueuedMessage.refusalOver(): QueuedMessage = if (waitingForConnection()) copy(outcome = "") else this
internal fun QueuedMessage.sameAttempt(id: String, submission: String): Boolean = this.id == id && submissionId == submission
internal fun PendingSend.matches(item: QueuedMessage): Boolean = item.sameAttempt(id, submissionId)

internal fun outboxHead(draft: Draft, nowMs: Long = System.currentTimeMillis()): QueuedMessage? =
    queueHead(draft.queued.filter { it.state != "accepted" }, nowMs)

/** Row 213: a held prompt stays on this phone until its epoch-ms reset time. */
internal fun QueuedMessage.sendAtPending(nowMs: Long = System.currentTimeMillis()): Boolean =
    sendAtMs > 0L && nowMs < sendAtMs

/** A message in the box behind which his next one waits; one whose Send at time has not come, or that is held for his own Send, lets it pass. The Send button and the send itself read this one rule. */
internal fun QueuedMessage.goesBeforeANewOne(nowMs: Long = System.currentTimeMillis()): Boolean =
    takesQueuePlace(nowMs) && !sendAtPending(nowMs) && !heldForHisSend()

private fun QueuedMessage.takesQueuePlace(nowMs: Long) =
    kind == "queue" && state != "sent" && state != "settled" && !fileNotSent() && !(state == "queued" && sendAtPending(nowMs))

/** The moment the earliest message still waiting for its Send at comes due, else null: the one wake a composer standing open needs to keep its word true. */
internal fun nextSendAtMoment(queued: List<QueuedMessage>, nowMs: Long = System.currentTimeMillis()): Long? =
    queued.filter { it.kind == "queue" && it.state !in setOf("sent", "settled") && it.sendAtPending(nowMs) }.minOfOrNull { it.sendAtMs }

/** A chat he is not in: the wait for a cached Beacon chat's live history ended when he left it. */
internal fun nextOutboxToSend(draft: Draft, nowMs: Long = System.currentTimeMillis()): QueuedMessage? =
    outboxHead(draft, nowMs)?.takeIf { !it.heldForHisSend() && (it.waitingForConnection() || it.waitsBehindTurn()) }

/** The message whose own reset time comes next. */
internal fun outboxSendAtHead(draft: Draft, nowMs: Long = System.currentTimeMillis()): QueuedMessage? =
    draft.queued.filter { it.waitsBehindTurn() && it.held.isBlank() && it.sendAtPending(nowMs) }.minByOrNull { it.sendAtMs }

internal const val OUTBOX_QUIET_STREAM_MS = 60_000L

/** Two quiet reads with backoff, then wait for the conversation's next frame. */
internal suspend fun awaitOutboxStream(
    frames: ReceiveChannel<Boolean>,
    current: () -> Boolean,
    look: suspend () -> String?,
): Boolean {
    var quietReads = 0
    while (current()) {
        val next = if (quietReads < 2) withTimeoutOrNull(OUTBOX_QUIET_STREAM_MS * (quietReads + 1)) { frames.receiveCatching() }
            else frames.receiveCatching()
        if (!current()) return false
        if (next?.isClosed == true || next?.getOrNull() == true) {
            when (look()) {
                "idle" -> return current()
                "lost", "question", "held" -> return false
            }
            delay(1_000)
            return current() && look() == "idle" && current()
        }
        if (next == null) {
            quietReads++
            when (look()) {
                "idle" -> return current()
                "lost", "question", "held" -> return false
            }
        } else quietReads = 0
    }
    return false
}
/**
 * CHAT-121 follow-up 9: a waiting message whose file could not get through (AttachmentStalled: its tries failed, or its one text frame lost the socket
 * under it). It stays in the box as "Not sent" with its Send, saved so a restart keeps it, and goes again only on that tap: nothing sends it by itself.
 */
internal const val FILE_NOT_SENT_OUTCOME = "not_sent_file"
/**
 * A Send made on a cached Beacon chat waits under this one marker until that chat's live history settles. Each row already belongs to its own chat's box,
 * so the marker carries no account key: a 1.2.10 downgrade, which prints a held row's marker as the box's hold line, shows nothing of the account.
 */
internal const val BEACON_REOPEN_HOLD = "beacon-reopen"
internal fun QueuedMessage.waitsForBeaconReopen(): Boolean = held == BEACON_REOPEN_HOLD
internal fun QueuedMessage.heldForHisSend(): Boolean = held.isNotBlank() && !waitsForBeaconReopen()
internal fun QueuedMessage.fileNotSent(): Boolean = state == "queued" && outcome == FILE_NOT_SENT_OUTCOME
/** Its row's Send: a waiting message again. The try that failed reached nobody, so its bubble carries the time it goes out now. */
internal fun QueuedMessage.fileGoesAgain(): QueuedMessage = if (fileNotSent()) copy(outcome = "", sentAt = 0) else this

/** The line the chat shows above the box for a held message (TURN-121's hold): the first waiting one's reason, or "" when none is held. */
internal fun queuedHoldLine(queued: List<QueuedMessage>): String =
    queued.firstOrNull { it.state == "queued" && it.heldForHisSend() }?.held.orEmpty()

/**
 * Whether a box row says "Not sent": one Hermes never started, one that never left the phone while Hermes was out of reach (D6, the offline outbox),
 * and one whose file could not get through (chat join). A message merely waiting says nothing.
 */
internal fun queueBoxSaysNotSent(item: QueuedMessage): Boolean = item.state != "queued" || item.waitingForConnection() || item.fileNotSent()

/** In the box: waiting to be sent, or not sent. */
internal fun QueuedMessage.inBox(): Boolean = state == "queued" || notSent()

internal fun QueuedMessage.savingLocally(): Boolean = state == "saving_locally"

/** The box's rows, oldest first. */
internal fun queueBoxItems(queued: List<QueuedMessage>): List<QueuedMessage> = queued.filter { it.inBox() }.sortedBy { it.createdAt }

/** A stamped user row is proof that even a copy saved as waiting already reached Hermes. */
internal fun waitingRowsTaken(queued: List<QueuedMessage>, rows: List<JSONObject>): List<QueuedMessage> {
    if (rows.isEmpty() || queued.none(QueuedMessage::inBox)) return queued
    val pairs = submittedRowPairs(queued, rows, includeWaiting = true)
    if (queued.none { it.inBox() && it.id in pairs }) return queued
    return queued.map { item ->
        val row = pairs[item.id]
        if (item.inBox() && row != null) item.copy(rowId = row, state = "sent", outcome = "", held = "", admissionStatus = "started") else item
    }
}

internal fun queuePairedOnRender(queued: List<QueuedMessage>, rows: List<JSONObject>): List<QueuedMessage> =
    steersPairedOnRender(waitingRowsTaken(queued, rows), rows)

/** A page starting below the old row, or still holding its send under a new number, does not prove Undo. */
internal fun undoneCopy(copy: QueuedMessage, rowId: String, newer: List<JSONObject>): Boolean {
    val id = rowId.toLongOrNull()?.takeIf { it > 0 } ?: return false
    return (newer.isEmpty() || newer.any { historyRowId(it)?.let { n -> n in 1..id } == true }) && newer.none {
        historyRowId(it) == id || copy.submissionId.isNotBlank() && copy.submissionId in rowSubmissionIds(it) ||
            copy.admissionId.isNotBlank() && copy.admissionId == it.string("platform_message_id")
    }
}

internal fun QueuedMessage.provedUndone(newer: List<JSONObject>): Boolean =
    state in setOf("settled", "sent") && held.isBlank() && outcome !in NOT_SENT_OUTCOMES &&
        outcome !in setOf(UNCONFIRMED_OUTCOME, PAIRED_BY_WORDS) && undoneCopy(this, rowId, newer)

/** A sent message whose saved row stood on [screen] and whose disappearance [newer] proves was undone elsewhere. */
internal fun withoutUndoneCopies(queued: List<QueuedMessage>, screen: List<Message>, newer: List<JSONObject>): List<QueuedMessage> = queued.filterNot { copy ->
    val old = screen.firstOrNull { it.id == copy.rowId && it.role == "user" }
    old != null && copy.provedUndone(newer) &&
        (old.messageUid.isBlank() || newer.none { dev.hermes.android.data.historyMessageUid(it) == old.messageUid })
}

/**
 * queue-design-129: the queue after moving the waiting box message [id] to [toIndex] among the box's rows, or null when it is not a waiting box
 * message (it left the box meanwhile) or nothing moves. The box rows keep their set of creation times, handed out again in the new order, so every
 * rule that compares them keeps its meaning; and the list's box slots follow the new order, which is the order the drain sends in.
 */
internal fun movedQueue(queued: List<QueuedMessage>, id: String, toIndex: Int): List<QueuedMessage>? {
    val box = queueBoxItems(queued)
    val moving = box.firstOrNull { it.id == id }?.takeIf { it.state == "queued" } ?: return null
    val order = box.filterNot { it.id == id }.toMutableList().apply { add(toIndex.coerceIn(0, size), moving) }
    if (order.map { it.id } == box.map { it.id }) return null
    val times = box.map { it.createdAt }.sorted()
    val next = order.mapIndexed { index, item -> item.copy(createdAt = times[index]) }.iterator()
    return queued.map { if (it.inBox()) next.next() else it }
}

/** queue-design-129: Undo of a box Remove: [item] put back exactly as it was, at its place by creation time; null when a copy with its id is there. */
internal fun restoredQueue(queued: List<QueuedMessage>, item: QueuedMessage): List<QueuedMessage>? {
    if (queued.any { it.id == item.id }) return null
    val at = queued.indexOfFirst { it.inBox() && it.createdAt > item.createdAt }.takeIf { it >= 0 } ?: queued.size
    return queued.toMutableList().apply { add(at, item) }
}

/** queue-design-129: how long a removed box message keeps its files, so Undo can put it back whole. */
internal const val QUEUE_UNDO_HOLD_MS = 6_000L

/**
 * The message the phone's drain sends next (BeaconViewModel.phoneQueueHead): oldest first, as the box shows it. A tap queued while a send was
 * still on its way sits before that send's own copy in the list (steer-129). An older one Hermes already has (accepted) is the head and blocks.
 * A file awaiting its own Send, a message whose Send at time has not come, or one held by a Stop or a failed turn stays in the box while the drain delivers
 * the next one: what he writes after a Stop goes at once. [passHeld] is false for the owner's Send on a row, which releases the held ones.
 */
internal fun queueHead(queued: List<QueuedMessage>, nowMs: Long = System.currentTimeMillis(), passHeld: Boolean = true): QueuedMessage? {
    val waiting = queued.filter { it.takesQueuePlace(nowMs) }.sortedBy { it.createdAt }
    return waiting.firstOrNull { !passHeld || !it.heldForHisSend() } ?: waiting.firstOrNull()
}

/** queue-design-129: a box Remove the composer offers to undo: the message (as the box held it, then as it left the saved queue) and its chat. */
internal data class QueueUndoOffer(val item: QueuedMessage, val scope: Scope, val removed: Boolean)

/**
 * fixrev-queue (REVIEW-5LANES-129 MUST 5): one clock for a box Remove, its Undo and the files kept for it.
 *  - [remove] offers the Undo at the tap, for a message the box holds, before anything suspends; its write then takes the message out of the
 *    saved queue and confirms the offer with the message as it left, or withdraws it (the drain claimed the message meanwhile).
 *  - [undo] claims the removal before anything suspends. During the write, the write leaves the message where it is (or, when it had already
 *    taken it, it goes straight back). After it, the cleanup is cancelled first and re-armed if restoring fails, so a file is never deleted
 *    under a restore that then commits.
 *  - The window ends [holdMs] after the write: the offer goes, and [release] drops the message's kept files unless it came back.
 * Main thread only (the view model's scope), like the draft it guards.
 */
internal class QueueUndoBook(
    private val coroutines: CoroutineScope,
    private val restore: suspend (QueuedMessage, Scope) -> Boolean,
    private val release: suspend (QueuedMessage, Scope) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val holdMs: () -> Long = { QUEUE_UNDO_HOLD_MS },
) {
    private class Removal(var item: QueuedMessage, val scope: Scope) { var written = false; var undone = false; var until = 0L; var cleanup: Job? = null }
    private val book = HashMap<String, Removal>()
    private val shown = MutableStateFlow<QueueUndoOffer?>(null)
    /** The removal the offer is for (by identity: a removal undone and made again for the same message is another removal). */
    private var offered: Removal? = null
    /** The newest Remove the composer offers to undo (one at a time; an older one keeps its own window and cleanup). */
    val offer: StateFlow<QueueUndoOffer?> = shown.asStateFlow()

    /**
     * Removes [item] from [scope]'s box. [write] takes it out of the saved queue, unless the `undone` it is given says Undo came first, and
     * returns the message as it left, or null when it did not take it. False when nothing stays removed.
     */
    suspend fun remove(item: QueuedMessage, scope: Scope, write: suspend (undone: () -> Boolean) -> QueuedMessage?): Boolean {
        if (item.id in book) return false  // its Remove is already under way (a second tap)
        val removal = Removal(item, scope).also { book[item.id] = it }
        offered = removal; shown.value = QueueUndoOffer(item, scope, removed = false)
        val left = try { write { removal.undone } } catch (e: Throwable) { forget(removal); throw e }
        if (left == null) { forget(removal); return false }
        removal.item = left; removal.written = true; removal.until = now() + holdMs()
        if (removal.undone) { putBack(removal); return false }  // Undo came while the write was saving: it goes straight back
        if (offers(removal)) shown.value = QueueUndoOffer(left, scope, removed = true)
        arm(removal)
        return true
    }

    /** Undo of [id]'s Remove in [scope]: true when it could still be undone (the message is back, or its write will leave it). */
    suspend fun undo(id: String, scope: Scope): Boolean {
        val removal = book[id]?.takeIf { it.scope == scope } ?: return false
        // The claim, before anything suspends: from here the cleanup cannot take this message's files.
        book.remove(id); removal.cleanup?.cancel(); withdraw(removal)
        if (!removal.written) { removal.undone = true; return true }
        return putBack(removal)
    }

    private suspend fun putBack(removal: Removal): Boolean {
        val back = try { restore(removal.item, removal.scope) } catch (e: Throwable) { rearm(removal); throw e }
        if (!back) rearm(removal)
        return back
    }
    /** Restoring failed: it stays a removal, and its files go when its window ends (at once when it already has). */
    private fun rearm(removal: Removal) { book[removal.item.id] = removal; arm(removal) }
    private fun arm(removal: Removal) {
        removal.cleanup = coroutines.launch {
            delay((removal.until - now()).coerceAtLeast(0))
            if (book[removal.item.id] !== removal) return@launch
            book.remove(removal.item.id); withdraw(removal)
            release(removal.item, removal.scope)
        }
    }
    private fun offers(removal: Removal) = offered === removal
    private fun forget(removal: Removal) { if (book[removal.item.id] === removal) book.remove(removal.item.id); withdraw(removal) }
    private fun withdraw(removal: Removal) { if (offers(removal)) { offered = null; shown.value = null } }
}

/** A queued message can be steered into the reply that is running, if it is plain text. */
internal fun canSteerQueued(item: QueuedMessage, replying: Boolean): Boolean =
    replying && item.state == "queued" && item.held.isBlank() && item.wire.isEmpty() && item.attachments.isEmpty() && item.text.isNotBlank()

/** The one main button of a box row: Steer into the running reply, Send a waiting message now, or Retry one that was not sent. Retry never appears on a message that is merely waiting. */
internal enum class QueueBoxAction { Steer, Send, Retry, CheckConnection, None }
internal fun queueBoxAction(item: QueuedMessage, replying: Boolean): QueueBoxAction = when {
    item.notSent() || item.waitingForConnection() -> QueueBoxAction.Retry
    item.sendAtMs > 0L && item.state == "queued" -> QueueBoxAction.None
    canSteerQueued(item, replying) -> QueueBoxAction.Steer
    item.state == "queued" && !replying -> QueueBoxAction.Send
    else -> QueueBoxAction.None
}

/** What the phone keeps of Hermes' answer about an admission: "queued" (it waits behind another turn) or "started"; anything else says nothing. */
internal fun admissionStatusOf(receiptStatus: String): String = receiptStatus.takeIf { it == "queued" || it == "started" }.orEmpty()

/**
 * Hermes accepted this plain message but its admission is still queued: Hermes is running another turn (started on another client, say) and nothing of
 * this message has started. No reply that streams, and no reply row after it, answers it yet: it shows two grey ticks, never blue, until a frame of its
 * own turn arrives ([afterTurnFrame]) or a receipt says started ([afterReceipt]).
 */
internal fun QueuedMessage.queuedBehindAnotherTurn(): Boolean = state == "accepted" && kind == "queue" && admissionStatus == "queued"

/**
 * The copy after a frame of the turn Hermes is running, or null when the frame changes nothing. Hermes answers "queued" to every fresh send (the row waits for
 * the reply loop to claim it), an idle chat too, so that answer alone says nothing about whose turn streams. Every frame of a turn carries that turn's
 * admission (stamped when the turn is claimed: session_authority._stamp_claim, session_events.publish), so a frame that names this copy's own admission shows
 * Hermes started it. A frame of another turn running before it names another admission; the one frame that names a never-started row's admission is
 * its cancellation (session_authority._settle_cancelled), which carries outcome "cancelled".
 */
internal fun QueuedMessage.afterTurnFrame(frameAdmission: String, outcome: String = ""): QueuedMessage? =
    if (queuedBehindAnotherTurn() && admissionId.isNotBlank() && frameAdmission == admissionId && outcome != "cancelled") copy(admissionStatus = "started") else null

/**
 * The copy after a receipt check: its state and outcome, and, while Hermes still holds it as accepted, what Hermes now says about the admission (an unreadable answer changes
 * nothing). A started admission never goes back to queued: a receipt read just before Hermes claimed the row and answered after its stamped start frame is older than that frame.
 */
internal fun QueuedMessage.afterReceipt(state: String, outcome: String, receiptStatus: String): QueuedMessage {
    val said = if (state == "accepted") admissionStatusOf(receiptStatus) else ""
    return copy(state = state, outcome = outcome, admissionStatus = if (said == "queued" && admissionStatus == "started") admissionStatus else said.ifBlank { admissionStatus })
}

/** The same message, now being sent at once as a steer. */
internal fun QueuedMessage.asSteer(): QueuedMessage = copy(state = "sending", kind = "steer")

/**
 * One tap on Steer: the row as this tap leaves it, or null when it must do nothing because an earlier tap already moved the row (or a reply ended, or
 * the row has files, or it is not waiting). The caller sets its own "moved" flag only when this returns a row, so a stale second tap cannot post the
 * same steer again (`/api/chat/steer` carries no request id Hermes could drop it by).
 */
internal fun claimSteer(item: QueuedMessage, replying: Boolean): QueuedMessage? = if (canSteerQueued(item, replying)) item.asSteer() else null

/**
 * Why Send on a waiting row cannot start now, in words for the owner; null when it can. Send hands the oldest waiting message to the drain, which
 * quietly gives up while a call, an approval, a question, an unconfirmed message or a running reply is in the way, so the tap says what to do instead.
 */
internal fun queueSendBlockedNotice(callActive: Boolean, approval: Boolean, question: Boolean, uncertain: Boolean, replying: Boolean, headState: String?): String? = when {
    callActive || approval || question -> "Finish the call or answer the request first."
    uncertain || headState == "unknown" -> "Wait for your last message first."
    replying || headState == "accepted" || headState == "sending" -> "Wait for the current reply first."
    else -> null
}

/** The same message, held to be sent again as a new submission (the earlier one did not go through), with the time of that sending. */
internal fun QueuedMessage.heldAgain(): QueuedMessage =
    copy(state = "queued", kind = "queue", admissionId = "", admissionStatus = "", outcome = "", sentAt = 0, submissionId = UUID.randomUUID().toString())

/** The TalkBack label of a box button: the action and the first 40 characters of the message, so a pasted paragraph is not read twice per row. */
internal fun queueButtonLabel(action: String, words: String): String {
    val cut = if (words.length <= 40) words else words.substring(0, if (Character.isHighSurrogate(words[39])) 39 else 40).trimEnd()
    return "$action $cut"
}
