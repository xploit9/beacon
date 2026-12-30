package dev.hermes.android.voice

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.DeviceRemovalAuthority
import dev.hermes.android.data.PhoneStorageFull
import dev.hermes.android.data.ProjectionCache
import dev.hermes.android.data.projectionFits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

internal const val CALL_CAPTION_INDEX = "kept-call-captions"
private const val VISIBLE_RECEIPT_CALLS = 12
private fun captionKind(id: String) = "$CALL_CAPTION_INDEX:$id"
private fun captionAccount(scope: Scope) = scope.copy(profile = "", session = "")

/** The encrypted copy of final captions awaiting an event receipt, separate from the server's chat snapshot. */
internal class KeptCallCaptions(private val cache: ProjectionCache) {
    private data class Call(val chat: Scope, val id: String) {
        val kind get() = captionKind(id)
        fun indexRow() = json("profile" to chat.profile, "session_id" to chat.session, "call_id" to id)
    }
    private data class Copy(val call: Call, val events: List<JSONObject>) {
        val lines = events.mapNotNull { event -> CallTranscript.from(JSONObject(event.toString())
            .put("event_id", event.string("display_event_id")).put("session_id", call.chat.session), call.chat.session, call.id)
            ?.copy(unconfirmed = true) }
    }
    private val lock = Mutex()
    private val generation = AtomicLong()
    private val forgotten = hashMapOf<Scope, Long>()
    fun capture(): Long = generation.get()
    private val loaded = hashSetOf<Scope>()
    private val copies = linkedMapOf<Call, Copy>()
    private val replaying = hashSetOf<Call>()
    private val legacyRefused = hashSetOf<Call>()
    private val refusedLines = hashMapOf<Call, MutableSet<String>>()
    private val _lines = MutableStateFlow<Map<Scope, List<CallTranscript>>>(emptyMap())
    val lines = _lines.asStateFlow()
    private fun publish() {
        _lines.value = (visibleReceipts.map { it.key.chat to it.value } + copies.values.map { it.call.chat to it.lines })
            .groupBy({ it.first }, { it.second }).mapValues { (_, held) -> held.flatten().distinctBy { it.eventId } }
    }

    private fun index(account: Scope, value: String?): List<Call> = value?.let { JSONObject(it).rows("calls") }.orEmpty().mapNotNull { row ->
        val profile = row.string("profile"); val chat = row.string("session_id"); val id = row.string("call_id")
        if (profile.isBlank() || chat.isBlank() || !id.matches(Regex("[A-Za-z0-9_-]{1,160}"))) null
        else Call(account.copy(profile = profile, session = chat), id)
    }
    private suspend fun ProjectionCache.Edit.putIndex(account: Scope, calls: List<Call>) {
        if (calls.isEmpty()) delete(account, CALL_CAPTION_INDEX)
        else putProtected(account, CALL_CAPTION_INDEX, json("calls" to JSONArray(calls.map { it.indexRow() })))
    }
    private suspend fun ProjectionCache.Edit.putProtected(scope: Scope, kind: String, payload: JSONObject) {
        val value = payload.toString()
        if (!projectionFits(value)) throw PhoneStorageFull()
        write(scope, kind, value, protected = true)
    }
    private fun events(raw: String?): List<JSONObject> = raw?.let { JSONObject(it).rows("events") }.orEmpty()

    suspend fun keep(chat: Scope, id: String, captions: List<JSONObject>, captured: Long, current: () -> Boolean) = withContext(Dispatchers.IO) {
        if (captions.isEmpty() || id.isBlank() || chat.session.isBlank()) return@withContext
        val account = captionAccount(chat); val call = Call(chat, id)
        lock.withLock {
            if (captured < maxOf(forgotten[chat] ?: 0, forgotten[account] ?: 0) || !current()) return@withLock
            val saved = cache.edit {
                if (!isWritable(chat) || !isWritable(account) || !current()) return@edit null
                val calls = (listOf(call) + index(account, read(account, CALL_CAPTION_INDEX)).filterNot { it == call })
                val retained = (events(read(chat, call.kind)) + captions).distinctBy { it.string("event_id") }
                putProtected(chat, call.kind, json("events" to JSONArray(retained)))
                putIndex(account, calls)
                Copy(call, retained)
            } ?: return@withLock
            copies[call] = saved
            publish()
        }
    }

