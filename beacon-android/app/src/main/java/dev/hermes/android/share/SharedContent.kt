package dev.hermes.android.share

import dev.hermes.android.core.*
import dev.hermes.android.data.*
import dev.hermes.android.preferences
import dev.hermes.android.push.validOpaque
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.json.JSONArray
import org.json.JSONObject

/**
 * What another app shares into Beacon from Android's share sheet. It is untrusted data: it is bounded here, shown to the owner, and
 * only ever placed in a composer; nothing is sent until the owner taps send.
 */
internal const val SHARE_TEXT_LIMIT = 50_000
internal const val SHARE_FILE_LIMIT = 10
private const val SHARE_URI_LIMIT = 2_048
private const val SHARE_SUBJECT_LIMIT = 200
internal const val SHARE_RECENT_LIMIT = 6
internal const val SHARE_OPEN_MILLIS = 20_000L
internal const val SHARE_ID_EXTRA = "dev.hermes.android.share.SHARE_ID"

/** The lines the share chooser and its hand-off show, in English; the chooser and notices run them through uiText. */
internal object ShareStrings {
    const val TITLE = "Add to a chat"
    const val RECENT = "Recent chats"
    const val NEW_CHAT = "New chat"
    const val ONE_IMAGE = "1 image"
    const val IMAGES = "{0} images"
    const val ONE_FILE = "1 file"
    const val FILES = "{0} files"
    const val SIGN_IN = "Open Beacon and connect to your Hermes first."
    const val UNSUPPORTED = "Beacon can only take text, links, images and documents."
    const val FILE_CAP = "Beacon takes up to {0} files at a time."
    const val TOO_LONG = "That is too long to share here."
    const val KEPT = "Couldn't open the chat. Your message is kept."
    const val STORAGE_FULL = "Phone storage is full"
    const val SAVED_TO_BEACON = "Saved to your Beacon chat"
    const val ADDING = "Adding what you shared…"
    val all = listOf(TITLE, RECENT, NEW_CHAT, ONE_IMAGE, IMAGES, ONE_FILE, FILES, SIGN_IN, UNSUPPORTED, FILE_CAP, TOO_LONG, KEPT, STORAGE_FULL, SAVED_TO_BEACON, ADDING)
}

/** [files]: the shared images and documents, attached as the attach button does; [onlyImages] when every one of them is an image. */
internal data class SharedContent(val text: String, val files: List<String>, val skippedFiles: Int = 0, val tooLong: Boolean = false, val onlyImages: Boolean = true) {
    val isEmpty get() = text.isBlank() && files.isEmpty()
}

/** What a chat can send from a share: images and documents (PDF, Office, text and any other application type Hermes stages with file.attach). */
internal fun sharableFileType(type: String?): Boolean = type != null && listOf("image/", "application/", "text/").any { type.startsWith(it, ignoreCase = true) }

internal fun cleanLine(value: CharSequence?): String = value?.toString().orEmpty().filter { !it.isISOControl() || it == '\n' || it == '\t' }.trim()

private fun bareLink(text: String): Boolean = (text.startsWith("http://") || text.startsWith("https://")) && text.none { it.isWhitespace() }

/**
 * A content address another app may name: a `content://` item from some other app's provider. A file path, or any of Beacon's own
 * providers, is refused, since reading it would use Beacon's access to the owner's files on another app's say.
 */
internal fun acceptableShareUri(uri: String, ownPackage: String): Boolean {
    if (uri.length > SHARE_URI_LIMIT) return false
    val parsed = runCatching { java.net.URI(uri) }.getOrNull() ?: return false
    // Android reads "user@authority" as that authority for another user, and decodes %40 first, so the part after the last "@" names the provider.
    val authorities = listOfNotNull(parsed.rawAuthority, parsed.authority).map { it.substringAfterLast('@').lowercase() }
    if (!parsed.scheme.equals("content", ignoreCase = true) || authorities.isEmpty() || authorities.any { it.isBlank() }) return false
    val own = ownPackage.lowercase()
    return authorities.none { it == own || it.startsWith("$own.") }
}

