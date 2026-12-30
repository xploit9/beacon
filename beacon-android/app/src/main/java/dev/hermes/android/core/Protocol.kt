package dev.hermes.android.core

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

fun json(vararg entries: Pair<String, Any?>): JSONObject = JSONObject().apply { entries.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) } }
fun JSONArray.objects(): List<JSONObject> = (0 until length()).mapNotNull { optJSONObject(it) }
fun JSONArray.strings(): List<String> = (0 until length()).map { optString(it) }
fun JSONObject.rows(key: String): List<JSONObject> = optJSONArray(key)?.objects().orEmpty()
fun JSONObject.string(key: String, default: String = ""): String = if (isNull(key)) default else optString(key, default)
fun JSONObject.copy(): JSONObject = JSONObject(toString())
private fun JSONObject.attachmentKey(): String = string("id").ifEmpty(::toString)
internal fun attachmentKeys(items: List<JSONObject>): List<String> = items.map { it.attachmentKey() }
/** For a change of the copy's own keys: nothing is parsed again, and what the keys hold is shared, so it is never written. */
fun JSONObject.shallowCopy(): JSONObject = JSONObject(this, keys().asSequence().toList().toTypedArray())
/** The submission ids a saved row names: the primary first, then any joined batch ids. */
internal fun submissionIds(value: Any?): List<String> {
    val fields = when (value) { is JSONObject -> value; is String -> runCatching { JSONObject(value) }.getOrNull(); else -> null } ?: return emptyList()
    val ids = linkedSetOf<String>()
    (fields.opt("submission_id") as? String)?.takeIf(String::isNotBlank)?.let(ids::add)
    fields.optJSONArray("submission_ids")?.let { values ->
        for (index in 0 until values.length()) (values.opt(index) as? String)?.takeIf(String::isNotBlank)?.let(ids::add)
    }
    return ids.toList()
}
// A table: String.format per byte made every scope key about twenty times slower.
private fun ByteArray.hex() = CharArray(size * 2) { "0123456789abcdef"[(this[it / 2].toInt() shr if (it % 2 == 0) 4 else 0) and 15] }.concatToString()
fun sha256(data: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(data).hex()
fun sha256(file: java.io.File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(32 * 1024)
        while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
    }
    return digest.digest().hex()
}
fun String.digest(): String = sha256(toByteArray())

data class Scope(val origin: String, val owner: String, val profile: String, val session: String = "", val nativeProvider: String = "") {
    // Kept: a streamed word asks for its chat's key about ten times.
    val key: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        if (nativeProvider.isEmpty()) listOf(origin, owner, profile, session).joinToString("\u0000").digest()
        else JSONArray(listOf(origin, nativeProvider, owner, profile, session)).toString().digest()
    }
    fun session(id: String) = copy(session = id)
    fun sameAccount(other: Scope): Boolean = origin == other.origin && owner == other.owner && nativeProvider == other.nativeProvider
}

fun trustedOrigin(input: String): String {
    val url = input.trim().toHttpUrl()
    require(url.isHttps) { "Enter an HTTPS site address." }
    require(url.username.isEmpty() && url.password.isEmpty() && url.encodedPath == "/" && url.query == null && url.fragment == null) {
        "Paste the https:// link from your Hermes dashboard, with nothing after the address."
    }
    return url.toString().trimEnd('/')
}

data class SseEvent(val type: String, val data: String, val id: String = "") {
    val terminal get() = type == "stream_end" || type == "cancel" || type == "error" || type == "apperror"
    private val parsed by lazy { runCatching { JSONObject(data) }.getOrElse { json("text" to data) } }
    /** Every reader of the event gets the same object, so a reader copies it before a change. */
    fun payload(): JSONObject = parsed
}

class ReplayCursor(private val stream: String, last: String = "") {
    var lastId: String = last; private set
    private val seen = LinkedHashSet<String>().apply { if (last.isNotEmpty()) add(last) }
    fun accept(event: SseEvent): Boolean {
        if (event.id.isEmpty()) return true
        val prefix = event.id.substringBeforeLast(':', "")
        val seq = event.id.substringAfterLast(':').toLongOrNull()
        val lastPrefix = lastId.substringBeforeLast(':', "")
        val lastSeq = lastId.substringAfterLast(':').toLongOrNull()
        if (prefix == lastPrefix && (prefix == stream || prefix.startsWith("$stream:")) && seq != null && lastSeq != null && seq <= lastSeq) return false
        if (!seen.add(event.id)) return false
        if (seen.size > 4096) seen.remove(seen.first())
        lastId = event.id
        return true
    }
}

