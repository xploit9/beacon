package dev.hermes.android.data

import dev.hermes.android.CHAT_GONE_OUTCOME
import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.SEND_PREPARING
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.inBox
import dev.hermes.android.waitingForConnection
import dev.hermes.android.waitsBehindTurn
import dev.hermes.android.ui.GLANCE_PROFILES_KIND
import dev.hermes.android.ui.decodeGlanceProfiles
import dev.hermes.android.ui.glanceProfilesJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal const val DELETED_HISTORY_KIND = "deleted-history"

internal fun JSONObject.attachmentIn(scope: Scope): JSONObject = copy().put("scope_key", scope.key)

internal data class DeletedHistoryChat(val id: String, val title: String, val deviceId: String?) {
    fun row(owner: Scope): JSONObject = json("session_id" to id, "title" to title, "profile" to owner.profile,
        "_local_deleted" to true, "_scope_key" to owner.key)
}

internal fun decodeDeletedHistory(raw: String?): List<DeletedHistoryChat> = raw?.let {
    runCatching { JSONObject(it) }.getOrNull()?.rows("chats").orEmpty().mapNotNull { row ->
        val id = row.string("session_id")
        id.takeIf(String::isNotBlank)?.let { DeletedHistoryChat(it, row.string("title"), row.opt("device_id") as? String) }
    }
}.orEmpty()

internal suspend fun ProjectionCache.deletedHistory(owner: Scope): List<DeletedHistoryChat> =
    decodeDeletedHistory(read(owner, DELETED_HISTORY_KIND))

/** [block] for a chat in the list of deleted ones. The list is read first: an edit waits behind the saves of the chat just left, and few chats are in it. */
internal suspend fun <T : Any> ProjectionCache.editDeleted(owner: Scope, id: String, block: suspend ProjectionCache.Edit.() -> T?): T? =
    if (deletedHistory(owner).none { it.id == id }) null else edit(block)

private suspend fun ProjectionCache.Edit.writeDeletedHistory(owner: Scope, chats: List<DeletedHistoryChat>) {
    if (chats.isEmpty()) delete(owner, DELETED_HISTORY_KIND)
    else write(owner, DELETED_HISTORY_KIND, json("chats" to JSONArray(chats.map {
        json("session_id" to it.id, "title" to it.title, "device_id" to it.deviceId)
    })).toString(), protected = true)
}

internal suspend fun ProjectionCache.Edit.rememberDeletedHistoryChat(scope: Scope, title: String, link: NativePairing.Link) {
    if (isPrivate(scope)) return // the entry would save the chat's title on the phone
    val owner = scope.copy(session = "")
    val chats = decodeDeletedHistory(read(owner, DELETED_HISTORY_KIND))
    // A chat found gone before it was ever read has no title here; an earlier entry's name stays.
    val name = title.ifBlank { chats.firstOrNull { it.id == scope.session }?.title.orEmpty() }.ifBlank { "New conversation" }
    val entry = DeletedHistoryChat(scope.session, name, link.deviceId)
    if (entry !in chats) writeDeletedHistory(owner, chats.filterNot { it.id == scope.session } + entry)
    val account = owner.copy(profile = "")
    val profiles = decodeGlanceProfiles(read(account, GLANCE_PROFILES_KIND))
    if (owner.profile !in profiles) write(account, GLANCE_PROFILES_KIND, glanceProfilesJson(profiles + owner.profile), protected = true)
}

internal suspend fun ProjectionCache.Edit.forgetDeletedHistoryChat(scope: Scope) {
    val owner = scope.copy(session = "")
    val chats = decodeDeletedHistory(read(owner, DELETED_HISTORY_KIND))
    val remaining = chats.filterNot { it.id == scope.session }
    if (remaining.size == chats.size) return
    writeDeletedHistory(owner, remaining)
    if (read(owner, "selected-session") == scope.session) delete(owner, "selected-session")
}

