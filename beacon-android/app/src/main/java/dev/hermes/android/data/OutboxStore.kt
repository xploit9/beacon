package dev.hermes.android.data

import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.SEND_PREPARING
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.ReplacementRewind
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.inBox
import dev.hermes.android.matches
import dev.hermes.android.nextOutboxToSend
import dev.hermes.android.queueHead
import dev.hermes.android.waitingForConnection
import dev.hermes.android.waitsBehindTurn
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject

private fun draftKind(scope: Scope) = if (scope.session.isBlank()) "initial-draft" else "draft"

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

internal fun PendingSend.requireQueueReceiptFits() {
    if (!attachmentFitsLocalCheckpoint(this)) throw QueueReceiptTooLarge()
}

internal fun outboxIds(raw: String?): List<String> =
    raw?.let { runCatching { JSONArray(it) }.getOrNull() }?.let { array ->
        (0 until array.length()).map(array::optString).filter(String::isNotBlank)
    }.orEmpty()

internal suspend fun ProjectionCache.Edit.listOutbox(scope: Scope, kind: String, listed: Boolean) {
    val owner = scope.copy(session = "")
    val ids = outboxIds(read(owner, kind))
    if (listed && scope.session !in ids) write(owner, kind, JSONArray(ids + scope.session).toString(), true)
    if (!listed && scope.session in ids) write(owner, kind, JSONArray(ids - scope.session).toString(), true)
}

internal suspend fun ProjectionCache.rememberOutbox(scope: Scope, kind: String) =
    edit { listOutbox(scope, kind, listed = true) }

/** Before queued chats had an index, only their protected draft held the wait. */
internal suspend fun ProjectionCache.indexWaitingDrafts(owner: Scope, ids: Set<String>): Boolean = edit {
    val listed = outboxIds(read(owner, QUEUED_OUTBOX_KIND))
    val waiting = ids.filter { id -> id !in listed &&
        read(owner.session(id), "draft")?.let { raw -> runCatching { Draft.decodeStored(raw) }.getOrNull() }
            ?.queued?.any(QueuedMessage::waitsBehindTurn) == true
    }
    if (waiting.isNotEmpty()) write(owner, QUEUED_OUTBOX_KIND, JSONArray(listed + waiting).toString(), true)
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

private fun Draft.protectedBox() = text.isNotBlank() || attachments.isNotEmpty() || queued.isNotEmpty()

internal fun Draft.encodeQueueBoxWithinLimit(): String = encode().also {
    if (!queueReceiptFits(it.toByteArray().size.toLong())) throw QueueReceiptTooLarge()
}

internal fun ProjectionCache.prepareBox(scope: Scope, draft: Draft): Projection =
    prepareWrite(scope, draftKind(scope), draft.encodeQueueBoxWithinLimit(), draft.protectedBox())

internal suspend fun ProjectionCache.Edit.saveBox(scope: Scope, draft: Draft, beaconTransferId: String? = null,
    prepared: Projection? = null) {
    if (prepared == null) {
        val encoded = draft.encode()
        val value = if (beaconTransferId == null) encoded else JSONObject(encoded).put("beacon_transfer_id", beaconTransferId).toString()
        write(scope, draftKind(scope), value, draft.protectedBox())
    } else write(scope, draftKind(scope), prepared)
    if (scope.session.isBlank()) return
    if (draft.queued.any(QueuedMessage::waitsBehindTurn)) listOutbox(scope, QUEUED_OUTBOX_KIND, listed = true)
    if (draft.queued.any(QueuedMessage::waitingForConnection)) listOutbox(scope, OFFLINE_OUTBOX_KIND, listed = true)
}

/** The composer may have been on screen while another model changed the saved queue. */
internal suspend fun ProjectionCache.checkpointBox(scope: Scope, visible: Draft): Draft = edit {
    val saved = read(scope, draftKind(scope))?.let(Draft::decodeStored)
    visible.copy(queued = saved?.queued.orEmpty()).also { saveBox(scope, it) }
}

internal suspend fun ProjectionCache.changeBox(
    scope: Scope,
    beaconTransferId: String? = null,
    commitIf: (() -> Boolean)? = null,
    deletedHistory: Pair<String, NativePairing.Link>? = null,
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
                    PendingSend.create(scope, Draft(row.text, attachments = row.attachments), row)
                    .copy(state = SEND_PREPARING, afterRowId = row.afterRowId).requireQueueReceiptFits()
            }
        }
        saveBox(scope, next, beaconTransferId)
        deletedHistory?.let { (title, link) -> rememberDeletedHistoryChat(scope, title, link) }
        if (previous?.queued?.any(QueuedMessage::inBox) == true && next.queued.none(QueuedMessage::inBox))
            forgetDeletedHistoryChat(scope)
        if (commitIf?.invoke() == false) throw CancellationException()
    }
}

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