data class QueuedMessage(
    val text: String, val attachments: List<JSONObject> = emptyList(), val model: String = "", val provider: String = "",
    val id: String = UUID.randomUUID().toString(), val createdAt: Long = System.currentTimeMillis(),
    val state: String = "queued", val kind: String = "queue", val rowId: String = "", val admissionId: String = "", val outcome: String = "", val submissionId: String = id,
    val afterRowId: String? = null,
    /** What Hermes said about this copy's admission when it accepted it: "queued" (it waits behind another turn), "started" (it is running), or "" (not told, e.g. a legacy gateway). */
    val admissionStatus: String = "",
    /**
     * Why this waiting message is held: the line the turn before it ended on (a failure retrying cannot fix, a stop, or a turn a Hermes restart cut). While it is set no
     * passive drain sends it (the open, the watch tick, a stream's end); the owner's Send releases it. Saved with the draft, so a cold start keeps the hold and its reason.
     */
    val held: String = "",
    val sentAt: Long = 0L,
    /** steer-129 part 4 (delta3 MUST 5): the admission of the turn a steer went into, so its receipt can be read again later. */
    val steeredTurn: String = "",
    val deletedRetryChat: String = "",
    val deletedRetryAdmission: String = "",
    /** What the model is sent when it differs from [text]: a command's turn carries Hermes' expanded body while the bubble shows the command as typed. */
    val wire: String = "", val sentAsGoal: Boolean = false,
    /** Row 213: a held prompt that must not leave the phone before this epoch-ms reset time. */
    val sendAtMs: Long = 0L,
    val goalResume: String = "",
) {
    fun encode(): JSONObject = json("text" to text, "attachments" to JSONArray(attachments), "model" to model, "provider" to provider,
        "id" to id, "created_at" to createdAt, "state" to state, "kind" to kind, "row_id" to rowId, "admission_id" to admissionId, "outcome" to outcome, "submission_id" to submissionId, "after_row_id" to afterRowId, "admission_status" to admissionStatus, "sent_at" to sentAt).apply {
        if (held.isNotEmpty()) put("held", held)
        if (steeredTurn.isNotBlank()) put("steered_turn", steeredTurn)
        if (wire.isNotEmpty()) put("wire", wire)
        if (sentAsGoal) put("sent_as_goal", true)
        if (goalResume.isNotEmpty()) put("goal_resume", goalResume)
        if (sendAtMs > 0L) put("send_at", sendAtMs)
        if (deletedRetryChat.isNotBlank()) put("deleted_retry_chat", deletedRetryChat).put("deleted_retry_admission", deletedRetryAdmission)
    }
    companion object {
        fun decode(item: Any?): QueuedMessage = decode(item, keepSending = false)

        internal fun decode(item: Any?, keepSending: Boolean): QueuedMessage {
            if (item !is JSONObject) return QueuedMessage(item?.toString().orEmpty(), createdAt = 0L)
            val state = when (val saved = item.string("state", "queued")) {
                "queued", "accepted", "unknown", "sent", "settled" -> saved
                "sending" -> if (keepSending) saved else "unknown"
                else -> "unknown"
            }
            val id = item.string("id").ifBlank { UUID.randomUUID().toString() }
            return QueuedMessage(item.string("text"), item.rows("attachments"), item.string("model"), item.string("provider"),
                id, item.optLong("created_at").coerceAtLeast(0), state, item.string("kind").takeIf { it in setOf("queue", "steer") } ?: "queue",
                item.string("row_id"), item.string("admission_id"), item.string("outcome"), item.string("submission_id").ifBlank { id }, item.opt("after_row_id") as? String,
                item.string("admission_status").takeIf { it == "queued" || it == "started" }.orEmpty(), item.string("held"), item.optLong("sent_at"), item.string("steered_turn"),
                item.string("deleted_retry_chat"), item.string("deleted_retry_admission"), item.string("wire"), item.optBoolean("sent_as_goal"),
                item.optLong("send_at").coerceAtLeast(0L), item.string("goal_resume"))
        }
    }
}
data class Draft(val text: String = "", val selectionStart: Int = 0, val selectionEnd: Int = 0, val attachments: List<JSONObject> = emptyList(), val queued: List<QueuedMessage> = emptyList(), val anchor: Int = 0, val anchorOffset: Int = 0, val anchorId: String = "",
    /** What the model is sent when it differs from [text]: a command's turn carries Hermes' expanded body while the bubble shows the command as typed. */
    val wire: String = "", val sentAsGoal: Boolean = false, val goalEdit: GoalEdit? = null,
    /** The letter at the top edge, among those of the row [anchorId]: the same line at any width. -1: [anchorOffset] pixels. */
    val anchorLetter: Int = -1, val goalResume: String = "", val anchorUid: String = "") {
    data class GoalEdit(val text: String, val start: Int, val end: Int, val restoreOnClear: Boolean = true)

    fun encode(): String = json("text" to text, "start" to selectionStart, "end" to selectionEnd, "attachments" to JSONArray(attachments), "queue" to JSONArray(queued.map { it.encode() }), "anchor" to anchor, "anchor_offset" to anchorOffset, "anchor_id" to anchorId, "anchor_letter" to anchorLetter).apply {
        if (anchorUid.isNotEmpty()) put("anchor_uid", anchorUid)
        if (wire.isNotEmpty()) put("wire", wire)
        if (sentAsGoal) put("sent_as_goal", true)
        if (goalResume.isNotEmpty()) put("goal_resume", goalResume)
        goalEdit?.let { edit ->
            put("goal_edit", json("text" to edit.text, "start" to edit.start, "end" to edit.end).apply {
                if (!edit.restoreOnClear) put("restore_on_clear", false)
            })
        }
    }.toString()
    fun afterAccepted(sent: Draft, takeText: Boolean = true): Draft {
        val sentKeys = attachmentKeys(sent.attachments).toSet()
        val remaining = if (sentKeys.isEmpty()) attachments else attachments.filterNot { it.attachmentKey() in sentKeys }
        if (!takeText || sent.text.isEmpty() || !text.startsWith(sent.text))
            return if (remaining == attachments) this else copy(attachments = remaining)
        val cut = sent.text.length
        return copy(text = text.substring(cut), selectionStart = (selectionStart - cut).coerceAtLeast(0),
            selectionEnd = (selectionEnd - cut).coerceAtLeast(0), attachments = remaining, wire = "", sentAsGoal = false, goalResume = "")
    }
    companion object {
        fun decode(raw: String): Draft = decode(raw, keepSending = false)
        internal fun decodeStored(raw: String): Draft = decode(raw, keepSending = true)

        private fun decode(raw: String, keepSending: Boolean): Draft {
            val o = JSONObject(raw)
            val text = o.string("text")
            val queue = o.optJSONArray("queue")
            val queued = (0 until (queue?.length() ?: 0)).map { i -> QueuedMessage.decode(queue?.opt(i), keepSending) }
            val edit = o.optJSONObject("goal_edit")?.let {
                val previous = it.string("text")
                GoalEdit(previous, it.optInt("start").coerceIn(0, previous.length), it.optInt("end").coerceIn(0, previous.length),
                    it.optBoolean("restore_on_clear", true))
            }
            return Draft(text, o.optInt("start").coerceIn(0, text.length), o.optInt("end").coerceIn(0, text.length), o.rows("attachments"),
                 queued, o.optInt("anchor").coerceAtLeast(0), o.optInt("anchor_offset").coerceAtLeast(0), o.string("anchor_id"), o.string("wire"), o.optBoolean("sent_as_goal"), edit, o.optInt("anchor_letter", -1), o.string("goal_resume"), o.string("anchor_uid"))
        }
    }
}

