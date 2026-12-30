package dev.hermes.android.data

import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.PAIRED_BY_WORDS
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.SEND_PREPARING
import dev.hermes.android.STARTED_OUTCOMES
import dev.hermes.android.UNCONFIRMED_OUTCOME
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.ReplacementRewind
import dev.hermes.android.core.Scope
import dev.hermes.android.core.automaticRowLabel
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.inBox
import dev.hermes.android.matches
import dev.hermes.android.nextOutboxToSend
import dev.hermes.android.provedUndone
import dev.hermes.android.savedSendRow
import dev.hermes.android.queueHead
import dev.hermes.android.submissionTimeKey
import dev.hermes.android.waitingForConnection
import dev.hermes.android.waitingRowsTaken
import dev.hermes.android.waitsBehindTurn
import dev.hermes.android.waitsForBeaconReopen
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

internal object OutboxEvents { @Volatile var changed: ((Scope) -> Unit)? = null }

internal fun draftKind(scope: Scope) = if (scope.session.isBlank()) "initial-draft" else "draft"

internal const val QUEUE_RECEIPT_TOO_LARGE_LINE = "Too large to send."
internal class QueueReceiptTooLarge : NativeTurnNotSent(QUEUE_RECEIPT_TOO_LARGE_LINE)

private fun queueReceiptFits(encodedBytes: Long): Boolean = encodedBytes + APP_CIPHER_OVERHEAD <= MAX_PROJECTION_BYTES

internal fun attachmentFitsLocalCheckpoint(send: PendingSend, encoded: String = send.encode()): Boolean {
    val actualBytes = encoded.toByteArray().size.toLong()
    if (!queueReceiptFits(actualBytes)) return false
    val adjustment = send.inlineReceiptAdjustment() ?: return false
    return queueReceiptFits(actualBytes + adjustment)
}

// The receipt quotes the draft JSON as one string. Count the fragment after that escaping, without the enclosing quotes.
private fun quotedDraftBytes(fragment: String): Int = JSONObject.quote(fragment).toByteArray().size - 2

private fun retryReceiptFields(chat: String, admission: String): String =
    "," + json("deleted_retry_chat" to chat, "deleted_retry_admission" to admission).toString().removeSurrounding("{", "}")

internal fun PendingSend.inlineReceiptAdjustment(): Long? {
    var adjustment = 0L
    if (deletedRetryChat.isNotBlank()) adjustment -= retryReceiptFields(deletedRetryChat, deletedRetryAdmission).toByteArray().size

    fun countMarked(items: List<JSONObject>): Boolean {
        for (item in items) {
            if (!item.has(INLINE_RECEIPT_BYTES)) continue
            val charge = item.optLong(INLINE_RECEIPT_BYTES, -1)
            if (charge !in 0L..MAX_PROJECTION_BYTES.toLong()) return false
            val kept = item.toString()
            val inline = JSONObject(kept).apply {
                remove(INLINE_RECEIPT_BYTES)
                remove("staged_file")
                remove("size")
                put("staged_base64", "")
            }
            adjustment += charge + quotedDraftBytes(inline.toString()) - quotedDraftBytes(kept)
        }
        return true
    }

    if (!countMarked(draft.attachments)) return null
    for (row in draft.queued) {
        if (!countMarked(row.attachments)) return null
        if (row.deletedRetryChat.isNotBlank()) adjustment -= quotedDraftBytes(retryReceiptFields(row.deletedRetryChat, row.deletedRetryAdmission))
    }
    return adjustment
}

private fun queueReceipt(scope: Scope, row: QueuedMessage) =
    PendingSend.create(scope, Draft(row.text, attachments = row.attachments, wire = row.wire), row).copy(state = SEND_PREPARING, afterRowId = row.afterRowId)

/** Whether [text] alone could wait in the box of [scope] and be sent whole. */
internal fun queueFits(scope: Scope, text: String): Boolean = attachmentFitsLocalCheckpoint(queueReceipt(scope, QueuedMessage(text)))

internal fun PendingSend.requireQueueReceiptFits() {
    if (!attachmentFitsLocalCheckpoint(this)) throw QueueReceiptTooLarge()
}

