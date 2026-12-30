package dev.hermes.android.push

import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.Context
import dev.hermes.android.BeaconApplication
import dev.hermes.android.NOT_SENT_OUTCOMES
import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.OFFLINE_OUTCOME
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.SEND_ADMITTED
import dev.hermes.android.SEND_PREPARING
import dev.hermes.android.admissionConflict
import dev.hermes.android.admissionStatusOf
import dev.hermes.android.askAgainBody
import dev.hermes.android.askableAgain
import dev.hermes.android.quietGoalResumeCancellation
import dev.hermes.android.staleGoalResume
import dev.hermes.android.attachmentRecord
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.LostTurnClose
import dev.hermes.android.data.NativeTurnNotSent
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.QueueClaim
import dev.hermes.android.data.RUNNING_TURN_KIND
import dev.hermes.android.data.admissionReceipt
import dev.hermes.android.data.cachedScopeFor
import dev.hermes.android.data.claimQueued
import dev.hermes.android.data.queueProofRows
import dev.hermes.android.data.draftKind
import dev.hermes.android.data.finishQueued
import dev.hermes.android.data.missingNativeConversation
import dev.hermes.android.data.forgetEmptyOutbox
import dev.hermes.android.data.outboxChats
import dev.hermes.android.data.recoveredNativeSessionStatus
import dev.hermes.android.data.replacePending
import dev.hermes.android.data.requireQueueReceiptFits
import dev.hermes.android.data.requestNeverSent
import dev.hermes.android.data.restoreUnsent
import dev.hermes.android.data.sessionReadOnly
import dev.hermes.android.failedTurnHold
import dev.hermes.android.holdBehindFailedTurn
import dev.hermes.android.inBox
import dev.hermes.android.keptAttachmentReceipts
import dev.hermes.android.matches
import dev.hermes.android.nextOutboxToSend
import dev.hermes.android.outboxSendAtHead
import dev.hermes.android.pendingAttachmentsKind
import dev.hermes.android.queueDeliveryRefused
import dev.hermes.android.refusedWithItsOwnWords
import dev.hermes.android.savedSendRow
import dev.hermes.android.sendsBeforeWrite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

/**
 * How long one run of the job may take: a file needs minutes on a slow link, and Android ends a job at about ten.
 * shortcut: a file that takes longer starts again at the next run; a user-initiated data transfer job (Android 14) has no such end.
 */
internal const val OUTBOX_JOB_BUDGET_MILLIS = 9 * 60_000L

/** How many rows one run sends from one chat: a box of ten queued messages must not hold the job past its budget. */
internal const val OUTBOX_ROWS_PER_CHAT = 3

/** The name a saved account's box is armed under; a name, never a credential. */
private const val OUTBOX_OWNERS = "owners"

/** The most accounts one phone's job carries: the app arms one for each account whose box waits. */
private const val OUTBOX_OWNERS_MAX = 8

/**
 * 210 (UX-IDEAS-R2): the row the phone sends by itself, or null when this chat's box has nothing the job may send. A retry of a deleted
 * chat waits for the owner's tap. [nextOutboxToSend] already refuses a held row, which is the owner's to release.
 */
internal fun outboxJobRow(draft: Draft, nowMs: Long = System.currentTimeMillis()): QueuedMessage? =
    nextOutboxToSend(draft, nowMs)?.takeIf { it.deletedRetryChat.isBlank() }

/** The next Send at reset of this chat's box, else null. */
internal fun outboxJobSendAt(draft: Draft, nowMs: Long = System.currentTimeMillis()): Long? =
    outboxSendAtHead(draft, nowMs)?.takeIf { it.deletedRetryChat.isBlank() }?.sendAtMs

/** The job has nothing to send but a message that waits for its own Send at reset time. */
internal fun outboxJobWaiting(draft: Draft, nowMs: Long = System.currentTimeMillis()): Boolean =
    outboxJobRow(draft, nowMs) == null && outboxJobSendAt(draft, nowMs) != null

/** What one pass over an account's chats leaves: a real wait for Android's backoff, or the earliest Send at wake across the scanned chats. */
internal data class OutboxPassResult(val retry: Boolean = false, val earliestSendAtMs: Long? = null)

/** What the job tells Android when it finishes: retry with backoff, or wake at the earliest pending Send at reset. */
internal data class OutboxJobWake(val retry: Boolean, val minimumLatencyMs: Long? = null)

internal fun outboxJobWake(pass: OutboxPassResult, nowMs: Long = System.currentTimeMillis()): OutboxJobWake = when {
    pass.retry -> OutboxJobWake(retry = true)
    pass.earliestSendAtMs != null -> OutboxJobWake(retry = false, minimumLatencyMs = (pass.earliestSendAtMs - nowMs).coerceAtLeast(0L))
    else -> OutboxJobWake(retry = false)
}

/**
 * Pass over [chats] once for an account: a real wait sets retry; a head held only for its Send at reset records its reset instead, so the run
 * finishes without backoff and re-arms at the earliest reset across all scanned chats.
 */