data class ReplacementRewind(val targetRowId: Long, val tailRowId: Long, val editing: Boolean)

data class PendingSend(val id: String, val scope: Scope, val draft: Draft, val state: String = "uncertain",
    val createdAt: Long = System.currentTimeMillis(), val model: String = "", val provider: String = "", val queued: Boolean = false,
    val rowId: String = "", val admissionId: String = "", val submissionId: String = id, val afterRowId: String? = null,
    /** CHATQA-121 follow-up 5: the staged attachments (JSON array) the lost answer's payload carried, so asking again sends them unchanged. */
    val staged: String = "",
    /** Follow-up 5: the record names its submission id (one saved before submission ids were saved does not, and its first request may have used another). */
    val submissionSaved: Boolean = true,
    val sentAt: Long = createdAt,
    val replacement: ReplacementRewind? = null, val deletedRetryChat: String = "", val deletedRetryAdmission: String = "",
    val composerTaken: Boolean = false) {
    fun encode(): String = json("id" to id, "draft" to draft.encode(), "state" to state, "created_at" to createdAt,
        "model" to model, "provider" to provider, "queued" to queued, "row_id" to rowId, "admission_id" to admissionId, "submission_id" to submissionId, "after_row_id" to afterRowId)
        .put("sent_at", sentAt).apply {
            if (composerTaken) put("composer_taken", true)
            if (!submissionSaved) remove("submission_id")
            if (staged.isNotBlank()) put("staged_attachments", staged)
            replacement?.let { put("replacement_rewind", json("target" to it.targetRowId, "tail" to it.tailRowId, "editing" to it.editing)) }
            if (deletedRetryChat.isNotBlank()) put("deleted_retry_chat", deletedRetryChat).put("deleted_retry_admission", deletedRetryAdmission)
        }.toString()
    companion object {
        fun create(scope: Scope, draft: Draft, queued: QueuedMessage? = null): PendingSend {
            val id = queued?.id ?: UUID.randomUUID().toString()
            val now = System.currentTimeMillis()
            val words = if (queued == null) draft else draft.copy(goalResume = queued.goalResume.ifEmpty { draft.goalResume }, sentAsGoal = queued.sentAsGoal || draft.sentAsGoal)
            return PendingSend(id, scope, words, createdAt = queued?.createdAt ?: now, model = queued?.model.orEmpty(),
                provider = queued?.provider.orEmpty(), queued = queued != null, submissionId = queued?.submissionId ?: id,
                sentAt = queued?.sentAt?.takeIf { it > 0 } ?: now, deletedRetryChat = queued?.deletedRetryChat.orEmpty(),
                deletedRetryAdmission = queued?.deletedRetryAdmission.orEmpty())
        }
        fun decode(scope: Scope, raw: String): PendingSend = JSONObject(raw).let { o -> PendingSend(o.getString("id"), scope, Draft.decode(o.getString("draft")),
            o.string("state", "uncertain"), o.optLong("created_at").coerceAtLeast(0), o.string("model"), o.string("provider"), o.optBoolean("queued"), o.string("row_id"), o.string("admission_id"), o.string("submission_id").ifBlank { o.getString("id") }, o.opt("after_row_id") as? String, o.string("staged_attachments"), o.string("submission_id").isNotBlank(),
            o.optLong("sent_at", if (o.optBoolean("queued")) 0L else o.optLong("created_at")),
            o.optJSONObject("replacement_rewind")?.let { ReplacementRewind(it.optLong("target"), it.optLong("tail"), it.optBoolean("editing")) },
            o.string("deleted_retry_chat"), o.string("deleted_retry_admission"), o.optBoolean("composer_taken")) }
    }
}