internal fun outboxIds(raw: String?): List<String> =
    raw?.let { runCatching { JSONArray(it) }.getOrNull() }?.let { array ->
        (0 until array.length()).map(array::optString).filter(String::isNotBlank)
    }.orEmpty()

internal suspend fun ProjectionCache.Edit.listOutbox(scope: Scope, kind: String, listed: Boolean) {
    if (isPrivate(scope)) return if (listed) write(scope, kind, "1") else delete(scope, kind)
    val owner = scope.copy(session = "")
    val ids = outboxIds(read(owner, kind))
    if (listed && scope.session !in ids) write(owner, kind, JSONArray(ids + scope.session).toString(), true)
    if (!listed && scope.session in ids) write(owner, kind, JSONArray(ids - scope.session).toString(), true)
}

/** The chats of [owner] that wait in the outbox list [kind], private ones included. */
internal suspend fun ProjectionCache.outboxChats(owner: Scope, kind: String): List<String> = outboxIds(read(owner, kind)) + privateOutbox(owner, kind)

internal suspend fun ProjectionCache.rememberOutbox(scope: Scope, kind: String) =
    edit { listOutbox(scope, kind, listed = true) }

/** Before queued chats had an index, only their protected draft held the wait. */
internal suspend fun ProjectionCache.indexWaitingDrafts(owner: Scope, ids: Set<String>): Boolean = edit {
    val listed = outboxIds(read(owner, QUEUED_OUTBOX_KIND))
    val waiting = ids.filter { id -> id !in listed &&
        read(owner.session(id), "draft")?.let { raw -> runCatching { Draft.decodeStored(raw) }.getOrNull() }
            ?.queued?.any(QueuedMessage::waitsBehindTurn) == true
    }
    waiting.forEach { listOutbox(owner.session(it), QUEUED_OUTBOX_KIND, listed = true) }
    waiting.isNotEmpty()
}

internal suspend fun ProjectionCache.forgetEmptyOutbox(scope: Scope) = edit {
    if (read(scope, "pending") != null) return@edit
    val rows = read(scope, draftKind(scope))?.let(Draft::decodeStored)?.queued.orEmpty()
    if (rows.none { it.waitingForConnection() || it.state == "sending" && it.kind == "queue" })
        listOutbox(scope, OFFLINE_OUTBOX_KIND, listed = false)
    if (rows.none { it.waitsBehindTurn() || it.state == "sending" && it.kind == "queue" })
        listOutbox(scope, QUEUED_OUTBOX_KIND, listed = false)
}

private fun Draft.protectedBox() = text.isNotBlank() || goalEdit != null || attachments.isNotEmpty() || queued.isNotEmpty()

internal fun Draft.encodeQueueBoxWithinLimit(): String = encode().also {
    if (!queueReceiptFits(it.toByteArray().size.toLong())) throw QueueReceiptTooLarge()
}

internal fun ProjectionCache.prepareBox(scope: Scope, draft: Draft): Projection =
    prepareWrite(scope, draftKind(scope), draft.encodeQueueBoxWithinLimit(), draft.protectedBox())

internal fun Draft.hasUnsentWords(): Boolean = text.isNotBlank() || goalEdit != null || attachments.isNotEmpty() || queued.any { row ->
    when (row.state) {
        "sent" -> row.outcome == PAIRED_BY_WORDS
        "settled" -> row.outcome == UNCONFIRMED_OUTCOME || row.rowId.isBlank() && row.outcome !in STARTED_OUTCOMES
        else -> true
    }
}
internal suspend fun ProjectionCache.Edit.saveBox(scope: Scope, draft: Draft, beaconTransferId: String? = null,
    prepared: Projection? = null, encodedDraft: String? = null) {
    if (prepared == null) {
        val encoded = encodedDraft ?: draft.encode()
        val value = if (beaconTransferId == null) encoded else JSONObject(encoded).put("beacon_transfer_id", beaconTransferId).toString()
        write(scope, draftKind(scope), value, draft.protectedBox())
    } else write(scope, draftKind(scope), prepared)
    if (scope.session.isBlank()) return
    if (draft.queued.any(QueuedMessage::waitsBehindTurn)) listOutbox(scope, QUEUED_OUTBOX_KIND, listed = true)
    if (draft.queued.any(QueuedMessage::waitingForConnection)) listOutbox(scope, OFFLINE_OUTBOX_KIND, listed = true)
}
/** The composer may have been on screen while another model changed the saved queue. Boxes that words and files move between are saved in one write. */
internal suspend fun ProjectionCache.checkpointBoxes(boxes: List<Pair<Scope, Draft>>, commitIf: (() -> Boolean)? = null): List<Draft> = edit {
    if (commitIf?.invoke() == false) throw CancellationException()
    boxes.map { (scope, visible) ->
        val saved = read(scope, draftKind(scope))?.let(Draft::decodeStored)
        visible.copy(queued = saved?.queued.orEmpty()).also { saveBox(scope, it) }
    }.also { if (commitIf?.invoke() == false) throw CancellationException() }
}

