package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.ApiFailure
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Base64

internal const val VOICE_NOTE_MIME = "audio/mp4"
internal const val VOICE_NOTE_NAME = "voice-note.m4a"
internal const val VOICE_NOTE_MIN_MS = 500L
internal const val VOICE_NOTE_MAX_MS = 120_000L
internal const val VOICE_NOTE_SAMPLES = 96
internal const val VOICE_NOTE_WAVEFORM_BARS = 28
internal const val VOICE_NOTE_CANCEL_DP = 72f
internal const val VOICE_NOTE_RETRIES_KIND = "voice-note-retries"

/** One failed recording kept for the chat that recorded it; the clip belongs to this state until adopted or discarded. */
internal data class VoiceNoteRetry(
    val scope: Scope, val clip: VoiceNoteClip, val waveform: List<Float>, val message: String,
    val transcript: String = "", val attachmentId: String = "",
)

/** Scope-keyed retry state kept outside the composer so a chat switch does not lose the recording. */
internal class VoiceNoteRetryStore {
    private val items = linkedMapOf<String, VoiceNoteRetry>()
    private val attempts = mutableMapOf<String, Pair<Scope, Long>>()
    private var latest = 0L
    val values: Map<String, VoiceNoteRetry> get() = items.toMap()
    fun get(scopeKey: String): VoiceNoteRetry? = items[scopeKey]
    /** The send took the adopted attachment: forget the retry without deleting the file it now owns. */
    fun complete(scopeKey: String) { attempts.remove(scopeKey); items.remove(scopeKey) }
    /** Puts a saved retry back after reopen; an in-process retry already held is never replaced. */
    fun restore(retry: VoiceNoteRetry): Boolean {
        if (items.containsKey(retry.scope.key)) return false
        items[retry.scope.key] = retry
        return true
    }
    /** Row 467: a renamed profile's recordings under its new name; whether there were any. An attempt still running ends under the name it began with. */
    fun rename(rename: dev.hermes.android.data.ProfileRename): Boolean = rename.scopes.count { (from, to) ->
        items.remove(from.key)?.also { if (!rename.late || to.key !in items) items[to.key] = it.copy(scope = to) } != null
    } > 0
    /** [account]'s recordings in the chats that [go] leave memory, and the caller owns their files; the others stay. */
    fun clear(account: Scope, go: (Scope) -> Boolean): List<VoiceNoteRetry> = items.values.filter { it.scope.sameAccount(account) && go(it.scope) }.also { mine ->
        mine.forEach { items.remove(it.scope.key) }
        attempts.values.removeAll { it.first.sameAccount(account) && go(it.first) }
    }
    fun attempting(scopeKey: String): Boolean = scopeKey in attempts
    /** Starts an attempt for [scope]'s chat; only the latest attempt may keep, send or clear its recording. */
    fun begin(scope: Scope): Long { latest++; attempts[scope.key] = scope to latest; return latest }
    fun current(scopeKey: String, attempt: Long): Boolean = attempts[scopeKey]?.second == attempt
    /** Keeps a failed clip only while its attempt is current; one kept clip per chat until Discard or a successful send. */
    fun keep(retry: VoiceNoteRetry, attempt: Long): Boolean {
        if (!current(retry.scope.key, attempt)) {
            if (items[retry.scope.key]?.clip?.file != retry.clip.file) retry.clip.file.delete()
            return false
        }
        val old = items[retry.scope.key]
        // The same recording moved to its attachment id has no old file left; a separate clip still kept is refused.
        if (old != null && old.clip.file != retry.clip.file && old.clip.file.exists()) { retry.clip.file.delete(); return false }
        items[retry.scope.key] = retry
        return true
    }
    /** Ends the scope's attempt and deletes its pending clip; a completion still in flight is now stale. */
    fun discard(scopeKey: String) {
        attempts.remove(scopeKey)
        items.remove(scopeKey)?.clip?.file?.delete()
    }
}

/** One hold-to-record gesture: elapsed time, its sampled loudness, and whether it has slid to cancel. */
internal data class VoiceNoteRecording(
    val active: Boolean = false,
    val elapsedMs: Long = 0L,
    val samples: List<Float> = emptyList(),
    val cancelling: Boolean = false,
)

internal fun voiceRecordingStart(): VoiceNoteRecording = VoiceNoteRecording(active = true)