/** The draft and the minimal local History entry agree even if the disk write fails. */
internal suspend fun ProjectionCache.confirmDeletedHistory(scope: Scope, title: String, link: NativePairing.Link,
    current: () -> Boolean): Draft? = edit {
    if (!current()) return@edit null
    val owner = scope.copy(session = "")
    val stored = read(scope, "draft")?.let(Draft::decodeStored) ?: Draft()
    val next = stored.copy(queued = stored.queued.map { row ->
        if (row.waitsBehindTurn() || row.waitingForConnection())
            row.copy(state = "settled", outcome = CHAT_GONE_OUTCOME, held = "")
        else row
    })
    if (next != stored) saveBox(scope, next)
    if (next.queued.any(QueuedMessage::inBox) && !link.unlinked) rememberDeletedHistoryChat(scope, title, link)
    listOutbox(scope, QUEUED_OUTBOX_KIND, listed = false)
    listOutbox(scope, OFFLINE_OUTBOX_KIND, listed = false)
    saveUnsentRow(scope, null)
    delete(scope, "session")
    delete(scope, "live-turn")
    delete(scope, "side-question")
    val index = read(owner, "conversation-index")?.let(::JSONObject)
    val indexed = index?.rows("sessions").orEmpty()
    val remaining = indexed.filterNot { it.string("session_id", it.string("id")) == scope.session }
    if (index != null && remaining.size != indexed.size)
        write(owner, "conversation-index", index.put("sessions", JSONArray(remaining)).toString())
    if (!current()) throw CancellationException()
    next
}

private fun QueuedMessage.retryAttachmentsBelongTo(source: Scope): Boolean {
    val sourceKey = source.key
    return attachments.all {
        val savedKey = it.string("scope_key")
        savedKey == sourceKey || (savedKey.isBlank() && !it.optBoolean("staged_file"))
    }
}

private fun QueuedMessage.firstDeletedHistoryRetry(source: Scope, admission: SignInAdmission): QueuedMessage =
    copy(state = "queued", outcome = "", kind = "queue", held = "", rowId = "", admissionId = "",
        admissionStatus = "", afterRowId = null, sentAt = 0L, submissionId = UUID.randomUUID().toString(),
        attachments = attachments.map { if (it.string("scope_key") == source.key) it else it.attachmentIn(source) },
        deletedRetryChat = source.session, deletedRetryAdmission = admission.id)

private fun QueuedMessage.requireDeletedHistoryReceiptFits(target: Scope) =
    PendingSend.create(target, Draft(text, attachments = attachments, wire = wire), this).copy(state = SEND_PREPARING).requireQueueReceiptFits()

private fun Draft.retainDeletedHistoryRetry(original: QueuedMessage, targetId: String, attempt: QueuedMessage): Draft =
    copy(queued = queued.map {
        if (it === original) it.copy(submissionId = attempt.submissionId, deletedRetryChat = targetId,
            deletedRetryAdmission = attempt.deletedRetryAdmission)
        else it
    })

/** Size the new receipt and both box writes before asking Hermes to open another chat. */
internal suspend fun ProjectionCache.prepareDeletedHistoryRetry(source: Scope, rowId: String, admission: SignInAdmission,
    visible: Draft?): Pair<QueuedMessage, QueuedMessage?>? = withContext(Dispatchers.IO) {
    val saved = snapshot(source, "draft").value?.let(Draft::decodeStored) ?: return@withContext null
    val original = saved.queued.firstOrNull { it.id == rowId && it.inBox() } ?: return@withContext null
    if (original.deletedRetryChat.isNotBlank()) return@withContext original to null
    if (!original.retryAttachmentsBelongTo(source)) return@withContext null
    val attempt = original.firstDeletedHistoryRetry(source, admission)
    // Attachment scope keys have fixed width. Only the retained box stores the returned chat ID itself.
    attempt.requireDeletedHistoryReceiptFits(source)
    val pendingTargetId = "0".repeat(MAX_NATIVE_SESSION_ID_LENGTH)
    val sourceBox = visible?.copy(queued = saved.queued) ?: saved
    sourceBox.retainDeletedHistoryRetry(original, pendingTargetId, attempt).encodeQueueBoxWithinLimit()
    Draft(queued = listOf(attempt)).encodeQueueBoxWithinLimit()
    original to attempt
}