/**
 * The saved box of the new chat page goes once the chat [opened] for it holds its words. A save of a box keeps the queue it finds, so a message that waited on the page
 * is written there in the same step, as Not sent: only his Retry sends it in a chat it was not written in.
 */
internal suspend fun ProjectionCache.Edit.endPageBox(page: Scope, opened: Scope) {
    // A damaged box goes too, or no new chat would open any more.
    val waited = read(page, draftKind(page))?.let { runCatching { Draft.decode(it) }.getOrNull() }?.queued.orEmpty()
    if (waited.isNotEmpty()) {
        val box = read(opened, draftKind(opened))?.let(Draft::decodeStored) ?: Draft()
        saveBox(opened, box.copy(queued = (box.queued + waited.map { row ->
            val here = row.copy(attachments = row.attachments.map { it.attachmentIn(opened) })
            if (row.inBox()) here.copy(state = "settled", outcome = "cancelled", held = "", admissionId = "", admissionStatus = "") else here
        }).distinctBy(QueuedMessage::id)))
    }
    delete(page, draftKind(page))
}

/** The client and cache key supply the account; a transcript that names a chat or profile must agree. */
internal fun queueProofRows(scope: Scope, transcript: JSONObject): List<JSONObject> {
    val chat = transcript.optJSONObject("session") ?: transcript
    val session = chat.string("session_id").ifBlank { chat.string("stored_session_id") }
    if (session.isNotBlank() && session != scope.session || chat.string("profile").ifBlank { scope.profile } != scope.profile) return emptyList()
    return chat.rows("messages")
}

/** The accepted empty transcript and its last saved user rows retire matching delivered attempts together. */
internal suspend fun ProjectionCache.Edit.retireUndoneBox(scope: Scope, prior: List<JSONObject>) {
    val raw = read(scope, draftKind(scope)) ?: return
    val saved = Draft.decodeStored(raw)
    val kept = saved.queued.filterNot {
        it.provedUndone(emptyList()) && savedSendRow(prior, it.submissionId, it.admissionId, it.rowId) == it.rowId
    }
    if (kept.size != saved.queued.size) saveBox(scope, saved.copy(queued = kept),
        beaconTransferId = JSONObject(raw).string("beacon_transfer_id").takeIf(String::isNotBlank))
}

internal suspend fun ProjectionCache.Edit.reconcileWaitingBox(scope: Scope, rows: List<JSONObject>): Draft? {
    val raw = read(scope, draftKind(scope)) ?: return null
    val saved = Draft.decodeStored(raw)
    return saveTakenRows(scope, raw, saved, rows)
}

private suspend fun ProjectionCache.Edit.saveTakenRows(scope: Scope, raw: String, saved: Draft, rows: List<JSONObject>): Draft? {
    val taken = waitingRowsTaken(saved.queued, rows)
    if (taken == saved.queued) return null
    val next = saved.copy(queued = taken.mapIndexed { index, row ->
        val before = saved.queued[index]
        if (row == before || row.deletedRetryChat.isBlank()) row else {
            finishDeletedHistoryRetry(scope, before, accepted = true)
            row.copy(deletedRetryChat = "", deletedRetryAdmission = "")
        }
    })
    saveBox(scope, next, beaconTransferId = JSONObject(raw).string("beacon_transfer_id").takeIf(String::isNotBlank))
    if (next.queued.none(QueuedMessage::inBox)) forgetDeletedHistoryChat(scope)
    return next
}