/**
 * The text, link and files of one share. A bare link keeps its page title above it when the sender gave one; files are only the ones the
 * sender's provider says are images or documents ([sharableFileType]), at most [SHARE_FILE_LIMIT].
 */
internal fun sharedContentOf(text: CharSequence?, subject: CharSequence?, streams: List<String>, typeOf: (String) -> String?, ownPackage: String): SharedContent {
    val body = cleanLine(text)
    val title = cleanLine(subject).lineSequence().firstOrNull().orEmpty().take(SHARE_SUBJECT_LIMIT).trim()
    val combined = if (title.isNotEmpty() && bareLink(body) && !body.contains(title)) "$title\n$body" else body
    val files = streams.filter { acceptableShareUri(it, ownPackage) }.distinct().mapNotNull { uri -> typeOf(uri)?.takeIf(::sharableFileType)?.let { uri to it } }
    val tooLong = combined.length > SHARE_TEXT_LIMIT
    val kept = files.take(SHARE_FILE_LIMIT)
    return SharedContent(if (tooLong) "" else combined, kept.map { it.first }, (files.size - SHARE_FILE_LIMIT).coerceAtLeast(0), tooLong,
        kept.all { it.second.startsWith("image/", ignoreCase = true) })
}

/** The shared text under what the composer already holds, never over it. */
internal fun mergeSharedDraft(existing: String, shared: String): String = when {
    shared.isBlank() -> existing
    existing.isBlank() -> shared
    else -> existing.trimEnd() + "\n\n" + shared
}

/** One short line naming what was shared: the start of its text. */
internal fun shareSnippet(text: String, limit: Int = 80): String {
    val first = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
    return if (first.length <= limit) first else first.take(limit - 1).trimEnd() + "…"
}

/** A saved chat the share can add to: one Beacon can open and send to, not an archived or read-only one. */
internal fun sharableChat(row: JSONObject): Boolean =
    validOpaque(sessionRowId(row)) && !row.optBoolean("archived") && !row.optBoolean("read_only") && !row.optBoolean("is_read_only")

/** A shortcut only names a chat belonging to the active account and profile. */
internal fun shortcutChatInIndex(id: String?, index: JSONObject?, assistantChat: String): String? =
    id?.takeIf { validOpaque(it) && (it == assistantChat || index?.rows("sessions").orEmpty().any { row -> sessionRowId(row) == it && sharableChat(row) }) }

internal data class SharedRecent(val id: String, val title: String, val source: String)

private fun recentChatRows(index: JSONObject?, limit: Int, assistantChat: String, assistantProfile: String, currentProfile: String): List<JSONObject> {
    val chats = index?.rows("sessions").orEmpty().filter(::sharableChat)
    return chats.filterNot { dev.hermes.android.ui.opensAssistantChat(sessionRowId(it), assistantChat, chats, assistantProfile, currentProfile) }
        .distinctBy(::sessionRowId).take(limit)
}

/** The recent chats to offer, id and title (blank for a chat with no title yet), from the saved chat list the app already keeps. */
internal fun recentChats(index: JSONObject?, limit: Int = SHARE_RECENT_LIMIT, assistantChat: String = "", assistantProfile: String = "", currentProfile: String = ""): List<Pair<String, String>> =
    recentChatRows(index, limit, assistantChat, assistantProfile, currentProfile).map { sessionRowId(it) to it.string("title").trim() }

/** The same recents with their Hermes source, so the share sheet can name a messenger chat beside its title. */
internal fun recentShareChats(index: JSONObject?, limit: Int = SHARE_RECENT_LIMIT, assistantChat: String = "", assistantProfile: String = "", currentProfile: String = ""): List<SharedRecent> =
    recentChatRows(index, limit, assistantChat, assistantProfile, currentProfile).map {
        SharedRecent(sessionRowId(it), it.string("title").trim(), it.string("source").trim().lowercase(java.util.Locale.ROOT))
    }

/**
 * Item 434: the assistant's own chat opens as Beacon from everywhere, so a share into it is the Beacon destination's share. Opened as
 * a chat it would never satisfy the open check, and the shared text and files would be dropped with "Couldn't open the chat".
 */