/** The old box owns the files until the new chat's existing receipt path settles the attempt. */
internal suspend fun ProjectionCache.stageDeletedHistoryRetry(source: Scope, target: Scope, row: QueuedMessage,
    admission: SignInAdmission, link: NativePairing.Link, prepared: QueuedMessage? = null,
    beforeCommitForTest: (suspend () -> Unit)? = null,
    current: () -> Boolean): Pair<QueuedMessage, Draft>? = withContext(Dispatchers.IO) {
    val owner = source.copy(session = "")
    require(target.copy(session = "") == owner && link.scope == owner && source != target)
    if (!current() || link.unlinked) return@withContext null
    val sourceSnapshot = snapshot(source, "draft")
    val from = sourceSnapshot.value?.let(Draft::decodeStored) ?: return@withContext null
    val original = from.queued.singleOrNull {
        it.id == row.id && it.submissionId == row.submissionId && it.inBox() &&
            it.deletedRetryChat == row.deletedRetryChat && it.deletedRetryAdmission == row.deletedRetryAdmission
    } ?: return@withContext null
    val targetSnapshot = snapshot(target, "draft")
    if (targetSnapshot.row?.protected == true && targetSnapshot.value == null) return@withContext null
    val to = targetSnapshot.value?.let(Draft::decodeStored) ?: Draft()
    val previous = if (original.deletedRetryChat.isBlank()) null else {
        if (original.deletedRetryChat != target.session || original.deletedRetryAdmission == admission.id) return@withContext null
        to.queued.singleOrNull { it.id == original.id && it.submissionId == original.submissionId &&
            it.deletedRetryChat == source.session && it.deletedRetryAdmission == original.deletedRetryAdmission && it.unclaimedDeletedHistoryRetry() }
            ?: return@withContext null
    }
    val attempt = if (previous != null) {
        // A sender waiting for the old claim must miss the restamped row.
        previous.copy(submissionId = UUID.randomUUID().toString(), deletedRetryAdmission = admission.id)
    } else {
        if (to.queued.any(QueuedMessage::inBox) || !original.retryAttachmentsBelongTo(source)) return@withContext null
        if (prepared != null && (original.copy(attachments = emptyList()) != row.copy(attachments = emptyList()) ||
                original.attachments.map(JSONObject::toString) != row.attachments.map(JSONObject::toString))) return@withContext null
        (prepared ?: original.firstDeletedHistoryRetry(source, admission)).copy(
            attachments = original.attachments.map { it.attachmentIn(target) },
        )
    }
    attempt.requireDeletedHistoryReceiptFits(target)
    val retained = from.retainDeletedHistoryRetry(original, target.session, attempt)
    val staged = to.copy(queued = if (previous == null) to.queued + attempt else to.queued.map { if (it === previous) attempt else it })
    val sourceWrite = prepareBox(source, retained)
    val targetWrite = prepareBox(target, staged)
    beforeCommitForTest?.invoke()
    edit {
        if (!current() || contains(target, "pending") ||
            decodeDeletedHistory(read(owner, DELETED_HISTORY_KIND)).none { it.id == source.session && it.deviceId == link.deviceId } ||
            !unchanged(sourceSnapshot) || !unchanged(targetSnapshot) || !current()) return@edit null
        saveBox(source, retained, prepared = sourceWrite)
        saveBox(target, staged, prepared = targetWrite)
        if (!current()) throw CancellationException()
        attempt to staged
    }
}

internal fun QueuedMessage.unclaimedDeletedHistoryRetry(): Boolean = waitsBehindTurn() && sentAt == 0L &&
    afterRowId == null && rowId.isBlank() && admissionId.isBlank() && admissionStatus.isBlank()

internal suspend fun ProjectionCache.Edit.finishDeletedHistoryRetry(target: Scope, attempt: QueuedMessage, accepted: Boolean) {
    val source = target.copy(session = attempt.deletedRetryChat)
    val box = read(source, "draft")?.let(Draft::decodeStored) ?: return
    val original = box.queued.singleOrNull {
        it.id == attempt.id && it.submissionId == attempt.submissionId && it.inBox() &&
            it.deletedRetryChat == target.session && it.deletedRetryAdmission == attempt.deletedRetryAdmission
    } ?: return
    val updated = box.copy(queued = box.queued.mapNotNull {
        if (it !== original) it
        else if (accepted) null else it.copy(deletedRetryChat = "", deletedRetryAdmission = "")
    })
    saveBox(source, updated)
    if (updated.queued.none(QueuedMessage::inBox)) forgetDeletedHistoryChat(source)
}

internal suspend fun ProjectionCache.hasDeletedHistoryRetryOrigin(send: PendingSend, link: NativePairing.Link): Boolean = withContext(Dispatchers.IO) {
    val owner = send.scope.copy(session = "")
    val source = owner.session(send.deletedRetryChat)
    if (link.unlinked) return@withContext false
    val sourceSnapshot = snapshot(source, "draft")
    val matches = sourceSnapshot.value?.let(Draft::decodeStored)?.queued.orEmpty().any {
        it.id == send.id && it.submissionId == send.submissionId && it.deletedRetryChat == send.scope.session &&
            it.deletedRetryAdmission == send.deletedRetryAdmission
    }
    matches && edit {
        decodeDeletedHistory(read(owner, DELETED_HISTORY_KIND)).any { it.id == source.session && it.deviceId == link.deviceId } &&
            unchanged(sourceSnapshot)
    }
}