internal suspend fun ProjectionCache.changeBox(
    scope: Scope,
    beaconTransferId: String? = null,
    commitIf: (() -> Boolean)? = null,
    deletedHistory: Pair<String, NativePairing.Link>? = null,
    onEncoded: ((String) -> Unit)? = null,
    change: suspend (Draft?) -> Draft?,
): Draft? = edit {
    val raw = read(scope, draftKind(scope))
    if (beaconTransferId != null && raw != null && JSONObject(raw).string("beacon_transfer_id") == beaconTransferId)
        return@edit null
    val previous = raw?.let(Draft::decodeStored)
    change(previous)?.takeIf { commitIf?.invoke() != false }?.also { next ->
        if (beaconTransferId == null) {
            val existing = previous?.queued.orEmpty().mapTo(mutableSetOf(), QueuedMessage::id)
            for (row in next.queued) {
                if (row.id !in existing && (row.waitsBehindTurn() || row.waitingForConnection() || row.kind == "steer" && row.state == "sending"))
                    queueReceipt(scope, row).requireQueueReceiptFits()
            }
        }
        val encoded = onEncoded?.let { next.encode() }
        saveBox(scope, next, beaconTransferId, encodedDraft = encoded)
        if (encoded != null) onEncoded?.invoke(encoded)
        deletedHistory?.let { (title, link) -> rememberDeletedHistoryChat(scope, title, link) }
        if (previous?.queued?.any(QueuedMessage::inBox) == true && next.queued.none(QueuedMessage::inBox))
            forgetDeletedHistoryChat(scope)
        if (commitIf?.invoke() == false) throw CancellationException()
    }
}.also { if (it != null) OutboxEvents.changed?.invoke(scope) }

/** Older builds could delete or omit a receipt while the row was still marked sending. */
internal suspend fun ProjectionCache.resolveMissingQueueReceipt(
    send: PendingSend,
    replace: (QueuedMessage) -> QueuedMessage?,
): Draft? = edit {
    val scope = send.scope
    if (read(scope, "pending") != null) return@edit null
    val stored = read(scope, draftKind(scope))?.let(Draft::decodeStored) ?: return@edit null
    val head = stored.queued.firstOrNull { send.matches(it) && it.kind == "queue" && it.state == "sending" } ?: return@edit null
    stored.copy(queued = stored.queued.mapNotNull { if (it === head) replace(it) else it }).also { saveBox(scope, it) }
}

internal data class QueueClaim(val box: Draft, val ready: Boolean)

/** First write wins on the saved head. A message already proven in History needs no receipt or post. */
internal suspend fun ProjectionCache.claimQueued(send: PendingSend, closed: Boolean = false, rows: List<JSONObject> = emptyList()): QueueClaim? = edit {
    val scope = send.scope
    if (read(scope, "pending") != null) return@edit null
    val raw = read(scope, draftKind(scope)) ?: return@edit null
    val previous = Draft.decodeStored(raw)
    val saved = saveTakenRows(scope, raw, previous, rows) ?: previous
    val next = if (closed) nextOutboxToSend(saved) else queueHead(saved.queued)
    val head = next?.takeIf { send.matches(it) && it.state == "queued" }
        ?: return@edit if (saved !== previous) QueueClaim(saved, ready = false) else null
    val receipt = send.encode()
    val fits = attachmentFitsLocalCheckpoint(send, receipt)
    // Claimed, it is past the wait for an opening Beacon chat: cut before its write, it waits again as any other.
    val changed = if (fits) head.copy(state = "sending", sentAt = send.sentAt, afterRowId = send.afterRowId, held = if (head.waitsForBeaconReopen()) "" else head.held)
        else head.copy(state = "settled", outcome = "cancelled", held = "")
    val claimed = saved.copy(queued = saved.queued.map {
        if (it === head) changed else it
    })
    saveBox(scope, claimed)
    if (fits) {
        write(scope, "pending", receipt, true)
        // A closed chat's send saves its time with its answer.
        if (!closed && send.sentAt > 0) write(scope, submissionTimeKey(send.submissionId), send.sentAt.toString())
        listOutbox(scope, if (head.waitingForConnection()) OFFLINE_OUTBOX_KIND else QUEUED_OUTBOX_KIND, listed = true)
    }
    QueueClaim(claimed, ready = fits)
}