internal fun shareTargetFor(target: ShareTarget, assistantChat: Boolean): ShareTarget =
    if (assistantChat && target is ShareTarget.Chat) ShareTarget.Beacon else target

internal sealed interface ShareTarget {
    data object Beacon : ShareTarget
    data object NewChat : ShareTarget
    data class Chat(val id: String) : ShareTarget
}

internal data class SharedDraft(val id: String, val target: ShareTarget, val profile: String, val draft: Draft, val at: Long = 0) {
    /** Over 30 seconds old: only then may Beacon's chat take it instead of its own. No time, or one still to come (the clock was set back), counts as old. */
    fun waited(now: Long) = at <= 0 || at > now || now - at > 30_000
    fun encode() = JSONObject(draft.encode()).put("id", id).put("at", at).put("profile", profile).put("target", when (target) { ShareTarget.Beacon -> "beacon"; ShareTarget.NewChat -> "new"; is ShareTarget.Chat -> "chat:${target.id}" }).toString()
    companion object {
        fun decode(raw: String): SharedDraft? = runCatching {
            val o = JSONObject(raw)
            val t = o.string("target"); val chat = t.removePrefix("chat:").takeIf { t.startsWith("chat:") && validOpaque(it) }
            val id = o.string("id").takeIf(::validOpaque)
            val target = chat?.let { ShareTarget.Chat(it) } ?: if (t == "beacon") ShareTarget.Beacon else if (t == "new") ShareTarget.NewChat else null
            if (id == null || target == null) null
            else SharedDraft(id, target, o.string("profile"), Draft.decode(raw), o.optLong("at"))
        }.getOrNull()
    }
}
internal const val SHARED_DRAFTS_KIND = "shared-drafts"
internal fun sharedDraftKind(id: String) = "shared-draft-$id"
private fun sharedIds(raw: String?): List<String> = runCatching { JSONArray(raw ?: "[]").let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf(::validOpaque) } }.distinct() }.getOrDefault(emptyList())
internal suspend fun ProjectionCache.sharedDraftIds(account: Scope): List<String> = sharedIds(read(account, SHARED_DRAFTS_KIND))
internal suspend fun ProjectionCache.sharedDrafts(account: Scope): List<SharedDraft> {
    val ids = sharedDraftIds(account); val rows = if (ids.isEmpty()) emptyMap() else readMany(account, ids.map(::sharedDraftKind))
    return ids.mapNotNull { rows[sharedDraftKind(it)]?.let(SharedDraft::decode) }
}
internal suspend fun ProjectionCache.saveSharedDraft(account: Scope, share: SharedDraft) = edit {
    write(account, sharedDraftKind(share.id), share.encode(), protected = true); write(account, SHARED_DRAFTS_KIND, JSONArray(sharedIds(read(account, SHARED_DRAFTS_KIND)) + share.id).toString(), protected = true)
}
internal suspend fun ProjectionCache.Edit.dropSharedDraft(account: Scope, id: String) {
    delete(account, sharedDraftKind(id)); val left = sharedIds(read(account, SHARED_DRAFTS_KIND)) - id
    if (left.isEmpty()) delete(account, SHARED_DRAFTS_KIND) else write(account, SHARED_DRAFTS_KIND, JSONArray(left).toString(), protected = true)
}
internal data class SharedPlacement(val draft: Draft?, val missing: List<JSONObject> = emptyList())
internal fun placeShared(base: Draft, shared: Draft, scope: Scope, limit: Int = SHARE_TEXT_LIMIT, kept: (JSONObject) -> Boolean): SharedPlacement {
    val text = mergeSharedDraft(base.text, shared.text); if (text.length > limit) return SharedPlacement(null)
    val claimed = shared.attachments.map { JSONObject(it.toString()).put("scope_key", scope.key) }
    val (good, missing) = claimed.partition(kept)
    return SharedPlacement(base.copy(text = text, selectionStart = text.length, selectionEnd = text.length, attachments = (good + base.attachments).distinctBy { it.string("id") }), missing)
}
internal fun appReadyForShare(ui: dev.hermes.android.AppState): Boolean = ui.authenticated && !ui.restoringSession && !ui.setupWizard
internal fun shareAccountMatches(owner: Scope, account: Scope, profile: String): Boolean = owner.sameAccount(account) && owner.profile == profile
internal fun shareChatOpen(target: ShareTarget, chat: dev.hermes.android.ChatState, ui: dev.hermes.android.AppState, beaconOpen: Boolean): Boolean = chat.sessionId.isNotBlank() && chat.projectionReady && when (target) {
    ShareTarget.Beacon -> ui.tab == "Beacon" && !ui.beaconOpening && ui.beaconError.isBlank() && beaconOpen; ShareTarget.NewChat -> ui.tab == "Chat" && !ui.newChatOpening
    is ShareTarget.Chat -> ui.tab == "Chat" && chat.sessionId == target.id
}
internal data class PendingShared(val account: Scope, val share: SharedDraft)
internal val pendingShares = java.util.concurrent.CopyOnWriteArrayList<PendingShared>()
/** A full phone holds every share it could not save, each one once. */
internal fun holdShare(pending: PendingShared) { pendingShares.removeIf { it.share.id == pending.share.id }; pendingShares.add(pending) }
@Volatile internal var shareFreeBytesForTest: (() -> Long)? = null
internal suspend fun saveShare(app: dev.hermes.android.BeaconApplication, content: SharedContent, target: ShareTarget, id: String): Boolean =
    saveShare(app, content, target, id, null)