const val MAX_UPDATE_APK_BYTES = 256L * 1024 * 1024
/** The release-version rule for app and plugin (major.minor.patch), bounded so each part fits an Int. */
val PLUGIN_VERSION_PATTERN = Regex("(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})\\.(0|[1-9][0-9]{0,8})")

/** One public GitHub release: this app version and the Hermes plugin version it ships with. [url] is the APK asset's download address. */
data class Release(val version: Long, val name: String, val packageName: String, val url: String, val sha: String, val size: Long, val signer: String, val pluginVersion: String, val notes: String = "", val published: String = "", val commit: String = "") {
    fun validate(installedPackage: String, installedVersion: Long, installedSigner: String) {
        require(url.isNotBlank()) { "Invalid release manifest" }
        require(packageName == installedPackage) { "Update belongs to another app" }
        require(version > installedVersion) { "Beacon is already up to date" }
        require(signer.equals(installedSigner, true)) { "Update signing identity differs" }
        require(sha.matches(Regex("[a-fA-F0-9]{64}")) && size in 1..MAX_UPDATE_APK_BYTES) { "Invalid release manifest" }
        require(pluginVersion.matches(PLUGIN_VERSION_PATTERN)) { "Invalid release manifest" }
    }
    /** Phone-local copy, so a 304 from GitHub can still show the release. */
    fun encode(): String = json("version_code" to version, "version_name" to name, "package_name" to packageName, "download_url" to url, "sha256" to sha,
        "size_bytes" to size, "certificate_sha256" to signer, "plugin_version" to pluginVersion, "notes" to notes, "published_at" to published, "signed_commit" to commit).toString()
    companion object {
        /** [commit] is the signed commit the release metadata names (the plugin install pins it); blank when it was not resolved. */
        fun from(metadata: JSONObject, url: String, notes: String, published: String, commit: String = "") = Release(metadata.getLong("version_code"), metadata.getString("version_name"), metadata.getString("package_name"), url,
            metadata.getString("sha256"), metadata.getLong("size_bytes"), metadata.getString("certificate_sha256"), metadata.getString("plugin_version"), notes, published, commit)
        /** A pre-279 record's legacy "commit" key is ignored: it was never signed, so only "signed_commit" is kept and invalid values are read as none. */
        fun decode(raw: String?): Release? = runCatching { JSONObject(raw!!).let { from(it, it.getString("download_url"), it.string("notes"), it.string("published_at"), it.string("signed_commit").takeIf { c -> c.matches(Regex("[0-9a-f]{40}")) }.orEmpty()) } }.getOrNull()
    }
}
