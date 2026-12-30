package dev.hermes.android.data

import dev.hermes.android.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import org.json.JSONArray
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Hermes `source` for a named Beacon thread (Relay tags its threads `phone`); every other phone chat is `android`. */
internal const val BEACON_THREAD_SOURCE = "android_thread"
internal val THREAD_SOURCES = listOf(BEACON_THREAD_SOURCE, "phone")
private val WINDOW_SERVER_REQUESTS = setOf("preview.act", "preview.read", "terminal.read", "window.read", "tour")
private val SECURE_SERVER_REQUESTS = setOf("vault.save_login", "vault.code", "vault.unlock_prompt", "secret")

private data class ParsedNativeRequestId(val key: String, val text: String)
private data class NativeRequestIdentity(val idKey: String, val method: String, val sessionId: String)
private data class NativeServerRequest(
    val id: Any,
    val idText: String,
    val idKey: String,
    val method: String,
    val sessionId: String,
    var params: JSONObject,
    val socket: WebSocket,
    val expiresAt: Long = Long.MAX_VALUE,
    var delivered: Boolean = false,
) {
    val identity get() = NativeRequestIdentity(idKey, method, sessionId)
}

data class NativeSessionBinding(val scope: Scope, val storedSessionId: String, val runtimeSessionId: String)

/** A live next-message guess from Hermes' `prompt.suggestion`, kept with the binding it belongs to so another chat, profile or sign-in never shows it. */
internal data class NativePromptSuggestion(val scope: Scope, val storedSessionId: String, val runtimeSessionId: String, val text: String, val turnId: String? = null, val sourceId: Long = 0)

internal open class NativeTurnNotSent(message: String, cause: Throwable? = null) : IOException(message, cause)
internal class NativePromptRefused(cause: Throwable? = null) : NativeTurnNotSent("Not sent. Your draft is kept.", cause)
/** CHATQA-121 follow-up 5: a prompt whose answer was lost; [staged] is its payload's staged attachments, so asking again re-sends them unchanged. */
internal class NativeSubmitUnknown(val staged: org.json.JSONArray, cause: Throwable) : IOException(NATIVE_OUTCOME_UNKNOWN, cause)
/** Follow-up 5: a refusal that names the field it is about (Hermes' error `data.field`, gateway/session_controls.py `_refusal_data`). */
internal class NativeRefusal(status: Int, message: String, val field: String) : ApiFailure(status, message)
internal class NativeTurnLease internal constructor(
    val binding: NativeSessionBinding, val authority: Boolean,
    internal val gateway: NativeGateway, internal val connectionToken: Any, internal val cursorToken: Any,
    internal val attachLimits: AttachmentLimits = AttachmentLimits(),
)

/**
 * What one file frame of this connection may carry (CHAT-121 follow-up 4), from its gateway ticket: the plugin's frame limit ([frameBytes], sent in
 * pieces when over CANONICAL_RELAY_FRAME_BYTES) and Hermes' own caps on one file and one image ([fileBytes], [imageBytes], null when not given). A 1.2.0
 * plugin, or a socket without the plugin, gives none: one text frame of 8 MiB, about 6 MB of file.
 */
internal data class AttachmentLimits(val frameBytes: Long = CANONICAL_RELAY_FRAME_BYTES.toLong(), val fileBytes: Long? = null, val imageBytes: Long? = null,
                                     val parallel: Int = 1) {
    val pieces get() = frameBytes > CANONICAL_RELAY_FRAME_BYTES
}

/**
 * The limits a gateway ticket's answer gives ([AttachmentLimits]); a value of the wrong kind or out of range counts as not given. Pieces are used only in the form
 * this phone sends ([ATTACHMENT_PIECES_FORM], `attach_pieces`): a plugin that names another form, or none (follow-up 4's), keeps one text frame.
 */
internal fun advertisedAttachmentLimits(admission: JSONObject): AttachmentLimits {
    fun bytes(key: String, range: LongRange): Long? = when (val value = admission.opt(key)) { is Int -> value.toLong(); is Long -> value; else -> null }?.takeIf { it in range }
    val gib = 1L shl 30
    val pieces = admission.opt("attach_pieces").let { it is Int && it == ATTACHMENT_PIECES_FORM }
    return AttachmentLimits((if (pieces) bytes("attach_frame_limit", CANONICAL_RELAY_FRAME_BYTES.toLong()..gib) else null) ?: CANONICAL_RELAY_FRAME_BYTES.toLong(),
        bytes("attach_file_limit", 1L..gib), bytes("attach_image_limit", 1L..gib),
        // JOINBFIX-121: the plugin's fixed number of files one message may open together; a plugin without it keeps one at a time.
        (admission.opt("attach_parallel") as? Int)?.coerceIn(1, MAX_FILE_UPLOADS) ?: 1)
}

/** steer-129 part 3: a canonical resume shows [admission] running as [generation]. Hermes lists the claimed admission in `pending` as `started` (gateway/session_contract.py). */
internal fun runsAdmission(resume: JSONObject, admission: String, generation: Long): Boolean = resume.rows("pending").any {
    it.string("admission_id") == admission && it.string("status") == "started" && it.optLong("execution_generation", -1) == generation
}

internal const val MAX_NATIVE_SESSION_ID_LENGTH = 256
internal val nativeSessionId = Regex("[A-Za-z0-9_.:-]{1,$MAX_NATIVE_SESSION_ID_LENGTH}")

/** Row 488: Hermes answers a resume of a compacted chat's newest id with its first one. The chat keeps the id it asked by. */
private const val OPENED_ID = "beacon_opened_id"
private fun openedAs(asked: String, answer: JSONObject) {
    val first = answer.opt("session_id")
    if (first == answer.opt("stored_session_id") && first != asked && nativeSessionId.matches(asked)) answer.put(OPENED_ID, asked)
}

internal fun nativeSessionBinding(scope: Scope, result: JSONObject): NativeSessionBinding {
    // Create and unpersisted resume use stored_session_id; persisted resume uses session_key.
    val identities = listOf("stored_session_id", "session_key").map { result.string(it) }.filter { it.isNotBlank() }.distinct()
    require(identities.size == 1 && identities.single().matches(nativeSessionId)) { "Invalid native stored session identity" }
    val runtime = result.string("session_id")
    require(runtime.matches(nativeSessionId)) { "Invalid native runtime session identity" }
    return NativeSessionBinding(scope, result.string(OPENED_ID).ifBlank { identities.single() }, runtime)
}

/** The ticket rides in a Sec-WebSocket-Protocol header value, so refuse anything but a bounded single token. */
internal fun nativeConnectionTicket(value: String): String {
    require(value.length in 1..1024 && value.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "!#\$%&'*+-.^_`|~" }) { "Native server did not return a usable connection ticket" }
    return value
}

/** The socket's address carries Hermes' own one-use ticket ([ticket]: the plugin's `hermes_ticket`), which Hermes asks for since v1.1.0; an older plugin gives none. */
internal fun hermesTicketQuery(ticket: Any?): Map<String, String> = if (ticket is String) mapOf("ticket" to ticket) else emptyMap()

/**
 * JOINBFIX-121: a plugin that names `attach_parallel` keys each file's socket by its own request id, so a message's files open together (up to
 * [MAX_FILE_UPLOADS]) without ending each other. An older plugin keeps one file on the way: that path holds every permit, so it is the same single
 * queue as before. Every send runs on its own detached client with its own gateway, so the chat's own frames are not held either way.
 */
private const val MAX_FILE_UPLOADS = 3
private val fileUploads = Semaphore(MAX_FILE_UPLOADS)
private val oneFileUpload = Mutex()

private suspend fun <T> withUploadSlot(parallel: Int, block: suspend () -> T): T =
    if (parallel <= 1) oneFileUpload.withLock { fileUploads.withPermit { block() } }
    else fileUploads.withPermit { block() }

/**
 * Row 215: the request id and last acknowledged byte of a file whose send ended without Hermes' answer, kept in memory for the next Send of that file to
 * the same chat. That Send goes on from the kept byte instead of from zero; it takes the entry, and keeps it again if it ends the same way.
 */
private class KeptFile(val requestId: String, val offset: Long)
private const val KEPT_FILES = 8
private val keptFiles = LinkedHashMap<String, KeptFile>()

/** [keptFiles] holds this file's kept part for one Send; nothing to keep when the file's base64 came in memory, or nothing of it was acknowledged. */
private fun keepFile(key: String?, requestId: String, offset: Long) {
    if (key == null || offset <= 0) return
    synchronized(keptFiles) {
        keptFiles[key] = KeptFile(requestId, offset)
        if (keptFiles.size > KEPT_FILES) keptFiles.remove(keptFiles.keys.first())
    }
}

/**
 * What makes two Sends the same file for [keptFiles]: the account and chat ([Scope.key]), the call, the params the file rides in (the same ones make
 * the frame's ends the same), and the file on disk. A file whose name or length or date changed is another file, and starts from zero.
 */
private fun keptFileKey(chat: Scope, method: String, wire: JSONObject, inline: InlineFile): String? {
    val file = inline.file ?: return null
    return listOf(chat.key, method, wire.toString(), file.name, file.length(), file.lastModified()).joinToString("\n")
}

/** A request whose frame may have reached Hermes; [requestNeverSent] reads this to keep such sends uncertain. */
internal const val NATIVE_OUTCOME_UNKNOWN = "Native request outcome may be unknown; reconcile history before resending"
private const val CANONICAL_ADMISSION_MS = 4_000L

/** The params field a file frame carries its file in, when the whole file goes in one text frame ([NativeGateway.turnRpc]). */
private val TEXT_FILE_FIELDS = mapOf("file.attach" to "data_url", "image.attach_bytes" to "content_base64")

/** The pauses before a busy admission is asked again ([admissionBusy]): about a second in all, then the refusal stands. */
internal val NATIVE_ADMISSION_BUSY_PAUSES_MS = longArrayOf(150, 300, 600)

/** K2: how old a shut door's mark has to be before a connect asks it the four quick ways again. */
internal const val NATIVE_DOOR_QUICK_REPEAT_AGE_MS = 60_000L
/**
 * S1: the pauses one connect waits between its asks, from how long ago the door refused this scope's socket ([HermesReach.doorRefusedFor]). A door that
 * refused a moment ago is asked once: four asks at a shut door bought four refused sockets and no answer. Past [NATIVE_DOOR_QUICK_REPEAT_AGE_MS] it is
 * asked the quick way again (a minute on, the door may be another Hermes), and a start it did not refuse keeps [admissionBusy]'s quick repeats (CHAT-121).
 */
internal fun admissionPauses(refusedAgoMs: Long?): LongArray =
    if (refusedAgoMs != null && refusedAgoMs < NATIVE_DOOR_QUICK_REPEAT_AGE_MS) LongArray(0) else NATIVE_ADMISSION_BUSY_PAUSES_MS
/**
 * Only a refusal this quick is asked again ([admissionBusy]). A 1.2.0 plugin's busy refusal comes at once (125-164 ms measured, CHAT-121)
 * and so does an at-once socket refusal; an "unavailable" after a slow step (the plugin's 6 s bound, a slow exchange) is a gateway that is
 * slow or down, and asking it four times only stacked about 25 s of waiting (REVIEW-121B P3-3).
 */
internal const val NATIVE_ADMISSION_QUICK_MS = 1_000L
/** S1: the chat sockets this app keeps open to one Hermes; a new one first ends idle ones of its own beyond that (the plugin admits 8, for every phone). */
internal const val NATIVE_SOCKET_BUDGET = 6
/** S1: a chat socket unused this long is idle ([NativeGateway.endIdleSockets]); once the plugin has refused a socket, [NATIVE_SOCKET_REFUSED_IDLE_MS] is. */
internal const val NATIVE_SOCKET_IDLE_MS = 20_000L
internal const val NATIVE_SOCKET_REFUSED_IDLE_MS = 2_000L
/** steer-129 part 6: how long a socket kept through a stay in the background has to answer before anything is sent on it ([NativeGateway.markKept]). */
internal const val NATIVE_KEPT_CHECK_MS = 3_000L
/**
 * steer-129 part 7: a turn request on a socket that has heard nothing from Hermes for this long is checked first, as a kept one is, so a socket that
 * went silent unseen (Hermes' host off its network) never takes a turn into doubt. The drain after a turn, the return and the reopen post within
 * about 2 s of their socket's last frame (Part 6 live logs), so they never pay the check.
 */
internal const val NATIVE_TURN_CHECK_IDLE_MS = 5_000L
/** Events a slow screen may fall behind before its socket ends: Hermes replays only its newest 512, so what the phone drops leaves a hole in a fast reply. */
internal const val NATIVE_EVENT_QUEUE = 4_096
/** On a frame that carries more than its own words: the sequence of the last one it took along. */
internal const val JOINED_SEQ = "_joined_seq"
private val STREAMED_WORDS = setOf("message.delta", "reasoning.delta")
private val FRAME_OWNERS = listOf("type", "session_id", "admission_id", "execution_generation", "authority_epoch", "replay_epoch")

/**
 * Puts the words of [waiting] frames that follow [frame] in the same text onto it, so a phone slower than the reply paints them in one step
 * and never falls behind. Returns the first frame that is something else; an empty chunk is Hermes' segment boundary and stays its own frame.
 */
internal fun joinWaitingWords(frame: JSONObject, waiting: () -> JSONObject?): JSONObject? {
    fun words(params: JSONObject?) = params?.takeIf { it.opt("type") in STREAMED_WORDS && it.optLong("seq") > 0 }?.optJSONObject("payload")?.opt("text") as? String
    val first = frame.optJSONObject("params")
    val text = StringBuilder(words(first)?.ifEmpty { null } ?: return null)
    val payload = first!!.getJSONObject("payload")
    var last = first.optLong("seq"); var other = waiting()
    while (other != null) {
        val params = other.optJSONObject("params")
        val more = words(params)?.ifEmpty { null } ?: break
        if (params!!.optLong("seq") != last + 1 || FRAME_OWNERS.any { params.opt(it) != first.opt(it) }) break
        val next = params.getJSONObject("payload")
        if (payload.has("turn_id") || next.has("turn_id")) {
            val offset = (payload.opt("offset") as? Number)?.toLong() ?: break
            if (payload.opt("turn_id") != next.opt("turn_id") || payload.opt("segment") != next.opt("segment") ||
                offset + text.length != (next.opt("offset") as? Number)?.toLong()) break
        }
        text.append(more); last++; other = waiting()
    }
    if (last != first.optLong("seq")) { first.getJSONObject("payload").put("text", text.toString()); first.put(JOINED_SEQ, last) }
    return other
}
internal const val NATIVE_TYPING_CHECK_MS = 2_500L // a check every 2.5 s while typing leaves Send a just-heard line
/** The clock idle sockets are measured on (tests move it). */
@Volatile internal var idleSocketNowMs: () -> Long = { System.nanoTime() / 1_000_000 }
/** The plugin refused a canonical socket before it opened: its upgrade answered [status], never 101, [tookMs] after the upgrade was asked. */
internal class NativeAdmissionRefused(val status: Int, cause: Throwable, val tookMs: Long = 0) : IOException("Native connection refused before it opened ($status)", cause)
/**
 * J7 (25 Dec): the admission got no answer at all - the ticket was cut or timed out, the upgrade was cut, or fifteen seconds passed in silence - so nothing
 * of the request reached Hermes, exactly as a refusal at the door did, but there is no answer to read. It rides as a suppressed marker on the failure it came
 * from ([markGotNoAnswer]), so that failure keeps the class and words it always had (J6a).
 */
internal class NativeAdmissionUnanswered : IOException("Native connection got no answer")
/**
 * J7: a link failure with no answer of its own, anywhere in its chain: not an answer ([ApiFailure]), not a refusal at the door ([NativeAdmissionRefused]),
 * not a sign-in's, a removed phone's or a pairing's own words, and not one that simply found Hermes absent ([requestNeverSent], which has its way back on
 * reconnect). The chain is read because a refusal arrives wrapped ([NativeGateway.onFailure]).
 */
internal fun admissionUnanswered(error: Throwable): Boolean {
    if (error !is IOException) return false
    val answered = generateSequence<Throwable>(error) { it.cause }.take(8).any {
        it is ApiFailure || it is NativeAdmissionRefused || it is CanonicalTicketNotJson || it is NativeAuthException || it is NativeAuthExpiredException ||
            it is SignInRefreshSlow || it is DeviceRemovedFailure || it is PairingFailure || it is LoopbackSessionRefreshFailed
    }
    return !answered && !requestNeverSent(error)
}
/**
 * A 1.2.0 plugin's 503 for a ticket it turned away at once with all its admission workers taken; Hermes' gateway being down answers the
 * same. A 1.2.1 plugin waits for a worker first and then answers "Canonical gateway busy", which is not asked again: it already waited.
 */