internal fun voiceRecordingTick(state: VoiceNoteRecording, elapsedMs: Long, amplitude: Float): VoiceNoteRecording {
    if (!state.active) return state
    val sample = amplitude.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
    return state.copy(elapsedMs = elapsedMs.coerceIn(0L, VOICE_NOTE_MAX_MS), samples = (state.samples + sample).takeLast(VOICE_NOTE_SAMPLES))
}

/** Sliding far past the cancel edge cancels the take; once cancelled, sliding back does not resurrect it. */
internal fun voiceRecordingDrag(state: VoiceNoteRecording, dxDp: Float, dyDp: Float, thresholdDp: Float = VOICE_NOTE_CANCEL_DP): VoiceNoteRecording =
    if (!state.active || state.cancelling) state
    else if (dxDp <= -thresholdDp || dyDp <= -thresholdDp) state.copy(cancelling = true) else state

internal enum class VoiceNoteRelease { Cancelled, TooShort, Send }

internal fun voiceNoteRelease(state: VoiceNoteRecording): VoiceNoteRelease = when {
    state.cancelling -> VoiceNoteRelease.Cancelled
    state.elapsedMs < VOICE_NOTE_MIN_MS -> VoiceNoteRelease.TooShort
    else -> VoiceNoteRelease.Send
}

/** Fixed bars for the waveform, each the loudest sample in its slice with a small visible floor. */
internal fun voiceWaveformBars(samples: List<Float>, bars: Int = VOICE_NOTE_WAVEFORM_BARS): List<Float> {
    if (bars <= 0) return emptyList()
    if (samples.isEmpty()) return List(bars) { 0.12f }
    return List(bars) { index ->
        val from = (index * samples.size / bars).coerceIn(0, samples.size - 1)
        val to = (((index + 1) * samples.size / bars).coerceAtLeast(from + 1)).coerceAtMost(samples.size)
        val peak = samples.subList(from, to).maxOrNull()?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 0f
        (0.12f + 0.88f * peak).coerceIn(0.12f, 1f)
    }
}

/** Hermes' audio transcription payload: the recording as a base64 data URL (hermes_cli/web_routers/audio.py). */
internal fun voiceNoteBody(bytes: ByteArray, mime: String = VOICE_NOTE_MIME): JSONObject {
    val clean = mime.substringBefore(';').trim().lowercase().ifBlank { VOICE_NOTE_MIME }
    return JSONObject().put("data_url", "data:$clean;base64," + Base64.getEncoder().encodeToString(bytes)).put("mime_type", clean)
}

internal fun voiceTranscript(response: JSONObject): String = response.optString("transcript").trim()

/** What the owner reads when a voice note could not be transcribed; a missing route says so plainly. */
internal fun voiceNoteErrorText(error: Throwable): String = when {
    error is ApiFailure -> when {
        // Hermes answers 400 when no STT provider is configured or STT is off; Retry can never fix that, so say so at once.
        error.status == 400 && listOf("No STT provider", "STT is disabled").any { error.message.trim().startsWith(it, ignoreCase = true) } -> "This Hermes can't transcribe voice notes."
        error.status in setOf(404, 405, 501) -> "This Hermes can't transcribe voice notes."
        error.status == 413 -> "That recording is too long."
        error.status in setOf(401, 403) -> "Reconnect before sending a voice note."
        error.status == 429 -> "Hermes is busy. Wait a moment and try again."
        error.status in setOf(502, 503, 504) -> "Hermes is reconnecting. Try again in a moment."
        else -> "Couldn't transcribe the voice note. Try again."
    }
    error is IOException -> "Can't reach Hermes. Check your connection."
    else -> "Couldn't transcribe the voice note. Try again."
}

/** Row 145 Should 13: a fixed reason a transcribed note cannot be sent now, or null when send may take it. */
internal fun voiceDraftRefusal(
    connected: Boolean, readOnly: Boolean, callActive: Boolean, pending: Boolean, approvalOrClarification: Boolean,
    replyRunning: Boolean, waitingRow: String, chatLoaded: Boolean, chatChanged: Boolean,
): String? = when {
    chatChanged -> "The chat changed. Try again."
    !connected -> "Connect to continue."
    readOnly -> "This chat is read-only. Branch it to continue."
    callActive -> "Finish the call or answer the request first."
    pending -> "Wait for your last message first."
    approvalOrClarification -> "Finish the call or answer the request first."
    replyRunning -> "Wait for the current reply first."
    waitingRow.isNotBlank() -> if (waitingRow in setOf("accepted", "sending")) "Wait for the current reply first." else "Wait for your last message first."
    !chatLoaded -> "Wait for this chat to load."
    else -> null
}