internal suspend fun outboxRunChats(
    chats: List<String>,
    chatScope: (String) -> Scope,
    drainFor: (Scope) -> OutboxDrain,
    boxFor: (Scope) -> OutboxBox,
    nowMs: Long = System.currentTimeMillis(),
    rowsPerChat: Int = OUTBOX_ROWS_PER_CHAT,
): OutboxPassResult {
    var retry = false
    var earliestSendAtMs: Long? = null
    fun noteSendAt(at: Long) { earliestSendAtMs = earliestSendAtMs?.let { minOf(it, at) } ?: at }
    chats@ for (session in chats) {
        val chat = chatScope(session)
        val drain = drainFor(chat)
        val box = boxFor(chat)
        var sent = 0
        while (sent < rowsPerChat) {
            // A chat whose own read or write failed waits for the next run; the account's other chats are still this run's work.
            val pass = try { drain.sendNext(chat, nowMs) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { retry = true; continue@chats }
            when (pass) {
                OutboxPass.Sent -> sent++
                OutboxPass.Waiting -> {
                    if (box.receipt(chat) != null || !outboxJobWaiting(box.load(chat) ?: Draft(), nowMs)) retry = true
                    break
                }
                OutboxPass.Stop -> break
            }
        }
        // A chat that used its rows and still holds sending work waits for Android's own backoff; however its pass ended, a Send at row wakes the job at its reset.
        val draft = box.load(chat) ?: Draft()
        if (sent == rowsPerChat && outboxJobRow(draft, nowMs) != null) retry = true
        outboxJobSendAt(draft, nowMs)?.let(::noteSendAt)
    }
    return OutboxPassResult(retry = retry, earliestSendAtMs = if (retry) null else earliestSendAtMs)
}

/**
 * 210 (REVIEW-LIVE-CHAT-S2 7): the chats whose box holds a row the job may send, read from the phone's own cache, so an account whose boxes wait for
 * nothing costs no sign-in check, no client and no Hermes round trip. [load] is a chat's saved box.
 */
internal suspend fun sendableChats(chats: List<String>, claim: suspend (String) -> PendingSend? = { null }, nowMs: Long = System.currentTimeMillis(),
    includeFuture: Boolean = true, load: suspend (String) -> Draft?): List<String> =
    // A claim no writer in this process holds is a dead run's: [OutboxDrain.sendNext] settles it first (REVIEW-LIVE-CHAT-S2-FIX 1).
    chats.filter {
        val draft = load(it) ?: Draft()
        outboxJobRow(draft, nowMs) != null || includeFuture && outboxJobSendAt(draft, nowMs) != null ||
            claim(it)?.let { c -> c.replacement == null && c.submissionId !in sendsBeforeWrite } == true
    }

/** What one pass over a chat's box did. */
internal enum class OutboxPass {
    /** The head left the box (Hermes holds it, or it is settled as not sent): this run may send the next row of the chat. */
    Sent,
    /** The chat's next row waits for another run: its turn still runs, or a claim in Hermes' hands still has to settle. */
    Waiting,
    /** The chat is the app's own now: nothing more in this run, and no wake-up for it. */
    Stop,
}

/**
 * What the job needs from the phone: the saved box, the claim that keeps one writer on a row, and the row's settle. The view model owns the same
 * three through `ProjectionCache` (`OutboxStore.kt`); this seam is what lets the rules be proved without one, which this project can do and cannot
 * do for the view model itself (no Robolectric: `data/AccountCacheBoundaryTest`).
 */
internal interface OutboxBox {
    /** The saved box of [scope], or null when nothing is saved. */
    suspend fun load(scope: Scope): Draft?
    /** The claim a writer left before this row, as saved, or null when nothing is on its way. */
    suspend fun receipt(scope: Scope): String?
    /** First write wins on the box's head, so the job and the app's own drain never both send a row. */
    suspend fun claim(send: PendingSend, rows: List<JSONObject>): QueueClaim?
    /** The claim as it leaves the phone, [send] being the row and [expected] the claim it replaces: what proves the request may have left. */
    suspend fun canonical(send: PendingSend, expected: String): Boolean
    /** The box after [send]'s receipt was checked as [expected]: [change] names its row, [next] the receipt that stays for the app, [evidence] the markers the phone keeps. */
    suspend fun settle(send: PendingSend, expected: String, next: PendingSend?, evidence: Map<String, String> = emptyMap(), change: (QueuedMessage) -> QueuedMessage?): Draft?
    /** Put a read-only refusal's words back in the saved box and leave no receipt or queue row behind. */
    suspend fun restoreToDraft(send: PendingSend, expected: String): Draft?
    /** Drops [scope] from the account's waiting list once its box holds nothing. */
    suspend fun forgetIfEmpty(scope: Scope)
    /** The record of [send]'s files its first answer left, or null. */
    suspend fun fileRecord(send: PendingSend): String?
    /** Hermes holds [send]: the copies of its files kept on this phone go, except one the box still lists. */
    suspend fun releaseFiles(send: PendingSend)
}

/** Words a background run gave back to a chat's saved box: a copy of that box this process still holds is older than the saved one. */
internal val wordsGivenBack = java.util.concurrent.ConcurrentHashMap<String, Draft>()

/** The phone's own box, as the app saves it. */
internal class SavedOutbox(private val cache: ProjectionCache) : OutboxBox {
    override suspend fun load(scope: Scope): Draft? = cache.read(scope, draftKind(scope))?.let(Draft::decodeStored)
    override suspend fun receipt(scope: Scope): String? = cache.read(scope, "pending")
    suspend fun sendable(owner: Scope, includeFuture: Boolean = true): List<String> =
        sendableChats(outboxWaitingChats(cache, owner), { session ->
            val chat = owner.session(session)
            receipt(chat)?.let { runCatching { PendingSend.decode(chat, it) }.getOrNull() }
        }, includeFuture = includeFuture) { load(owner.session(it)) }
    override suspend fun claim(send: PendingSend, rows: List<JSONObject>): QueueClaim? = cache.claimQueued(send, closed = true, rows = rows)
    override suspend fun canonical(send: PendingSend, expected: String): Boolean = cache.replacePending(send.scope, expected, send)
    override suspend fun settle(send: PendingSend, expected: String, next: PendingSend?, evidence: Map<String, String>, change: (QueuedMessage) -> QueuedMessage?): Draft? =
        cache.finishQueued(send, expected, evidence, nextPending = next, change = change)
    override suspend fun restoreToDraft(send: PendingSend, expected: String): Draft? =
        cache.finishQueued(send, expected, restoreDraft = true) { null }
            ?.also { wordsGivenBack.merge(send.scope.key, send.draft) { earlier, later -> earlier.restoreUnsent(later) } }
    override suspend fun forgetIfEmpty(scope: Scope) { cache.forgetEmptyOutbox(scope) }
    override suspend fun fileRecord(send: PendingSend): String? = cache.read(send.scope, pendingAttachmentsKind(send.submissionId))
    override suspend fun releaseFiles(send: PendingSend) {
        val kept = send.draft.attachments.filter { it.optBoolean("staged_file") }
        if (kept.isEmpty()) return
        val box = load(send.scope) ?: Draft()
        val listed = (box.attachments + box.queued.filter { it.inBox() }.flatMap { it.attachments }).map { it.string("id") }.toSet()
        withContext(Dispatchers.IO) { ChatAttachmentStore.deleteAll(ChatAttachmentStore.toRelease(kept, listed)) }
    }
}

/** The chats of [owner] whose box holds something, from the two lists the app keeps for an account. */
internal suspend fun outboxWaitingChats(cache: ProjectionCache, owner: Scope): List<String> =
    (cache.outboxChats(owner, OFFLINE_OUTBOX_KIND) + cache.outboxChats(owner, QUEUED_OUTBOX_KIND)).distinct()

internal fun movedOutboxOwners(kept: List<Scope>, old: Scope, new: Scope): List<Scope> =
    if (new in kept) kept.filter { it != old || old == new }.distinct()
    else if (old in kept) kept.map { if (it == old) new else it }
    else (kept + new).takeLast(OUTBOX_OWNERS_MAX)

/**
 * The start a queued row makes by itself: `/api/chat/start` with the row's own submission id as `client_request_id`, so Hermes answers the row it
 * already holds for that id instead of admitting a second copy ([askAgainBody] without the `resubmit` a retry carries).
 */
internal fun outboxJobBody(send: PendingSend): JSONObject = askAgainBody(send.scope, send).apply { remove("resubmit") }

/**
 * The row after Hermes' answer to the job's own start. A cancel before admission is "Not sent"; a turn that already ended is settled with its
 * outcome; a row Hermes saved is in the chat; an admission with no row yet waits as accepted until the app settles it from the receipt (the
 * receipt is written beside it, [outboxJobReceipt]).
 */
internal fun outboxJobSettled(item: QueuedMessage, send: PendingSend, answer: JSONObject): QueuedMessage? {
    if (quietGoalResumeCancellation(send.draft.goalResume, answer)) return null
    val status = answer.string("status")
    val rowId = answer.string("user_row_id")
    val outcome = answer.string("outcome")
    val admissionId = answer.string("admission_id").ifBlank { send.admissionId }
    val accepted = item.copy(state = "accepted", outcome = "", admissionId = admissionId, rowId = rowId,
        sentAt = send.sentAt, admissionStatus = admissionStatusOf(status))
    return when {
        status == "terminal" && outcome in NOT_SENT_OUTCOMES && rowId.isBlank() ->
            item.copy(state = "settled", outcome = outcome, admissionId = admissionId)
        status == "terminal" -> accepted.copy(state = "settled", outcome = outcome)
        rowId.isNotBlank() -> accepted.copy(state = "sent")
        else -> accepted
    }
}

/**
 * The receipt that stays for the app: an admission Hermes took and no row yet, so the chat settles it from `/api/chat/receipt` when it opens
 * (`BeaconViewModel.settleOutboxAnswer`'s admitted record). Null when Hermes saved a row, cancelled, or answered something this build cannot read.
 */
internal fun outboxJobReceipt(send: PendingSend, answer: JSONObject): PendingSend? =
    if (answer.string("user_row_id").isBlank() && answer.string("status") in setOf("queued", "started"))
        send.copy(state = SEND_ADMITTED, admissionId = answer.string("admission_id").ifBlank { send.admissionId }, queued = true)
    else null

/** Whether [answer] says Hermes holds the message; a cancel before admission is "Not sent", and an unknown answer says neither. */
internal fun outboxJobTook(answer: JSONObject): Boolean = answer.string("user_row_id").isNotBlank() || when (answer.string("status")) {
    "", "unknown" -> false
    "terminal" -> answer.string("outcome") !in NOT_SENT_OUTCOMES
    else -> true
}

/**
 * 308 with 255: a turn the job starts is a phone send, so its own-turn Working notice still asks for its one identity read until the turn settles.
 * The files of a message stay with it as they do for the app's own send (`BeaconViewModel.settleOutboxAnswer`), so its bubble shows them;
 * [fileRecord] is the record its first answer left.
 */
internal suspend fun outboxJobEvidence(send: PendingSend, answer: JSONObject, fileRecord: String? = null): Map<String, String> = buildMap {
    if (answer.string("status").let { it.isNotBlank() && it !in setOf("terminal", "unknown") }) put(RUNNING_TURN_KIND, send.submissionId)
    if (send.draft.sentAsGoal) answer.string("user_row_id").takeIf(String::isNotBlank)?.let { put("message-goal:$it", "1") }
    if (outboxJobTook(answer) && !quietGoalResumeCancellation(send.draft.goalResume, answer) && send.draft.attachments.isNotEmpty()) {
        val record = fileRecord ?: attachmentRecord(keptAttachmentReceipts(answer, send) ?: JSONArray(), send.draft.text, send.submissionId)
        put(pendingAttachmentsKind(send.submissionId), record)
        answer.string("user_row_id").takeIf(String::isNotBlank)?.let { put("attachments:$it", record) }
    }
}

/** Hermes' own word on a chat's turn, as the phone's own send reads it: the state a Boolean would hide is what the run needs. */
internal enum class OutboxTurn {
    /** No turn runs, so the chat's next row may go. */
    Idle,
    /** A turn runs, or another waits behind it: the row goes at a later run, when Hermes is idle. */
    Running,
    /** Hermes no longer holds this chat (a deleted one, or a turn it lost): the app settles those rows, as it does for any deleted chat. */
    Gone,
    /** Hermes cannot be asked now: the link, or an answer this build cannot read. The row waits for the next run. */
    Unknown,
}

/**
 * What the job needs from Hermes about one chat: whether its turn is over, what it holds for a row, and the row's own start. The view model's closed
 * drain asks the same questions (`sendWaiting`), and this is the seam that lets those rules be proved without a server.
 */
internal interface OutboxHermes {
    /** Whether Hermes can name this chat's mobile sends by their submission ids. */
    suspend fun canNameSends(scope: Scope): Boolean
    /** Hermes' own word on the chat's turn. Never throws: a chat that cannot be read is [OutboxTurn.Unknown], not the end of the account's run. */
    suspend fun idle(scope: Scope): OutboxTurn
    /** The chat's session as Hermes answers it now, or null when it cannot be read. */
    suspend fun session(scope: Scope): JSONObject?
    /** What Hermes holds for [send]: its receipt, or the row it saved; `unknown` when it answered and has neither. Null when the question failed. */
    suspend fun admission(scope: Scope, send: PendingSend): JSONObject?
    /**
     * Posts the row under its own submission id, after [beforeSubmit] wrote the claim: [beforeSubmit]'s flag says whether Hermes can name it,
     * its list the uploaded files. [again]: the same request once more, with the files its first one uploaded.
     */
    suspend fun start(send: PendingSend, again: Boolean = false, beforeSubmit: suspend (Boolean, JSONArray) -> Unit): JSONObject
}

/** Hermes, over the app's own client: the reads the closed drain makes before it sends a row. */
internal class BeaconOutboxHermes(private val client: BeaconClient) : OutboxHermes {
    override suspend fun canNameSends(scope: Scope): Boolean = client.nativeSessionAuthority()

    override suspend fun idle(scope: Scope): OutboxTurn = try {
        when (client.recoveredNativeSessionStatus(scope.session, LostTurnClose.Never)) {
            "idle" -> OutboxTurn.Idle
            // A turn runs, or another waits behind it: the row goes when Hermes is idle, at the next run.
            "working", "waiting", "queued", "held" -> OutboxTurn.Running
            // A turn Hermes lost, or an answer this build cannot read: what waits for the owner's decision is the app's to settle.
            else -> OutboxTurn.Gone
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // Hermes does not hold it any more. One chat out of an account's list must never end the run for the others.
        if (missingNativeConversation(e)) OutboxTurn.Gone else OutboxTurn.Unknown
    }

    override suspend fun session(scope: Scope): JSONObject? = try {
        client.get("/api/session", mapOf("session_id" to scope.session)).let { it.optJSONObject("session") ?: it }
    } catch (e: CancellationException) { throw e } catch (_: Exception) { null }

    override suspend fun admission(scope: Scope, send: PendingSend): JSONObject? {
        var asked = true
        val receipt = try { client.admissionReceipt(scope, send.submissionId, send.admissionId, completedProof = true)?.first }
        catch (e: CancellationException) { throw e } catch (_: Exception) { asked = false; null }
        if (receipt?.string("status") == "terminal" || receipt?.string("user_row_id")?.isNotBlank() == true) return receipt
        // A receipt that only says the admission is queued still answers for the row; Hermes' own history row answers when it saved one.
        val response = session(scope) ?: return receipt
        val row = savedSendRow(response.rows("messages"), send.submissionId, send.admissionId, send.rowId) ?: return receipt ?: if (asked) json("status" to "unknown") else null
        return json("status" to "started", "user_row_id" to row, "admission_id" to send.admissionId)
    }

    override suspend fun start(send: PendingSend, again: Boolean, beforeSubmit: suspend (Boolean, JSONArray) -> Unit): JSONObject =
        client.post("/api/chat/start", if (again) askAgainBody(send.scope, send) else outboxJobBody(send)) { canonical, staged -> beforeSubmit(canonical, staged) }
}

/**
 * 210: one chat's box, sent by the phone itself. The claim is what keeps a row one message: the app's own drains take the same claim on the same
 * receipt, so whichever writes first sends it and the other stands down. Every rule here is the closed drain's (`BeaconViewModel.sendWaiting`):
 * nothing goes into a turn that still runs, past a failed-turn hold, or into the chat on screen, and a lost answer is never a reason to send again.
 * [sent] is told once of each message with a file that Hermes took.
 */
internal class OutboxDrain(private val phone: OutboxBox, private val hermes: OutboxHermes, private val sent: suspend (PendingSend) -> Unit = {}) {
    /** Sends the chat's next row once, and says what the next run waits for. */
    suspend fun sendNext(scope: Scope, nowMs: Long = System.currentTimeMillis()): OutboxPass {
        // The chat on screen has the app's own drain, on the same claim and the same rules: the job leaves it alone.
        if (shownChatNotice(ShownChat.scope, scope, scope.session)) return OutboxPass.Stop
        // Waiting for a reset is not the app's own chat work: keep the job waiting without touching Hermes before the reset. A message cut off on its way does not wait for it.
        val claim = phone.receipt(scope)
        if (claim == null && outboxJobWaiting(phone.load(scope) ?: Draft(), nowMs)) return OutboxPass.Waiting
        // A legacy Hermes cannot name a mobile send, so the app hands it back only after staging. Avoid that upload here.
        if (claim == null && !hermes.canNameSends(scope)) return OutboxPass.Stop
        when (hermes.idle(scope)) {
            OutboxTurn.Idle -> Unit
            // Its turn still runs, or the link cannot say: the row waits behind it, as the app's own drain waits (`awaitChatIdle`).
            OutboxTurn.Running, OutboxTurn.Unknown -> return OutboxPass.Waiting
            OutboxTurn.Gone -> return OutboxPass.Stop
        }
        val history = hermes.session(scope) ?: return OutboxPass.Waiting
        if (claim != null) return settleClaim(scope, claim)
        val row = outboxJobRow(phone.load(scope) ?: Draft(), nowMs) ?: return OutboxPass.Stop
        // TURN's hold: what waited behind a failed turn waits for the owner's own Send, in the app that can say so; what he wrote after it, or scheduled, goes.
        val hold = failedTurnHold(history.rows("messages"))
        if (hold != null && holdBehindFailedTurn(listOf(row), hold.first, hold.second).single() != row) return OutboxPass.Stop
        return send(scope, row, queueProofRows(scope, history))
    }

    /**
     * REVIEW-LIVE-CHAT-S2 3: the claim an earlier run or the app left before this row's turn. A claim that wrote nothing to Hermes is the box's
     * again; one Hermes answers is settled from its own receipt, so the chat's next row may follow it instead of waiting for an open chat.
     */
    private suspend fun settleClaim(scope: Scope, raw: String): OutboxPass {
        val send = runCatching { PendingSend.decode(scope, raw) }.getOrNull() ?: return OutboxPass.Stop
        // A 212/313 replacement carrier belongs to the app's recoverReplacement: the job must never queue or post it as a plain message before its rewind commits.
        if (send.replacement != null) return OutboxPass.Stop
        // A writer in this process owns it now: its own rules settle it, and nothing here may take it from them.
        if (send.submissionId in sendsBeforeWrite) return OutboxPass.Waiting
        // The claim before the wire: nothing of this row reached Hermes, so its words are the box's again under the same submission id.
        if (send.state == SEND_PREPARING) {
            phone.settle(send, raw, null) { if (it.state == "sending") it.copy(state = "queued") else it } ?: return OutboxPass.Stop
            return OutboxPass.Sent
        }
        // Hermes' own answer for the admission, or nothing this run: the row keeps the claim it already has, and the next run asks again.
        var answer = hermes.admission(scope, send) ?: return OutboxPass.Waiting
        if (answer.string("status") == "unknown") {
            // Only the open app can settle a send without a name: backing off for it would delay another chat's Send at reset.
            if (!askableAgain(send) || !hermes.canNameSends(scope)) return OutboxPass.Stop
            // Hermes does not have it. The same request under the same id is one message however often it is asked (BeaconViewModel.askAgainSaved).
            if (!sendsBeforeWrite.add(send.submissionId)) return OutboxPass.Waiting
            answer = try {
                hermes.start(send, again = true) { canonical, _ -> if (!canonical || phone.receipt(scope) != raw) throw NativeTurnNotSent(OUTBOX_ROW_CHANGED) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // Hermes' own refusal is the app's to say, with the words; a line that fails is asked again at the next run.
                return if (refusedWithItsOwnWords(e) || sessionReadOnly(e) || admissionConflict(e) || e.staleGoalResume()) OutboxPass.Stop else OutboxPass.Waiting
            } finally { sendsBeforeWrite -= send.submissionId }
            if (answer.string("status") == "unknown") return OutboxPass.Stop
        }
        val before = phone.load(scope)?.queued?.firstOrNull(send::matches)
        val record = if (send.state == SEND_ADMITTED) phone.fileRecord(send) else null
        val saved = phone.settle(send, raw, outboxJobReceipt(send, answer), outboxJobEvidence(send, answer, record)) { outboxJobSettled(it, send, answer) } ?: return OutboxPass.Stop
        filesTaken(send, answer)
        // Hermes answered what it already said, so nothing changed: no next row this run and no wake-up for the same answer (REVIEW-LIVE-CHAT-S2 3).
        return if (saved.queued.firstOrNull(send::matches) == before) OutboxPass.Stop else OutboxPass.Sent
    }

    /** The message's files are Hermes' now: a queued admission can still be cancelled, so its kept copies stay until it settles. */
    private suspend fun filesTaken(send: PendingSend, answer: JSONObject) {
        if (send.draft.attachments.isEmpty()) return
        if (quietGoalResumeCancellation(send.draft.goalResume, answer)) { phone.releaseFiles(send); return }
        if (!outboxJobTook(answer)) return
        if (outboxJobReceipt(send, answer) == null) phone.releaseFiles(send)
        if (send.state != SEND_ADMITTED) sent(send)
    }

    /** REVIEW-LIVE-CHAT-S2 1: the closed drain's send, rule for rule, from the claim to what a refusal or a lost answer leaves. */
    private suspend fun send(scope: Scope, row: QueuedMessage, rows: List<JSONObject>): OutboxPass {
        var send = PendingSend.create(scope, Draft(row.text, attachments = row.attachments, wire = row.wire), row)
            .copy(state = SEND_PREPARING, afterRowId = row.afterRowId)
        // The same process-wide mark the app's own drains use: while this row's request runs here, its claim is no dead writer's to release
        // (BeaconViewModel.askAgainSaved). A second writer that already holds it stands down.
        if (!sendsBeforeWrite.add(send.submissionId)) return OutboxPass.Waiting
        try {
            val claim = phone.claim(send, rows) ?: return OutboxPass.Stop
            // The claim can settle an already-taken or oversized row without posting.
            if (!claim.ready) return OutboxPass.Sent
            var refusedAtBoundary = false
            val answer = try {
                hermes.start(send) { canonical, staged ->
                    // A Hermes without session authority cannot name a send, so it is never one the phone sends twice: the app's own drain makes it.
                    if (!canonical) { refusedAtBoundary = true; throw NativeTurnNotSent(OUTBOX_NO_AUTHORITY) }
                    // The claim says the request may have left before it does, so a lost answer keeps it (BeaconViewModel.askAgainSaved asks it again).
                    val written = send.copy(state = "canonical", staged = staged.takeIf { it.length() > 0 }?.toString().orEmpty())
                    written.requireQueueReceiptFits()
                    if (!phone.canonical(written, send.encode())) throw NativeTurnNotSent(OUTBOX_ROW_CHANGED)
                    send = written
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (send.draft.goalResume.isNotEmpty() && e.staleGoalResume()) {
                    phone.settle(send, send.encode(), null) { null } ?: return OutboxPass.Stop
                    if (send.draft.attachments.isNotEmpty()) phone.releaseFiles(send)
                    return OutboxPass.Sent
                }
                if (sessionReadOnly(e)) {
                    phone.restoreToDraft(send, send.encode())
                    return OutboxPass.Stop
                }
                val rowFailure = queueDeliveryRefused(e, row)
                val neverSent = refusedAtBoundary || rowFailure != null || e is NativeTurnNotSent || requestNeverSent(e)
                // A lost answer is no proof the request never left: the claim stays canonical and the app asks Hermes for it under this id, so the
                // row is never a second message.
                if (!neverSent) return OutboxPass.Waiting
                phone.settle(send, send.encode(), null) { item ->
                    when {
                        // The chat, the account or the model changed under the request: the row waits here for the app.
                        refusedAtBoundary -> item.copy(state = "queued")
                        rowFailure != null -> item.copy(state = rowFailure.state, outcome = rowFailure.outcome, held = rowFailure.held)
                        refusedWithItsOwnWords(e) -> item.copy(state = "settled", outcome = "cancelled")
                        else -> item.copy(state = "queued", outcome = OFFLINE_OUTCOME)
                    }
                } ?: return OutboxPass.Stop
                return when {
                    // No id to name it by: only the app's own drain sends one of those (sendNobodyCanName), and the job must not try again.
                    refusedAtBoundary -> OutboxPass.Stop
                    // Hermes' own refusal settled the row: it is no waiting message any more, so the chat's next one may go.
                    rowFailure != null || refusedWithItsOwnWords(e) -> OutboxPass.Sent
                    // Nothing left the phone while Hermes was out of reach: the same request goes at the next run.
                    else -> OutboxPass.Waiting
                }
            }
            // Hermes may hold it and the phone cannot tell: the claim keeps the row's submission id, and the app settles it from its receipt.
            if (answer.string("status") == "unknown") return OutboxPass.Waiting
            // The row stays in the box's list as Hermes' (accepted, sent or settled); it is no waiting message any more.
            phone.settle(send, send.encode(), outboxJobReceipt(send, answer), outboxJobEvidence(send, answer)) { outboxJobSettled(it, send, answer) } ?: return OutboxPass.Stop
            filesTaken(send, answer)
            phone.forgetIfEmpty(scope)
            return OutboxPass.Sent
        } finally { sendsBeforeWrite -= send.submissionId }
    }
}

/** A send of the app that is still on its way when the owner leaves ends first: while this job runs, Android does not freeze its upload. */
internal suspend fun awaitAppSends() { while (sendsBeforeWrite.isNotEmpty()) delay(250) }

/**
 * Whether a run is in this process, and whether a row was armed during it. One lock holds both, so an ask comes either before the run's end, which
 * then starts the job again, or after it, and schedules the job itself.
 */
internal class OutboxRuns {
    @Volatile var active = false
        private set
    private var asked = false
    /** Android lists a run that has ended as pending for a moment more; that job takes no new row. */
    private var ended = false
    private var recovering = false

    @Synchronized fun begin() { active = true; asked = false; ended = false; recovering = false }
    @Synchronized fun stop() { active = false }

    /** Schedules a job in [delayMs], unless the delay of the one that waits already ([pendingMs]) is [enough]. */
    @Synchronized fun ask(delayMs: Long, pendingMs: () -> Long?, enough: (Long) -> Boolean, schedule: (Long) -> Unit) {
        if (active) { asked = true; return }
        if (!ended && pendingMs()?.let(enough) == true) return
        ended = false
        schedule(delayMs)
    }

    @Synchronized fun reconnected(pendingMs: () -> Long?, schedule: (Long) -> Unit) {
        if (active) { recovering = true; return }
        val pending = pendingMs()
        if (recovering && pending == 0L) return
        recovering = true
        ended = false
        schedule(0L)
    }

    /** A real wait keeps Android's backoff; else a row armed meanwhile goes now, and Send at heads left alone wake the job at the earliest reset. */
    @Synchronized fun end(wake: OutboxJobWake, schedule: (Long) -> Unit) {
        active = false
        if (wake.retry && !recovering) return
        val next = if (recovering || asked) 0L else wake.minimumLatencyMs
        ended = next == null
        next?.let(schedule)
    }
}

/** Whether [owner]'s boxes may go once Hermes answered as [answered]: true sends, null waits, false forgets a profile Hermes [listed] no more. */
internal fun outboxOwnerSends(owner: Scope, answered: Scope, listed: List<String>, selected: String): Boolean? = when {
    listed.isNotEmpty() && owner.profile !in listed -> false
    // A Hermes without a list can prove only the profile the owner is in.
    answered != owner || listed.isEmpty() && owner.profile != selected -> null
    else -> true
}

/** Why the job hands a row back to the app's own drain instead of sending it. */
private const val OUTBOX_NO_AUTHORITY = "This Hermes cannot name a send; Beacon sends it."

/** Why the job hands a row back when its claim was taken by another writer between the read and the write. */
private const val OUTBOX_ROW_CHANGED = "This message changed before sending"

/**
 * 210 (UX-IDEAS-R2): a waiting message's own send. Android runs this when a network is up, with Beacon closed or frozen by the system, and it
 * posts each chat's next row itself under that row's submission id, so a message queued on a train and forgotten still goes. The app
 * hands it the accounts whose boxes wait ([arm]); the sign-in itself is read here, when the job runs, and nothing of it is copied into the job.
 */
class OutboxJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        dev.hermes.android.data.PhoneMetrics.jobRan()
        running?.cancel()
        runs.begin()
        running = scope.launch {
            var wake = OutboxJobWake(retry = true)
            try {
                // A run that used its whole budget leaves rows waiting: Android asks again, with its own backoff.
                val pass = withTimeoutOrNull(OUTBOX_JOB_BUDGET_MILLIS) { awaitAppSends(); sendWaitingBoxes() }
                wake = if (pass == null) OutboxJobWake(retry = true) else outboxJobWake(pass)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                wake = OutboxJobWake(retry = true)
            } finally {
                // A cancelled run was stopped already; a later one may be on by now.
                if (isActive) {
                    jobFinished(params, wake.retry)
                    // Finish on the JobService queue before replacing the same job id.
                    withContext(Dispatchers.Main) { runs.end(wake) { schedule(this@OutboxJob, it) } }
                }
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean { running?.cancel(); runs.stop(); return true }
    override fun onDestroy() { scope.cancel(); runs.stop(); super.onDestroy() }

    /** Every armed account's waiting chats, each sent a few rows; a real wait asks for backoff, else the earliest Send at wakes the job. */
    private suspend fun sendWaitingBoxes(): OutboxPassResult {
        val app = application as BeaconApplication
        var retry = false
        var earliestSendAtMs: Long? = null
        fun noteSendAt(at: Long) { earliestSendAtMs = earliestSendAtMs?.let { minOf(it, at) } ?: at }
        for (owner in owners(this)) {
            val saved = app.auth.read(owner.origin)
            // His other profiles' boxes wait too: which one he is in now does not matter, only whose sign-in it is.
            if (saved.cachedScopeFor(owner.origin, replacingAccount = false)?.sameAccount(owner) != true) { forget(this, owner); continue }
            val box = SavedOutbox(app.cache)
            // REVIEW-LIVE-CHAT-S2 7: the phone's own lists first, so an account whose boxes wait for nothing costs no client and no Hermes round trip.
            val chats = box.sendable(owner)
            if (chats.isEmpty()) continue
            val client = BeaconClient(saved, app.auth, persistContext = false).forAuthorizedProfile(owner.profile)
            try {
                client.bootstrap()
                val sends = outboxOwnerSends(owner, client.scope, client.listedProfiles, saved.profile)
                if (sends != true) { if (sends == null) retry = true else forget(this, owner); continue }
                val drain = OutboxDrain(box, BeaconOutboxHermes(client)) { showSentNotice(app, it) }
                val pass = outboxRunChats(chats, owner::session, { drain }, { box })
                retry = retry || pass.retry
                pass.earliestSendAtMs?.let(::noteSendAt)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                retry = true
            } finally { client.closeNative() }
        }
        return OutboxPassResult(retry = retry, earliestSendAtMs = if (retry) null else earliestSendAtMs)
    }

    companion object {
        internal const val ID = 7245

        private val runs = OutboxRuns()
        internal val active get() = runs.active

        private fun pendingMs(context: Context): Long? = context.getSystemService(JobScheduler::class.java)?.getPendingJob(ID)?.minLatencyMillis
        /** The same id replaces the job that waits and its backoff, which is what a new reason to run needs. */
        private fun schedule(context: Context, delayMs: Long) =
            scheduleNetworkJob(context, ID, OutboxJob::class.java, replace = true, what = "the outbox send", minimumLatencyMs = delayMs)

        /**
         * Hands the job [owner]'s box: the app calls this whenever it drains or a row is saved, so a row queued while it was open is in the job's
         * keeping before the owner leaves. No token, cookie or word of a message is saved here, and a job that is already armed reads the list again
         * when it runs.
         */
        internal fun arm(context: Context, owner: Scope, notBeforeMs: Long = 0L) {
            if (!outboxArmable(owner)) return
            remember(context, owner)
            wake(context, (notBeforeMs - System.currentTimeMillis()).coerceAtLeast(0L))
        }

        internal fun rename(context: Context, old: Scope, new: Scope, waiting: Boolean) {
            if (outboxArmable(new) && replaceOwner(context, old, new, waiting)) wake(context, 0L)
        }

        private fun wake(context: Context, delayMs: Long) {
            runs.ask(delayMs, { pendingMs(context) }, { it <= delayMs }) { schedule(context, it) }
        }

        /**
         * 210 (REVIEW-LIVE-CHAT-S2 2, 4): something ended — Hermes' completion notice, or the owner leaving Beacon — so whatever waits in an armed box
         * is this run's work now, not the end of Android's backoff for a run that found nothing to do. Names only: the accounts are the ones the app
         * already handed over, and a phone with none schedules nothing.
         */
        internal fun kick(context: Context) {
            if (owners(context).isEmpty()) return
            // A send-at row already armed for its reset keeps that wake; immediate rows replaced it when they were saved.
            runs.ask(0L, { pendingMs(context) }, { it > 0L }) { schedule(context, it) }
        }

        internal suspend fun reconnected(app: BeaconApplication, account: Scope) {
            val box = SavedOutbox(app.cache)
            if (owners(app).none { it.sameAccount(account) && box.sendable(it, includeFuture = false).isNotEmpty() }) return
            runs.reconnected({ pendingMs(app) }) { schedule(app, it) }
        }

        /** The accounts whose boxes the job sends, as the app armed them. */
        internal fun owners(context: Context): List<Scope> = runCatching {
            val raw = context.getSharedPreferences("outbox-job", Context.MODE_PRIVATE).getString(OUTBOX_OWNERS, null) ?: return emptyList()
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index -> array.optJSONObject(index)?.let(::savedOwner) }
        }.getOrDefault(emptyList())

        private fun savedOwner(row: JSONObject): Scope? {
            val origin = row.string("origin")
            val owner = Scope(origin, row.string("owner"), row.string("profile", "default"), nativeProvider = row.string("provider"))
            return owner.takeIf { outboxArmable(it) && origin.length <= 2048 && origin.startsWith("https://") }
        }

        /** A user id is whatever the sign-in names the person: an address, "auth0|…", a name with an accent. */
        internal fun outboxArmable(owner: Scope): Boolean =
            owner.session.isBlank() && owner.nativeProvider.isNotBlank() && owner.owner.length in 1..256 && owner.profile.length in 1..256

        private fun prefs(context: Context) = context.getSharedPreferences("outbox-job", Context.MODE_PRIVATE)

        private fun save(context: Context, next: List<Scope>) {
            if (next.isEmpty()) { prefs(context).edit().remove(OUTBOX_OWNERS).apply(); return }
            prefs(context).edit().putString(OUTBOX_OWNERS, JSONArray(next.map {
                json("origin" to it.origin, "owner" to it.owner, "profile" to it.profile, "provider" to it.nativeProvider)
            }).toString()).apply()
        }

        @Synchronized private fun remember(context: Context, owner: Scope) {
            val kept = owners(context)
            if (owner in kept) return
            save(context, (kept + owner).takeLast(OUTBOX_OWNERS_MAX))
        }

        @Synchronized private fun replaceOwner(context: Context, old: Scope, new: Scope, waiting: Boolean): Boolean {
            val kept = owners(context)
            if (old !in kept && !waiting) return false
            val moved = movedOutboxOwners(kept, old, new)
            if (moved != kept) save(context, moved)
            return true
        }

        /** An account that signed out, or a profile Hermes lists no more: its box is the app's again. */
        @Synchronized private fun forget(context: Context, owner: Scope) {
            val kept = owners(context)
            if (owner !in kept) return
            save(context, kept - owner)
        }
    }
}