internal suspend fun saveShare(app: dev.hermes.android.BeaconApplication, content: SharedContent, target: ShareTarget, id: String, open: (() -> Unit)?): Boolean {
    if (content.isEmpty || content.tooLong) return false
    val scope = shareScope(app) ?: return false
    val account = scope.copy(profile = "", session = "")
    val staged = mutableListOf<JSONObject>()
    var storageFull = false
    var persisted = false
    var delivered = false
    try {
        val files = content.files.map { keepShareFile(app, it, account, scope, staged) { e -> if (phoneStorageFull(e)) storageFull = true } }
        val share = SharedDraft(id, target, scope.profile, Draft(content.text, content.text.length, content.text.length, files), System.currentTimeMillis())
        currentCoroutineContext().ensureActive()
        if (!storageFull) try {
            withContext(NonCancellable) {
                app.cache.saveSharedDraft(account, share)
                persisted = true
            }
        } catch (e: CancellationException) { throw e } catch (_: Exception) { /* Held in memory instead. */ }
        if (!persisted) holdShare(PendingShared(scope, share))
        if (open == null) delivered = true else withContext(Dispatchers.Main) {
            open()
            delivered = true
        }
        return true
    } finally {
        if (!delivered) withContext(NonCancellable + Dispatchers.IO) {
            pendingShares.removeIf { it.share.id == id }
            // Keep the file if its durable handoff could not be removed.
            if (!persisted || runCatching { app.cache.edit { dropSharedDraft(account, id) } }.isSuccess) ChatAttachmentStore.deleteAll(staged)
        }
    }
}
internal suspend fun shareScope(app: dev.hermes.android.BeaconApplication): Scope? {
    val prefs = app.preferences.data.first(); val origin = prefs[androidx.datastore.preferences.core.stringPreferencesKey("origin")] ?: dev.hermes.android.BuildConfig.DEFAULT_ORIGIN
    if (origin.isBlank() || prefs[androidx.datastore.preferences.core.booleanPreferencesKey("setup_complete")] != true || prefs[androidx.datastore.preferences.core.booleanPreferencesKey("setup_active")] == true) return null
    return runCatching { app.auth.read(origin).cachedScopeFor(origin, replacingAccount = false) }.getOrNull()
}
private suspend fun keepShareFile(app: dev.hermes.android.BeaconApplication, uri: String, account: Scope, chat: Scope,
                                  staged: MutableList<JSONObject>, failed: (Throwable) -> Unit): JSONObject = withContext(Dispatchers.IO) {
    val parsed = android.net.Uri.parse(uri); val resolver = app.contentResolver
    var name = "Attachment"; var mime = "application/octet-stream"; var size: Long? = null
    fun missing() = json("id" to java.util.UUID.randomUUID().toString(), "state" to "ready", "scope_key" to chat.key,
        "name" to name, "mime" to mime, "size" to (size ?: 0L), "staged_file" to true)
    try {
        val details = pickedDetails { resolver.query(parsed, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME, android.provider.OpenableColumns.SIZE), null, null, null) }
        name = dev.hermes.android.attachmentName(uri, details.first).takeIf(::validUploadName) ?: "Attachment"
        mime = runCatching { resolver.getType(parsed) }.getOrNull() ?: "application/octet-stream"
        val knownSize = details.second; size = knownSize
        if (knownSize != null && knownSize > PHONE_ATTACHMENT_MAX_BYTES) throw AttachmentTooLarge(PHONE_ATTACHMENT_MAX_BYTES)
        val budget = (shareFreeBytesForTest?.invoke() ?: app.cacheDir.usableSpace) - 8L * 1024 * 1024
        if (budget < (knownSize ?: 0L)) throw PhoneStorageFull()
        val copy = java.io.File.createTempFile("share", ".data", app.cacheDir)
        try {
            copyPickedUri(resolver, parsed, copy, PHONE_ATTACHMENT_MAX_BYTES, budget)
            val item = ChatAttachmentStore.picked(copy, name, mime, chat, null)
            ChatAttachmentStore.adopt(copy, item.string("id"), account)
            staged += item
            item
        } finally { copy.delete() }
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        failed(e)
        missing().apply { if (e is AttachmentTooLarge) put("attachment_limit", e.limitBytes) }
    }
}