/** Compare the phase as well as identity, so a stale preparing read cannot return a written attempt. */
internal suspend fun ProjectionCache.replacePending(scope: Scope, expected: String?, next: PendingSend,
    commitIf: (() -> Boolean)? = null): Boolean = edit {
    if (read(scope, "pending") != expected || commitIf?.invoke() == false) return@edit false
    savePendingReceipt(scope, expected, next)
    if (commitIf?.invoke() == false) throw CancellationException()
    true
}

internal suspend fun ProjectionCache.claimPendingComposer(send: PendingSend, composer: Draft, commitIf: () -> Boolean): Draft? = edit {
    val scope = send.scope
    if (read(scope, "pending") != null || !commitIf()) return@edit null
    val queued = read(scope, draftKind(scope))?.let(Draft::decodeStored)?.queued.orEmpty()
    composer.copy(queued = queued).also {
        saveBox(scope, it)
        savePendingReceipt(scope, null, send)
        if (!commitIf()) throw CancellationException()
    }
}

private suspend fun ProjectionCache.Edit.savePendingReceipt(scope: Scope, expected: String?, next: PendingSend) {
    require(next.scope == scope)
    write(scope, "pending", next.encode(), true)
    if (expected == null && next.sentAt > 0) write(scope, submissionTimeKey(next.submissionId), next.sentAt.toString())
}

/** The receipt and its row settle together. A retry can keep the row's id with a new submission id. */
internal suspend fun ProjectionCache.finishQueued(
    send: PendingSend,
    expected: String,
    evidence: Map<String, String> = emptyMap(),
    nextPending: PendingSend? = null,
    deletedRetryAccepted: Boolean? = null,
    restoreDraft: Boolean = false,
    commitIf: (() -> Boolean)? = null,
    change: (QueuedMessage) -> QueuedMessage?,
): Draft? = edit {
    val scope = send.scope
    if (read(scope, "pending") != expected || commitIf?.invoke() == false) return@edit null
    val stored = read(scope, draftKind(scope))?.let(Draft::decodeStored) ?: Draft()
    val rows = if (!send.queued && stored.queued.none { it.id == send.id }) stored.queued +
        QueuedMessage(send.draft.text, send.draft.attachments, send.model, send.provider, id = send.id,
            createdAt = send.createdAt, submissionId = send.submissionId, afterRowId = send.afterRowId, sentAt = send.sentAt,
            wire = send.draft.wire, sentAsGoal = send.draft.sentAsGoal, goalResume = send.draft.goalResume)
    else stored.queued
    val updatedRows = stored.copy(queued = rows.mapNotNull { item ->
        if (!send.matches(item)) item
        else if (deletedRetryAccepted != null && item.deletedRetryChat.isNotBlank()) {
            finishDeletedHistoryRetry(scope, item, deletedRetryAccepted)
            if (deletedRetryAccepted) change(item)?.copy(deletedRetryChat = "", deletedRetryAdmission = "") else null
        } else change(item)
    })
    val updated = if (restoreDraft) updatedRows.restoreUnsent(send.draft) else updatedRows
    evidence.forEach { (kind, value) -> write(scope, kind, value) }
    if (nextPending != null && updated.queued.any(send::matches)) {
        require(nextPending.scope == scope && nextPending.id == send.id && nextPending.submissionId == send.submissionId)
        write(scope, "pending", nextPending.encode(), true)
    } else delete(scope, "pending")
    if (updated != stored) saveBox(scope, updated)
    if (commitIf?.invoke() == false) throw CancellationException()
    updated
}

