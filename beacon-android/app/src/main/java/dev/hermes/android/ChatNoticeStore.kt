package dev.hermes.android

import androidx.compose.runtime.mutableStateSetOf
import dev.hermes.android.core.Scope
import dev.hermes.android.core.digest
import dev.hermes.android.core.json
import dev.hermes.android.core.objects
import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

internal data class ChatDockNotice(val scope: Scope, val key: String, val text: String, val detail: String, val expiresAt: Long?, val level: String = "",
    /** Hermes cleared it: the dock shows it grey with a tick for a moment, then lets it go. */
    val settled: Boolean = false) {
    fun visibleAt(now: Long): Boolean = expiresAt == null || expiresAt > now
}

/** Hermes owns the notice. The phone remembers its lifetime, level and the user's local dismissal. */
internal class ChatNoticeStore(
    private val jobs: CoroutineScope,
    private val read: suspend (Scope) -> String?,
    private val write: suspend (Scope, String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Key(val session: String, val notice: String)
    private data class Receipt(val event: String, val content: String, val expiresAt: Long?, val dismissed: Boolean, val level: String = "")

    private val lock = Mutex()
    private val receipts = mutableMapOf<Scope, LinkedHashMap<Key, Receipt>>()
    private val _visible = MutableStateFlow(emptyList<ChatDockNotice>())
    val visible = _visible.asStateFlow()
    /** Notices the owner tapped open, by chat and notice key: new words under a key leave it open. Kept here, not in the screen, so a fold, a rotation or a hidden dock does not close one. */
    val opened = mutableStateSetOf<Pair<Scope, String>>()

    fun show(scope: Scope, key: String, event: String, text: String, detail: String, ttlMs: Long, level: String = "") = jobs.launch {
        if (scope.session.isBlank() || key.isBlank() || key.length > 256 || text.isBlank() || !chatNoticeAllowed(key)) return@launch
        val headline = text.take(500)
        val body = detail.take(2_000)
        val cleanLevel = level.trim().lowercase().take(32)
        val content = JSONArray(listOf(cleanLevel, headline, body)).toString().digest()
        lock.withLock {
            val owner = scope.copy(session = "")
            val records = receiptsFor(owner)
            val id = Key(scope.session, key)
            val previous = records[id]
            val time = now()
            // Nothing under this key is on screen any more (dismissed or run out): what comes now starts closed.
            if (_visible.value.none { it.scope == scope && it.key == key && !it.settled && it.visibleAt(time) }) opened.remove(scope to key)
            val replay = event.isNotBlank() && previous?.event == event
            if (previous?.dismissed == true && (replay ||
                    previous.content == content && (previous.expiresAt == null || previous.expiresAt > time))) return@withLock
            val expiry = if (replay) previous.expiresAt else ttlMs.takeIf { it > 0 }?.let { time + it.coerceAtMost(Long.MAX_VALUE - time) }
            val notice = ChatDockNotice(scope, key, headline, body, expiry, cleanLevel)
            if (!notice.visibleAt(time)) return@withLock
            _visible.update { shown -> (shown.filter { !it.settled && it.visibleAt(time) && !(it.scope == scope && it.key == key) } + notice).takeLast(64) }
            val receipt = Receipt(event, content, expiry, dismissed = false, level = cleanLevel)
            if (previous != receipt) {
                records.remove(id)
                records[id] = receipt
                save(owner, records)
            }
        }
    }

    fun dismiss(notice: ChatDockNotice) = jobs.launch {
        lock.withLock {
            if (notice !in _visible.value) return@withLock
            val owner = notice.scope.copy(session = "")
            val records = receiptsFor(owner)
            val id = Key(notice.scope.session, notice.key)
            _visible.update { it - notice }
            val receipt = records.remove(id) ?: return@withLock
            records[id] = receipt.copy(dismissed = true)
            save(owner, records)
        }
    }

    fun clear(scope: Scope, key: String, account: Boolean) = jobs.launch {
        if (key.isBlank()) return@launch
        lock.withLock {
            val owner = scope.copy(session = "")
            val records = receiptsFor(owner)
            _visible.update { shown -> shown.map { notice ->
                if (notice.key == key && if (account) notice.scope.copy(session = "") == owner else notice.scope == scope) notice.copy(settled = true) else notice
            } }
            if (records.keys.removeAll { it.notice == key && (account || it.session == scope.session) }) save(owner, records)
        }
    }

    private suspend fun receiptsFor(owner: Scope): LinkedHashMap<Key, Receipt> = receipts.getOrPut(owner) {
        val stored = readSafely { read(owner)?.let(::JSONArray) }
        stored?.objects().orEmpty().takeLast(128).associateTo(linkedMapOf()) { row ->
            Key(row.string("session"), row.string("key")) to Receipt(row.string("event"), row.string("content"),
                row.optLong("expires_at").takeIf { it > 0 }, row.optBoolean("dismissed"), row.string("level"))
        }
    }

    private suspend fun save(owner: Scope, records: LinkedHashMap<Key, Receipt>) {
        while (records.size > 128) records.remove(records.keys.first())
        val encoded = JSONArray(records.map { (key, receipt) ->
            json("session" to key.session, "key" to key.notice, "event" to receipt.event, "content" to receipt.content,
                "expires_at" to receipt.expiresAt, "dismissed" to receipt.dismissed, "level" to receipt.level)
        }).toString()
        readSafely { write(owner, encoded) }
    }

    private suspend fun <T> readSafely(block: suspend () -> T): T? = try { block() }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { null }
}

// Hermes already puts these allowance messages in the turn's own result.
private fun chatNoticeAllowed(key: String): Boolean = key != "credits.window_limit" && !key.startsWith("credits.window.")