    suspend fun load(accountScope: Scope) = withContext(Dispatchers.IO) {
        val account = captionAccount(accountScope)
        lock.withLock {
            if (account in loaded) return@withLock
            val readable = cache.edit {
                if (!isWritable(account)) return@edit false
                for (call in index(account, read(account, CALL_CAPTION_INDEX, protectedOnly = true))) {
                    val rows = events(read(call.chat, call.kind, protectedOnly = true))
                    if (rows.isNotEmpty()) copies[call] = Copy(call, rows)
                }
                true
            }
            if (!readable) return@withLock
            loaded += account
            publish()
        }
    }

    /** Row 467: the profile's saved captions stand under its new name now. What memory held goes and is read again from there. */
    suspend fun renamed(old: Scope, new: Scope) {
        val account = captionAccount(old)
        lock.withLock {
            fun moved(call: Call) = call.chat.copy(session = "") == old
            copies.keys.removeAll(::moved); visibleReceipts.keys.removeAll(::moved); legacyRefused.removeAll(::moved); refusedLines.keys.removeAll(::moved)
            loaded.remove(account)
        }
        load(new)
    }

    /** A valid stored receipt removes only the events it names. The visible copy stays until history replaces it. */
    suspend fun confirmed(chat: Scope, id: String, receipts: Set<String>, history: Boolean = false) = withContext(Dispatchers.IO) {
        if (receipts.isEmpty()) return@withContext
        val account = captionAccount(chat); val call = Call(chat, id)
        lock.withLock {
            cache.edit {
                val previous = events(read(chat, call.kind))
                val remaining = previous.filterNot { it.string(if (history) "display_event_id" else "event_id") in receipts }
                if (previous.size == remaining.size) return@edit
                if (remaining.isEmpty()) {
                    delete(chat, call.kind)
                    putIndex(account, index(account, read(account, CALL_CAPTION_INDEX)).filterNot { it == call })
                } else write(chat, call.kind, json("events" to JSONArray(remaining)).toString(), protected = true)
            }
            // Keep receipt-backed words on screen while the ordinary archive read catches up. Do not replay them.
            copies[call]?.let { copy ->
                val (confirmed, remaining) = copy.events.partition { it.string(if (history) "display_event_id" else "event_id") in receipts }
                if (remaining.isEmpty()) { copies.remove(call); refusedLines.remove(call) }
                else copies[call] = Copy(call, remaining)
                if (!history && confirmed.isNotEmpty()) {
                    visibleReceipts[call] = (visibleReceipts[call].orEmpty() + Copy(call, confirmed).lines.map { it.copy(unconfirmed = false) }).distinctBy { it.eventId }
                    if (visibleReceipts.size > VISIBLE_RECEIPT_CALLS) visibleReceipts.remove(visibleReceipts.keys.first())
                }
            }
            if (history) visibleReceipts[call]?.filterNot { it.eventId in receipts }?.let {
                if (it.isEmpty()) visibleReceipts.remove(call) else visibleReceipts[call] = it
            }
            publish()
        }
    }
    private val visibleReceipts = linkedMapOf<Call, List<CallTranscript>>()

    suspend fun reconcile(chat: Scope, archive: List<CallTranscript>) {
        if (lines.value[chat].isNullOrEmpty()) return
        for ((id, rows) in archive.filter { it.final }.groupBy { it.eventId.substringBefore(':') })
            confirmed(chat, id, rows.mapTo(HashSet()) { it.eventId }, history = true)
    }

    suspend fun replay(client: BeaconClient, current: () -> Boolean) {
        val permit = client.signInPermit()
        replay(client.scope, { current() && permit {} }) { chat, id, body ->
            client.forAuthorizedProfile(chat.profile).nativeRequest("/api/plugins/beacon/mobile/calls/$id/events", "POST", body, timeoutMillis = 5000)
        }
    }