/** First write wins on the saved head, either writing its receipt or settling a legacy row too large to claim. */
internal suspend fun ProjectionCache.claimQueued(send: PendingSend, closed: Boolean = false): QueueClaim? = edit {
    val scope = send.scope
    if (read(scope, "pending") != null) return@edit null
    val saved = read(scope, draftKind(scope))?.let(Draft::decodeStored) ?: return@edit null
    val next = if (closed) nextOutboxToSend(saved) else queueHead(saved.queued)
    val head = next?.takeIf { send.matches(it) && it.state == "queued" } ?: return@edit null
    val receipt = send.encode()
    val fits = attachmentFitsLocalCheckpoint(send, receipt)
    val changed = if (fits) head.copy(state = "sending", sentAt = send.sentAt, afterRowId = send.afterRowId)
        else head.copy(state = "settled", outcome = "cancelled", held = "")
    val claimed = saved.copy(queued = saved.queued.map {
        if (it === head) changed else it
    })
    saveBox(scope, claimed)
    if (fits) {
        write(scope, "pending", receipt, true)
        listOutbox(scope, if (head.waitingForConnection()) OFFLINE_OUTBOX_KIND else QUEUED_OUTBOX_KIND, listed = true)
    }
    QueueClaim(claimed, ready = fits)
}

/** Compare the phase as well as identity, so a stale preparing read cannot return a written attempt. */
internal suspend fun ProjectionCache.replacePending(scope: Scope, expected: String?, next: PendingSend,
    commitIf: (() -> Boolean)? = null): Boolean = edit {
    require(next.scope == scope)
    if (read(scope, "pending") != expected || commitIf?.invoke() == false) return@edit false
    write(scope, "pending", next.encode(), true)
    if (commitIf?.invoke() == false) throw CancellationException()
    true
}

/** The receipt and its row settle together. A retry can keep the row's id with a new submission id. */
internal suspend fun ProjectionCache.finishQueued(
    send: PendingSend,
    expected: String,
    evidence: Map<String, String> = emptyMap(),
    nextPending: PendingSend? = null,
    deletedRetryAccepted: Boolean? = null,
    commitIf: (() -> Boolean)? = null,
    change: (QueuedMessage) -> QueuedMessage?,
): Draft? = edit {
    val scope = send.scope
    if (read(scope, "pending") != expected || commitIf?.invoke() == false) return@edit null
    val stored = read(scope, draftKind(scope))?.let(Draft::decodeStored) ?: Draft()
    val rows = if (!send.queued && stored.queued.none { it.id == send.id }) stored.queued +
        QueuedMessage(send.draft.text, send.draft.attachments, send.model, send.provider, id = send.id,
            createdAt = send.createdAt, submissionId = send.submissionId, afterRowId = send.afterRowId, sentAt = send.sentAt, wire = send.draft.wire)
    else stored.queued
    val updated = stored.copy(queued = rows.mapNotNull { item ->
        if (!send.matches(item)) item
        else if (deletedRetryAccepted != null && item.deletedRetryChat.isNotBlank()) {
            finishDeletedHistoryRetry(scope, item, deletedRetryAccepted)
            if (deletedRetryAccepted) change(item)?.copy(deletedRetryChat = "", deletedRetryAdmission = "") else null
        } else change(item)
    })
    if (updated != stored) saveBox(scope, updated)
    evidence.forEach { (kind, value) -> write(scope, kind, value) }
    if (nextPending != null && updated.queued.any(send::matches)) {
        require(nextPending.scope == scope && nextPending.id == send.id && nextPending.submissionId == send.submissionId)
        write(scope, "pending", nextPending.encode(), true)
    } else delete(scope, "pending")
    if (commitIf?.invoke() == false) throw CancellationException()
    updated
}

internal enum class ReplacementDisposition { QUEUE, RETRY, RESTORE_EDIT, DISCARD }

internal fun replacementResumeDisposition(rewind: ReplacementRewind, rows: List<JSONObject>?): ReplacementDisposition {
    fun id(row: JSONObject) = row.string("row_id", row.string("_row_id", row.string("id"))).toLongOrNull()
    val target = rows?.singleOrNull { id(it) == rewind.targetRowId }
    val liveTail = rows?.lastOrNull { it.opt("archived") != true }?.let(::id)
    val unchanged = rewind.targetRowId > 0 && rewind.tailRowId > 0 && target?.string("role") == "user" &&
        target.opt("archived") != true && target.opt("archived_truncated") != true && liveTail == rewind.tailRowId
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
    if (next != saved) saveBox(scope, next)
    delete(scope, "pending")
    next
}
