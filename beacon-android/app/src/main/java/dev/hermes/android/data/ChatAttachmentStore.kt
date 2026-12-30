package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import org.json.JSONObject
import org.json.JSONArray
import java.io.File

internal const val INLINE_RECEIPT_BYTES = "inline_receipt_bytes"
internal const val KEPT_ATTACHMENT_MISSING = "The attached file is no longer on this phone"
/** Item 169: a pick killed while it copied says this on reopen instead of vanishing. */
internal const val ATTACH_AGAIN = "Attach again"

/**
 * Picked chat files stay on this phone until they are sent. The draft, pending send and queued message keep `staged_file: true` with the
 * attachment's id. The file sits in the app's own
 * storage under that id plus its account's key ([file]: a path never comes from what was stored), so a draft survives a restart; it is deleted
 * when it is removed, once Hermes has it, with its account when the phone is removed, and after [KEEP_MILLIS] untouched.
 */
internal object ChatAttachmentStore {
    /** The app's chat-attachments folder (BeaconApplication sets it); tests set a folder of their own. */
    @Volatile var dir: File? = null
    /** Whether a chat is private (BeaconApplication sets it). Its words end with the app, so its files wait in a folder of their own that the next start empties. */
    @Volatile var isPrivate: (Scope) -> Boolean = { false }
    private fun privateDir(): File? = dir?.let { File(it, "private") }
    private fun folderFor(privateChat: Boolean): File = requireNotNull(if (privateChat) privateDir() else dir) { "Attachment storage is unavailable" }.apply { mkdirs() }
    private fun files(): List<File> = listOfNotNull(dir, privateDir()).flatMap { it.listFiles().orEmpty().asList() }.filter { it.isFile }
    const val KEEP_MILLIS = 30L * 24 * 60 * 60 * 1000
    private const val ORIGINAL_TAG = ".original"
    /** Ordinary staging evicts the oldest copies above this size. Beacon's originals can take it over the cap. */
    const val MAX_BYTES = 512L * 1024 * 1024
    private val id = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val preparingLock = Any()
    /** The picks this process is copying, for every window of it: only a pick that is not among them was killed. */
    internal val copying: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Describe a pick before adoption. Files previously kept outside the box stay exempt from the inline receipt budget. */
    fun picked(source: File, name: String, mime: String, chat: Scope, connection: Pair<Boolean, AttachmentLimits>?): JSONObject {
        val size = source.length()
        val previouslyInline = connection?.first == false || size <= textFrameFileBytes(name, mime)
        return json("id" to java.util.UUID.randomUUID().toString(), "state" to "ready", "scope_key" to chat.key,
            "name" to name, "mime" to mime, "size" to size, "staged_file" to true).apply {
            if (previouslyInline) {
                require(validUploadName(name)) { "Choose a file name without quotes, slashes, \$ or %." }
                put(INLINE_RECEIPT_BYTES, inlineReceiptBytes(source, size))
            }
        }
    }

    /**
     * The kept file of [item], or null when it has no kept copy or its id is not one of ours. A file adopted
     * for an account carries that account's key after the id. Sends pass [chat] to look up only that chat's saved attachment.
     */
    fun file(item: JSONObject, chat: Scope? = null): File? {
        if (!item.optBoolean("staged_file")) return null
        val name = item.string("id").takeIf { it.matches(id) } ?: return null
        val folder = dir ?: return null
        if (chat != null) {
            if (item.string("scope_key") != chat.key) return null
            val suffix = ".${accountKey(chat)}"
            return listOfNotNull(folder, privateDir()).firstNotNullOfOrNull {
                File(it, name + suffix).takeIf(File::isFile) ?: File(it, name + ORIGINAL_TAG + suffix).takeIf(File::isFile)
            } ?: File(folder, name).takeIf { NativePairing.mayReadLegacyAttachment(chat) && it.isFile }
        }
        return File(folder, name).takeIf { it.isFile }
            ?: files().firstOrNull { it.name.startsWith(name + ".") }
    }

    /**
     * Moves [source] (the picked file, read in full) into the store under [attachmentId]; the attachment's JSON says `staged_file: true`.
     * [owner] names the account the file belongs to, so a device removal purges only that account's kept copies.
     */
    fun adopt(source: File, attachmentId: String, owner: Scope? = null, capBytes: Long = MAX_BYTES): File =
        adopt(source, attachmentId, owner, original = false, capBytes = capBytes)