/** Row 145 Must 5: one saved retry entry, carrying its verified attachment id and waveform. */
internal fun voiceNoteRetryJson(retry: VoiceNoteRetry): JSONObject = json(
    "origin" to retry.scope.origin, "owner" to retry.scope.owner, "profile" to retry.scope.profile,
    "session" to retry.scope.session, "native_provider" to retry.scope.nativeProvider,
    "attachment_id" to retry.attachmentId, "mime" to retry.clip.mime, "duration_ms" to retry.clip.durationMs,
    "waveform" to JSONArray(retry.waveform.take(VOICE_NOTE_SAMPLES).map { it.toDouble().coerceIn(0.0, 1.0) }),
    "message" to retry.message, "transcript" to retry.transcript,
)

internal fun voiceNoteRetryScope(row: JSONObject, account: Scope): Scope? {
    val scope = Scope(row.optString("origin"), row.optString("owner"), row.optString("profile"), row.optString("session"), row.optString("native_provider"))
    return scope.takeIf { it.session.isNotBlank() && it.origin.isNotBlank() && it.owner.isNotBlank() && it.sameAccount(account) }
}

private val voiceNoteAttachmentId = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

/** Row 145 Must 5: rebuilds a retry only for its own account and while the saved clip still exists on this phone. */
internal fun voiceNoteRetryFromJson(row: JSONObject, account: Scope, fileFor: (String, Scope) -> File?): VoiceNoteRetry? {
    val scope = voiceNoteRetryScope(row, account) ?: return null
    val id = row.optString("attachment_id")
    if (!voiceNoteAttachmentId.matches(id)) return null
    val file = fileFor(id, scope)?.takeIf { it.isFile && it.length() > 0L } ?: return null
    val waveform = row.optJSONArray("waveform")?.let { array ->
        (0 until array.length()).map { array.optDouble(it, 0.0).toFloat().coerceIn(0f, 1f) }
    }.orEmpty()
    val message = row.optString("message").filterNot { it == '\n' || it == '\r' }.trim().take(200)
        .ifBlank { "Couldn't transcribe the voice note. Try again." }
    return VoiceNoteRetry(scope, VoiceNoteClip(file, VOICE_NOTE_MIME, row.optLong("duration_ms").coerceIn(0L, VOICE_NOTE_MAX_MS)),
        waveform, message, row.optString("transcript").take(20_000), id)
}

/** Row 145 Must 5: the account's rows as [stored], with those of [chats] as [retryOf] says; null (sent, discarded, a private chat) takes the row out. */
internal inline fun voiceNoteRetryManifest(stored: String?, chats: List<String>, retryOf: (String) -> VoiceNoteRetry?): JSONObject =
    (stored?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject()).apply { chats.forEach { put(it, retryOf(it)?.let(::voiceNoteRetryJson)) } }

internal data class RestoredVoiceNoteRetries(
    val retries: List<VoiceNoteRetry>, val droppedFiles: List<Pair<Scope, String>>, val droppedChats: List<String>,
)

/**
 * Row 145 Must 5: validates every saved row for [account]; private or missing clips are dropped and their files reported for deletion.
 * A recording a saved message has already ([held]) goes with that message: no retry, and its file stays.
 */
internal fun restoreVoiceNoteRetriesFromManifest(raw: String, account: Scope, isPrivate: (Scope) -> Boolean,
    held: (Scope, String) -> Boolean, fileFor: (String, Scope) -> File?): RestoredVoiceNoteRetries {
    val entries = runCatching { JSONObject(raw) }.getOrNull() ?: return RestoredVoiceNoteRetries(emptyList(), emptyList(), emptyList())
    val retries = ArrayList<VoiceNoteRetry>()
    val dropped = ArrayList<Pair<Scope, String>>()
    val droppedChats = ArrayList<String>()
    entries.keys().forEach { key ->
        val row = entries.optJSONObject(key) ?: run { droppedChats += key; return@forEach }
        val scope = voiceNoteRetryScope(row, account)
        val id = row.optString("attachment_id")
        if (scope != null && held(scope, id)) { droppedChats += key; return@forEach }
        val retry = if (scope != null && !isPrivate(scope)) voiceNoteRetryFromJson(row, account, fileFor) else null
        if (retry != null) retries += retry
        else {
            droppedChats += key
            if (scope != null && id.isNotBlank()) dropped += scope to id
        }
    }
    return RestoredVoiceNoteRetries(retries, dropped, droppedChats)
}