internal suspend fun copyPickedUri(resolver: android.content.ContentResolver, uri: android.net.Uri, file: java.io.File,
                                   limit: Long, budget: Long, tooLarge: () -> Exception = { AttachmentTooLarge(limit) }) = coroutineScope {
    val attempt = coroutineContext[Job]!!
    val signal = android.os.CancellationSignal()
    val stream = java.util.concurrent.atomic.AtomicReference<java.io.InputStream?>()
    // A provider can block both open and read. Cancel the former and close the latter from another IO thread.
    val cancellation = launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
        try { awaitCancellation() }
        finally {
            if (!attempt.isActive) runCatching {
                val open = stream.getAndSet(null)
                if (open == null) signal.cancel() else open.close()
            }
        }
    }
    try {
        if (budget < 0) throw PhoneStorageFull()
        val descriptor = phoneRead { resolver.openAssetFileDescriptor(uri, "r", signal) } ?: throw AttachmentUnreadable()
        pickedStream {
            try { descriptor.createInputStream() }
            catch (e: Exception) { runCatching { descriptor.close() }; throw e }
        }.use { input ->
            stream.set(input)
            try {
                ensureActive()
                file.outputStream().use { copyPickedFile(input, it, limit, budget, tooLarge) }
            } finally { stream.compareAndSet(input, null) }
        }
    } finally { cancellation.cancel() }
}

internal suspend fun copyPickedFile(input: java.io.InputStream, output: java.io.OutputStream, limit: Long,
                                    budget: Long = Long.MAX_VALUE, tooLarge: () -> Exception = { AttachmentTooLarge(limit) }) {
    val context = currentCoroutineContext()
    val buffer = ByteArray(32 * 1024)
    var remaining = limit
    var space = budget
    var stalls = 0
    while (true) {
        context.ensureActive()
        val count = phoneRead { input.read(buffer, 0, minOf(buffer.size.toLong(), remaining + 1).toInt()) }
        context.ensureActive()
        if (count < 0) return
        if (count == 0) {
            if (++stalls == 2) throw AttachmentUnreadable()
            continue
        }
        stalls = 0
        if (count > remaining) throw tooLarge()
        if (count > space) throw PhoneStorageFull()
        output.write(buffer, 0, count)
        remaining -= count
        space -= count
    }
}