    fun adopt(source: File, attachmentId: String, owner: Scope?, original: Boolean, capBytes: Long = MAX_BYTES): File {
        require(attachmentId.matches(id)) { "Invalid attachment id" }
        val folder = folderFor(source.parentFile == privateDir() || owner != null && isPrivate(owner))
        val tag = if (original) ORIGINAL_TAG else ""
        val target = File(folder, attachmentId + tag + (owner?.let { "." + accountKey(it) } ?: ""))
        if (!source.renameTo(target)) { source.copyTo(target, overwrite = true); source.delete() }
        capTotal(folder, target, capBytes)
        return target
    }

    /**
     * Item 169: the file a pick copies into, inside the store rather than the cache the system may clear. The manifest beside it
     * names the pick, so a process killed at "Preparing…" leaves a row that says [ATTACH_AGAIN] when its chat is opened. A private
     * chat's pick is not in it: the file's name would stay on the phone.
     */
    fun preparingFile(uploadId: String, owner: Scope?, name: String): File {
        copying += uploadId
        val privateChat = owner != null && isPrivate(owner)
        val folder = folderFor(privateChat)
        val target = File(folder, uploadId + (owner?.let { "." + accountKey(it) } ?: "") + ".preparing")
        if (!privateChat) synchronized(preparingLock) {
            val entries = JSONArray(readPreparing(folder))
            entries.put(json("id" to uploadId, "name" to name, "scope_key" to owner?.key.orEmpty(),
                "account_key" to owner?.let(::accountKey).orEmpty()))
            writePreparing(folder, entries)
        }
        return target
    }

    /** A failed or removed pick leaves no row and no partial file. A kill skips this, so the row survives to be recovered. */
    fun abandon(uploadId: String) {
        forget(uploadId)
        copying -= uploadId
        files().filter { it.name.startsWith(uploadId + ".") && it.name.endsWith(".preparing") }.forEach { it.delete() }
    }

    /** Picks killed while preparing for [scope], as the composer's failed chips, read once and then forgotten. One that is still being copied stays. */
    fun recovering(scope: Scope): List<JSONObject> {
        val folder = dir ?: return emptyList()
        synchronized(preparingLock) {
            val rows = mutableListOf<JSONObject>()
            dropPreparing(folder, drop = { entry ->
                if (entry.string("scope_key") != scope.key || entry.string("id") in copying) return@dropPreparing false
                rows += json("id" to entry.string("id"), "name" to entry.string("name").ifBlank { "File" },
                    "status" to "error", "error" to ATTACH_AGAIN, "attachment_limit" to entry.optLong("attachment_limit"))
                true
            })
            rows.forEach { entry -> abandon(entry.string("id")) }
            return rows
        }
    }

    /** Puts back picks recovered for a chat that left the screen before they could be shown, so its next open offers them again. */
    fun restorePreparing(scope: Scope, rows: List<JSONObject>) {
        val folder = dir ?: return
        synchronized(preparingLock) {
            val entries = JSONArray(readPreparing(folder))
            val have = (0 until entries.length()).mapNotNull { entries.optJSONObject(it)?.string("id") }.toSet()
            rows.forEach { row ->
                val id = row.string("id")
                if (id.isNotBlank() && id !in have) entries.put(json("id" to id, "name" to row.string("name"), "scope_key" to scope.key,
                    "account_key" to accountKey(scope), "attachment_limit" to row.optLong("attachment_limit")))
            }
            writePreparing(folder, entries)
        }
    }

    private fun forget(uploadId: String) {
        val folder = dir ?: return
        synchronized(preparingLock) { dropPreparing(folder) { it.string("id") == uploadId } }
    }

    /** The manifest rows kept after dropping those [drop] matches, written only when something went; caller holds [preparingLock]. */
    private fun dropPreparing(folder: File, drop: (JSONObject) -> Boolean): List<JSONObject> {
        val entries = JSONArray(readPreparing(folder))
        val kept = JSONArray()
        for (index in 0 until entries.length()) {
            val entry = entries.optJSONObject(index) ?: continue
            if (!drop(entry)) kept.put(entry)
        }
        if (kept.length() != entries.length()) writePreparing(folder, kept)
        return (0 until kept.length()).mapNotNull { kept.optJSONObject(it) }
    }

    private fun readPreparing(folder: File): String = runCatching { File(folder, "preparing.json").readText() }.getOrDefault("[]")

    private fun writePreparing(folder: File, entries: JSONArray) {
        val target = File(folder, "preparing.json")
        val temp = File(folder, "preparing.json.tmp")
        runCatching { temp.writeText(entries.toString()); if (!temp.renameTo(target)) { temp.copyTo(target, overwrite = true); temp.delete() } }
    }