    suspend fun replay(scope: Scope, current: () -> Boolean, send: suspend (Scope, String, JSONObject) -> JSONObject) = withContext(Dispatchers.IO) {
        val account = captionAccount(scope)
        load(account)
        for (attempt in 0..3) {
            if (!current()) return@withContext
            val candidates = lock.withLock { copies.values.filter { it.call.chat.sameAccount(account) && it.events.isNotEmpty() } }
            var retry = false
            for (copy in candidates) {
                val call = copy.call
                if (!current()) return@withContext
                if (!lock.withLock { copies[call] === copy && call !in legacyRefused && replaying.add(call) }) continue
                try {
                    if (cache.edit { isPrivate(call.chat) }) { forgetChat(call.chat); continue }
                    val receipts = hashSetOf<String>()
                    for (event in copy.events) {
                        val id = event.string("event_id")
                        if (!current()) return@withContext
                        if (!lock.withLock {
                            val latest = copies[call]
                            (latest === copy || latest?.events?.contains(event) == true) && id !in refusedLines[call].orEmpty()
                        }) continue
                        val stored = try {
                            send(call.chat, call.id, json("events" to JSONArray().put(event), "late_transcript" to true,
                                "conversation_id" to call.chat.session)).optBoolean("stored")
                        } catch (error: ApiFailure) {
                            if (error.status in setOf(403, 404, 405) || error.status == 409 && error.detail in
                                setOf("Call is closed", "Call admission expired", "Late captions do not belong to this call")) {
                                lock.withLock { if (call in copies) legacyRefused += call }
                                break
                            }
                            if (error.status in setOf(400, 409, 413, 422)) {
                                lock.withLock { if (call in copies) refusedLines.getOrPut(call) { hashSetOf() } += id }
                                continue
                            }
                            false
                        } catch (_: java.io.IOException) { false }
                        if (!stored) { retry = true; break }
                        receipts += id
                    }
                    if (current()) confirmed(call.chat, call.id, receipts)
                } finally { withContext(NonCancellable) { lock.withLock { replaying -= call } } }
            }
            if (!retry || attempt == 3) break
            delay(1_000L shl attempt)
        }
    }

    suspend fun forgetChat(chat: Scope) = forget(captionAccount(chat), chat, null)
    suspend fun forgetAccount(account: Scope, removal: DeviceRemovalAuthority?) = forget(captionAccount(account), null, removal)
    private suspend fun forget(account: Scope, chat: Scope?, removal: DeviceRemovalAuthority?) = withContext(Dispatchers.IO) {
        lock.withLock {
            if (removal?.ifCurrent {} == false) return@withLock
            forgotten[chat ?: account] = generation.incrementAndGet()
            if (chat == null) forgotten.keys.removeAll { it != account && it.sameAccount(account) }
            val raw = cache.edit { if (removal == null) read(account, CALL_CAPTION_INDEX, protectedOnly = true)
                else readForRemoval(account, CALL_CAPTION_INDEX, removal) }
            val calls = index(account, raw)
            fun take(call: Call) = call.chat.sameAccount(account) && (chat == null || chat == call.chat)
            if (removal == null) cache.edit {
                val gone = calls.filter(::take)
                gone.forEach { delete(it.chat, it.kind) }
                if (gone.isNotEmpty()) putIndex(account, calls.filterNot(::take))
            } else {
                calls.forEach { if (!cache.deleteIfCurrent(it.chat, it.kind, removal)) return@withLock }
                if (!cache.deleteIfCurrent(account, CALL_CAPTION_INDEX, removal)) return@withLock
            }
            copies.keys.removeAll(::take)
            visibleReceipts.keys.removeAll(::take)
            legacyRefused.removeAll(::take)
            refusedLines.keys.removeAll(::take)
            if (chat == null) loaded.remove(account)
            publish()
        }
    }
}