/** Put a refused send's words and files back without discarding a newer draft already in the box. */
internal fun Draft.restoreUnsent(words: Draft): Draft {
    val restoredText = when {
        // A box that already begins with these words got them from the background run; they are not said twice.
        words.text.isEmpty() || text.startsWith(words.text.trimEnd() + "\n\n") -> text
        text.isEmpty() || text == words.text -> words.text
        else -> words.text.trimEnd() + "\n\n" + text.trimStart()
    }
    val files = (words.attachments + attachments).distinctBy { attachment -> attachment.optString("id").ifBlank { attachment.toString() } }
    return copy(text = restoredText, selectionStart = restoredText.length, selectionEnd = restoredText.length,
        attachments = files, goalEdit = goalEdit ?: words.goalEdit)
}

/** Row 467: one chat's box under both names of its profile: [older]'s words above these, unless one begins with the other, and every waiting message once. */
internal fun Draft.withOlder(older: Draft): Draft = (if (text.startsWith(older.text)) older.copy(text = "") else older).let { (if (it.text.startsWith(text)) copy(text = "") else this).restoreUnsent(it) }.copy(queued = (older.queued + queued).associateBy { it.id }.values.toList())

/** Row 467: this box took [before]'s words in, alone or beside others, and the screen has gone on from them to [now]. Its waiting messages stay as saved. */
internal fun Draft.goneOn(before: Draft, now: Draft): Draft {
    val others = attachments.filter { file -> before.attachments.none { it.string("id") == file.string("id") } && now.attachments.none { it.string("id") == file.string("id") } }
    val words = when {
        now.text == before.text -> text
        text == before.text -> now.text
        text.startsWith(before.text.trimEnd() + "\n\n") -> (now.text.trimEnd() + text.removePrefix(before.text.trimEnd())).trim('\n')
        else -> (text.removeSuffix(before.text.trimStart()).trimEnd() + "\n\n" + now.text).trim('\n')
    }
    val box = now.copy(attachments = now.attachments + others, queued = queued)
    return if (words == now.text) box else box.copy(text = words, selectionStart = words.length, selectionEnd = words.length)
}

internal enum class ReplacementDisposition { QUEUE, RETRY, RESTORE_EDIT, DISCARD }

internal fun replacementResumeDisposition(rewind: ReplacementRewind, rows: List<JSONObject>?): ReplacementDisposition {
    fun id(row: JSONObject) = row.string("row_id", row.string("_row_id", row.string("id"))).toLongOrNull()
    val target = rows?.singleOrNull { id(it) == rewind.targetRowId }
    val liveTail = rows?.lastOrNull { it.opt("archived") != true }?.let(::id)
    val unchanged = rewind.targetRowId > 0 && rewind.tailRowId > 0 && target?.string("role") == "user" &&
        automaticRowLabel(target) == null && target.opt("archived") != true && target.opt("archived_truncated") != true && liveTail == rewind.tailRowId
    return when {
        !unchanged -> ReplacementDisposition.RETRY
        rewind.editing -> ReplacementDisposition.RESTORE_EDIT
        else -> ReplacementDisposition.DISCARD
    }
}

/** The confirmed rewind leaves either a durable queue row or its original carrier. */
internal suspend fun ProjectionCache.finishReplacement(
    send: PendingSend,
    expected: String,
    disposition: ReplacementDisposition,
    afterRow: String? = send.afterRowId,
): Draft? = edit {
    val scope = send.scope
    if (read(scope, "pending") != expected) return@edit null
    val saved = read(scope, draftKind(scope))?.let(Draft::decodeStored) ?: Draft()
    val queued = disposition == ReplacementDisposition.QUEUE
    val row = QueuedMessage(send.draft.text, send.draft.attachments, send.model, send.provider,
        id = send.id, submissionId = send.submissionId, createdAt = send.createdAt,
        state = if (queued) "queued" else "settled", outcome = if (queued) "" else "cancelled", afterRowId = afterRow, sentAt = send.sentAt, wire = send.draft.wire)
    val next = when {
        disposition == ReplacementDisposition.DISCARD -> saved
        disposition == ReplacementDisposition.RESTORE_EDIT && saved.text.isEmpty() && saved.attachments.isEmpty() ->
            saved.copy(text = send.draft.text, selectionStart = send.draft.text.length, selectionEnd = send.draft.text.length, attachments = send.draft.attachments)
        else -> saved.copy(queued = saved.queued + row)
    }
    delete(scope, "pending")
    if (next != saved) saveBox(scope, next)
    next
}