private const val NATIVE_ADMISSION_REFUSED_AT_ONCE = "Canonical gateway unavailable"
/** Hermes' gateway was down when the chat's socket was asked for (the plugin's own 503): nothing reached Hermes, and asking again later can get in. */
internal fun gatewayUnavailable(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
    it is ApiFailure && it.plugin && it.status == 503 && it.detail == NATIVE_ADMISSION_REFUSED_AT_ONCE
}
/**
 * The plugin turned a native connection away before anything reached Hermes, quickly, and asking again shortly may get in: its gateway ticket answered a
 * 1.2.0 plugin's busy-or-down 503 within [NATIVE_ADMISSION_QUICK_MS] ([ticketMs], the ticket call's own time), or it refused the canonical socket's upgrade
 * at once with a 403 or a 503 (within the same time from the upgrade's own start, [NativeAdmissionRefused.tookMs]). Only the step that failed is timed, so
 * a slow link or a proxy's extra round trips before it do not count (REVIEW-121B FU-P3-1). Not a 1.2.1 plugin's 429, a socket that already waited for a
 * worker, and not any other refusal: every refusal at the door shuts it ([socketRefusedAtTheDoor], a 5xx included) and is asked once.
 */
internal fun admissionBusy(error: Throwable, ticketMs: Long): Boolean = generateSequence(error) { it.cause }.take(8).any {
    it is ApiFailure && it.plugin && it.status == 503 && it.detail == NATIVE_ADMISSION_REFUSED_AT_ONCE && ticketMs < NATIVE_ADMISSION_QUICK_MS ||
        it is NativeAdmissionRefused && it.status in setOf(403, 503) && it.tookMs < NATIVE_ADMISSION_QUICK_MS
}

internal class NativeGateway(private val client: BeaconClient, private val socketFactory: WebSocket.Factory = client.http, private val rpcTimeoutMs: Long = 60000) {
    private class PendingRpc {
        val result = CompletableDeferred<JSONObject>()
        @Volatile var issuedAt: Long? = null
    }

    private class Connection(val identity: BeaconClient.GatewayIdentity, val canonical: Boolean, val stalls: StallPermit) {
        val authorityVersion = identity.authority
        val secureAdmission = identity.admission
        val frames = Channel<JSONObject>(NATIVE_EVENT_QUEUE)
        val pending = ConcurrentHashMap<String, PendingRpc>()
        val requestLock = Any()
        val serverRequests = linkedMapOf<String, NativeServerRequest>()
        val retiredServerRequests = linkedSetOf<NativeRequestIdentity>()
        val secureIds = mutableSetOf<String>()
        var secureExhausted = false
        val secureConnection = UUID.randomUUID().toString()
        val ready = CompletableDeferred<Unit>()
        val sessionAuthority = CompletableDeferred<Boolean?>()
        @Volatile var capabilitiesSent = false
        @Volatile var socket: WebSocket? = null
        @Volatile var failure: IOException? = null
        /** What a file frame may carry (its ticket's answer); in pieces, it goes on a socket of its own ([attachFile]). */
        @Volatile var attachLimits = AttachmentLimits()
        /** S1: requests in flight on this socket, and when it last carried one ([idleSocketNowMs]); a socket with neither for a while is idle. */
        val busy = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var usedAt = idleSocketNowMs()
        /** steer-129 part 6: kept open through a stay in the background; it answers a quick request before anything else is sent on it. */
        @Volatile var kept = false
        /** steer-129 part 7: when this socket last heard a frame from Hermes ([idleSocketNowMs]). */
        @Volatile var heardAt = idleSocketNowMs()
        /** When a typing check last started on this socket ([idleSocketNowMs]). */
        @Volatile var typedAt = 0L
    }
    /** A binding names a runtime that lives on the socket that made it: once that socket is gone Hermes may reap the runtime. */
    private class Cursor(val binding: NativeSessionBinding, val connection: Connection?, var sequence: Long = 0, var epoch: String = "") {
        /** steer-129: the execution generation Hermes stamped on this conversation's latest frame (session_events.publish); null when it named none. */
        var secureReplayComplete = false // under cursorLock
        /** The replay answer [prepareReplay] chose the start from, when the [events] right after it reads that one too. */
        var chosen: JSONObject? = null
        var generation: Long? = null
        /** steer-129 part 3: the admission named by the last frame that named a generation, i.e. the turn this stream followed. It is kept through unstamped frames. */
        var admission: String? = null
        /** What the socket has heard of the chat since it bound it, read or not, for [position]: the newest frame, when the history last changed, whether a turn runs. Under cursorLock. */
        var heard = 0L
        var heardEpoch = ""
        var changedAt = 0L
        var turnRuns = false
        /** A `message.start` was heard on this binding; [startTurnId] is its turn_id, or null when it named none. */
        var startHeard = false
        var startTurnId: String? = null
        /** A dismissed guess stays hidden until the next turn's `message.start`. */
        var suggestionDismissed = false
        var suggestion: NativePromptSuggestion? = null
        /** The guess of the binding before this one: it stands while Hermes' own counter says nothing was said since it was heard. */
        fun suggestionSince(before: Cursor?) = apply {
            suggestion = before?.takeIf { it.binding == binding && !turnRuns && heardEpoch.isNotEmpty() && it.heardEpoch == heardEpoch && it.heard == heard }?.suggestion
        }
        fun boundBy(reply: JSONObject) = apply {
            heard = reply.optLong("last_sequence"); heardEpoch = reply.optString("replay_epoch"); changedAt = System.nanoTime()
            turnRuns = reply.optBoolean("running") || reply.has("inflight") && !reply.isNull("inflight")
        }
    }
    private fun hear(mine: Connection, event: JSONObject) = synchronized(cursorLock) {
        val chat = cursor?.takeIf { it.connection === mine && it.binding.runtimeSessionId == event.string("session_id") } ?: return@synchronized
        val type = event.string("type")
        // A new epoch, or Hermes ended this socket's subscription: the position is no longer known.
        if (type == "session.replay_gap" || event.has("seq") && event.string("replay_epoch") != chat.heardEpoch) chat.heardEpoch = ""
        chat.heard = maxOf(chat.heard, event.optLong("seq"))
        // A turn, an undo or a summary, and a completion note written without a turn: each changes the saved history.
        if (type == "message.start" || type == "message.complete" || type == "session.updated" || type == "plugin.card") chat.changedAt = System.nanoTime()
        if (type == "message.start") chat.turnRuns = true
        // The end of a message that never started names its admission and no generation (session_authority._settle_cancelled): a running reply goes on.
        else if (type == "message.complete" && (event.has("execution_generation") || !event.has("admission_id"))) chat.turnRuns = false
        // Next-message guess: kept for the bound chat only while it belongs to the newest heard turn, or when no start was heard
        // on this binding (a viewer joined a running turn); a new start clears it. Frames without payload leave it unchanged.
        when (type) {
            "message.start" -> {
                chat.startHeard = true
                chat.startTurnId = (event.optJSONObject("payload")?.opt("turn_id") as? String)?.takeIf { it.isNotBlank() }
                chat.suggestionDismissed = false
                chat.suggestion = null
                _promptSuggestion.value = null
            }
            "prompt.suggestion" -> {
                val payload = event.optJSONObject("payload")
                val text = (payload?.opt("text") as? String)?.trim().orEmpty()
                val turnId = (payload?.opt("turn_id") as? String)?.takeIf { it.isNotBlank() }
                if (!chat.suggestionDismissed && text.isNotEmpty() && (!chat.startHeard || chat.startTurnId == null || turnId == chat.startTurnId)) {
                    chat.suggestion = NativePromptSuggestion(chat.binding.scope, chat.binding.storedSessionId, chat.binding.runtimeSessionId, text, turnId, instanceId)
                    _promptSuggestion.value = chat.suggestion
                }
            }
        }
    }
    /** The guess ends with a send, Undo, swipe or Esc; a replay of it stays hidden until the next turn's start. */
    internal fun dismissPromptSuggestion() = synchronized(cursorLock) {
        cursor?.let { it.suggestion = null; it.suggestionDismissed = true }
        _promptSuggestion.value = null
    }
    /** Where a prompt sent now can be replayed from, as a stream's last id; no request. Empty while a turn runs, or when the page read begun at [pageRead] may lack a change. */
    fun position(pageRead: Long): String = synchronized(cursorLock) {
        val chat = cursor?.takeIf { it.live() } ?: return@synchronized ""
        if (pageRead == 0L || pageRead - chat.changedAt <= 0 || chat.turnRuns || chat.heard <= 0 || chat.heardEpoch.isEmpty()) ""
        else "${chat.binding.runtimeSessionId}:${chat.heardEpoch}:${chat.heard}"
    }
    companion object {
        private val nextInstanceId = java.util.concurrent.atomic.AtomicLong()
        // Weak, so a gateway leaves with its client; answers are only routed between gateways of one account and profile.
        private val gateways: MutableSet<NativeGateway> = java.util.Collections.newSetFromMap(java.util.WeakHashMap())
        /** When a secure question was first seen, so a replay after the app returns keeps Hermes' original deadline. */
        private val secureFirstSeen = ConcurrentHashMap<String, Long>()
        /** Told when a secret question arrives and no screen is collecting events (the app is away); the app posts a notice. */
        @Volatile internal var secureAwaiting: ((Scope, String, String, Long) -> Unit)? = null
        @Volatile internal var secureWithdrawn: ((Scope, String, String) -> Unit)? = null
        /** Another gateway of this account reads [runtime]'s events right now (a screen shows its questions). */
        private fun readByPeer(self: NativeGateway, runtime: String) = runtime.isNotBlank() &&
            synchronized(gateways) { gateways.toList() }.any { it !== self && it.client.scope == self.client.scope && it.reads(runtime) }
        /**
         * S1: every chat socket this process holds open, held strongly: a client that nobody closed (a detached view dropped on a path that skipped its
         * closeNative) keeps its socket open and pinging for the life of the process, and the plugin admits only MAX_SOCKETS (8) chat sockets at once for
         * every phone. With all 8 held, every new socket is refused and every send fails until the process dies (R2C's dead Send, Q2's Hermes 22 Nov).
         */
        private val held = ConcurrentHashMap<Connection, NativeGateway>()

        /** How many chat sockets this process held open, per Hermes origin (tests count with it). */
        internal fun heldSockets(origin: String): Int = held.keys.count { it.identity.scope.origin == origin }

        /**
         * Ends this process's idle chat sockets to [origin], least recently used first, until at most [keep] are held: only a detached view's socket
         * (never the app's own client's), with no request in flight, no reader of its events and no question of Hermes open, unused for [idleMs].
         */
        internal fun endIdleSockets(origin: String, keep: Int, idleMs: Long): Int {
            val now = idleSocketNowMs()
            val mine = held.entries.filter { it.key.identity.scope.origin == origin }
            val idle = mine.filter { (socket, gateway) -> gateway.idle(socket, now, idleMs) }.sortedBy { it.key.usedAt }
            return idle.take((mine.size - keep).coerceAtLeast(0)).count { (socket, gateway) -> gateway.endIdle(socket, now, idleMs) }
        }

        /** Live, already-entitled prompts for the open conversation; values are never retained here. */
        internal fun pendingSecureRequests(scope: Scope, authorityVersion: Long? = null): List<JSONObject> {
            if (scope.session.isBlank() || authorityVersion == null) return emptyList()
            // Idle weak-registry entries must not hide a live entitled socket; output stays bounded below.
            val peers = synchronized(gateways) { gateways.filter { it.client.scope == scope.copy(session = "") && it.client.nativeAuthorityVersion() == authorityVersion } }
            return peers.asSequence().flatMap { it.secureRequests(scope).asSequence() }.take(8).toList()
        }

        /** An entitled viewer whose open requests have been replayed can say that this conversation has no open question. */
        internal fun secureLinkLive(scope: Scope, authorityVersion: Long? = null): Boolean {
            if (scope.session.isBlank() || authorityVersion == null) return false
            val peers = synchronized(gateways) { gateways.filter { it.client.scope == scope.copy(session = "") && it.client.nativeAuthorityVersion() == authorityVersion } }
            return peers.any { it.secureLinkLive(scope) }
        }
    }
    private val connectLock = Mutex()
    private val sessionLock = Mutex()
    private val lifecycle = Any()
    private val cursorLock = Any()
    private val consuming = AtomicBoolean()
    private val generation = java.util.concurrent.atomic.AtomicLong()
    private val canonicalScopes = mutableSetOf<Scope>()
    private val instanceId = nextInstanceId.incrementAndGet()
    @Volatile private var connection: Connection? = null
    private var cursor: Cursor? = null
    private val _promptSuggestion = MutableStateFlow<NativePromptSuggestion?>(null)
    internal val promptSuggestion: StateFlow<NativePromptSuggestion?> = _promptSuggestion.asStateFlow()
    init { synchronized(gateways) { gateways += this } }
    private fun connectionIdentityCurrent(mine: Connection): Boolean = client.gatewayIdentityCurrent(mine.identity) &&
        mine.stalls.link.isCurrent()
    private fun secureCurrent(mine: Connection): Boolean = connectionIdentityCurrent(mine) && mine.authorityVersion != null &&
        mine.authorityVersion == client.nativeAuthorityVersion() && mine.secureAdmission != null && mine.secureAdmission == client.nativeSecureAdmission()

    private fun secureLinkLive(scope: Scope): Boolean {
        // steer-129 part 5: only a socket someone reads lists the questions it gets, so only its empty list says Hermes has none open.
        if (!consuming.get()) return false
        val mine = connection?.takeIf { it.failure == null && it.ready.isCompleted && secureCurrent(it) } ?: return false
        return synchronized(cursorLock) {
            cursor?.let { it.secureReplayComplete && it.connection === mine && it.binding.scope == scope.copy(session = "") &&
                it.binding.storedSessionId == scope.session } == true
        }
    }