    /** Deletes the oldest eligible files until the folder fits. The new file and ordinary staging originals stay. */
    internal fun capTotal(folder: File, keep: File, capBytes: Long) {
        val files = folder.listFiles()?.filter { it.isFile && it.name != "preparing.json" } ?: return
        var total = files.sumOf { it.length() }
        if (total <= capBytes) return
        val privateFolder = folder == privateDir()
        val evictable = files.filterNot { it == keep || !privateFolder && (it.name.endsWith(ORIGINAL_TAG) || "$ORIGINAL_TAG." in it.name) }
        for (old in evictable.sortedBy { it.lastModified() }) {
            if (total <= capBytes) break
            val size = old.length()
            if (old.delete()) total -= size
        }
    }

    fun delete(item: JSONObject) { file(item)?.delete() }
    fun deleteAll(items: Iterable<JSONObject>) { items.forEach(::delete) }

    /**
     * Finding 8 (REVIEW-LIVE-CHAT-S2): the kept copies of [kept] that nothing on the phone lists any more. [stillListed] holds the ids the composer, the saved
     * draft, a message waiting in a box and a command name, so the path that dropped the last row naming a file may delete it at once instead of leaving it
     * to [sweep].
     */
    fun toRelease(kept: List<JSONObject>, stillListed: Set<String>): List<JSONObject> = kept.filter { it.string("id") !in stillListed }

    /** Removes files older than [KEEP_MILLIS] (a draft left that long gets "attach it again" at send). */
    fun sweep(now: Long = System.currentTimeMillis()) {
        dir?.listFiles()?.filter { it.isFile && it.name != "preparing.json" && now - it.lastModified() > KEEP_MILLIS }?.forEach { it.delete() }
    }

    /** The kept files of [items] go where the Private chat switch takes them. */
    fun move(items: List<JSONObject>, toPrivate: Boolean) = items.mapNotNull { file(it) }.forEach {
        it.setLastModified(System.currentTimeMillis())
        it.renameTo(File(folderFor(toPrivate), it.name))
    }

    /** Deletes the private chats' files an earlier run of the app left; those of this run are newer than [startedAt]. */
    fun forgetPrivate(startedAt: Long) { privateDir()?.listFiles()?.filter { it.lastModified() < startedAt }?.forEach { it.delete() } }

    /**
     * Purges the retiring account's kept copies while its sign-out or device-removal authority is current; after a sign-out only its private chats' ones.
     * A replacement sign-in or pairing that lands before deletion keeps its files.
     */
    fun clear(removal: DeviceRemovalAuthority, legacyIds: Set<String> = emptySet()) {
        val folder = dir ?: return
        val key = accountKey(removal.scope)
        val suffix = ".$key"
        val files = if (removal.signedOut) privateDir()?.listFiles().orEmpty().asList() else files()
        val owned = files.filter {
            it.isFile && (it.name.endsWith(suffix) || it.name in legacyIds && id.matches(it.name))
        }
        val preparing = files.filter {
            it.isFile && (it.name.endsWith("$suffix.preparing") || it.name.endsWith(".preparing") && it.name.substringBefore(".") in legacyIds)
        }
        val preparingIds = preparing.map { it.name.substringBefore(".") }.toSet()
        removal.ifCurrent {
            owned.forEach { it.delete() }
            preparing.forEach { it.delete() }
            if (!removal.signedOut) synchronized(preparingLock) {
                dropPreparing(folder) { entry ->
                    val entryId = entry.string("id")
                    entryId in preparingIds || entryId in legacyIds || entry.optString("account_key") == key
                }
            }
        }
    }

    private fun accountKey(scope: Scope): String = scope.copy(profile = "", session = "").key
}

// A pending receipt quotes the draft JSON, which quotes the base64. Android's JSON writer escapes slashes.
private val inlineSlashBytes = JSONObject.quote(JSONObject.quote("/")).length - JSONObject.quote(JSONObject.quote("A")).length

private fun inlineReceiptBytes(source: File, size: Long): Long {
    if (inlineSlashBytes == 0) return base64Length(size)
    var slashes = 0L
    var bits = 0
    var value = 0
    source.inputStream().use { input ->
        val buffer = ByteArray(32 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            for (index in 0 until count) {
                value = (value shl 8) or (buffer[index].toInt() and 0xff)
                bits += 8
                while (bits >= 6) {
                    bits -= 6
                    if (((value ushr bits) and 63) == 63) slashes++
                }
            }
        }
    }
    return base64Length(size) + slashes * inlineSlashBytes
}
