package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import org.json.JSONObject
import java.io.File

internal const val INLINE_RECEIPT_BYTES = "inline_receipt_bytes"
internal const val KEPT_ATTACHMENT_MISSING = "The attached file is no longer on this phone"

/**
 * Picked chat files stay on this phone until they are sent. The draft, pending send and queued message keep `staged_file: true` with the
 * attachment's id. The file sits in the app's own
 * storage under that id plus its account's key ([file]: a path never comes from what was stored), so a draft survives a restart; it is deleted
 * when it is removed, once Hermes has it, at sign-out, and after [KEEP_MILLIS] untouched.
 */
internal object ChatAttachmentStore {
    /** The app's chat-attachments folder (BeaconApplication sets it); tests set a folder of their own. */
    @Volatile var dir: File? = null
    const val KEEP_MILLIS = 7L * 24 * 60 * 60 * 1000
    /** The most the kept files may hold together: past it the oldest go (their drafts say "attach it again", as after [KEEP_MILLIS]). */
    const val MAX_BYTES = 512L * 1024 * 1024
    private val id = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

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
            return File(folder, "$name.${accountKey(chat)}").takeIf { it.isFile }
                ?: File(folder, name).takeIf { NativePairing.mayReadLegacyAttachment(chat) && it.isFile }
        }
        return File(folder, name).takeIf { it.isFile }
            ?: folder.listFiles()?.firstOrNull { it.isFile && it.name.startsWith(name + ".") }
    }

    /**
     * Moves [source] (the picked file, read in full) into the store under [attachmentId]; the attachment's JSON says `staged_file: true`.
     * [owner] names the account the file belongs to, so a device removal purges only that account's kept copies.
     */
    fun adopt(source: File, attachmentId: String, owner: Scope? = null, capBytes: Long = MAX_BYTES): File {
        require(attachmentId.matches(id)) { "Invalid attachment id" }
        val folder = requireNotNull(dir) { "Attachment storage is unavailable" }.apply { mkdirs() }
        val target = File(folder, attachmentId + (owner?.let { "." + accountKey(it) } ?: ""))
        if (!source.renameTo(target)) { source.copyTo(target, overwrite = true); source.delete() }
        capTotal(folder, target, capBytes)
        return target
    }

    /** Deletes the oldest files, never [keep], until the folder fits [capBytes]. */
    internal fun capTotal(folder: File, keep: File, capBytes: Long) {
        val files = folder.listFiles()?.filter { it.isFile } ?: return
        var total = files.sumOf { it.length() }
        for (old in files.filter { it != keep }.sortedBy { it.lastModified() }) {
            if (total <= capBytes) break
            val size = old.length()
            if (old.delete()) total -= size
        }
    }

    fun delete(item: JSONObject) { file(item)?.delete() }
    fun deleteAll(items: Iterable<JSONObject>) { items.forEach(::delete) }

    /** Removes files older than [KEEP_MILLIS] (a draft left that long gets "attach it again" at send). */
    fun sweep(now: Long = System.currentTimeMillis()) {
        dir?.listFiles()?.filter { it.isFile && now - it.lastModified() > KEEP_MILLIS }?.forEach { it.delete() }
    }

    /**
     * Purges the retiring account's kept copies while its sign-out or device-removal authority is current.
     * A replacement sign-in or pairing that lands before deletion keeps its files.
     */
    fun clear(removal: DeviceRemovalAuthority, legacyIds: Set<String> = emptySet()) {
        val folder = dir ?: return
        val suffix = "." + accountKey(removal.scope)
        val owned = folder.listFiles()?.filter {
            it.isFile && (it.name.endsWith(suffix) || it.name in legacyIds && id.matches(it.name))
        } ?: return
        removal.ifCurrent { owned.forEach { it.delete() } }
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