    private fun secureRequests(scope: Scope): List<JSONObject> {
        val mine = connection?.takeIf { it.failure == null && it.ready.isCompleted && secureCurrent(it) } ?: return emptyList()
        val active = synchronized(cursorLock) { cursor } ?: return emptyList()
        if (active.connection !== mine || active.binding.scope != scope.copy(session = "") || active.binding.storedSessionId != scope.session) return emptyList()
        return synchronized(mine.requestLock) {
            if (connection !== mine || mine.failure != null) return@synchronized emptyList()
            val now = System.nanoTime() / 1_000_000
            mine.serverRequests.values.filter { it.method in SECURE_SERVER_REQUESTS && it.delivered && it.socket === mine.socket && now < it.expiresAt }
                .map { request -> request.params.copy().put("id", request.id).put("stream_id", request.sessionId)
                    .put("secure_method", request.method).put("secure_connection", mine.secureConnection).put("secure_expires_ms", request.expiresAt) }
        }
    }
    private suspend fun connect(): Connection = connectLock.withLock {
        connection?.let { previous ->
            // steer-129 part 6: a socket kept through the background answers first; a silent one is ended here, and a new one admitted below.
            if (previous.kept) passKeptGate(previous)
            if (previous.failure == null && previous.ready.isCompleted && connectionIdentityCurrent(previous) &&
                (previous.canonical || !client.canonicalRequired(previous.identity))) return@withLock previous
            terminate(previous, IOException("Native connection authority changed")); previous.socket?.cancel()
        }
        require(client.auth.backend == "hermes-dashboard" && client.auth.owner.isNotBlank() && client.auth.profile.isNotBlank()) { "Verify native dashboard identity before connecting" }
        val attempt = generation.get()
        val door = client.scope.copy(session = "").key
        // A 1.2.0 plugin turns an admission away at once while its few admission workers are taken (canonical_transport.BoundedWorkers):
        // its ticket answers 503, or the socket is refused before it opens. The app's own connections at startup met that (CHAT-121: a new
        // chat failed with "Couldn't open the chat" before Hermes saw it). Nothing reaches Hermes before the socket is ready, so the
        // admission is asked again after a short pause ([admissionBusy]: never a newer plugin's "busy", which has already waited); any other
        // failure, and a refused one after the last pause, stays as it was.
        try {
            try {
                fun pauses() = admissionPauses(HermesReach.doorRefusedFor(door))
                for (pause in pauses()) {
                    try { return@withLock admit(attempt) }
                    // A door another connect marked while this one waited is not asked four times either: its next ask is one too.
                    catch (e: Exception) { if (e is CancellationException || pauses().isEmpty() || !admissionBusy(e, failedTicketMs)) throw e }
                    // S1: the plugin may be full of this app's own idle sockets; end them so the next ask gets in, in this process.
                    endIdleSockets(client.scope.origin, 0, NATIVE_SOCKET_REFUSED_IDLE_MS)
                    delay(pause)
                }
                admit(attempt)
            } catch (e: LinkChangedDuringAdmission) {
                // The phone links itself beside a start (a sign-in, a profile switch): that link landed while this admission
                // held the link it began with. The sign-in did not change, so the admission goes again on the link Hermes just
                // named. A removal (an unlinked mark) is not a link to continue on.
                if (client.stallPermit().link.unlinked) throw e
                admit(attempt)
            }
        } catch (e: Throwable) {
            // G1, L2: refused at the door (any status the sign decides, a 5xx included), or a gateway that is down (its ticket's quick 503):
            // this scope's door stays shut until a socket is taken again, and only after a ticket's 503 does a connect keep its four quick ways
            // ([HermesReach.doorRefusedFor] reads only a socket's own refusal), because a 1.2.0 plugin that is only busy at a start says the same (CHAT-121).
            if (socketRefusedAtTheDoor(e) || admissionBusy(e, failedTicketMs)) HermesReach.shutDoor(door, e)
            if (admissionUnanswered(e)) markGotNoAnswer(e)
            throw e
        }
    }
    /** How long the last admission's ticket call took when it failed (read by [connect] under connectLock, which [admit] runs under). */
    private var failedTicketMs = Long.MAX_VALUE
    /** A device link landed while this admission was in flight: the same sign-in and scope, only the link moved. */
    private class LinkChangedDuringAdmission : IllegalStateException("Native device link changed during ticket admission")
    private suspend fun admit(attempt: Long): Connection {
        failedTicketMs = Long.MAX_VALUE
        val identity = client.gatewayIdentity()
        val stalls = client.stallPermit()
        fun current(checkAdmission: Boolean = false) = attempt == generation.get() && client.gatewayIdentityCurrent(identity, checkAdmission) &&
            stalls.scope == identity.scope && stalls.link.isCurrent()
        /** The admission still belongs to the same sign-in and scope; a link the phone made for it is not a change. */
        fun currentNow() {
            if (attempt == generation.get() && client.gatewayIdentityCurrent(identity, true) && stalls.scope == identity.scope && !stalls.link.isCurrent())
                throw LinkChangedDuringAdmission()
            check(current(true)) { "Native identity changed during ticket admission" }
        }
        currentNow()
        endIdleSockets(identity.scope.origin, NATIVE_SOCKET_BUDGET - 1, NATIVE_SOCKET_IDLE_MS)
        val verifiedTicket = client.captureGatewayTicketVerification(stalls)
        val started = System.nanoTime()
        val admission = try {
            client.nativeRequest(CANONICAL_TICKET_PATH, "POST", JSONObject(), stalls)
        } catch (e: CanonicalRouteMissing) {
            currentNow()
            if (synchronized(lifecycle) { identity.scope in canonicalScopes } || client.canonicalRequired(identity)) throw e
            null
        } catch (e: Exception) {
            failedTicketMs = (System.nanoTime() - started) / 1_000_000
            throw e
        }
        currentCoroutineContext().ensureActive()
        currentNow()
        val canonical = admission != null
        val attachLimits = admission?.let(::advertisedAttachmentLimits) ?: AttachmentLimits()
        val ticket: String
        val deadline: Long
        if (admission != null) {
            if (admission.opt("ticket") !is String) throw CanonicalTicketNotJson()
            require(admission.opt("path") == CANONICAL_SOCKET_PATH && admission.opt("profile") == identity.scope.profile && admission.opt("canonical") == true) { "Canonical gateway admission did not match this profile" }
            val seconds = when (val value = admission.opt("expires_in")) { is Int -> value.toLong(); is Long -> value; else -> 0L }
            require(seconds in 1..25) { "Invalid canonical gateway admission" }
            ticket = nativeConnectionTicket(admission.opt("ticket") as String)
            deadline = started + seconds * 1_000_000_000L
            check(System.nanoTime() < deadline) { "Canonical gateway ticket expired" }
            synchronized(lifecycle) {
                currentNow()
                canonicalScopes += identity.scope
            }
        } else {
            val stock = client.nativeRequest(STOCK_TICKET_PATH, "POST", JSONObject(), stalls)
            if (stock.opt("ticket") !is String) throw CanonicalTicketNotJson()
            ticket = nativeConnectionTicket(stock.opt("ticket") as String)
            deadline = Long.MAX_VALUE
        }
        currentCoroutineContext().ensureActive()
        val mine = Connection(identity, canonical, stalls).also { it.attachLimits = attachLimits }
        synchronized(lifecycle) { currentNow(); connection = mine }
        return try {
            val path = if (canonical) CANONICAL_SOCKET_PATH else "/api/ws"
            val protocols = if (canonical) "beacon-canonical-v1, beacon-ticket.$ticket" else "hermes-gateway-v1, hermes-gateway-ticket.$ticket"
            check(!canonical || System.nanoTime() < deadline) { "Canonical gateway ticket expired" }
            val request = client.request(path, hermesTicketQuery(admission?.opt("hermes_ticket")), stalls = stalls).removeHeader("Authorization").removeHeader(HERMES_LOOPBACK_SESSION_HEADER)
                .header("Sec-WebSocket-Protocol", protocols).build()
            var upgradeAsked = System.nanoTime()
            val listener = object : WebSocketListener() {
                override fun onOpen(ws: WebSocket, response: Response) {
                    mine.socket = ws
                    val advertised = runCatching { synchronized(lifecycle) {
                        if (connection !== mine || mine.failure != null || !current(true) || canonical && System.nanoTime() >= deadline) false
                        else {
                            val send = { ws.send(json("jsonrpc" to "2.0", "id" to "capabilities-${UUID.randomUUID()}", "method" to "client.capabilities",
                                "params" to json("server_requests" to true)).toString()) }
                            if (canonical) send() else client.withLegacyCanonicalPermit(identity, send)
                        }
                    } }.getOrDefault(false)
                    if (!advertised) {
                        terminate(mine, IOException("Native connection could not advertise server-request support"))
                        ws.cancel()
                        return
                    }
                    mine.capabilitiesSent = true
                    if (!canonical) mine.ready.complete(Unit)
                }
                override fun onMessage(ws: WebSocket, text: String) {
                    if (connection !== mine || mine.failure != null) return
                    if (!runCatching { current() && (canonical || !client.canonicalRequired(identity)) }.getOrDefault(false)) { terminate(mine, IOException("Native connection identity changed")); ws.cancel(); return }
                    if (text.length > 8 * 1024 * 1024) { terminate(mine, IOException("Native frame exceeds size limit")); ws.cancel(); return }
                    val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
                    mine.heardAt = idleSocketNowMs()
                    val id = frame.optString("id")
                    val method = frame.optString("method")
                    val event = frame.optJSONObject("params")
                    if (method == "event" && event?.optString("type") == "gateway.ready") {
                        val payload = event.optJSONObject("payload")
                        val capability = payload?.opt("session_authority")
                        if (canonical && (!mine.capabilitiesSent || capability != true)) { terminate(mine, IOException("Canonical gateway did not become ready")); ws.cancel(); return }
                        if (canonical) {
                            val retained = runCatching { synchronized(lifecycle) {
                                connection === mine && mine.failure == null && current(true) && client.rememberCanonical(identity)
                            } }.getOrDefault(false)
                            if (!retained) { terminate(mine, IOException("Canonical gateway authority could not be retained")); ws.cancel(); return }
                        }
                        mine.sessionAuthority.complete(when {
                            payload == null -> null
                            !payload.has("session_authority") -> false
                            capability is Boolean -> capability
                            else -> null
                        })
                        if (canonical) mine.ready.complete(Unit)
                    }
                    if (!frame.has("method") && id.isNotBlank()) {
                        val pending = mine.pending.remove(id)
                        if (pending != null) {
                            val error = frame.optJSONObject("error")
                            val success = frame.has("result") && !frame.has("error")
                            val refusal = !frame.has("result") && error?.opt("code") is Number && error.opt("message") is String
                            if (pending.result.complete(frame) && frame.opt("jsonrpc") == "2.0" && (success || refusal))
                                pending.issuedAt?.let { gatewayAnswered(mine, it) }
                        }
                    }
                    else if (method == "approval" || method == "clarify" || method in SECURE_SERVER_REQUESTS) {
                        if (method in SECURE_SERVER_REQUESTS) {
                            frame.put("_secure_received_ms", System.nanoTime() / 1_000_000)
                            // Nothing is collecting events (the app is away): the question waits in the queue, and the person is told.
                            // steer-129 part 5: the app's own socket, kept open while its chat is on screen, gets a copy of each question; the screen's reader shows it.
                            val runtime = frame.optJSONObject("params")?.string("session_id").orEmpty()
                            if (runtime.isNotBlank() && !consuming.get() && !readByPeer(this@NativeGateway, runtime) && securePromptsAvailable(mine))
                                requestId(frame)?.let { request ->
                                    val seen = secureReceivedMs(runtime, method, request.key, frame.optLong("_secure_received_ms"))
                                    secureAwaiting?.invoke(secureStoredScope(runtime), method, request.text, seen + securePromptWindowMs(method))
                                }
                        }
                        // A prompt can precede the session.resume acknowledgement that installs its owner binding.
                        // Without an id it is a notification: JSON-RPC never answers one, and it cannot be answered.
                        // steer-129 part 5: on the app's own socket with no reader a full queue drops the question, not the socket; a reader gets it from Hermes' replay.
                        if (frame.has("id") && !mine.frames.trySend(frame).isSuccess && !(client.ownsChatConnection && !consuming.get())) {
                            terminate(mine, IOException("Native event queue overflow; reconcile history")); ws.cancel()
                        }
                    } else if (isServerRequest(frame)) {
                        prepareServerRequest(mine, frame)
                    } else {
                        if (method == "event" && event != null) hear(mine, event)
                        if (method == "event" && event?.string("type") == "message.complete")
                            frame.put("_live_completion_ms", System.currentTimeMillis())
                        retireCancelledServerRequest(mine, frame)
                        // steer-129 part 5: the app's own socket, kept open between requests, may have no reader: a full queue there drops the event, not the
                        // socket (a long reply would end it). A reader that starts later replays from its cursor (events()), and a gap reconciles.
                        if (!mine.frames.trySend(frame).isSuccess && !(client.ownsChatConnection && !consuming.get())) { terminate(mine, IOException("Native event queue overflow; reconcile history")); ws.cancel() }
                        else if (method == "event" && !frame.has("id") && frame.opt("jsonrpc") == "2.0" && event?.opt("type") is String && event.getString("type").isNotBlank())
                            gatewayAnswered(mine)
                    }
                }
                override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                    // A connection that could not open (not one that dropped later) says Hermes is out of reach right now.
                    if (response == null) client.noteReachFailure(t, mine.stalls)
                    // A socket the plugin refused before it opened (its upgrade answered, never 101): no frame of this connection reached Hermes.
                    terminate(mine, IOException("Native connection interrupted", if (canonical && response != null && !mine.capabilitiesSent)
                        NativeAdmissionRefused(response.code, t, (System.nanoTime() - upgradeAsked) / 1_000_000) else t))
                }
                override fun onClosing(ws: WebSocket, code: Int, reason: String) { terminate(mine, IOException("Native connection closed ($code)")); ws.close(code, reason) }
                override fun onClosed(ws: WebSocket, code: Int, reason: String) { terminate(mine, IOException("Native connection closed ($code)")) }
            }
            val socket = synchronized(lifecycle) {
                check(connection === mine && current(true) && (!canonical || System.nanoTime() < deadline)) { "Native identity changed during connection admission" }
                if (canonical) {
                    verifiedTicket()
                    upgradeAsked = System.nanoTime()
                    socketFactory.newWebSocket(request, listener)
                } else {
                    var opened: WebSocket? = null
                    check(client.withLegacyCanonicalPermit(identity) { opened = socketFactory.newWebSocket(request, listener); true }) { "Canonical gateway authority is required" }
                    requireNotNull(opened)
                }
            }
            mine.socket = socket
            if (connection !== mine) socket.cancel()
            try { withTimeout(15000) { mine.ready.await() } } catch (e: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); throw IOException("Native connection admission timed out", e) }
            mine.failure?.let { throw it }
            check(current(true)) { "Native identity changed during connection admission" }
            // G1: a socket for this scope is admitted, so a door that refused it is taken again ([HermesReach.doorTaken] says so once).
            HermesReach.doorTaken(client.scope.copy(session = "").key)
            mine.usedAt = idleSocketNowMs()
            held[mine] = this
            // A socket that ended while it was being registered must not stay listed.
            if (mine.failure != null) held.remove(mine)
            mine
        } catch (e: Throwable) { terminate(mine, IOException("Native connection admission ended", e)); mine.socket?.cancel(); throw e }
    }
    private fun terminate(mine: Connection, error: IOException) {
        synchronized(lifecycle) { if (connection === mine) connection = null; if (mine.failure == null) mine.failure = error }
        // Unheard from here on: a turn started elsewhere would leave the guess standing under a newer reply.
        synchronized(cursorLock) { if (cursor?.connection === mine) _promptSuggestion.value = null }
        held.remove(mine)
        mine.ready.completeExceptionally(error)
        mine.sessionAuthority.complete(null)
        mine.pending.values.forEach { it.result.completeExceptionally(unknown(error)) }; mine.pending.clear()
        // Channel closure cannot be dropped when the queue is full and wakes an idle collector.
        mine.frames.close(error)
    }
    private fun unknown(cause: Throwable) = IOException(NATIVE_OUTCOME_UNKNOWN, cause)
    suspend fun rpc(method: String, params: JSONObject): JSONObject = rpcOn(connect(), method, params)
    /** G2b: a read that refreshes by itself takes the door's just-said refusal instead of asking it again. */
    suspend fun rpcRead(method: String, params: JSONObject): JSONObject {
        HermesReach.doorJustRefused(client.scope.copy(session = "").key, NATIVE_SOCKET_REFUSED_IDLE_MS)?.let { throw it }
        return rpcOn(connect(), method, params)
    }

    /**
     * What [mine]'s Hermes says of itself. A legacy socket is open before that word: one that then says nothing, or dies first (a Hermes that is starting), is
     * an admission without an answer, as fifteen seconds of silence are on the plugin's: nothing of a request is out yet.
     */
    private suspend fun authorityOf(mine: Connection): Boolean = withTimeoutOrNull(4000) { mine.sessionAuthority.await() }
        ?: throw IOException("Native gateway readiness is unavailable").also(::markGotNoAnswer)

    /** Read this connection's protocol without attaching a conversation. */
    internal suspend fun sessionAuthority(): Boolean {
        val mine = connect()
        val authority = authorityOf(mine)
        if (connection !== mine || mine.failure != null || !connectionIdentityCurrent(mine))
            throw IOException("Native connection authority changed").also(::markGotNoAnswer)
        return authority
    }

    private suspend fun rpcOn(mine: Connection, method: String, params: JSONObject, normalizeLegacyCreateSource: Boolean = false,
        sendGuard: (() -> Unit)? = null, sendLock: Any? = null, probe: Boolean = false, replyTimeoutMs: Long = rpcTimeoutMs): JSONObject {
        // steer-129 part 7: a turn on a socket that has heard nothing for a while is checked first, as a kept one is.
        if (!probe && method in setOf("prompt.submit", "session.steer") && idleSocketNowMs() - mine.heardAt > NATIVE_TURN_CHECK_IDLE_MS) mine.kept = true
        // steer-129 part 6: a socket kept through the background answers first; one that did not is ended, and the check below refuses (never sent).
        if (mine.kept && !probe) passKeptGate(mine)
        if (connection !== mine || !connectionIdentityCurrent(mine)) {
            if (sendGuard != null) throw NativeTurnNotSent("Native connection changed before the request")
            throw IOException("Native connection changed before request")
        }
        val id = UUID.randomUUID().toString()
        val pending = PendingRpc()
        mine.pending[id] = pending
        try {
            mine.failure?.let { if (sendGuard != null) throw NativeTurnNotSent("Native connection changed before the request", it) else throw unknown(it) }
            val requestScope = client.scope
            val wireParams = params.copy().put("profile", requestScope.profile)
            var canonicalCreate = false
            if (method == "session.resume" || method == "session.create") {
                // Create and resume fields differ between Hermes authorities; wait for this socket's ready event.
                val authority = authorityOf(mine)
                if (connection !== mine || mine.failure != null || client.scope != requestScope) throw IOException("Native connection or conversation scope changed before request")
                if (method == "session.resume") {
                    wireParams.put("source", "android")
                    if (authority) {
                        if (wireParams.has("lazy") && wireParams.opt("lazy") != false)
                            throw IOException("Native authority does not offer lazy session recovery")
                        wireParams.remove("lazy")
                        wireParams.remove("eager_build")
                        wireParams.remove("close_on_disconnect")
                        wireParams.remove("inline_images")
                    } else {
                        // Keep required history, without retransmitting legacy inline photos beyond the frame cap.
                        wireParams.put("inline_images", false)
                    }
                } else if (authority) {
                    canonicalCreate = true
                    // 307: the creator's label Hermes records with the chat; the plugin's prompt section keys on "beacon". No
                    // policy reads it, and both supported Hermes authorities accept the field (gateway/session_policy.py).
                    wireParams.put("client", JSONObject().put("name", "beacon").put("version", dev.hermes.android.BuildConfig.VERSION_NAME).put("kind", "mobile"))
                    val source = wireParams.string("source")
                    if (source in THREAD_SOURCES) throw NativeThreadUnsupported()
                    if (source == "android") wireParams.remove("source")
                    if (wireParams.has("close_on_disconnect")) {
                        if (wireParams.opt("close_on_disconnect") != false) throw IOException("Native authority cannot apply this disconnect policy")
                        wireParams.remove("close_on_disconnect")
                    }
                } else if (normalizeLegacyCreateSource) {
                    wireParams.put("source", if (wireParams.string("source") == BEACON_THREAD_SOURCE) BEACON_THREAD_SOURCE else "android")
                    // The legacy contract refuses an unknown key as version skew; its create has no retry identity (apps/desktop/src/api/client.ts, LEGACY_STRIP).
                    wireParams.remove("request_id")
                }
            }
            currentCoroutineContext().ensureActive()
            val frame = json("jsonrpc" to "2.0", "id" to id, "method" to method, "params" to wireParams).toString()
            if (mine.canonical && method == "prompt.submit" && frame.toByteArray(Charsets.UTF_8).size > CANONICAL_RELAY_FRAME_BYTES)
                throw NativePromptRefused()
            sendFrame(mine, frame, pending, sendGuard, sendLock)
            // tailnet-129: a socket that hears nothing at all while a request waits (a frozen tailnet path) asks a quick probe whether Hermes can be reached.
            val askedAt = idleSocketNowMs()
            val suspicion = CoroutineScope(currentCoroutineContext()).launch {
                while (true) {
                    delay(REACH_SUSPECT_MS / 4)
                    val now = idleSocketNowMs()
                    if (now - askedAt >= REACH_SUSPECT_MS && now - mine.heardAt >= REACH_SUSPECT_MS) { client.suspectReach(mine.stalls); break }
                }
            }
            val response = try { withTimeout(replyTimeoutMs) { pending.result.await() } } catch (e: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); throw unknown(e) }
                finally { suspicion.cancel() }
            return finishRpc(method, params, response, canonicalCreate, requestScope)
        } finally { mine.pending.remove(id); mine.usedAt = idleSocketNowMs() }
    }

    /** Sends one frame as text, after the same checks as always; anything that fails after it may have left the phone is an unknown outcome. */
    private fun sendFrame(mine: Connection, frame: String, pending: PendingRpc?, sendGuard: (() -> Unit)?, sendLock: Any?) {
            val sent = synchronized(lifecycle) {
                val guardedSend = {
                    if (connection !== mine || mine.failure != null || !connectionIdentityCurrent(mine)) throw NativeTurnNotSent("Native connection changed before the request")
                    sendGuard?.invoke()
                    val send = {
                        pending?.issuedAt = System.nanoTime()
                        mine.socket?.send(frame) == true
                    }
                    try {
                        if (mine.canonical) send()
                        else {
                            var attempted = false
                            val sent = client.withLegacyCanonicalPermit(mine.identity) { attempted = true; send() }
                            if (!attempted) throw NativeTurnNotSent("Canonical gateway authority is required")
                            sent
                        }
                    } catch (e: NativeTurnNotSent) { throw e } catch (e: Exception) { throw unknown(e) }
                }
                if (sendLock == null) guardedSend() else synchronized(sendLock) { guardedSend() }
            }
            if (sent != true) throw unknown(IOException("Native connection unavailable"))
    }

    /** A socket of one file (form 4, CHAT-121 follow-up 9): what its listener has seen. */
    private class FileLink(val resumable: Boolean) {
        val ready = CompletableDeferred<Unit>()
        val answers = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
        @Volatile var socket: WebSocket? = null
        @Volatile var failure: IOException? = null
        /** The plugin's latest acknowledgment of the file's pieces: the frame's request id, the base64 it holds (PIECE_ACK). */
        @Volatile var ack: Pair<String, Long>? = null
        fun fail(error: IOException) {
            if (failure == null) failure = error
            ready.completeExceptionally(error)
            answers.values.forEach { it.completeExceptionally(error) }
        }
    }
    /** One try of a file failed on the file's own socket (it could not open or join the chat, it closed, or the plugin gave up on its pieces). */
    private class FileLinkLost(cause: Throwable, val offset: Long? = null) : IOException("The file's connection failed", cause)
    private class FileResumeMiss : IOException()

    /**
     * Sends one frame that carries a whole file ([inline]) on a socket of its own (CHAT-121 follow-up 9, the plugin's form 4), never on the chat's [mine]: the
     * chat's pongs never wait behind the file's data, and a file that cannot get through ends only its own socket. Each try opens that socket with its own
     * ticket, attaches it to the chat's session (Hermes stages a file only for a session the connection is attached to), sends the frame in pieces sized
     * and paced from the plugin's acknowledgments ([PieceSizer]), and closes it once Hermes has answered. A stalled or lost try opens a new socket and
     * continues from the acknowledged offset when the plugin kept it. After [ATTACHMENT_STALL_TRIES] tries in a row that got no further the file raises
     * [AttachmentStalled] and a queued message with it waits for the person. However it ends without Hermes' answer, the next Send of that file to the same
     * chat goes on from the last byte the plugin acknowledged ([keptFiles]) rather than from zero. [bound] fails when the chat this file is for is no longer
     * the one held: before any piece went, that ends the send as the chat's own change ([NativeTurnNotSent]); once pieces were on the way, the file may have caused it (one upload queue),
     * so it is not sent and waits for the person ([AttachmentStalled]). A chat found gone between two tries ends as [NativeTurnNotSent]: offline, the message goes by
     * itself once Hermes is back, and the file goes on from the kept part.
     */
    private suspend fun attachFile(mine: Connection, binding: NativeSessionBinding, method: String, params: JSONObject, inline: InlineFile, bound: () -> Unit): JSONObject {
        val limits = mine.attachLimits
        if (!mine.canonical || !limits.pieces) throw NativeTurnNotSent("This connection takes no file frames in pieces")
        val requestScope = client.scope
        val wire = params.copy().put("profile", requestScope.profile)
        if (inlineFrameBytes(json("jsonrpc" to "2.0", "id" to UUID.randomUUID().toString(), "method" to method, "params" to wire), inline) > limits.frameBytes)
            throw NativeTurnNotSent("The file is larger than this connection takes")
        var sizer = PieceSizer()
        var tries = 0
        var furthest = 0L  // row 215: the furthest a try of this send got; only a try that gets further starts the count of tries again
        val keptKey = keptFileKey(requestScope.session(binding.storedSessionId), method, wire, inline)
        val kept = keptKey?.let { synchronized(keptFiles) { keptFiles.remove(it) } }
        // The same id on every retry, and on that next Send: the plugin ends this file's older socket, and leaves a different file's alone.
        val requestId = kept?.requestId ?: UUID.randomUUID().toString()
        // What the plugin holds of the file, as far as the phone knows: a try goes on from it and raises it on every acknowledgment.
        val held = longArrayOf(kept?.offset ?: 0L)
        var answered = false
        try {
            while (true) {
                synchronized(lifecycle) { bound() }
                // A plugin that takes the files together gets up to its own number of slots; an older one holds every slot, so its second file waits
                // here, and goes between a stuck file's tries. Every wait inside a try has a bound ([attachFileOnce]), so a slot is never held for ever.
                try {
                    return withUploadSlot(limits.parallel) {
                        val response = attachFileOnce(mine, binding, method, wire, inline, sizer, bound, requestId, held)
                        answered = true
                        finishRpc(method, params, response, false, requestScope)
                    }
                } catch (_: FileResumeMiss) {
                    held[0] = 0L
                } catch (e: FileLinkLost) {
                    e.offset?.let { held[0] = it }
                    if ((e.offset ?: 0L) > furthest) { furthest = held[0]; tries = 0 }
                    else if (++tries >= ATTACHMENT_STALL_TRIES) throw AttachmentStalled(e)
                    else delay(2_000)  // With no network a try fails at once: a gap of a few seconds must not use up all three.
                    // The next try starts again from a small piece and grows only on its own acknowledgments (follow-up 10).
                    sizer = sizer.nextTry()
                } catch (e: NativeTurnNotSent) {
                    // The chat's own socket was lost while this file's pieces were on the way. A phone's upload is one queue, so a sudden deep drop can
                    // close it with them: the file is not sent and waits for the person, as a lost one-frame file does, so it cannot happen again by itself.
                    if (sizer.largest > 0 && runCatching { synchronized(lifecycle) { bound() } }.isFailure) throw AttachmentStalled(e)
                    throw e
                }
            }
        } finally {
            if (!answered) keepFile(keptKey, requestId, held[0])
        }
    }

    /** One try of [attachFile]: the file's socket opened, attached to the chat's session, the frame sent from [from]; Hermes' answer, or [FileLinkLost].
     *  [from] is raised to every byte the plugin acknowledges, so a send that ends without an answer still knows where it got to. */
    private suspend fun attachFileOnce(mine: Connection, binding: NativeSessionBinding, method: String, wire: JSONObject, inline: InlineFile,
        sizer: PieceSizer, bound: () -> Unit, requestId: String, from: LongArray): JSONObject {
        val total = withContext(Dispatchers.IO) { inline.encodedLength }
        val link = openFileLink(mine, requestId)
        val start = from[0].takeIf { link.resumable && it in 1L until total } ?: 0L
        var sentThrough: Long? = null
        fun held() = link.ack?.takeIf { it.first == requestId && it.second <= (sentThrough ?: 0L) }?.second ?: 0L
        var answered = false
        try {
            fun live() { synchronized(lifecycle) { bound() }; link.failure?.let { throw FileLinkLost(it) } }
            suspend fun answer(pending: CompletableDeferred<JSONObject>, timeoutMs: Long): JSONObject = try { withTimeout(timeoutMs) { pending.await() } }
                catch (e: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); throw FileLinkLost(e) }
                catch (e: IOException) { throw if (e is FileLinkLost) e else FileLinkLost(e) }
            fun ask(id: String) = CompletableDeferred<JSONObject>().also { link.answers[id] = it }
            // Attach this socket to the chat's session, as the chat's own resume does (omit_messages: no history), by the id the file's frame names:
            // the plugin closes a file socket whose two ids differ, and a compacted chat has two (row 488).
            val resume = UUID.randomUUID().toString()
            val resumeAnswer = ask(resume)
            live()
            if (link.socket?.send(json("jsonrpc" to "2.0", "id" to resume, "method" to "session.resume", "params" to json("session_id" to binding.runtimeSessionId,
                    "omit_messages" to true, "source" to "android", "profile" to client.scope.profile)).toString()) != true)
                throw FileLinkLost(IOException("The file's connection is unavailable"))
            val resumed = answer(resumeAnswer, 15_000).optJSONObject("result")?.also { openedAs(binding.storedSessionId, it) }
            if (resumed == null || runCatching { nativeSessionBinding(binding.scope, resumed) }.getOrNull() != binding)
                throw FileLinkLost(IOException("The file's connection could not join the chat"))
            val pending = ask(requestId)
            val envelope = json("jsonrpc" to "2.0", "id" to requestId, "method" to method, "params" to wire)
            // The upload's own bound: a socket that stays open (it answers pings) but shows no new acknowledgment for [attachmentSilenceMs] while the file is
            // on the way loses this try. Without it a stuck plugin would hold the one upload lock, and so every later file on this phone, for ever.
            var acknowledged = 0L
            var progressAt = System.nanoTime()
            fun acks(): Long = held().also { from[0] = maxOf(from[0], it); if (it > acknowledged) { acknowledged = it; progressAt = System.nanoTime() } }
            fun silent() { if ((System.nanoTime() - progressAt) / 1_000_000 > attachmentSilenceMs) throw FileLinkLost(IOException("The file's connection went silent")) }
            val queued = try {
                streamInlineFrame(envelope, inline, send = { piece ->
                    live()
                    val accepted = link.socket?.send(piece) == true
                    if (accepted) sentThrough = if (piece[0] == PIECE_HEAD) start else checkNotNull(sentThrough) + piece.size - 1
                    accepted
                },
                    queued = { link.socket?.queueSize() ?: 0L }, pause = { live(); silent(); delay(10) },
                    acked = ::acks, answered = { pending.isCompleted }, sizer = sizer, offset = start.takeIf { link.resumable })
            } catch (e: CancellationException) { throw e } catch (e: NativeTurnNotSent) { throw e } catch (e: FileLinkLost) { throw e }
            catch (e: IllegalArgumentException) { throw NativeTurnNotSent("The file could not be sent", e) }  // it changed while it was read
            catch (e: Exception) { throw FileLinkLost(e) }
            if (!queued && !pending.isCompleted) throw FileLinkLost(link.failure ?: IOException("The file's connection refused a piece"))
            // The answer's wait starts once the plugin holds the whole file (or it answered first: "busy" at the header, "stalled").
            val response = answer(pending, rpcTimeoutMs)
            if (attachmentStalled(response)) {
                val retained = when (val value = response.optJSONObject("error")?.optJSONObject("data")?.opt("held")) {
                    is Int -> value.toLong()
                    is Long -> value
                    else -> null
                }
                if (start > 0 && retained == 0L && sentThrough == start) throw FileResumeMiss()
                val retryOffset = minOf(maxOf(start, held()), (retained ?: 0L).coerceIn(0L, total))
                throw FileLinkLost(ApiFailure(408, ATTACHMENT_STALLED, plugin = true), retryOffset)
            }
            answered = true
            return response
        } catch (e: FileLinkLost) {
            val retryOffset = if (!link.resumable) 0L else e.offset ?: sentThrough?.let { maxOf(start, held()) }
            throw FileLinkLost(e.cause ?: e, retryOffset)
        } finally {
            if (answered) link.socket?.close(1000, null) else link.socket?.cancel()
        }
    }

    /** Opens a socket of one file ([attachFile]): its own ticket ({"purpose": "file"}, and its request id on a plugin that takes files together), the
     *  chat's device and profile; a failure is [FileLinkLost]. */
    private suspend fun openFileLink(mine: Connection, requestId: String): FileLink {
        if (!connectionIdentityCurrent(mine)) throw NativeTurnNotSent("Native connection changed before the request")
        val verifiedTicket = client.captureGatewayTicketVerification(mine.stalls)
        val started = System.nanoTime()
        val ticketBody = json("purpose" to "file").apply { if (mine.attachLimits.parallel > 1) put("request_id", requestId) }
        val admission = try { client.nativeRequest(CANONICAL_TICKET_PATH, "POST", ticketBody, mine.stalls) }
            catch (e: CancellationException) { throw e } catch (e: Exception) { throw FileLinkLost(e) }
        currentCoroutineContext().ensureActive()
        if (!connectionIdentityCurrent(mine)) throw NativeTurnNotSent("Native connection changed before the request")
        val seconds = when (val value = admission.opt("expires_in")) { is Int -> value.toLong(); is Long -> value; else -> 0L }
        val ticket = (admission.opt("ticket") as? String)?.let { runCatching { nativeConnectionTicket(it) }.getOrNull() }
        if (ticket == null || seconds !in 1..25 || admission.opt("path") != CANONICAL_SOCKET_PATH || admission.opt("profile") != mine.identity.scope.profile ||
            admission.opt("canonical") != true || admission.opt("purpose") != "file") throw FileLinkLost(IOException("Invalid file connection admission"))
        val request = client.request(CANONICAL_SOCKET_PATH, hermesTicketQuery(admission.opt("hermes_ticket")), stalls = mine.stalls).removeHeader("Authorization").removeHeader(HERMES_LOOPBACK_SESSION_HEADER)
            .header("Sec-WebSocket-Protocol", "beacon-canonical-v1, beacon-ticket.$ticket").build()
        if (!connectionIdentityCurrent(mine)) throw NativeTurnNotSent("Native device changed before the request")
        if (System.nanoTime() >= started + seconds * 1_000_000_000L) throw FileLinkLost(IOException("File connection ticket expired"))
        verifiedTicket()
        val link = FileLink(ticketBody.has("request_id") && admission.opt("attach_resume") == true &&
            admission.opt("attach_pieces") == ATTACHMENT_PIECES_FORM)
        link.socket = socketFactory.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                link.socket = ws
                // It answers none of Hermes' questions (the chat's socket does), and the plugin sends it none.
                ws.send(json("jsonrpc" to "2.0", "id" to "capabilities-${UUID.randomUUID()}", "method" to "client.capabilities",
                    "params" to json("server_requests" to false)).toString())
            }
            override fun onMessage(ws: WebSocket, bytes: ByteString) { pieceAcknowledgment(bytes)?.let { link.ack = it } }
            override fun onMessage(ws: WebSocket, text: String) {
                val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
                val event = frame.optJSONObject("params")
                if (frame.optString("method") == "event" && event?.optString("type") == "gateway.ready") {
                    if (event.optJSONObject("payload")?.opt("session_authority") == true) link.ready.complete(Unit)
                    else { link.fail(IOException("Canonical gateway did not become ready")); ws.cancel() }
                } else if (!frame.has("method")) frame.optString("id").takeIf(String::isNotBlank)?.let { link.answers.remove(it)?.complete(frame) }
            }
            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) { link.fail(IOException("The file's connection failed", t)) }
            override fun onClosing(ws: WebSocket, code: Int, reason: String) { link.fail(IOException("The file's connection closed ($code)")); ws.close(code, reason) }
            override fun onClosed(ws: WebSocket, code: Int, reason: String) { link.fail(IOException("The file's connection closed ($code)")) }
        })
        try { withTimeout(15_000) { link.ready.await() } }
        catch (e: TimeoutCancellationException) { link.socket?.cancel(); currentCoroutineContext().ensureActive(); throw FileLinkLost(e) }
        catch (e: CancellationException) { link.socket?.cancel(); throw e }  // the send was cancelled while the socket opened (a timeout is a CancellationException: its catch is first)
        catch (e: IOException) { link.socket?.cancel(); throw FileLinkLost(e) }
        return link
    }

    private fun finishRpc(method: String, params: JSONObject, response: JSONObject, canonicalCreate: Boolean, requestScope: Scope): JSONObject {
            response.optJSONObject("error")?.let {
                // 4001: Hermes no longer holds this runtime (reaped or evicted). Nothing may keep addressing it; the next use resumes the stored conversation.
                if (method !in setOf("session.activate", "session.resume") && it.optInt("code", 500) == 4001 && it.optString("message") == "session not found") forget(params.string("session_id"))
                // The plugin's own refusal of a frame it relays (a file frame it cannot take now: "busy") says so in its data. CHATQA-121 follow-up 5:
                // Hermes' refusal that names a field (admission_conflict on request_id) keeps it; such a refusal is Hermes', never the plugin's.
                val data = it.optJSONObject("data")
                val field = data?.optString("field").orEmpty()
                if (method == "prompt.submit" && params.has("submission_id") && data?.opt("admitted") == false)
                    throw NativePromptRefused(ApiFailure(it.optInt("code", 500), it.optString("message")))
                throw if (field.isBlank()) ApiFailure(it.optInt("code", 500), it.optString("message", "Native operation failed"), plugin = data?.optString("source") == "beacon",
                    data = data ?: it.takeIf { error -> error.has("revision") || error.has("execution_generation") })
                    else NativeRefusal(it.optInt("code", 500), it.optString("message", "Native operation failed"), field)
            }
            val output = response.optJSONObject("result") ?: JSONObject().put("value", response.opt("result"))
            if (method == "session.resume") openedAs(params.string("session_id"), output)
            if (canonicalCreate) {
                try {
                    require(output.opt("session_id") is String && output.opt("stored_session_id") is String) { "Canonical create returned invalid identities" }
                    val binding = nativeSessionBinding(requestScope, output)
                    require(binding.runtimeSessionId == binding.storedSessionId) { "Canonical create returned conflicting identities" }
                    output.optJSONObject("info")?.let { info ->
                        if (info.has("profile_name") && !info.isNull("profile_name"))
                            require(info.opt("profile_name") is String && info.opt("profile_name") == requestScope.profile) { "Canonical create returned a different profile" }
                    }
                } catch (e: IllegalArgumentException) {
                    throw unknown(e)
                }
            }
            return output
    }

    /** Stage visual evidence and submit on one socket; a legacy file reference never uses the shared image queue. */
    suspend fun voiceSubmit(binding: NativeSessionBinding, params: JSONObject, jpeg: String?, legacyJobCapacity: Boolean,
        sendLock: Any, callOwned: () -> Boolean, markAttempt: () -> Boolean, permitted: () -> Boolean): JSONObject {
        val mine = connect()
        fun bound(): Boolean = binding.scope == client.scope && synchronized(cursorLock) {
            cursor?.let { it.binding == binding && it.connection === mine && it.live() } == true
        }
        if (!bound()) return JSONObject().put("status", "not_sent").put("reason", "gateway_unconfirmed")
        val authority = withTimeoutOrNull(4000) { mine.sessionAuthority.await() }
            ?: return JSONObject().put("status", "not_sent").put("reason", "gateway_unconfirmed")
        if (!bound()) return JSONObject().put("status", "not_sent").put("reason", "gateway_unconfirmed")
        if (!authority && !legacyJobCapacity) return JSONObject().put("status", "not_sent").put("reason", "job_capacity")
        val request = params.copy()
        if (!authority) {
            // The legacy prompt contract forbids canonical admission identities.
            request.remove("submission_id")
            request.remove("input_id")
        }
        var visual = "none"
        var stageRefusal = "gateway_unconfirmed"
        fun guardStage() {
            if (!callOwned()) { stageRefusal = "call_ended"; throw NativeTurnNotSent("Call ended before native staging") }
            if (!bound()) throw NativeTurnNotSent("Native conversation changed before staging")
            if (!permitted()) { stageRefusal = "visual_unavailable"; throw NativeTurnNotSent("Visual permission changed before staging") }
            if (!callOwned()) { stageRefusal = "call_ended"; throw NativeTurnNotSent("Call ended before native staging") }
            if (!bound()) throw NativeTurnNotSent("Native conversation changed before staging")
        }
        if (jpeg != null && permitted()) {
            try {
                if (authority) {
                    val staged = rpcOn(mine, "image.attach_bytes", json("session_id" to binding.runtimeSessionId,
                        "content_base64" to jpeg, "filename" to "voice-frame.jpg"), sendGuard = ::guardStage, sendLock = sendLock)
                    require(staged.optBoolean("attached") && staged.string("path").isNotBlank() && staged.string("mime") == "image/jpeg") { "Native image staging was not confirmed" }
                    if (permitted() && bound()) {
                        request.put("attachments", JSONArray().put(json("path" to staged.string("path"), "mime" to "image/jpeg")))
                        visual = "image"
                    } else visual = "unavailable"
                } else {
                    val staged = rpcOn(mine, "file.attach", json("session_id" to binding.runtimeSessionId,
                        "data_url" to "data:image/jpeg;base64,$jpeg", "name" to "voice-frame.jpg"), sendGuard = ::guardStage, sendLock = sendLock)
                    val ref = staged.string("ref_text")
                    require(staged.optBoolean("attached") && ref.startsWith("@file:") && ref.length <= 2048 && ref.none { it == '\n' || it == '\r' || it == '\u0000' }) { "Native file staging was not confirmed" }
                    if (permitted() && bound()) {
                        request.put("text", request.getString("text") + "\n" + ref)
                        visual = "file_reference"
                    } else visual = "unavailable"
                }
            } catch (e: NativeTurnNotSent) {
                if (stageRefusal != "visual_unavailable") return JSONObject().put("status", "not_sent").put("reason", stageRefusal)
                visual = "unavailable"
            } catch (e: ApiFailure) {
                visual = "unavailable"
            }
        } else if (jpeg != null) visual = "unavailable"
        if (!bound()) return JSONObject().put("status", "not_sent").put("reason", "gateway_unconfirmed")
        if (visual == "unavailable") request.put("text", request.getString("text") + "\n[The current shared image could not be attached.]")
        var notSentReason = "gateway_unconfirmed"
        var pictureRevoked = false
        fun submitGuard(checkVisual: Boolean) {
            if (!callOwned()) { notSentReason = "call_ended"; throw NativeTurnNotSent("Call ended before native submission") }
            if (checkVisual && !permitted()) { pictureRevoked = true; throw NativeTurnNotSent("Visual permission changed before native submission") }
            if (!bound() || !markAttempt()) throw NativeTurnNotSent("Native conversation changed before submission")
        }
        suspend fun submitPrompt(checkVisual: Boolean): JSONObject = try {
            rpcOn(mine, "prompt.submit", request, sendGuard = { submitGuard(checkVisual) }, sendLock = sendLock)
        } catch (e: NativeTurnNotSent) {
            if (!pictureRevoked) throw e
            // Permission ended before the picture reached the socket: the words go once, without it.
            pictureRevoked = false
            visual = "unavailable"
            val clean = request.copy().apply {
                remove("attachments")
                put("text", params.getString("text") + "\n[The current shared image could not be attached.]")
            }
            rpcOn(mine, "prompt.submit", clean, sendGuard = { submitGuard(false) }, sendLock = sendLock)
        }
        val result = try {
            submitPrompt(visual == "image" || visual == "file_reference")
        } catch (e: NativeTurnNotSent) {
            return JSONObject().put("status", "not_sent").put("reason", notSentReason)
        } catch (e: ApiFailure) {
            // The legacy dispatcher emits this specific extra-field refusal before invoking the handler.
            if (!authority && e.status == 4000 && e.message.orEmpty().startsWith("invalid params for prompt.submit: "))
                return JSONObject().put("status", "not_sent").put("reason", "native_invalid_params")
            throw e
        }
        if (result.optString("status") !in setOf("streaming", "queued", "steered", "redirected", "started", "terminal", "unknown"))
            throw IOException("Native prompt admission was not confirmed")
        return result.put("voice_visual", visual).put("voice_authority", authority)
    }

    /** The live connection of this gateway that received [requestId] for its bound conversation, if any. */
    private fun openServerRequest(method: String, requestId: String, sessionId: String, secureConnection: String = "", wireId: Any? = null): Triple<NativeGateway, Connection, NativeServerRequest>? {
        val mine = connection?.takeIf { it.failure == null && it.ready.isCompleted } ?: return null
        if (method in SECURE_SERVER_REQUESTS && (secureConnection.isBlank() || secureConnection != mine.secureConnection || !secureCurrent(mine))) return null
        val binding = synchronized(cursorLock) { cursor?.binding }
        if (binding == null || binding.scope != client.scope || binding.runtimeSessionId != sessionId) return null
        val open = synchronized(mine.requestLock) {
            mine.serverRequests.values.filter { request ->
                request.method == method && request.sessionId == sessionId &&
                    (wireId == null || request.id == wireId) &&
                    (method !in SECURE_SERVER_REQUESTS || System.nanoTime() / 1_000_000 < request.expiresAt) &&
                    (if (method == "approval") request.params.string("request_id") == requestId else request.idText == requestId)
            }.singleOrNull()
        } ?: return null
        return Triple(this, mine, open)
    }

    /** A new, attached socket may answer a still-open ordinary request from Hermes' own snapshot. */
    internal fun answerReplayedPrompt(lease: NativeTurnLease, frame: JSONObject, method: String, id: String, payload: JSONObject): JSONObject {
        require(method in setOf("approval", "clarify") && frame.string("method") == method)
        val mine = lease.connectionToken as? Connection ?: throw NativeRequestEnded()
        val runtime = lease.binding.runtimeSessionId
        val params = frame.optJSONObject("params") ?: throw NativeRequestEnded()
        require(lease.gateway === this && params.string("session_id") == runtime &&
            (if (method == "approval") params.string("request_id") else frame.string("id")) == id)
        synchronized(lifecycle) {
            if (mine !== connection || mine.failure != null || synchronized(cursorLock) { cursor !== lease.cursorToken }) throw NativeRequestEnded()
            prepareServerRequest(mine, frame.copy().put("jsonrpc", "2.0")) ?: throw NativeRequestEnded()
        }
        return answerServerRequest(method, id, runtime, payload.copy().put("_wire_id", frame.get("id")))
    }

    // Adapted from Hermes Relay's GatewayChatClient request lifecycle; Beacon keeps its existing native session cursor.
    internal fun answerServerRequest(method: String, requestId: String, sessionId: String, payload: JSONObject): JSONObject {
        // A chat action answers from its own detached client, but the request stays owned by the stream connection that received it.
        val peers = synchronized(gateways) { gateways.filter { it !== this && it.client.scope == client.scope } }
        val wireId = if (method in setOf("approval", "clarify")) payload.opt("_wire_id") else null
        val (owner, mine, open) = (listOf(this) + peers).firstNotNullOfOrNull { it.openServerRequest(method, requestId, sessionId, payload.optString("secure_connection"), wireId) }
            ?: throw NativeRequestEnded()
        val result = when (method) {
            "approval" -> {
                val choice = payload.string("choice")
                val offered = open.params.optJSONArray("choices")?.let { choices -> (0 until choices.length()).map { choices.optString(it) } }.orEmpty()
                if (choice !in offered.ifEmpty { listOf("deny") }) throw IOException("Approval choice was not offered by Hermes")
                JSONObject().put("choice", choice).apply {
                    if (payload.has("all")) {
                        if (payload.opt("all") !is Boolean) throw IOException("Invalid approval response")
                        put("all", payload.getBoolean("all"))
                    }
                }
            }
            "clarify" -> {
                val questions = open.params.optJSONArray("questions") ?: throw IOException("Invalid clarify request")
                val qids = (0 until questions.length()).map { questions.getJSONObject(it).getString("qid") }
                val answers = payload.optJSONObject("answers")?.copy() ?: run {
                    if (qids.size != 1 || !payload.has("response") || payload.opt("response") !is String) throw IOException("Answer every clarification question before continuing")
                    JSONObject().put(qids.single(), payload.getString("response"))
                }
                val answerIds = answers.keys().asSequence().toSet()
                if (answerIds != qids.toSet() || answerIds.size != qids.size || qids.any { answers.opt(it) !is String && answers.opt(it) != JSONObject.NULL }) {
                    throw IOException("Answer every clarification question before continuing")
                }
                JSONObject().put("answers", answers).put("outcome", "submitted")
            }
            in SECURE_SERVER_REQUESTS -> {
                if (payload.keys().asSequence().toSet() != setOf("value", "secure_connection")) throw IOException("Invalid secure response")
                val value = payload.opt("value") as? String ?: throw IOException("Invalid secure response")
                if (value.length > 8192) throw IOException("Invalid secure response")
                if (method == "vault.save_login" && value.isNotEmpty()) {
                    val login = try { JSONObject(value) } catch (_: Exception) { throw IOException("Invalid secure response") }
                    if (login.keys().asSequence().toSet() != setOf("identifier", "password") ||
                        login.opt("identifier") !is String || login.opt("password") !is String ||
                        login.optString("identifier").isBlank() || login.optString("password").isBlank()) throw IOException("Invalid secure response")
                }
                JSONObject().put("value", value)
            }
            else -> throw IOException("Not available on the phone")
        }
        synchronized(mine.requestLock) {
            if (mine.serverRequests[open.idKey] !== open || owner.connection !== mine || mine.failure != null || open.socket !== mine.socket ||
                method in SECURE_SERVER_REQUESTS && (System.nanoTime() / 1_000_000 >= open.expiresAt || !owner.secureCurrent(mine))) {
                throw IOException("Native server request is no longer active")
            }
            val response = JSONObject().put("jsonrpc", "2.0").put("id", open.id).put("result", result)
            val sent = if (method in SECURE_SERVER_REQUESTS) runCatching { owner.client.enqueueSecureResponse(mine.secureAdmission) { open.socket.send(response.toString()) } }.getOrDefault(false)
                else open.socket.send(response.toString())
            if (!sent) {
                if (method in SECURE_SERVER_REQUESTS) retireServerRequestLocked(mine, open)
                throw IOException("Native server request response could not be sent")
            }
            retireServerRequestLocked(mine, open)
        }
        return JSONObject().put("ok", true)
    }

    /** A JSON-RPC request needs an id; a method-only frame (for example `message.complete`) is an event notification. */
    private fun isServerRequest(frame: JSONObject) = frame.has("id") && frame.has("method") && frame.optString("method") != "event"

    private fun requestId(frame: JSONObject): ParsedNativeRequestId? {
        if (!frame.has("id")) return null
        return when (val id = frame.opt("id")) {
            is String -> id.takeIf(String::isNotBlank)?.let { ParsedNativeRequestId("s:$it", it) }
            is Number -> id.toString().takeIf(String::isNotBlank)?.let { ParsedNativeRequestId("n:$it", it) }
            else -> null
        }
    }

    /**
     * Hermes sends these questions only to a viewer that said it can answer them (client.capabilities server_requests), so no plugin has to
     * vouch for them. The phone still refuses to take a secret over plain http, except to this device.
     */
    private fun securePromptsAvailable(mine: Connection): Boolean {
        val origin = runCatching { java.net.URI(client.scope.origin) }.getOrNull() ?: return false
        val host = origin.host ?: return false
        return origin.userInfo == null && (origin.scheme == "https" || origin.scheme == "http" &&
            (host.equals("localhost", true) || host in setOf("127.0.0.1", "::1", "[::1]"))) && connection === mine && mine.failure == null && secureCurrent(mine)
    }

    /** The first time this question was seen, so a replay keeps Hermes' deadline instead of starting a new window. */
    private fun secureReceivedMs(sessionId: String, method: String, idKey: String, received: Long): Long {
        if (secureFirstSeen.size > 256) secureFirstSeen.entries.removeIf { received - it.value > 600_000 }
        return secureFirstSeen.getOrPut("${client.scope.key}\u0000$sessionId\u0000$method\u0000$idKey") { received }
    }

    /** Only the fields needed for the protected form leave the socket reader. */
    private fun secureRequestParams(method: String, params: JSONObject): JSONObject? {
        fun text(key: String, limit: Int, required: Boolean = true): String? {
            val value = params.opt(key)
            if (value == null || value == JSONObject.NULL) return if (required) null else ""
            return (value as? String)?.takeIf { it.length <= limit && (!required || it.isNotBlank()) && it.none(Char::isISOControl) }
        }
        val session = text("session_id", 256) ?: return null
        val clean = JSONObject().put("session_id", session)
        when (method) {
            "vault.save_login" -> {
                val origin = text("origin", 2048) ?: return null
                val uri = runCatching { java.net.URI(origin) }.getOrNull() ?: return null
                uri.host ?: return null
                if (uri.scheme != "https" || uri.userInfo != null ||
                    uri.rawQuery != null || uri.rawFragment != null || uri.rawPath !in setOf("", "/")) return null
                text("site", 255) ?: return null
                clean.put("origin", origin)
            }
            "vault.code" -> {
                val site = text("site", 255) ?: return null
                val uri = runCatching { java.net.URI("https://$site") }.getOrNull() ?: return null
                if (uri.host.isNullOrBlank() || uri.userInfo != null || uri.rawPath != "" || uri.rawQuery != null || uri.rawFragment != null) return null
                text("hint", 240, false) ?: return null
                clean.put("site", site)
            }
            "vault.unlock_prompt" -> {
                val backend = text("backend", 64)?.takeIf { it.matches(Regex("[A-Za-z0-9_.-]+")) } ?: return null
                clean.put("backend", backend).put("display_name", text("display_name", 120) ?: return null)
            }
            "secret" -> {
                val variable = text("env_var", 128)?.takeIf { it.matches(Regex("[A-Za-z_][A-Za-z0-9_]*")) } ?: return null
                text("prompt", 240) ?: return null
                clean.put("env_var", variable)
            }
            else -> return null
        }
        return clean
    }

    /**
     * What the phone cannot show is refused with 4404 or -32601: from Hermes v1.1.0 on (gateway/session_server_requests.py) these two leave the question
     * open for the chat's other windows, and end it at once when nobody else has it. Any other code ends it for everyone.
     */
    private fun prepareServerRequest(mine: Connection, frame: JSONObject): NativeServerRequest? {
        val method = frame.optString("method")
        val id = frame.opt("id") ?: JSONObject.NULL
        val idParts = requestId(frame)
        if (idParts == null) {
            val responseId = when (id) { is String, is Number -> id; else -> JSONObject.NULL }
            serverRequestError(mine, responseId, -32600, "Invalid request id")
            return null
        }
        if (frame.optString("jsonrpc") != "2.0") {
            serverRequestError(mine, id, -32600, "Invalid JSON-RPC request")
            return null
        }
        if (method in WINDOW_SERVER_REQUESTS) {
            serverRequestError(mine, id, 4404, "This request is not shown on the phone")
            return null
        }
        if (method != "approval" && method != "clarify" && method !in SECURE_SERVER_REQUESTS) {
            serverRequestError(mine, id, -32601, "Not available on the phone")
            return null
        }
        val params = frame.optJSONObject("params")
        if (params == null) {
            serverRequestError(mine, id, -32602, "Invalid request parameters")
            return null
        }
        val sessionId = params.string("session_id")
        val binding = synchronized(cursorLock) { cursor?.binding }
        if (sessionId.isBlank() || binding == null || binding.scope != client.scope || binding.runtimeSessionId != sessionId) {
            serverRequestError(mine, id, -32601, "Request is not owned by this conversation")
            return null
        }
        val secure = method in SECURE_SERVER_REQUESTS
        if (secure && (idParts.text.length > 160 || !idParts.text.matches(Regex("[A-Za-z0-9_.:-]+")))) {
            serverRequestError(mine, id, -32600, "Invalid request id")
            return null
        }
        val safeParams = if (secure) secureRequestParams(method, params) else params
        if (safeParams == null) {
            if (secure) synchronized(mine.requestLock) { rememberRetiredRequestLocked(mine, NativeRequestIdentity(idParts.key, method, sessionId)) }
            serverRequestError(mine, id, -32601, "Invalid secure request")
            return null
        }
        if (method == "approval" && params.string("request_id").isBlank()) {
            serverRequestError(mine, id, -32602, "Invalid approval request")
            return null
        }
        if (method == "clarify") {
            val questions = params.optJSONArray("questions")
            val qids = questions?.let { rows -> (0 until rows.length()).mapNotNull { rows.optJSONObject(it)?.string("qid")?.takeIf(String::isNotBlank) } }.orEmpty()
            val valid = questions != null && questions.length() in 1..5 && qids.size == questions.length() && qids.distinct().size == qids.size &&
                (0 until questions.length()).all { questions.optJSONObject(it)?.string("question")?.isNotBlank() == true }
            if (!valid) {
                serverRequestError(mine, id, -32602, "Invalid clarify request")
                return null
            }
        }
        val identity = NativeRequestIdentity(idParts.key, method, sessionId)
        val now = System.nanoTime() / 1_000_000
        val window = securePromptWindowMs(method)
        var expiresAt = if (secure) secureReceivedMs(sessionId, method, idParts.key, frame.optLong("_secure_received_ms", now)) + window else Long.MAX_VALUE
        if (secure && params.has("expires_at_ms")) {
            val raw = params.opt("expires_at_ms")
            if (raw !is Number || !raw.toDouble().isFinite() || raw.toDouble() != raw.toLong().toDouble() || raw.toLong() <= 0) {
                synchronized(mine.requestLock) { rememberRetiredRequestLocked(mine, identity) }
                serverRequestError(mine, id, -32601, "Invalid secure request")
                return null
            }
            val remaining = raw.toLong() - System.currentTimeMillis()
            expiresAt = minOf(expiresAt, now + remaining.coerceIn(0, window))
        }
        if (secure && expiresAt <= now) {
            synchronized(mine.requestLock) { rememberRetiredRequestLocked(mine, identity) }
            serverRequestError(mine, id, -32000, "Secure request expired")
            return null
        }
        var failure: Pair<Int, String>? = null
        val open = synchronized(mine.requestLock) {
            mine.serverRequests.values.filter { it.method in SECURE_SERVER_REQUESTS && now >= it.expiresAt }.toList().forEach { retireServerRequestLocked(mine, it) }
            if (identity in mine.retiredServerRequests) return null
            val previous = mine.serverRequests[idParts.key]
            when {
                secure && previous == null && idParts.key in mine.secureIds -> return null
                secure && previous == null && (mine.secureExhausted || mine.secureIds.size >= 256) -> {
                    mine.secureExhausted = true
                    failure = -32601 to "Secure request capacity reached"
                    null
                }
                previous != null && (previous.method != method || previous.sessionId != sessionId) -> {
                    failure = -32602 to "Request identity changed"
                    null
                }
                // A replayed request keeps its identity and takes the latest parameters.
                previous != null && secure && previous.params.toString() != safeParams.toString() -> {
                    failure = -32602 to "Request identity changed"
                    null
                }
                previous != null -> previous.also { if (!secure) it.params = safeParams.copy() }
                mine.serverRequests.size >= 64 -> {
                    failure = -32601 to "Too many open requests"
                    null
                }
                else -> NativeServerRequest(id, idParts.text, idParts.key, method, sessionId, safeParams.copy(), mine.socket!!, expiresAt)
                    .also { if (secure) mine.secureIds.add(idParts.key); mine.serverRequests[idParts.key] = it }
            }
        }
        failure?.let { serverRequestError(mine, id, it.first, it.second) }
        return open
    }

    private fun secureStoredScope(runtime: String): Scope = synchronized(cursorLock) {
        cursor?.binding?.takeIf { it.runtimeSessionId == runtime }?.let { it.scope.session(it.storedSessionId) } ?: client.scope.session(runtime)
    }

    private fun retireCancelledServerRequest(mine: Connection, frame: JSONObject) {
        val params = frame.optJSONObject("params") ?: return
        if (params.string("type", frame.optString("method")) != "request.cancel") return
        val payload = params.optJSONObject("payload") ?: params
        val idParts = requestId(json("id" to payload.opt("id"))) ?: return
        val method = payload.string("method")
        val sessionId = params.string("session_id").ifBlank { payload.string("session_id") }
        if (method.isBlank() || sessionId.isBlank()) return
        synchronized(mine.requestLock) {
            val identity = NativeRequestIdentity(idParts.key, method, sessionId)
            mine.serverRequests[idParts.key]?.takeIf { it.method == method && it.sessionId == sessionId }?.let { mine.serverRequests.remove(idParts.key) }
            rememberRetiredRequestLocked(mine, identity)
        }
        if (method in SECURE_SERVER_REQUESTS && securePromptsAvailable(mine)) secureWithdrawn?.invoke(secureStoredScope(sessionId), method, idParts.text)
    }

    private fun retireServerRequestLocked(mine: Connection, request: NativeServerRequest) {
        if (mine.serverRequests[request.idKey] === request) mine.serverRequests.remove(request.idKey)
        rememberRetiredRequestLocked(mine, request.identity)
    }

    private fun rememberRetiredRequestLocked(mine: Connection, identity: NativeRequestIdentity) {
        if (identity.method in SECURE_SERVER_REQUESTS && identity.idKey !in mine.secureIds) {
            if (mine.secureIds.size >= 256) mine.secureExhausted = true else mine.secureIds.add(identity.idKey)
        }
        mine.retiredServerRequests += identity
        if (mine.retiredServerRequests.size > 256) mine.retiredServerRequests.remove(mine.retiredServerRequests.first())
    }

    private fun serverRequestError(mine: Connection, id: Any, code: Int, message: String) {
        if (connection !== mine || mine.failure != null) return
        val response = JSONObject().put("jsonrpc", "2.0").put("id", id)
            .put("error", JSONObject().put("code", code).put("message", message))
        if (mine.socket?.send(response.toString()) != true) terminate(mine, IOException("Native server request error could not be sent"))
    }

    private var sessionState = JSONObject()
    /**
     * steer-129 parts 5-6 / REVIEW-DELTA7-129 SHOULD 3 / REVIEW-DELTA8-129 S1: the chat this socket is kept open for: its own model's chat on screen, or the one
     * it keeps through its grace after the app went away. It belongs to this connection's client, so one view model (the activity's, or the assist overlay's)
     * never speaks for the other's socket, and another model's chat in front never ends this one's grace.
     */
    @Volatile private var keptChat: Scope? = null
    private fun Cursor.live() = connection != null && connection === this@NativeGateway.connection && connection.failure == null && connection.ready.isCompleted
    internal fun hasLiveBinding(stored: String) = synchronized(cursorLock) {
        cursor?.let { it.live() && it.binding.scope == client.scope && it.binding.storedSessionId == stored } == true
    }
    /** steer-129 part 5: a reader follows this socket's events (a reply's stream), or it is connecting: closing it now would cut that off. */
    internal fun inUse() = consuming.get() || connectLock.isLocked
    /**
     * steer-129 part 6: the app goes to the background with this socket open. Android may freeze the app meanwhile, and a socket can go half-open
     * (a network change): its next request first passes [passKeptGate], so nothing waits on a dead socket and no turn request is left in doubt.
     */
    internal fun markKept() { connection?.kept = true }
    /** The chat its model shows or keeps, or null; only the model that owns this chat client sets it ([BeaconClient.ownsChatConnection]). */
    internal fun keepChat(chat: Scope?) { keptChat = chat }
    /** steer-129 part 6: the app is back: its kept socket is checked now, while the screen paints, instead of at its first request. */
    internal suspend fun checkKept() { connection?.takeIf { it.kept }?.let { passKeptGate(it) } }
    internal fun typingCheck(): (() -> Unit)? {
        val mine = connection?.takeIf { !it.kept && it.failure == null && it.ready.isCompleted } ?: return null
        val now = idleSocketNowMs()
        if (now - maxOf(mine.heardAt, mine.typedAt) < NATIVE_TYPING_CHECK_MS) return null
        mine.typedAt = now
        return {
            try {
                // Not a request, so Send still finds the socket quiet.
                val frame = json("jsonrpc" to "2.0", "id" to UUID.randomUUID().toString(), "method" to "ping",
                    "params" to json("profile" to client.scope.profile)).toString()
                sendFrame(mine, frame, null, null, null)
            } catch (_: Exception) {}
        }
    }
    private val keptGate = Mutex()
    /** One quick request on a kept socket ([NATIVE_KEPT_CHECK_MS]); one that does not answer is ended before anything else is sent on it. */
    private suspend fun passKeptGate(mine: Connection) = keptGate.withLock {
        if (!mine.kept) return@withLock
        // Hermes' own liveness probe. A canonical socket answers it from AuthorityConnection.ping (gateway/session_controls.py:540-544), which refuses
        // any non-empty params with 4001 invalid_params, and rpcOn always adds the profile, so the probe's answer is normally that refusal: a refusal
        // is proof of life (the frame was served and answered), and it must keep counting as one.
        val answered = try { withTimeoutOrNull(NATIVE_KEPT_CHECK_MS) { rpcOn(mine, "ping", JSONObject(), probe = true) } != null }
            catch (e: ApiFailure) { true } catch (e: Exception) { if (e is CancellationException) throw e; false }
        mine.kept = false
        if (!answered) { terminate(mine, IOException("The connection kept while the app was away did not answer")); mine.socket?.cancel() }
    }
    /** steer-129 part 5: nothing waits on this gateway's socket (no turn request, no reply, no question from Hermes), so binding it to another chat cuts nothing off. */
    internal fun quiet(): Boolean = connection?.let { mine -> mine.busy.get() == 0 && mine.pending.isEmpty() && synchronized(mine.requestLock) { mine.serverRequests.isEmpty() } } ?: true
    /**
     * steer-129 part 5: its model shows or keeps no chat ([keptChat]: app away past its grace, list or settings open), or this socket views another chat
     * than that one (Hermes would keep fanning that chat's reply and questions out to it). The app's own socket stays open between requests only otherwise.
     */
    internal fun offScreen(): Boolean = keptChat.let { shown ->
        shown == null || synchronized(cursorLock) { cursor?.let { it.live() && (it.binding.scope != shown.copy(session = "") || it.binding.storedSessionId != shown.session) } == true }
    }
    internal fun boundElsewhere(stored: String) = synchronized(cursorLock) { cursor?.let { it.live() && it.binding.storedSessionId != stored } == true }
    /** Row 488: only session.resume takes a compacted chat's newest id; every other call wants the first, which any socket of this account that has the chat knows. */
    internal fun wireId(stored: String): String = synchronized(gateways) { gateways.toList() }.firstNotNullOfOrNull { it.firstId(client.scope, stored) } ?: stored
    private fun firstId(scope: Scope, stored: String): String? = synchronized(cursorLock) {
        cursor?.binding?.takeIf { it.scope == scope && it.storedSessionId == stored && sessionState.has(OPENED_ID) }?.runtimeSessionId
    }
    private fun reads(runtime: String) = consuming.get() && synchronized(cursorLock) { cursor?.let { it.live() && it.binding.runtimeSessionId == runtime } == true }
    /** The runtime this gateway holds right now: empty once its socket has closed, so a poller never names a runtime Hermes may have reaped. */
    internal fun sessionSnapshot(): JSONObject = synchronized(cursorLock) { if (cursor?.live() == true) sessionState.copy() else JSONObject() }
    /** Carry a committed mutation's fences, and its applied pick, into the snapshot the next operation on this socket uses. */
    internal fun mutationApplied(lease: NativeTurnLease, result: JSONObject) {
        val snapshot = lease.cursorToken as? Cursor ?: return
        val revision = when (val value = result.opt("revision")) { is Int -> value.toLong(); is Long -> value; else -> return }
        val generation = when (val value = result.opt("execution_generation")) { is Int -> value.toLong(); is Long -> value; else -> return }
        if (revision < 0 || generation < 0) return
        synchronized(cursorLock) {
            if (cursor !== snapshot || !snapshot.live() || snapshot.binding != lease.binding) return
            sessionState.put("revision", revision).put("execution_generation", generation)
            snapshot.generation = generation
            if (result.string("status") == "deferred") return
            val info = sessionState.optJSONObject("info") ?: JSONObject().also { sessionState.put("info", it) }
            when (result.string("operation")) {
                "model" -> {
                    info.put("model", result.string("model"))
                    result.string("provider").takeIf(String::isNotBlank)?.let { info.put("provider", it) }
                }
                "reasoning" -> result.string("effort").takeIf(String::isNotBlank)?.let { info.put("reasoning_effort", it) }
            }
        }
    }
    /** A resume answer on this socket is fresher than its cached fences; keep it for the next pick without another read. */
    private fun sessionObserved(lease: NativeTurnLease, result: JSONObject) {
        if (!lease.authority) return
        val snapshot = lease.cursorToken as? Cursor ?: return
        val binding = runCatching { nativeSessionBinding(client.scope, result) }.getOrNull() ?: return
        if (binding != lease.binding || snapshot.binding != binding) return
        val profile = result.optJSONObject("info")?.opt("profile_name")
        if (profile != null && profile != JSONObject.NULL && profile != client.scope.profile) return
        val revision = when (val value = result.opt("revision")) { is Int -> value.toLong(); is Long -> value; else -> return }
        val generation = when (val value = result.opt("execution_generation")) { is Int -> value.toLong(); is Long -> value; else -> return }
        if (revision < 0 || generation < 0) return
        synchronized(cursorLock) {
            if (cursor !== snapshot || !snapshot.live() || snapshot.connection !== connection) return
            sessionState.put("revision", revision).put("execution_generation", generation)
            result.optJSONObject("info")?.let { sessionState.put("info", it.copy()) }
            snapshot.generation = generation
        }
    }
    private fun forget(runtime: String) { if (runtime.isNotBlank()) synchronized(cursorLock) { if (cursor?.binding?.runtimeSessionId == runtime) { cursor = null; sessionState = JSONObject(); _promptSuggestion.value = null } } }
    private fun bind(result: JSONObject, mine: Connection, scope: Scope): NativeSessionBinding {
        val binding = nativeSessionBinding(scope, result)
        synchronized(lifecycle) {
            check(connection === mine && mine.failure == null && client.scope == scope) { "Native connection or conversation scope changed" }
            // Without the whole chat Hermes sends along: nothing reads it here.
            synchronized(cursorLock) { sessionState = result.shallowCopy().apply { remove("messages") }.copy(); cursor = Cursor(binding, mine, epoch = result.string("replay_epoch")).boundBy(result).suggestionSince(cursor); _promptSuggestion.value = cursor?.suggestion }
        }
        return binding
    }
    suspend fun create(params: JSONObject): NativeSessionBinding = sessionLock.withLock {
        val scope = client.scope
        val mine = connect()
        val requested = params.copy().apply { if (!has("source")) put("source", "android") }.put("close_on_disconnect", false)
        bind(rpcOn(mine, "session.create", requested, normalizeLegacyCreateSource = true), mine, scope)
    }
    /** [lazy]: reattach a live unsent shell or answer 4007, never let Hermes materialize an ownerless row for a runtime that is gone. */
    suspend fun session(stored: String?, lazy: Boolean = false, omitMessages: Boolean = false): NativeSessionBinding = sessionFresh(stored, lazy, omitMessages).first
    /** As [session]; the second value is Hermes' resume answer when this call made it, null when the chat was already bound here (steer-129 part 5). */
    suspend fun sessionFresh(stored: String?, lazy: Boolean = false, omitMessages: Boolean = false): Pair<NativeSessionBinding, JSONObject?> = sessionLock.withLock {
        // The first id's chat is its own: it never takes the binding of the one opened by the newest id.
        synchronized(cursorLock) { cursor?.takeIf { it.live() && it.binding.scope == client.scope && (stored == it.binding.storedSessionId || stored == it.binding.runtimeSessionId && !sessionState.has(OPENED_ID)) } }?.let { return@withLock it.binding to null }
        // steer-129 part 5: one socket views one chat. A socket kept open and bound to another chat starts afresh when nothing waits on it.
        if (synchronized(cursorLock) { cursor }?.let { it.live() && it.connection === connection } == true && quiet() && !consuming.get()) close()
        val scope = client.scope
        val mine = connect()
        val authority = authorityOf(mine)
        val legacy = !authority
        // Nobody reads the history out of a bind. Only a Hermes without session authority needs it asked for: there an omitting bind left the turn stuck on "Working".
        val result = rpcOn(mine, if (stored.isNullOrBlank()) "session.create" else "session.resume", if (stored.isNullOrBlank()) json("source" to "android", "close_on_disconnect" to false) else json("session_id" to stored, "close_on_disconnect" to false, "omit_messages" to (omitMessages || authority)).apply { if (lazy && legacy && !stored.isNullOrBlank()) put("lazy", true) })
        if (authority) require(result.opt("session_id") is String && result.opt("stored_session_id") == result.opt("session_id")) {
            "Canonical resume returned conflicting conversation identities"
        }
        bind(result, mine, scope) to result
    }
    /** Reattach the original live runtime before replay; replay alone never creates a viewer. */
    private suspend fun recoverCursorLocked(mine: Connection): Cursor? {
        val previous = synchronized(cursorLock) { cursor } ?: return null
        if (previous.connection === mine && previous.live()) return previous
        val binding = previous.binding
        require(binding.scope == client.scope) { "Native conversation scope changed" }
        val originalAuthority = previous.connection?.let { withTimeoutOrNull(4000) { it.sessionAuthority.await() } }
            ?: throw IOException("Original native gateway readiness is unavailable")
        val authority = authorityOf(mine)
        if (authority != originalAuthority) throw IOException("Native gateway authority changed")
        val result = if (authority) {
            rpcOn(mine, "session.resume", json("session_id" to binding.storedSessionId, "omit_messages" to true))
        } else {
            rpcOn(mine, "session.activate", json("session_id" to binding.runtimeSessionId, "omit_messages" to true))
        }
        if (nativeSessionBinding(binding.scope, result) != binding) throw IOException("Native recovery identity changed")
        currentCoroutineContext().ensureActive()
        return synchronized(lifecycle) {
            check(connection === mine && mine.failure == null && client.scope == binding.scope) { "Native connection or conversation scope changed" }
            synchronized(cursorLock) {
                check(cursor === previous) { "Native conversation changed during recovery" }
                Cursor(binding, mine, previous.sequence, previous.epoch).boundBy(result).suggestionSince(previous).also { cursor = it; sessionState = result.copy(); _promptSuggestion.value = it.suggestion }
            }
        }
    }
    /** Capture only a currently bound stream; never resume or move it while preparing a turn. */
    suspend fun turnLease(storedSessionId: String, expectedRuntimeSessionId: String? = null): NativeTurnLease {
        val snapshot = synchronized(cursorLock) { cursor } ?: throw NativeTurnNotSent("Native conversation is not attached")
        val mine = snapshot.connection ?: throw NativeTurnNotSent("Native conversation is not attached")
        fun bound() = snapshot.live() && snapshot.binding.scope == client.scope &&
            snapshot.binding.storedSessionId == storedSessionId &&
            (expectedRuntimeSessionId == null || snapshot.binding.runtimeSessionId == expectedRuntimeSessionId) &&
            synchronized(cursorLock) { cursor === snapshot }
        if (!bound()) throw NativeTurnNotSent("Native conversation changed before the request")
        val authority = withTimeoutOrNull(4000) { mine.sessionAuthority.await() }
            ?: throw NativeTurnNotSent("Native gateway readiness is unavailable")
        return synchronized(lifecycle) {
            if (!bound()) throw NativeTurnNotSent("Native conversation changed before the request")
            NativeTurnLease(snapshot.binding, authority, this, mine, snapshot, if (mine.canonical) mine.attachLimits else AttachmentLimits())
        }
    }

    /** Pin every operation to the connection and cursor captured before attachment or mutation. */
    suspend fun turnRpc(lease: NativeTurnLease, method: String, params: JSONObject, inline: InlineFile? = null, intended: Pair<String, Long>? = null): JSONObject {
        val mine = lease.connectionToken as? Connection ?: throw NativeTurnNotSent("Native operation has no connection")
        // A file's pieces go on a socket of their own: the chat's socket is in use the whole time, never idle.
        mine.busy.incrementAndGet()
        try {
            val result = turnRpcOn(mine, lease, method, params, inline, intended)
            // A read by the runtime id (the first one) is still this chat's.
            if (method == "session.resume") { openedAs(lease.binding.storedSessionId, result); sessionObserved(lease, result) }
            return result
        } finally { mine.usedAt = idleSocketNowMs(); mine.busy.decrementAndGet() }
    }
    private suspend fun turnRpcOn(mine: Connection, lease: NativeTurnLease, method: String, params: JSONObject, inline: InlineFile?, intended: Pair<String, Long>? = null): JSONObject {
        val snapshot = lease.cursorToken as? Cursor ?: throw NativeTurnNotSent("Native operation has no conversation")
        fun bound() {
            if (lease.gateway !== this || snapshot.connection !== mine || snapshot.binding != lease.binding ||
                !snapshot.live() || lease.binding.scope != client.scope || synchronized(cursorLock) { cursor !== snapshot })
                throw NativeTurnNotSent("Native conversation changed before the request")
        }
        if (params.opt("session_id") !is String || params.opt("session_id") != lease.binding.runtimeSessionId)
            throw NativeTurnNotSent("Native request belongs to another conversation")
        if (method == "session.steer" && params.has("execution_generation"))
            throw NativeTurnNotSent("Native turn generation must be verified")
        synchronized(lifecycle) { bound() }
        val wire = params.copy()
        if (method == "session.steer" && lease.authority) {
            // steer-129 part 4 (delta3 MUST 3): the steer is for the turn the chat showed at its tap, as that turn's own frames named it (admission and
            // generation, taken before anything suspended). With no such turn, or once this stream has heard another turn since the tap, nothing proves
            // which turn the words are for: nothing is sent, and they go back to the box.
            val (followed, tapped) = intended ?: throw NativeTurnNotSent("The reply this was meant for is not known")
            if (synchronized(cursorLock) { snapshot.admission }.let { it != null && it != followed }) throw NativeTurnNotSent("The reply this was meant for has ended")
            // steer-129: that generation goes at once (the read below took 6-8 s on a busy Hermes, the steer 15 ms). Hermes refuses a stale one before
            // delivering anything (check_approval_generation); only then is the running generation read.
            try { return rpcOn(mine, method, wire.copy().put("execution_generation", tapped), sendGuard = ::bound) }
            catch (e: ApiFailure) { if (e.detail != "stale_generation") throw e }
            val result = try {
                rpcOn(mine, "session.resume", json("session_id" to lease.binding.storedSessionId, "omit_messages" to true), sendGuard = ::bound)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { throw NativeTurnNotSent("Native turn generation is unavailable", e) }
            try {
                require(result.opt("session_id") is String && result.opt("stored_session_id") is String)
                require(nativeSessionBinding(lease.binding.scope, result) == lease.binding)
                result.optJSONObject("info")?.let { info ->
                    if (info.has("profile_name") && !info.isNull("profile_name"))
                        require(info.opt("profile_name") is String && info.opt("profile_name") == lease.binding.scope.profile)
                }
                require(result.opt("running") == true)
                val generation = when (val value = result.opt("execution_generation")) {
                    is Int -> value.toLong()
                    is Long -> value
                    else -> throw IllegalArgumentException("Invalid native turn generation")
                }
                require(generation >= 0)
                wire.put("execution_generation", generation)
            } catch (e: IllegalArgumentException) { throw NativeTurnNotSent("Native turn generation is unavailable", e) }
            // steer-129 part 3 (review MUST 3): a new generation goes only to the same turn. Hermes lists the running admission as `started` with its
            // generation; if that is another turn (the tapped one ended and the next started), nothing is sent and the instruction goes back to the box.
            if (!runsAdmission(result, followed, wire.getLong("execution_generation")))
                throw NativeTurnNotSent("The reply this was meant for has ended")
        }
        if (inline != null) return attachFile(mine, lease.binding, method, wire, inline, ::bound)
        // The kept-socket check precedes prompt.submit, so only waiting for admission uses this window.
        if (lease.authority && method == "prompt.submit")
            return rpcOn(mine, method, wire, sendGuard = ::bound, replyTimeoutMs = minOf(rpcTimeoutMs, CANONICAL_ADMISSION_MS))
        if (TEXT_FILE_FIELDS[method]?.let(wire::has) != true) return rpcOn(mine, method, wire, sendGuard = ::bound)
        // A file in one text frame on the chat's own socket (a plugin without file sockets, or a gateway without the plugin): when its answer is lost
        // (the socket closed under it, as Hermes' dashboard closes one whose pong waits too long behind the file), the file is not sent and a queued
        // message with it waits for the person, so a link that cannot carry it never takes the chat's socket down again and again (CHAT-121 follow-up 9).
        return try { rpcOn(mine, method, wire, sendGuard = ::bound) }
        catch (e: IOException) { if (e !is ApiFailure && e !is NativeTurnNotSent && e.message == NATIVE_OUTCOME_UNKNOWN) throw AttachmentStalled(e) else throw e }
    }

    /** Whether this connection's chats have session authority, and what one file frame may carry on it (the picker's limit). */
    suspend fun attachmentLimits(): Pair<Boolean, AttachmentLimits> {
        val mine = connect()
        return authorityOf(mine) to if (mine.canonical) mine.attachLimits else AttachmentLimits()
    }

    private suspend fun reconciliationHistory(mine: Connection, snapshot: Cursor): JSONObject {
        val binding = snapshot.binding
        require(binding.scope == client.scope) { "Conversation scope changed" }
        // session.history has no compact-image option; reuse the scoped, bounded REST projection.
        val history = NativeOperations(client).passiveHistory(binding.storedSessionId)
        if (mine.sessionAuthority.await() == true) {
            val fresh = rpcOn(mine, "session.resume", json("session_id" to binding.storedSessionId, "omit_messages" to false), sendGuard = {
                if (binding.scope != client.scope || synchronized(cursorLock) { cursor !== snapshot }) throw NativeTurnNotSent("Conversation scope changed")
            })
            require(nativeSessionBinding(binding.scope, fresh) == binding) { "Conversation identity changed during reconciliation" }
            val profile = fresh.optJSONObject("info")?.opt("profile_name")
            require(profile == null || profile == JSONObject.NULL || profile == binding.scope.profile) { "Conversation scope changed" }
            val rows = fresh.optJSONArray("messages") ?: throw IOException("Native reconciliation history is unavailable")
            require(!fresh.optBoolean("messages_omitted") && fresh.opt("message_count") is Number &&
                fresh.optLong("message_count") == rows.length().toLong() && rows.objects().size == rows.length()) { "Native reconciliation history is incomplete" }
            fun rowId(row: JSONObject) = row.string("row_id", row.string("_row_id", row.string("id")))
            val display = history.rows("messages")
            val snapshots = rows.objects()
            val live = snapshots.filter { rowId(it).isNotBlank() }.associateBy(::rowId)
            val saved = display.mapTo(hashSetOf(), ::rowId)
            val uids = display.mapNotNullTo(hashSetOf()) { historyMessageUid(it).takeIf(String::isNotBlank) }
            fun shown(row: JSONObject) = rowId(row) in saved || historyMessageUid(row) in uids
            val limit = history.optInt("history_limit", 500)
            // Resume proves running state and can carry a just-committed tail. It does not replace the REST display window.
            val overlap = snapshots.indexOfLast(::shown)
            val tail = if (overlap < 0 && display.isNotEmpty()) emptyList() else snapshots.drop(overlap + 1)
                .filterNot { isArchivedHistoryRow(it) || isHiddenHistoryRow(it) || shown(it) }
            val reconciled = display.map { row ->
                val snapshot = live[rowId(row)]
                if (snapshot == null || isArchivedHistoryRow(row) || isHiddenHistoryRow(row)) row else row.copy().apply {
                    snapshot.keys().forEach { key -> if (!has(key)) put(key, snapshot.opt(key)) }
                }
            } + tail
            if (reconciled.size > limit) history.remove("_history_next_cursor")
            history.put("messages", JSONArray(reconciled.takeLast(limit)))
                .put("history_truncated", history.optBoolean("history_truncated") || reconciled.size > limit)
            history.remove("_history_metadata_stamp")
            for (key in listOf("running", "pending", "queue_held", "prompts", "execution_generation", "replay_epoch", "last_sequence")) if (fresh.has(key)) history.put(key, fresh.opt(key))
            history.put("active_stream_id", if (fresh.opt("running") == true) binding.runtimeSessionId else JSONObject.NULL)
        }
        require(binding.scope == client.scope) { "Conversation scope changed" }
        return history
    }
    private suspend fun replayParams(mine: Connection, snapshot: Cursor, seen: Long): JSONObject =
        json("session_id" to snapshot.binding.runtimeSessionId, "last_seen" to seen).apply {
            if (mine.sessionAuthority.await() == true && snapshot.epoch.isNotBlank()) put("replay_epoch", snapshot.epoch)
        }
    suspend fun prepareReplay(lastId: String = "", beforePrompt: Boolean = false, askOnce: Boolean = false, sentAt: String = "") = sessionLock.withLock {
        if (synchronized(cursorLock) { cursor } == null) return@withLock
        check(!consuming.get()) { "Prepare replay before starting the native event collector" }
        val mine = connect()
        val snapshot = recoverCursorLocked(mine) ?: return@withLock
        val b = snapshot.binding
        // The phone's own send: [sentAt] is the [position] read before its prompt, so a full ring is not brought back from its start, nor the chat with it.
        val sent = sentAt.takeIf { askOnce && lastId.isBlank() && it.startsWith("${b.runtimeSessionId}:") && mine.sessionAuthority.await() == true }?.removePrefix("${b.runtimeSessionId}:")
        if (sent != null) {
            val epoch = sent.substringBeforeLast(':')
            val at = sent.substringAfterLast(':').toLong()
            val replay = rpcOn(mine, "session.events.since", json("session_id" to b.runtimeSessionId, "last_seen" to at, "replay_epoch" to epoch))
            // Hermes threw frames out past it, or restarted since: the old way, below.
            if (!replay.optBoolean("truncated") && replay.string("epoch") == epoch) {
                synchronized(cursorLock) { if (cursor === snapshot) { snapshot.epoch = epoch; snapshot.sequence = at; snapshot.chosen = replay } }
                return@withLock
            }
        }
        val saved = lastId.takeIf { it.startsWith("${b.runtimeSessionId}:") }?.removePrefix("${b.runtimeSessionId}:")
        val savedEpoch = saved?.substringBeforeLast(':', "").orEmpty()
        if (!beforePrompt && savedEpoch.isNotBlank()) synchronized(cursorLock) { if (cursor === snapshot) snapshot.epoch = savedEpoch }
        val replay = rpcOn(mine, "session.events.since", replayParams(mine, snapshot, 0))
        // The canonical authority adds this socket to the live frames at resume, before it answered this (both Hermes' session_authority._join_viewer):
        // what was published since arrives by itself, and [deliver] drops what is before the start. A Hermes without it is asked again.
        val once = askOnce && mine.sessionAuthority.await() == true
        synchronized(cursorLock) {
            if (cursor === snapshot) {
                if (beforePrompt || savedEpoch.isBlank()) snapshot.epoch = replay.string("epoch")
                snapshot.sequence = when { beforePrompt -> replay.optLong("latest_seq", 0); saved != null -> saved.substringAfterLast(':').toLongOrNull() ?: 0; replay.optBoolean("truncated") -> 0; else -> replay.rows("events").lastOrNull { it.string("type") == "message.start" }?.optLong("seq")?.minus(1) ?: replay.optLong("latest_seq", 0) }
                snapshot.chosen = replay.takeIf { once }
            }
        }
    }
    /** Wait on the command's existing subscription, without reconnecting or advancing its replay cursor. */
    suspend fun awaitTurnStart(lease: NativeTurnLease): Boolean {
        val mine = lease.connectionToken as? Connection ?: return false
        val snapshot = lease.cursorToken as? Cursor ?: return false
        if (!consuming.compareAndSet(false, true)) return false
        try {
            if (connection !== mine || !snapshot.live()) return false
            fun started(frame: JSONObject): Boolean = frame.optJSONObject("params")?.let {
                it.string("session_id") == lease.binding.runtimeSessionId && it.string("type") == "message.start"
            } == true
            for (frame in mine.frames) if (started(frame)) return true
            return false
        } finally { consuming.set(false) }
    }

    /** [onReady]: the line stands and what was missed has been handed over. */
    suspend fun events(onReady: () -> Unit = {}, onEvent: suspend (JSONObject) -> Unit) {
        check(consuming.compareAndSet(false, true)) { "Only one native event collector is allowed per client" }
        var mine: Connection? = null
        try {
            mine = connect()
            val snapshot = sessionLock.withLock { recoverCursorLocked(mine) }
            if (snapshot != null) {
                val b = snapshot.binding
                val seen = synchronized(cursorLock) { snapshot.secureReplayComplete = false; snapshot.sequence }
                val replay = snapshot.chosen?.also { snapshot.chosen = null } ?: rpcOn(mine, "session.events.since", replayParams(mine, snapshot, seen))
                mine.failure?.let { throw it }
                var nextEpoch = replay.string("epoch")
                var latestSequence = replay.optLong("latest_seq", 0)
                val reconcile = synchronized(cursorLock) { cursor === snapshot && (replay.optBoolean("truncated") || snapshot.epoch.isNotBlank() && nextEpoch != snapshot.epoch) }
                if (reconcile) {
                    val history = reconciliationHistory(mine, snapshot)
                    nextEpoch = history.string("replay_epoch", nextEpoch)
                    latestSequence = history.optLong("last_sequence", latestSequence)
                    if (synchronized(cursorLock) { cursor === snapshot }) onEvent(json("method" to "reconciliation.required", "params" to json("session_id" to b.runtimeSessionId, "history" to history, "epoch" to nextEpoch,
                        "replay_reset" to (snapshot.epoch.isNotBlank() && snapshot.epoch != nextEpoch))))
                }
                synchronized(cursorLock) { if (cursor === snapshot) { if (reconcile) snapshot.sequence = latestSequence; snapshot.epoch = nextEpoch } }
                if (synchronized(cursorLock) { cursor === snapshot } && replay.string("epoch") == nextEpoch) {
                    val events = replay.rows("events")
                    events.forEach { retireCancelledServerRequest(mine, it) }
                    // Hermes replays open requests as {id, method, params}, without the JSON-RPC envelope field.
                    replay.rows("open_requests").forEach {
                        it.put("jsonrpc", "2.0")
                        if (it.optString("method") in SECURE_SERVER_REQUESTS) it.put("_secure_received_ms", System.nanoTime() / 1_000_000)
                        deliver(mine, it, onEvent)
                    }
                    val missed = events.iterator()
                    fun nextMissed() = if (missed.hasNext()) json("method" to "event", "params" to missed.next(), UNTIMED to true) else null
                    var frame = nextMissed()
                    while (frame != null) frame = deliverWithWords(mine, frame, onEvent, ::nextMissed) ?: nextMissed()
                    synchronized(cursorLock) { if (cursor === snapshot) snapshot.secureReplayComplete = replay.optJSONArray("open_requests") != null }
                }
            }
            onReady()
            var next: JSONObject? = null
            while (true) {
                val frame = next ?: mine.frames.receiveCatching().run { exceptionOrNull()?.let { throw it }; getOrNull() } ?: break
                mine.failure?.let { throw it }
                next = deliverWithWords(mine, frame, onEvent) { mine.frames.tryReceive().getOrNull() }
            }
        } finally {
            synchronized(cursorLock) { cursor?.takeIf { it.connection === mine }?.secureReplayComplete = false }
            consuming.set(false)
            mine?.let { current -> synchronized(current.requestLock) {
                // The screen stopped listening (app left, chat closed). Hermes still waits for its own timeout, so the question is released,
                // not retired: a replay when the app returns brings it back, and until then it cannot be answered.
                current.serverRequests.values.filter { it.method in SECURE_SERVER_REQUESTS }.toList().forEach { request ->
                    if (current.serverRequests[request.idKey] === request) current.serverRequests.remove(request.idKey)
                    current.secureIds.remove(request.idKey)
                }
            } }
            if (mine?.failure != null) mine.frames.cancel()
        }
    }
    private fun idle(mine: Connection, now: Long, idleMs: Long) = !client.ownsChatConnection && connection === mine && mine.failure == null && !consuming.get() &&
        mine.busy.get() == 0 && mine.pending.isEmpty() && now - mine.usedAt >= idleMs && synchronized(mine.requestLock) { mine.serverRequests.isEmpty() }
    private fun endIdle(mine: Connection, now: Long, idleMs: Long): Boolean {
        synchronized(lifecycle) { if (!idle(mine, now, idleMs)) return false; connection = null }
        terminate(mine, IOException("Native connection closed while idle")); mine.socket?.cancel()
        return true
    }
    private fun gatewayAnswered(mine: Connection, issuedAt: Long? = null) {
        if (mine.ready.isCompleted && connection === mine && mine.failure == null && connectionIdentityCurrent(mine))
            client.noteReachAnswer(mine.stalls, issuedAt)
    }

    /** Hands [frame] over with the words waiting right behind it, and returns the first that is something else. */
    private suspend fun deliverWithWords(mine: Connection, frame: JSONObject, callback: suspend (JSONObject) -> Unit, waiting: () -> JSONObject?): JSONObject? {
        // Only the next one in line takes others along: one the page already has is dropped whole, and a gap is repaired first.
        val due = synchronized(cursorLock) { cursor?.sequence }?.plus(1)
        val next = if (frame.optJSONObject("params")?.optLong("seq") == due) joinWaitingWords(frame, waiting) else null
        deliver(mine, frame, callback)
        return next
    }

    private suspend fun deliver(mine: Connection, frame: JSONObject, callback: suspend (JSONObject) -> Unit) {
        if (isServerRequest(frame)) {
            val secure = frame.optString("method") in SECURE_SERVER_REQUESTS
            if (secure && !securePromptsAvailable(mine)) {
                val parts = requestId(frame)
                val session = frame.optJSONObject("params")?.string("session_id").orEmpty()
                if (parts != null && session.isNotBlank()) synchronized(mine.requestLock) {
                    rememberRetiredRequestLocked(mine, NativeRequestIdentity(parts.key, frame.optString("method"), session))
                }
                serverRequestError(mine, frame.opt("id") ?: JSONObject.NULL, -32601, "Secure input unavailable")
                return
            }
            val request = sessionLock.withLock { prepareServerRequest(mine, frame) } ?: return
            val shouldDeliver = synchronized(mine.requestLock) {
                if (mine.serverRequests[request.idKey] !== request || request.delivered || connection !== mine || mine.failure != null ||
                    secure && System.nanoTime() / 1_000_000 >= request.expiresAt) false
                else { request.delivered = true; true }
            }
            if (shouldDeliver) gatewayAnswered(mine)
            if (shouldDeliver) callback(if (secure) json("jsonrpc" to "2.0", "id" to request.id, "method" to request.method,
                "params" to request.params.copy().put("secure_method", request.method).put("secure_connection", mine.secureConnection).put("secure_expires_ms", request.expiresAt)) else frame)
            return
        }
        retireCancelledServerRequest(mine, frame)
        val p = frame.optJSONObject("params") ?: frame
        val snapshot = synchronized(cursorLock) { cursor }
        val b = snapshot?.binding
        if (b != null && p.string("session_id").isNotBlank() && p.string("session_id") != b.runtimeSessionId) return
        val epoch = p.string("replay_epoch")
        if (snapshot != null && epoch.isNotBlank() && snapshot.epoch.isNotBlank() && epoch != snapshot.epoch) {
            val history = reconciliationHistory(mine, snapshot)
            if (synchronized(cursorLock) { cursor !== snapshot }) return
            val currentEpoch = history.string("replay_epoch", epoch)
            callback(json("method" to "reconciliation.required", "params" to json("session_id" to b?.runtimeSessionId,
                "history" to history, "epoch" to currentEpoch, "replay_reset" to true)))
            synchronized(cursorLock) { if (cursor === snapshot) { snapshot.epoch = currentEpoch; snapshot.sequence = history.optLong("last_sequence") } }
            if (epoch != currentEpoch) return
        }
        val seq = p.optLong("seq", frame.optLong("seq", 0))
        val seen = synchronized(cursorLock) { snapshot?.sequence ?: 0 }
        if (b != null && seq > 0 && seq <= seen) return
        if (b != null && seq > 0 && seen > 0 && seq != seen + 1) {
            val history = reconciliationHistory(mine, snapshot)
            if (synchronized(cursorLock) { cursor !== snapshot }) return
            val currentEpoch = history.string("replay_epoch", snapshot.epoch)
            val reset = currentEpoch != snapshot.epoch
            callback(json("method" to "reconciliation.required", "params" to json("session_id" to b.runtimeSessionId, "gap" to true,
                "history" to history, "epoch" to currentEpoch, "replay_reset" to reset)))
            synchronized(cursorLock) {
                if (cursor === snapshot) {
                    snapshot.sequence = if (reset) history.optLong("last_sequence") else maxOf(snapshot.sequence, history.optLong("last_sequence", snapshot.sequence))
                    snapshot.epoch = currentEpoch
                }
            }
            if (reset || seq <= synchronized(cursorLock) { snapshot.sequence }) return
        }
        if (synchronized(cursorLock) { cursor !== snapshot }) return
        if (snapshot != null && p.opt("type") is String && p.string("session_id") == snapshot.binding.runtimeSessionId) synchronized(cursorLock) {
            if (cursor === snapshot) snapshot.generation = when (val stamp = p.opt("execution_generation")) { is Int -> stamp.toLong(); is Long -> stamp; else -> null }?.takeIf { it >= 0 }
            if (cursor === snapshot && snapshot.generation != null) snapshot.admission = p.string("admission_id").takeIf(String::isNotBlank)
        }
        callback(frame)
        synchronized(cursorLock) { if (snapshot != null && cursor === snapshot && seq > 0) snapshot.sequence = p.optLong(JOINED_SEQ, seq) }
    }
    fun close() { val mine = synchronized(lifecycle) { generation.incrementAndGet(); connection.also { connection = null } } ?: return; terminate(mine, IOException("Native client connection closed")); mine.socket?.cancel() }
}
