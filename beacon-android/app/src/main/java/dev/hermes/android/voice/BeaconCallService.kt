package dev.hermes.android.voice

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.net.Uri
import android.os.IBinder
import android.os.Handler
import android.os.HandlerThread
import android.telecom.DisconnectCause
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.telecom.*
import dev.hermes.android.*
import dev.hermes.android.R
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.MISSING_VOICE_KEY_MESSAGE
import dev.hermes.android.data.MissingVoiceKeyException
import dev.hermes.android.data.VoiceKeyAvailability
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.ServerClock
import dev.hermes.android.data.VoiceSessionCredentials
import dev.hermes.android.data.voiceProviderSupported
import dev.hermes.android.data.appErrorText
import dev.hermes.android.data.authorizesPushSource
import dev.hermes.android.data.cachedScopeFor
import dev.hermes.android.data.changeBox
import kotlinx.coroutines.*
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.*
import okio.ByteString
import org.json.JSONObject
import android.content.pm.ServiceInfo
import androidx.core.app.ServiceCompat
import java.util.concurrent.atomic.AtomicBoolean
import dev.hermes.android.push.noticeBadgeIcon
import dev.hermes.android.push.BEACON_NOTICE_GOLD
import dev.hermes.android.push.quietly
import dev.hermes.android.ui.LockLeaveStore

data class AudioRoute(val id: String, val name: String, val type: Int = 0)
data class CallState(val active: Boolean = false, val state: String = "idle", val muted: Boolean = false, val transcript: String = "", val error: String = "", val routes: List<AudioRoute> = emptyList(), val route: String = "", val startedAt: Long = 0, val conversationScope: Scope? = null, val callId: String = "", val transcripts: List<CallTranscript> = emptyList(), val transcriptStatus: String = "", val cameraSharing: Boolean = false, val cameraRear: Boolean = false, val cameraBusy: Boolean = false, val cameraCanFlip: Boolean = false, val cameraStopPending: Boolean = false, val held: Boolean = false, val userSpeaking: Boolean = false, val remoteSpeaking: Boolean = false, val localAudioLevel: Float? = null, val remoteAudioLevel: Float? = null, val minimized: Boolean = false, val screenSharing: Boolean = false, val screenBusy: Boolean = false, val screenStopPending: Boolean = false, val overlayPermissionMissing: Boolean = false, val audioStopPending: Boolean = false, val toolApprovals: List<CallToolApproval> = emptyList(), val voiceProvider: String = "gemini", val visionAvailable: Boolean = true, val failureReason: String = "", val toolReceipts: List<CallToolReceipt> = emptyList(),
    /** The call's link to Hermes is lost (a function was told hermes_unreachable or lost_result) until Hermes answers again. */
    val hermesUnreachable: Boolean = false, val endedAt: Long = 0,
    /** The calling profile's name, kept from the start so the shade says the same name as the ringing card and the call screen. */
    val callerName: String = "",
    /** How far the start has come: 0 asked, 1 Hermes granted the call, 2 the voice socket opened, 3 live (round 3, idea 398). */
    val startStage: Int = 0,
    /** Which of those milestones really happened, one bit each, so a dot never claims another stage's event (review Must 1). */
    val startStages: Int = 0,
    /** When the call went live; 0 until then, so the timer never counts the connecting time. */
    val liveAt: Long = 0,
    /** Hand-offs to Hermes made in this call (round 3, idea 400). */
    val handoffs: List<CallHandoff> = emptyList(),
    /** The phone's stable id for this call's grant; kept after a drop so Rejoin replays the same call. */
    val clientRequestId: String = "",
    /** Gemini's last resumption handle, kept across a drop so Rejoin continues the provider session. */
    val resumptionHandle: String = "", val providerSetup: Pair<String, String>? = null) {
    internal val linkPending get() = state == "connecting" || state == "reconnecting"
    internal val canStartSharing get() = active && !held && !linkPending
}
internal fun CallState.failedCallConversation(expectedId: String): Scope? =
    conversationScope.takeIf { !active && callId == expectedId && failureReason.isNotBlank() }
internal const val CALL_REJOIN_WINDOW_MS = 120_000L
/** The dropped call's identity and provider state for a retry inside two minutes. */
data class CallRejoin(val clientRequestId: String, val callId: String, val provider: String, val resumptionHandle: String = "",
                      val providerSetup: Pair<String, String>? = null)
internal class CallRejoinRefused : Exception()
internal fun CallState.canRejoin(now: Long = System.currentTimeMillis()): Boolean =
    !active && callId.isNotBlank() && conversationScope != null && clientRequestId.isNotBlank() &&
        failureReason.isNotBlank() && endedAt > 0 && now >= endedAt && now - endedAt <= CALL_REJOIN_WINDOW_MS
/** The way back into the dropped call. A plugin of before 1.2.11 hands the ended call out again without opening it, so its words could never be saved: that one gets a new call. */
internal fun CallState.rejoin(plugin: dev.hermes.android.updates.PluginVersionObservation?, now: Long = System.currentTimeMillis()): CallRejoin? =
    if (!canRejoin(now) || dev.hermes.android.updates.pluginFeatureGate(dev.hermes.android.updates.CallRejoinFeature, conversationScope, plugin).blocked) null
    else CallRejoin(clientRequestId, callId, voiceProvider, resumptionHandle, providerSetup)
/** "Rejoin" while the dropped call's replay window is open, otherwise the ordinary retry. */
internal fun callRetryActionText(call: CallState, now: Long = System.currentTimeMillis()): String =
    if (call.canRejoin(now)) "Rejoin" else "Call again"
internal fun rejoinRefusalFallsBack(status: Int): Boolean = status in setOf(404, 409, 410)
internal fun CallState.watchedCallFailure(watchedStart: Long): String =
    if (!active && watchedStart > 0 && startedAt == watchedStart) failureReason.ifBlank { error } else ""
/**
 * tailnet-129 (Root msg_93c0a9e8404d, C2): the owner's words of each hand-over Hermes never got before the call ended wait in [chat]'s box as a message
 * waiting for the connection; the outbox sends each once when Hermes answers again, and its answer comes in the chat (no call back).
 */
internal suspend fun keepUnsentWork(cache: dev.hermes.android.data.ProjectionCache, chat: Scope, work: List<QueuedMessage>, currentSignIn: () -> Boolean): Boolean {
    if (work.isEmpty()) return true
    if (chat.session.isBlank() || !currentSignIn()) return false
    // Check again inside the projection transaction, through the same cache lock as account cleanup.
    return cache.changeBox(chat) { saved ->
        if (!currentSignIn()) return@changeBox null
        val box = saved ?: Draft()
        val existing = box.queued.mapTo(mutableSetOf()) { it.submissionId }
        val waiting = work.filter { existing.add(it.submissionId) }
            .map { it.copy(createdAt = System.currentTimeMillis(), outcome = dev.hermes.android.OFFLINE_OUTCOME) }
        box.copy(queued = box.queued + waiting)
    } != null
}
private const val CALL_NOT_SENT_ONE = "1 request wasn't sent before the call ended."
private const val CALL_NOT_SENT = "{1} requests weren't sent before the call ended."
private const val CALL_UNKNOWN_ONE = "{0} couldn't confirm 1 request. Check the chat before asking again."
private const val CALL_UNKNOWN = "{0} couldn't confirm {1} requests. Check the chat before asking again."
private const val CALL_MIC_MAY_BE_ON = "The microphone may still be on. Close Beacon if it stays on."
/** What a call that ended leaves to say; [text] is [callText]. */
internal fun callEndNotSentText(count: Int, text: (String) -> String): String = text(if (count == 1) CALL_NOT_SENT_ONE else CALL_NOT_SENT).replace("{1}", "$count")
internal fun callEndUnknownText(count: Int, text: (String) -> String): String = text(if (count == 1) CALL_UNKNOWN_ONE else CALL_UNKNOWN).replace("{1}", "$count")

/** Whether the call can reach Hermes; once it can again, the "Lost Hermes" line of that outage goes (device round 2). */
internal fun CallState.withHermesLink(reachable: Boolean): CallState =
    copy(hermesUnreachable = !reachable, error = if (reachable && error == CALL_LOST_HERMES) "" else error)
/** A hold that begins or ends takes along that Android refused the last Resume; any other line is still for him to read. */
internal fun CallState.withoutResumeLine(): CallState = if (error == CALL_NOT_RESUMED) copy(error = "") else this
private val SHARING_LINES = setOf("Screen sharing stopped.", "Screen sharing didn't start.", "Screen sharing isn't available.", "Camera stopped.", "Camera didn't start.")
/** Sharing again takes away what the last share ended with. */
internal fun CallState.withoutSharingLine(): CallState = if (error in SHARING_LINES) copy(error = "") else this
internal fun CallState.withServerWarning(message: String, eventCallId: String, authorizedCallId: String): CallState {
    if (!active || callId.isBlank() || callId != authorizedCallId || eventCallId.isNotBlank() && eventCallId != callId || message.isBlank() || message.length > 240) return this
    return copy(error = message)
}
// Normal syncing stays quiet, and a saved call has its tick on the ended card; only a gap or the saving itself is worth a line.
internal fun CallState.transcriptLabel(): String = when (transcriptStatus) {
    "partial", "unavailable", "failed" -> "Some of this call wasn't saved to the chat"
    "finalizing" -> "Saving to the chat"
    else -> ""
}
internal fun CallState.afterCleanupFailure(error: Throwable): CallState =
    if (error is ApiFailure && error.status == 404) this else copy(error=listOf(this.error, "Call ended.").filter(String::isNotBlank).distinct().joinToString(" "))
internal fun finishCallOnce(closed: AtomicBoolean, fence: () -> Unit = {}, finish: (Throwable?) -> Unit): Boolean {
    if (!synchronized(closed) { closed.compareAndSet(false, true) }) return false
    val fenceFailure = runCatching(fence).exceptionOrNull()
    finish(fenceFailure)
    return true
}
internal suspend fun awaitCallTeardown(destroyed: Deferred<Unit>, timeoutMillis: Long = 45_000, current: () -> Boolean) {
    check(withTimeoutOrNull(timeoutMillis) { destroyed.await();true } == true) { "The previous call is still closing. Wait a moment and try again." }
    check(current()) { "Call start was cancelled" }
}
internal suspend fun awaitHandoffVisibility(visible: StateFlow<Boolean>, closing: StateFlow<Boolean>) {
    combine(visible, closing) { _, _ -> visible.value || closing.value }.first { it }
    if (closing.value) throw CancellationException("Voice switch cancelled")
}

internal suspend fun awaitHandoffTeardown(destroyed: Deferred<Unit>, current: () -> Boolean, end: () -> Boolean) {
    if (!current() || !end()) throw CancellationException("Voice switch cancelled")
    awaitCallTeardown(destroyed, current = current)
}

internal suspend fun StateFlow<CallState>.awaitVisionCall(requestId: String, current: () -> Boolean): String = first {
    check(current() && it.clientRequestId == requestId) { "Voice switch cancelled" }
    check(it.error.isBlank()) { it.error }
    check(it.active) { "Voice switch cancelled" }
    it.callId.isNotBlank() && it.visionAvailable && (it.state == "listening" || it.state == "speaking")
}.callId

internal fun CallTrust.rejoinContext(rejoin: CallRejoin?, words: List<CallTranscript>) =
    if (trusted()) rejoin to words else null to emptyList()

internal suspend fun finishTranscriptSyncForCleanup(finish: suspend () -> Boolean): Boolean = runCatching { finish() }.getOrDefault(false)
internal suspend fun confirmHostCallCleanup(request: suspend (String) -> JSONObject): Boolean =
    withTimeoutOrNull(20_000) {
        repeat(2) {
            for(method in listOf("DELETE","GET")) {
                val receipt=try { withTimeoutOrNull(5_000) { request(method) } }
                catch(error:CancellationException) { throw error }
                catch(_:Exception) { null }
                if(receipt?.optBoolean("closed")==true||receipt?.optString("status")=="closed") return@withTimeoutOrNull true
            }
        }
        false
    } ?: false
internal fun CallState.afterOwnedCleanupFailure(error: Throwable, ownsCall: Boolean): CallState =
    if (ownsCall) afterCleanupFailure(error) else this
internal fun CallState.afterTerminalControls(fenceFailure: Throwable?): CallState = copy(
    held=false,muted=false,userSpeaking=false,remoteSpeaking=false,localAudioLevel=null,remoteAudioLevel=null,
    routes=emptyList(),route="",cameraRear=false,cameraCanFlip=false,overlayPermissionMissing=false,toolApprovals=emptyList(),handoffs=emptyList(),hermesUnreachable=false,
    error=listOf(error,if(fenceFailure!=null) "Call ended. Some of it may not be saved." else "")
        .filter(String::isNotBlank).distinct().joinToString(" "))
internal fun cameraMayShare(requested: Boolean, visible: Boolean, held: Boolean, closed: Boolean): Boolean =
    requested && visible && !held && !closed

/**
 * One call being started. [admission] is Hermes' grant, which runs alongside the voice connection: [grant] is empty until
 * it lands. [tappedAt] is the owner's tap on `elapsedRealtime`, the one origin for the call's timing; [warm] is the live
 * session opened before the tap and [context] the conversation's context read before it; [early] holds the stages
 * reported before the call had an id.
 */
internal class CallSpec(val client: BeaconClient, val admission: Deferred<JSONObject>, val incoming: Boolean = false, val credentials: VoiceSessionCredentials? = null,
    val tappedAt: Long = 0, val warm: LiveSession? = null, val context: JSONObject? = null, val conversation: String = "",
    val early: MutableList<JSONObject> = java.util.Collections.synchronizedList(mutableListOf()),
    /** Where this conversation's phone requests come from: the assistant overlay when it started the call, else the call itself. */
    val phoneOrigin: dev.hermes.android.phone.PhoneOrigin = dev.hermes.android.phone.PhoneOrigin.LiveCall,
    /** Whether the phone was unlocked when the call started, or since; until then no tool runs and the brief holds nothing private. Held back unless a start says otherwise. */
    val trust: CallTrust = CallTrust { true },
    /** An authenticated, scoped context read started before the service/Telecom pipeline; never used until the normal call boundary validates it. */
    val earlyContext: Deferred<JSONObject?>? = null, val earlyContextAt: Long = 0,
    /** A chat prepared for this tap; a start that never becomes active retires it, so a failed tap leaves no hidden chat behind. */
    val preparedFresh: dev.hermes.android.data.NativeSessionBinding? = null,
    /** The client that prepared [preparedFresh]: its native connection holds the binding the verified delete resumes. */
    val preparedClient: BeaconClient? = null,
    /** When the grant attempt started: the connect deadline counts from here (the tap when no attempt started). */
    val admissionAt: Long = 0,
    /** Mints a fresh token for the same live call when a phone with no key reconnects. */
    val refreshGrant: (suspend () -> JSONObject?)? = null,
    /** A retry within two minutes of a dropped call: replay its grant, provider handle and transcript. */
    val rejoin: CallRejoin? = null) {
    constructor(client: BeaconClient, grant: JSONObject) : this(client, CompletableDeferred(grant))
    val grant: JSONObject get() = if (admission.isCompleted && !admission.isCancelled) runCatching { admission.getCompleted() }.getOrElse { JSONObject() } else JSONObject()
}

/** Whether the chat's own row allows the verified retire: it holds no words, and the unused viewer only takes hidden ones. */
internal fun freshConversationCanBeRetired(details: JSONObject, mustStayHidden: Boolean): Boolean =
    details.optInt("message_count", -1) == 0 &&
        (!mustStayHidden || dev.hermes.android.data.nativeSessionFlag(details, "hidden"))

/**
 * REVIEW-DELTA6-129 SHOULD 1: what this app held for a prepared chat when its start failed. [typed] is composed text or files that are not
 * queued yet, [drafts] the draft's waiting rows. Any word here means the chat must not be retired.
 */
internal data class PreparedShellWords(val send: Boolean, val drafts: Int, val outbox: Boolean, val typed: Boolean = false) {
    val none: Boolean get() = !send && drafts == 0 && !outbox && !typed
}

/**
 * REVIEW-DELTA6-129 SHOULD 1: deletes [prepared] only while it is still the empty chat the call prepared: the verified delete for a chat prepared
 * for a call that never made it to active. [mustStayHidden] is the unused-viewer rule; a tapped call retires its chat after the tap published it.
 *
 * A canonical chat is fenced on the revision its snapshot read: a first message that lands between the read and the delete moves the revision and
 * Hermes refuses (revision_conflict, stale_generation, session_busy or unknown_execution), so the chat stays. A chat without that authority reads
 * its row again immediately before the legacy delete, and the owner's own activity for it since the tap ([words]) aborts too: a send, a draft's
 * waiting rows or an outbox row. Words written by another device between the re-read and the delete remain possible on the legacy path only.
 */
internal suspend fun retireFreshConversation(client: BeaconClient, prepared: dev.hermes.android.data.NativeSessionBinding,
                                             mustStayHidden: Boolean = true, words: PreparedShellWords) {
    if (prepared.scope != client.scope) return
    // The owner's own words reached this chat since the tap: it is not the untouched shell any more.
    if (!words.none) return
    withTimeoutOrNull(5_000) {
        try {
            val lease = client.nativeTurnLease(prepared.storedSessionId, prepared.runtimeSessionId)
            val details = client.nativeGet("/api/sessions/${prepared.storedSessionId}", mapOf("profile" to prepared.scope.profile))
            if (!freshConversationCanBeRetired(details, mustStayHidden)) return@withTimeoutOrNull
            if (lease.authority) {
                val snapshot = client.nativeTurnRpc(lease, "session.resume", JSONObject().put("session_id", prepared.runtimeSessionId).put("omit_messages", true))
                require(dev.hermes.android.data.nativeSessionBinding(client.scope, snapshot) == prepared) { "Conversation identity changed; nothing was deleted." }
                val revision = dev.hermes.android.data.nativeReplayNumber(snapshot.opt("revision"))?.takeIf { it >= 0 }
                    ?: error("The chat has no revision to fence its delete on")
                val generation = dev.hermes.android.data.nativeReplayNumber(snapshot.opt("execution_generation"))?.takeIf { it >= 0 }
                    ?: error("The chat has no generation to fence its delete on")
                // The app's own delete fence: a word that lands after this read moves the revision and Hermes refuses the delete.
                val result = client.nativeTurnRpc(lease, "session.mutate", JSONObject().put("session_id", prepared.runtimeSessionId)
                    .put("profile", prepared.scope.profile)
                    .put("request_id", java.util.UUID.randomUUID().toString())
                    .put("expected_revision", revision)
                    .put("expected_generation", generation)
                    .put("operation", "delete")
                    .put("payload", JSONObject()))
                require(result.string("session_id") == prepared.runtimeSessionId && result.string("operation") == "delete") { "Deletion was not confirmed." }
                require(result.optJSONArray("deleted_ids")?.let { ids -> (0 until ids.length()).any { ids.optString(it) == prepared.storedSessionId } } == true) { "Deletion was not confirmed." }
            } else {
                // No revision fence on this gateway: resume and close the chat as the app's legacy delete does, then read its row again immediately
                // before the delete. A word that arrived since the first read is seen here and the chat stays.
                val fresh = client.nativeRpc("session.resume", json("session_id" to prepared.storedSessionId, "omit_messages" to true, "close_on_disconnect" to false))
                val target = dev.hermes.android.data.nativeSessionBinding(client.scope, fresh)
                require(target.storedSessionId == prepared.storedSessionId) { "Conversation identity changed; nothing was deleted." }
                require(fresh.opt("running") is Boolean) { "Refresh this chat to see if the reply is still running." }
                require(fresh.opt("running") == false && fresh.opt("inflight") in listOf(null, JSONObject.NULL) && fresh.opt("queued") in listOf(null, JSONObject.NULL)) { "Stop the reply before deleting this chat." }
                val closed = client.nativeRpc("session.close", json("session_id" to target.runtimeSessionId))
                require(closed.opt("closed") == true) { "Conversation close was not confirmed." }
                // The re-read is the legacy path's only fence: words that reached the chat since the first read abort here, right before the delete.
                val again = client.nativeGet("/api/sessions/${prepared.storedSessionId}", mapOf("profile" to prepared.scope.profile))
                // An aborted legacy retire leaves the row stored but its runtime closed, and the next open resumes it.
                if (!freshConversationCanBeRetired(again, mustStayHidden)) return@withTimeoutOrNull
                client.nativeRpc("session.delete", json("session_id" to prepared.storedSessionId))
            }

        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { /* The unused conversation remains hidden. */ }
    }
}

/**
 * REVIEW-DELTA6-129 SHOULD 1: what this app holds for [chat] right now, from the rows the app itself writes: a send's pending record, the chat's draft
 * with its typed words, files or waiting rows, and the account's queued and offline outbox lists. Any of them means the chat must stay.
 */
internal fun preparedShellWordsFrom(sendRaw: String?, draftRaw: String?, queuedIds: List<String>, offlineIds: List<String>, chat: String): PreparedShellWords {
    val draft = draftRaw?.let { raw -> runCatching { dev.hermes.android.core.Draft.decodeStored(raw) }.getOrNull() }
    return PreparedShellWords(send = sendRaw != null, drafts = draft?.queued?.size ?: 0,
        typed = draft != null && (draft.text.isNotBlank() || draft.attachments.isNotEmpty()),
        outbox = chat.isNotBlank() && (chat in queuedIds || chat in offlineIds))
}

/** The saved rows [preparedShellWords] asks for, so a JVM fixture can drive the same wiring without Room's transaction executor. */
internal typealias ShellWordsReader = suspend (Scope, List<String>) -> Map<String, String>

/**
 * REVIEW-FIX6-129 MUST 1: what the app holds for [prepared]'s own chat right now. The draft and the send's pending record are read at the chat's
 * scope, where the composer and [dev.hermes.android.BeaconViewModel] write them, and the account's queued and offline outbox lists keep only the
 * rows that name this chat. Any of them means the chat is not the untouched shell the call prepared.
 */
internal suspend fun preparedShellWords(prepared: dev.hermes.android.data.NativeSessionBinding, read: ShellWordsReader): PreparedShellWords {
    val chat = prepared.scope.session(prepared.storedSessionId)
    val saved = read(chat, listOf("draft", "pending"))
    val outbox = read(chat.copy(session = ""), listOf(dev.hermes.android.QUEUED_OUTBOX_KIND, dev.hermes.android.OFFLINE_OUTBOX_KIND))
    return preparedShellWordsFrom(saved["pending"], saved["draft"],
        dev.hermes.android.data.outboxIds(outbox[dev.hermes.android.QUEUED_OUTBOX_KIND]),
        dev.hermes.android.data.outboxIds(outbox[dev.hermes.android.OFFLINE_OUTBOX_KIND]), prepared.storedSessionId)
}

/** REVIEW-FIX6-129 MUST 2: a prepare or start that never took [prepared] retires it with the words the app already holds for it, on every failed-tap leg. */
internal suspend fun retireUnstartedPreparedChat(client: BeaconClient, prepared: dev.hermes.android.data.NativeSessionBinding,
                                                 mustStayHidden: Boolean = false, read: ShellWordsReader) {
    val words = recoverStorage { preparedShellWords(prepared, read) } ?: return
    retireFreshConversation(client, prepared, mustStayHidden = mustStayHidden, words = words)
}

/** What the owner reads when the phone itself can't start a call; {0} is the assistant's name. The precise reason stays in diagnostics. */
internal const val CALL_START_FAILED = "Couldn't start the call"
/** How long the steps before the voice connection may take before the start ends with [CALL_START_FAILED]. */
internal const val TRANSPORT_START_LIMIT_MS = 12_000L
internal const val CALL_ALREADY_ON = "{0} is already on a call."
internal const val CALL_STILL_CONNECTING = "{0} is still connecting."
internal const val CALL_ALLOW_MIC = "Allow the microphone to call {0}."
internal const val CALL_STILL_ENDING = "The last call is still ending. Try again in a moment."
internal const val CALL_MIC_STILL_ON = "The last call's microphone is still on. Stop Beacon in Android's active apps first."
internal const val CALL_INVITATION_ENDED = "This call has already ended."
internal const val CALL_SIGN_IN_TO_ANSWER = "Sign in again to answer."
internal const val CALL_OPEN_TO_ANSWER = "Open Beacon to finish answering {0}."
internal const val CALL_ANDROID_REFUSED = "Android couldn't start the call. Open Beacon and try again."
internal const val CALL_NOT_RESUMED = "Couldn't resume the call."
internal const val CALL_SIGN_IN_AND_MIC = "Sign in and allow the microphone before calling {0}."
/** Hermes asks something in the call's chat; the service puts the name in. */
internal const val CALL_NEEDS_ANSWER = "{0} needs your answer. Open the chat."
/** The owner's line for [template], in the phone's language, with the assistant's name. */
internal fun callText(context: Context, template: String, name: String = ""): String =
    dev.hermes.android.push.serviceText(context, template).replace("{0}", name.ifBlank { dev.hermes.android.data.currentAssistantName })
/** Every fixed line a call's start, failure or end can show, so the translation test checks each one. */
internal val CallFailureStrings = listOf(CALL_START_FAILED, CALL_ALREADY_ON, CALL_STILL_CONNECTING, CALL_ALLOW_MIC, CALL_STILL_ENDING, CALL_MIC_STILL_ON,
    CALL_INVITATION_ENDED, CALL_SIGN_IN_TO_ANSWER, CALL_OPEN_TO_ANSWER, CALL_ANDROID_REFUSED, CALL_SIGN_IN_AND_MIC,
    CALL_HERMES_NO_ANSWER, CALL_VOICE_NO_ANSWER, CALL_SIGN_IN_EXPIRED, CALL_MIC_FAILED, CALL_DROPPED, CALL_VOICE_STOPPED, MISSING_VOICE_KEY_MESSAGE, dev.hermes.android.data.APP_CONNECTION_ERROR,
    CALL_NEEDS_ANSWER, CALL_NOT_SENT_ONE, CALL_NOT_SENT, CALL_UNKNOWN_ONE, CALL_UNKNOWN, CALL_MIC_MAY_BE_ON)
/** A call the phone refused to start; its message is the owner's line, already translated. */
internal class CallStartRefused(text: String) : IllegalStateException(text)
/** The line a call start that failed shows: a refusal's own line as it is, a known call line in the phone's language, else a generic one. */
internal fun callStartFailureLine(error: Throwable, translate: (String) -> String): String =
    if (error is CallStartRefused) error.message.orEmpty() else translate(error.message?.takeIf { it in CallStrings || it in CallFailureStrings } ?: CALL_START_FAILED)

/**
 * The line a call leaves on [CallState.error] once it is not live (a refused start, an ended call) belongs to a call nobody can answer when its ring
 * window is over. The controller outlives every screen, so without an end each screen that opened later showed the same line again, over the chat.
 */
internal object CallLine {
    @Volatile private var lifetimeOverride: Long? = null
    /** How long the line of a call that is not live stays: a call's ring window. */
    fun lifetimeMs(): Long = if (dev.hermes.android.BuildConfig.DEBUG) lifetimeOverride ?: RelayCallback.RING_WINDOW_MS else RelayCallback.RING_WINDOW_MS
    /** Debug builds only: a device test shortens the life to watch the line go. Null restores the ring window. */
    fun lifetimeForTest(millis: Long?) { check(dev.hermes.android.BuildConfig.DEBUG); lifetimeOverride = millis }
}
/** The line of a call that is not live. A failed call keeps its reason on its own panel until the owner closes it; that is not a line. */
internal fun CallState.idleLine(): String = if (active || failureReason.isNotBlank()) "" else error
/** Clears each line of a call that is not live once [lifetimeMs] has passed; a call starting, or a newer line, is left alone. Runs until cancelled. */
internal suspend fun fadeIdleLines(state: MutableStateFlow<CallState>, lifetimeMs: () -> Long = CallLine::lifetimeMs) {
    state.map { it.idleLine() }.distinctUntilChanged().collectLatest { line ->
        if (line.isBlank()) return@collectLatest
        delay(lifetimeMs())
        state.update { if (it.idleLine() == line) it.copy(error = "") else it }
    }
}
/** Tells a screen whether a line is new to the owner: each line is shown once, wherever and however many times a screen opens, and again after it cleared. */
internal class LineOnce {
    private var shown = ""
    @Synchronized fun isNew(line: String): Boolean {
        if (line.isBlank()) { shown = ""; return false }
        if (line == shown) return false
        shown = line
        return true
    }
}

/** [ownerName] lets the grant's greeting use the name the owner typed in Beacon, as the call context does. */
internal fun phoneKeyCallBody(provider:String,profile:String,conversationId:String?,ownerName:String="",clientRequestId:String?=null,needsToken:Boolean=false):JSONObject {
    require(voiceProviderSupported(provider))
    return JSONObject().put("profile",profile).put("voice_provider",provider).put("client_key",true).apply {
        conversationId?.let { put("conversation_id",it) }
        ownerName.trim().takeIf { it.isNotEmpty() }?.let { put("owner_name",it) }
        clientRequestId?.let { put("client_request_id",it) }
        if (needsToken) put("voice_token",true)
    }
}
internal fun phoneKeyAnswerBody(provider:String,needsToken:Boolean=false,clientRequestId:String?=null):JSONObject {
    require(voiceProviderSupported(provider))
    return JSONObject().put("voice_provider",provider).put("client_key",true).apply {
        if (needsToken) put("voice_token",true)
        clientRequestId?.let { put("client_request_id",it) }
    }
}

/**
 * A tool receipt as the call's timeline stores it, with the lost link's cause (LINK-121) when this call's plugin keeps it ([voice]'s own
 * context advertises `call_capabilities.tool_receipt_cause`); an older plugin would refuse the whole event batch over it.
 */
internal fun callTimelineReceipt(value: JSONObject, voice: DirectVoice?): JSONObject? = timelineToolReceipt(value, voice?.takesReceiptCause == true)

/** One row of a call's tool log: what the call engine reported for a request, at [elapsedMs] from the tap. */
internal fun toolLogEntry(value: JSONObject, elapsedMs: Long): JSONObject = JSONObject().put("elapsed_ms", elapsedMs).apply {
    for (key in listOf("request_id", "tool_name", "status", "error_code", "ran_on_hermes", "detail", "log_only", "cause_class")) if (value.has(key)) put(key, value.get(key))
    // Hermes' own execute time for the request (a v3 receipt's server_ms), for the tool budget of live timing (device round 1).
    value.optJSONObject("server_ms")?.optDouble("execute")?.takeIf { !it.isNaN() }?.let { put("execute_ms", it) }
}

/** Applies one change to the call's state under [lock] and hands each new transition to [sink], so a minimised call still buzzes. */
internal fun applyCallChange(lock: Any, state: MutableStateFlow<CallState>, tracker: CallHapticTracker,
    change: (CallState) -> CallState, sink: (CallHapticEvent) -> Unit) {
    val events = synchronized(lock) {
        val next = change(state.value)
        val observed = tracker.observe(next)
        state.value = next
        observed
    }
    events.forEach(sink)
}

class CallController(private val app: BeaconApplication) {
    internal val keptCaptions get() = app.cache.keptCallCaptions
    // Every live session, warm or not, declares the phone tools that are switched on in Phone access.
    init { PhoneVoiceTools.attach(app) }
    private val _state = MutableStateFlow(CallState())
    val state = _state.asStateFlow()
    private val callHaptics = CallHapticTracker()
    private val stateLock = Any()
    private fun changeState(change: (CallState) -> CallState) = applyCallChange(stateLock, _state, callHaptics, change) { performCallHaptic(app, it) }
    @Volatile internal var spec: CallSpec? = null
    @Volatile internal var service: BeaconCallService? = null
    @Volatile var ownerScope: Scope? = null
        set(value) {
            val account=field?.copy(session="")!=value?.copy(session="")
            field=value; service?.refreshOverlay()
            // Sign-out, another owner or profile: the warm session belongs to the old account and closes.
            if(account) prewarm.changed()
        }
    /** The words typed in the call's phone view and not sent, after the request id of their call: they outlast the view, and no other call shows them. */
    internal val phoneWords = androidx.compose.runtime.mutableStateOf("" to "")
    private val approvalCards = ApprovalCardsOnScreen()
    /**
     * An approval's card reports here when it is really on screen (drawn on a started screen) and when it leaves or its screen stops.
     * An approval shows as that card, or as a notification when no card of it is on screen, or the screen is off.
     */
    fun approvalCardShown(requestId: String, shown: Boolean) { if (approvalCards.set(requestId, shown)) service?.refreshToolNotification() }
    internal fun approvalCardOnScreen(requestId: String) = approvalCards.shown(requestId) && app.getSystemService(android.os.PowerManager::class.java).isInteractive
    internal fun approvalUiVisible(requestId: String, account: Scope): Boolean = uiVisible ||
        (approvalCardOnScreen(requestId) && dev.hermes.android.agentphone.AgentPhoneActivity.showsAccount(account) &&
            !app.getSystemService(KeyguardManager::class.java).isDeviceLocked)
    fun minimize(expectedId: String) { if(state.value.callId==expectedId) service?.minimize(expectedId) }
    fun resumeWindow() { service?.restoreWindow() }
    private val callOnResume = java.util.concurrent.atomic.AtomicReference<String?>(null)
    /** The owner left the agent phone during a call: the screen coming back opens that call's live surface once. */
    internal fun requestCallOnResume(id: String) { if (id.isNotBlank()) callOnResume.set(id) }
    internal fun takeCallOnResume(): String? = callOnResume.getAndSet(null)
    fun refreshOverlayPermission() { changeState { it.withOverlayPermission(android.provider.Settings.canDrawOverlays(app)) } }
    /** The lock-screen dialer is on screen: a call answered there has a window, like one answered in the app. */
    @Volatile var dialerVisible = false
    /** A window of Beacon's shows the call: its own screen, which sets this, or the side button's overlay. */
    private val activityVisible = MutableStateFlow(false)
    @Volatile var uiVisible = false
        get() = field || overlayVisible
        set(value) { field = value; activityVisible.value = value; windowChanged() }
    /** The side button's overlay shows, with the screen on. It outlives Beacon's own screen under it, which stops as the phone locks. */
    @Volatile var overlayVisible = false
        // Back on, it is the call's window again: the bubble the dark screen asked for goes.
        set(value) { if (field != value) { field = value; windowChanged(); if (value) service?.restoreWindow() } }
    private fun windowChanged() {
        // Invalidate before minimize starts its first asynchronous authorization read.
        service?.refreshOverlay()
        service?.refreshToolNotification()
        if (!uiVisible) { if (backgroundNeedsBubble(state.value,false)) service?.minimize(state.value.callId) else service?.camera(false) }
    }
    private val _cameraTrack = MutableStateFlow<android.graphics.Bitmap?>(null)
    val cameraTrack = _cameraTrack.asStateFlow()
    fun cameraPreview(callId:String,view:android.view.TextureView,attached:Boolean) {
        val current=state.value
        if(callId.isNotBlank()&&current.active&&current.callId==callId) service?.cameraPreview(callId,view,attached)
    }
    internal fun cameraTrack(owner: BeaconCallService, track: android.graphics.Bitmap?) { if (service === owner) _cameraTrack.value = track }
    fun camera(value: Boolean) { service?.camera(value) }
    fun decideTool(callId: String, requestId: String, proposalId: String, decision: String) { callCardAnsweredAt = android.os.SystemClock.elapsedRealtime(); if (state.value.callId == callId && decision in setOf("approve", "approve_call", "deny")) service?.decideTool(requestId, proposalId, decision) }
    /** The phone locked, or its screen went off, on [requestId]'s countdown: from here on, wherever the card is drawn, that call waits for the owner's tap. */
    fun stopCountdown(requestId: String) = update { it.copy(toolApprovals = it.toolApprovals.map { p -> if (p.requestId == requestId) p.copy(phone = p.phone?.copy(countdown = 0)) else p }) }
    fun flipCamera() { service?.flipCamera() }
    fun beginScreenConsent(expectedId: String): Long = service?.beginScreenConsent(expectedId) ?: 0L
    fun screenConsent(expectedId: String, token: Long, consent: Intent?, retry: () -> Unit = {}) { service?.screenConsent(expectedId,token,consent,retry) }
    fun stopScreen() { service?.stopScreen() }
    fun previewFailed(expectedCall: String) { service?.previewFailed(expectedCall) }
    private val starting = MutableStateFlow(false)
    private val switching = AtomicBoolean(false)
    private val epoch = java.util.concurrent.atomic.AtomicLong()
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures)
    internal fun replayEndedCaptions(client: BeaconClient, chat: Scope) {
        if (chat.origin in HermesReach.origins.value) return
        background.launch {
            keptCaptions.replay(client) { ownerScope?.sameAccount(chat) == true && chat.origin !in HermesReach.origins.value }
        }
    }
    /** Each call start, kept until a Hermes that takes start diagnostics has it (calls contract section 5). */
    internal val startDiagnostics by lazy { CallStartDiagnostics(java.io.File(app.noBackupFilesDir, "call-start-diagnostics.json")) }
    /** Keeps the next call ready while a call entry is on screen ([VoicePrewarm]); each context it reads says what that Hermes takes. */
    internal val prewarm = CallPrewarm(app, { ownerScope }, { _state.value.active || starting.value }, contextRead = { client, context ->
        startDiagnostics.learned(client.scope, context)
        if (startDiagnostics.takes(client.scope)) sendStartDiagnostics(client)
    }, callStarting = { starting.value })
    /** The call-start stages of the current call, as they were reported, and its tap on `elapsedRealtime` (live timing reads them). */
    internal val stageLog = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    /** The current call's tool receipts as the call engine reported them, with the time from the tap (live timing and device tests read them). */
    internal val toolLog = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    internal fun toolEvent(value: JSONObject) {
        if (toolLog.size >= 256) return
        toolLog.add(toolLogEntry(value, android.os.SystemClock.elapsedRealtime() - tappedAt))
    }
    private var diagnosticsJob: Job? = null
    /**
     * Sends [client]'s account's unsent start rows. While a row cannot be sent it tries again every few seconds for two minutes,
     * so a start that failed for want of Hermes is on record soon after the link returns.
     */
    internal fun sendStartDiagnostics(client: BeaconClient) {
        val account = client.scope.copy(session = "")
        synchronized(this) {
            if (diagnosticsJob?.isActive == true) return
            diagnosticsJob = background.launch {
                val until = android.os.SystemClock.elapsedRealtime() + 120_000
                while (isActive && app.auth.read(account.origin).authorizesPushSource(account)) {
                    if (startDiagnostics.flush(account, client::nativeRequest)) return@launch
                    if (!startDiagnostics.takes(account) || android.os.SystemClock.elapsedRealtime() > until) return@launch
                    delay(3_000)
                }
            }
        }
    }
    /**
     * Keeps one row for the start of [call] (connected, failed or cancelled): its stages from [stageLog] and, for a failure, the
     * line it showed ([shownLine], before translation). A refusal before the grant was sent leaves no row.
     */
    internal fun recordStart(call: CallSpec, failed: Boolean, shownLine: String?) {
        val account = call.client.scope.copy(session = "")
        val allStages = stageLog.toList()
        if (allStages.none { it.optString("stage") == "grant_sent" }) return
        val context = call.context ?: call.earlyContext?.takeIf { it.isCompleted && !it.isCancelled }?.let { runCatching { it.getCompleted() }.getOrNull() }
        val tappedAtEpoch = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - call.tappedAt)
        val callId = call.grant.optString("call_id")
        // A hang-up can end the call from the main thread: the store's disk work runs in the background.
        background.launch {
            context?.let { startDiagnostics.learned(account, it) }
            // A Hermes without the capability refuses a row that carries network samples, so they are left out there.
            val stages = startStagesFor(allStages, startDiagnostics.takesNetwork(account))
            val row = callStartRow(java.util.UUID.randomUUID().toString(), callId, tappedAtEpoch, call.credentials?.provider.orEmpty(),
                when { call.incoming -> "callback_answer"; call.phoneOrigin == dev.hermes.android.phone.PhoneOrigin.Overlay -> "overlay"; else -> "tap" },
                dev.hermes.android.BuildConfig.VERSION_NAME, startDiagnostics.contract(account), stages, failed, shownLine)
            runCatching { startDiagnostics.record(account, row) }
            if (startDiagnostics.takes(account)) sendStartDiagnostics(call.client)
        }
    }
    @Volatile internal var tappedAt = 0L
        private set
    /** Which call line a screen has been told about ([lineIsNew]); declared before the collectors in init that reset it. */
    private val shownLines = LineOnce()
    init {
        VoicePrewarm.engine = prewarm
        // A new key or voice changes the live session's setup.
        background.launch { VoiceKeyStore.changes.drop(1).collect { prewarm.changed() } }
        // 1.1.22 kept synthesized greetings on the phone; calls no longer play them, so they are removed once.
        background.launch { runCatching { java.io.File(app.noBackupFilesDir, "voice-greetings").takeIf { it.exists() }?.deleteRecursively() } }
        // The line a refused or ended call leaves here (state is the app's, not a screen's) goes with its ring window, so no later screen shows it.
        background.launch { fadeIdleLines(_state) }
        // Whoever cleared a line, the next one with the same words is a new line again, even if no chat was open to see it clear.
        background.launch { _state.map { it.error }.distinctUntilChanged().collect { if (it.isBlank()) shownLines.isNew("") } }
    }
    /** True the first time a screen asks about [line]: the chat shows a call's line once, however many times it is opened. */
    fun lineIsNew(line: String): Boolean = shownLines.isNew(line)
    private suspend fun readOwnerName(): String = try { app.preferences.data.first().let(dev.hermes.android.data.AppPreferences::read).ownerName }
        catch(error:CancellationException) { throw error } catch(_:Exception) { "" }
    /** A stage reported before the service took the call: kept with the call and uploaded once it has an id. */
    private fun earlyStage(pending: MutableList<JSONObject>, stage: String, tappedAt: Long, provider: String) {
        val value = JSONObject().put("type", "media_diagnostic").put("stage", stage).put("elapsed_ms", android.os.SystemClock.elapsedRealtime() - tappedAt)
            .put("provider", provider).put("attempt", 0)
        pending.add(value); stageLog.add(value)
    }
    /** The grant found no Hermes: kept for the start's diagnostics row only, never for the call timeline (whose stage list lacks it). */
    private fun unreachable(tappedAt: Long, provider: String, error: Throwable) {
        stageLog.add(JSONObject().put("type", "media_diagnostic").put("stage", "reach_failed").put("elapsed_ms", android.os.SystemClock.elapsedRealtime() - tappedAt)
            .put("provider", provider).put("attempt", 0).put("error_code", diagnosticErrorCode(error)).put("cause_class", voiceTransportCause(error)))
    }
    internal suspend fun prepareFreshConversation(client: BeaconClient): dev.hermes.android.data.NativeSessionBinding {
        // A titled create opens the existing chat with that title on canonical Hermes.
        val entry = client.nativeCreate(JSONObject().put("hidden", true))
        try {
            val details = client.nativeGet("/api/sessions/${entry.storedSessionId}", mapOf("profile" to entry.scope.profile))
            require(details.optInt("message_count", -1) == 0)
            if (!dev.hermes.android.data.nativeSessionFlag(details, "hidden")) setFreshConversationHidden(client, entry, true)
            return entry
        } catch (error: Exception) {
            background.launch { discardFreshConversation(client, entry) }
            throw error
        }
    }

    private suspend fun setFreshConversationHidden(client: BeaconClient, entry: dev.hermes.android.data.NativeSessionBinding, hidden: Boolean) {
        require(entry.scope == client.scope)
        client.call("/api/session/archive", method = "POST",
            data = JSONObject().put("session_id", entry.storedSessionId).put("archived", hidden))
    }

    internal suspend fun discardFreshConversation(client: BeaconClient, prepared: dev.hermes.android.data.NativeSessionBinding) {
        // REVIEW-FIX6-129 MUST 2: this failed prepare goes through the same word check as every other unstarted chat.
        retireUnstartedPreparedChat(client, prepared, mustStayHidden = true, read = app.cache::readMany)
    }

    suspend fun start(client: BeaconClient, conversationId: String? = null,
        phoneOrigin: dev.hermes.android.phone.PhoneOrigin = dev.hermes.android.phone.PhoneOrigin.LiveCall,
        preparedFresh: dev.hermes.android.data.NativeSessionBinding? = null,
        rejoin: CallRejoin? = null, seedTranscripts: List<CallTranscript> = emptyList()) {
        val tappedAt=android.os.SystemClock.elapsedRealtime()
        try {
            check(!switching.get()) { "Wait for the voice model switch to finish" }
            val keyStore=VoiceKeyStore(app)
            // A phone key is optional: without one the call's grant supplies a short-lived Hermes token.
            val provider=rejoin?.provider?.takeIf { rejoin.clientRequestId.isNotBlank() && rejoin.callId.isNotBlank() }
                ?: keyStore.settings(client.scope.profile).provider
            val credentials=withContext(Dispatchers.IO) { keyStore.callSession(client.scope.profile, provider, client.scope, client) }
            if (preparedFresh != null) {
                require(conversationId == null && preparedFresh.scope == client.scope)
                if (!client.signInPermit().invoke {}) throw CancellationException("Sign-in changed")
            }
            start(client, null, preparedFresh?.storedSessionId ?: conversationId, credentials, tappedAt, phoneOrigin, preparedFresh, rejoin, seedTranscripts)
        } catch (error: Throwable) {
            // The tap already took this chat from the viewer: a start the service never took must not leave it in History.
            preparedFresh?.let { entry -> background.launch { retireUnstartedPreparedChat(client, entry, read = app.cache::readMany) } }
            throw error
        }
        if (preparedFresh != null) background.launch {
            // Publishing the conversation in History can run beside the grant and the live greeting.
            try { withTimeoutOrNull(15_000) { setFreshConversationHidden(client, preparedFresh, false) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* The call keeps its admitted conversation. */ }
        }
    }
    internal suspend fun switchToGemini(expectedId: String, askingChatStillOpen: () -> Boolean): String {
        val before = state.value
        val conversation = before.conversationScope
        require(before.active && before.callId == expectedId && before.voiceProvider == "grok" && conversation != null) { "This Grok call has ended" }
        check(switching.compareAndSet(false, true)) { "A voice switch is already in progress" }
        val replacement = newCallRequestId()
        var client: BeaconClient? = null
        try {
            val previous = checkNotNull(service) { "Wait until the call has connected" }
            val frozen = previous.clientForHandoff(expectedId).also { client = it }
            if (!askingChatStillOpen() || ownerScope != frozen.scope) throw CancellationException("Voice switch cancelled")
            val beforeCheck = epoch.get()
            fun sameOwner() = askingChatStillOpen() && ownerScope == frozen.scope
            val (key, credentials) = withContext(Dispatchers.IO) {
                val keys = VoiceKeyStore(app)
                val available = keys.callKeyAvailability("gemini", conversation.profile, frozen)
                available to if (available == VoiceKeyAvailability.Available)
                    keys.callSession(conversation.profile, "gemini", conversation, frozen) else null
            }
            fun stillOld() = sameOwner() && service === previous && !previous.closing.value && state.value.let {
                it.active && it.callId == expectedId && it.conversationScope == conversation
            }
            if (!stillOld() || epoch.get() != beforeCheck) throw CancellationException("Voice switch cancelled")
            when (key) {
                VoiceKeyAvailability.Missing -> throw MissingVoiceKeyException()
                VoiceKeyAvailability.Unanswered -> throw CallStartRefused(callText(app, CALL_HERMES_NO_ANSWER))
                VoiceKeyAvailability.Available -> Unit
            }
            awaitHandoffVisibility(activityVisible, previous.closing)
            val generation = beforeCheck + 1
            if (!stillOld() || !epoch.compareAndSet(beforeCheck, generation)) throw CancellationException("Voice switch cancelled")
            fun switchingHere() = epoch.get() == generation && sameOwner()
            val phoneOrigin = spec?.phoneOrigin ?: dev.hermes.android.phone.PhoneOrigin.LiveCall
            awaitHandoffTeardown(previous.destroyed, ::switchingHere, previous::endForHandoff)
            return checkNotNull(withTimeoutOrNull(45_000) {
                start(frozen, null, conversation.session, checkNotNull(credentials), phoneOrigin = phoneOrigin, requestId = replacement)
                state.awaitVisionCall(replacement, ::switchingHere)
            }) { callText(app, CALL_START_FAILED) }
        } catch (error: Throwable) {
            if (state.value.clientRequestId == replacement) hangup()
            throw error
        } finally {
            client?.closeNative()
            switching.set(false)
        }
    }
    /** A provider refused the rejoin handle: start one fresh call after this call finishes closing. */
    internal fun fallbackFreshRejoin(spec: CallSpec, previous: BeaconCallService) {
        val generation = epoch.get()
        val prior = spec.credentials ?: return
        background.launch {
            try {
                awaitCallTeardown(previous.destroyed) { true }
                val account = ownerScope?.copy(session = "") ?: spec.client.scope.copy(session = "")
                if (generation != epoch.get() || _state.value.active || account != spec.client.scope.copy(session = "")) return@launch
                val credentials = withContext(Dispatchers.IO) {
                    VoiceKeyStore(app).callSession(spec.client.scope.profile, prior.provider, spec.client.scope, recover = false)
                        .copy(model = prior.model, voice = prior.voice)
                }
                val tapped = android.os.SystemClock.elapsedRealtime()
                start(spec.client.detached(), incoming = null, conversationId = spec.conversation.ifBlank { null }, voiceSettings = credentials,
                    tappedAt = tapped, phoneOrigin = spec.phoneOrigin)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                val line = appErrorText(error)
                changeState { it.copy(active = false, state = "idle", failureReason = line, error = line, endedAt = System.currentTimeMillis()) }
            }
        }
    }
    suspend fun answer(source: String, event: String) {
        val tappedAt=android.os.SystemClock.elapsedRealtime()
        check(!switching.get()) { "Wait for the voice model switch to finish" }
        val keyStore=VoiceKeyStore(app)
        val sourceScope=app.push.sourceScope(source)
        check(ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) { "Allow microphone access to answer ${dev.hermes.android.data.currentAssistantName}" }
        require(app.push.claimInvitation(source, event)) { "This ${dev.hermes.android.data.currentAssistantName} invitation has ended" }
        try {
            val (client, route) = callLookup { resolveIncoming(app, source, event) }
            val credentials=withContext(Dispatchers.IO) { keyStore.callSession(sourceScope?.profile.orEmpty(), scope = sourceScope, client = client) }
            start(client, IncomingCall(source, event, route.getLong("expires_at")),voiceSettings=credentials,tappedAt=tappedAt)
        } finally { app.push.retryInvitation(source, event) }
    }
    private suspend fun start(client: BeaconClient, incoming: IncomingCall?, conversationId: String? = null, voiceSettings:VoiceSessionCredentials,
        tappedAt: Long = android.os.SystemClock.elapsedRealtime(), phoneOrigin: dev.hermes.android.phone.PhoneOrigin = dev.hermes.android.phone.PhoneOrigin.LiveCall,
        preparedFresh: dev.hermes.android.data.NativeSessionBinding? = null,
        rejoin: CallRejoin? = null, seedTranscripts: List<CallTranscript> = emptyList(), requestId: String? = null) {
        // Under the name of the call that is up or connecting; with none, never the last call's.
        fun refuse(template: String): Nothing = throw CallStartRefused(callText(app, template, _state.value.run { if (active) callerName else "" }))
        // The last call's camera, screen or microphone release is unconfirmed: nothing new starts until it is.
        if (_state.value.audioStopPending) refuse(CALL_MIC_STILL_ON)
        if (runCatching { requireCameraReleasedForNewCall(_state.value) }.isFailure) refuse(CALL_STILL_ENDING)
        if (_state.value.active) refuse(CALL_ALREADY_ON)
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) refuse(CALL_ALLOW_MIC)
        if (!starting.compareAndSet(false, true)) refuse(CALL_STILL_CONNECTING)
        // The lock screen as this conversation finds it, read now: started on a locked phone it is told nothing private until the phone is unlocked.
        val trust = CallTrust.forPhone(app)
        val (trustedRejoin, trustedSeed) = trust.rejoinContext(rejoin, seedTranscripts)
        val generation = epoch.get()
        val frozen = client.detached()
        var grant: JSONObject? = null
        var callCredentials = voiceSettings
        var warm: LiveSession? = null
        var started = false
        var parallel: Deferred<JSONObject>? = null
        var activeRejoin = trustedRejoin?.takeIf {
            incoming == null && conversationId?.isNotBlank() == true && it.clientRequestId.isNotBlank() && it.callId.isNotBlank() && it.provider == voiceSettings.provider
        }
        val held = activeRejoin?.providerSetup
        val prior = if (activeRejoin != null) _state.value.takeIf { it.callId == activeRejoin?.callId } else null
        val transcriptSeed = if (activeRejoin == null) emptyList() else trustedSeed.ifEmpty { prior?.transcripts.orEmpty() }
        var grantRequestId = activeRejoin?.clientRequestId ?: requestId ?: newCallRequestId()
        try {
            service?.let { awaitCallTeardown(it.destroyed) { generation == epoch.get() } }
            check(generation == epoch.get()) { "Call start was cancelled" }
            stageLog.clear(); toolLog.clear(); this.tappedAt = tappedAt
            // A keyless tap must not reserve a call or create a chat when neither the phone nor Hermes has a key.
            if (!voiceSettings.usable) {
                // Unreachable Hermes is reported by the grant.
                val hermesKey = VoiceKeyStore(app).callKeyAvailable(voiceSettings.provider, frozen.auth.profile, frozen)
                if (!hermesKey) throw MissingVoiceKeyException()
            }
            // Hermes may take seconds to say whether it has a key: ended meanwhile, no "Connecting" comes up that nothing ends.
            check(generation == epoch.get()) { "Call start was cancelled" }
            // Saved-auth restoration must recognize an already admitted local owner during reservation.
            changeState { CallState(true, "connecting", startedAt = System.currentTimeMillis(), conversationScope = conversationId?.let { frozen.scope.session(it) },
                clientRequestId = grantRequestId, resumptionHandle = activeRejoin?.resumptionHandle.orEmpty(), transcripts = transcriptSeed,
                transcriptStatus = if (activeRejoin != null) prior?.transcriptStatus.orEmpty() else "", providerSetup = held) }
            // The last call's line went with that: the same words, said again by this one, are new.
            shownLines.isNew("")
            val callerName = incoming?.callerName?.takeIf { it.isNotBlank() } ?: callerDisplayName(app, frozen.scope)
            changeState { if (it.active) it.copy(callerName = callerName) else it }
            if (incoming != null && app.push.invitation(incoming.source, incoming.event) == null) refuse(CALL_INVITATION_ENDED)
            val ownerName = if (incoming == null) withContext(Dispatchers.IO) { readOwnerName() } else ""
            val target = conversationId?.takeIf { incoming == null && it.isNotBlank() }?.let { frozen.scope.session(it) }
            // The conversation's context and a live session set up with it are ready before the tap when a call entry was on screen:
            // the live model is asked to greet now, while Hermes admits the call and the service, Telecom and microphone start.
            // The context and the live session read before the tap carry the owner's memory: a locked start takes neither.
            val prefetched = if (activeRejoin == null && trust.trusted()) target?.let { prewarm.context(it, ownerName) } else null
            // Taken, or closed when this call cannot use it (no context, locked, an incoming call): never a second session beside the call's own.
            warm = if (activeRejoin != null) null else prewarm.claim(target?.takeIf { prefetched != null }, voiceSettings)
            // The Call button's touch-down usually sent it already.
            warm?.takeIf { !it.cueRequested }?.let { it.startTurn(liveStartCue(it.context)) }
            // An authenticated, scoped context read may overlap the service/Telecom/media pipeline. Its value is never
            // used here: DirectVoice re-validates it against this call's scope and trust before it becomes the brief.
            val earlyContextAt = if (prefetched == null && target != null && trust.trusted())
                android.os.SystemClock.elapsedRealtime() else 0L
            val earlyContext = if (earlyContextAt > 0) {
                val earlySession = target!!.session
                background.async {
                    if (generation != epoch.get()) null else try {
                        withTimeoutOrNull(8_000) { frozen.nativeVoiceContext(earlySession, ownerName) }
                    } catch (error: CancellationException) { currentCoroutineContext().ensureActive(); null }
                    catch (_: Throwable) { null }
                }.also { read -> read.invokeOnCompletion { error -> if (error == null) read.getCompleted()?.let { startDiagnostics.learned(frozen.scope, it) } } }
            } else null
            val early = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
            val needsToken = !voiceSettings.usable
            var grantBody: JSONObject? = if (incoming == null)
                phoneKeyCallBody(voiceSettings.provider, frozen.auth.profile, conversationId, ownerName, grantRequestId, needsToken = needsToken) else null
            val answerBody = if (incoming != null)
                phoneKeyAnswerBody(voiceSettings.provider, needsToken = needsToken, clientRequestId = grantRequestId) else null
            // Only a context that proved idempotent admission lets the copies of one start overlap: an older plugin
            // would create a duplicate call, so it keeps the sequential retry. A stale capability ends at the hedge
            // route's 404 instead of a second call on the old route.
            val hedgedGrant = prefetched?.let(::takesIdempotentGrant) == true
            // A phone with no key mints a fresh token for the same live call by replaying its start.
            val refreshGrant: (suspend () -> JSONObject?)? = if (needsToken) ({
                if (incoming != null) frozen.nativeRequest("/api/plugins/beacon/mobile/callbacks/" + incoming.event + "/answer", "POST", checkNotNull(answerBody))
                else checkNotNull(grantBody).let { if (hedgedGrant) frozen.nativeCallGrantHedge(it) else frozen.nativeCallGrant(it) }
            }) else null
            earlyStage(early, "grant_sent", tappedAt, voiceSettings.provider)
            val admissionAt=android.os.SystemClock.elapsedRealtime()
            suspend fun fetchGrant(body: JSONObject?, expectedCallId: String? = null): JSONObject {
                val onUnreachable: (Throwable) -> Unit = { unreachable(tappedAt, voiceSettings.provider, it) }
                val value = if (incoming == null) {
                    val request = checkNotNull(body)
                    if (target == null) reachCallGrant(onUnreachable) { written ->
                        frozen.nativeCallGrant(request, onBodyWritten = written)
                    } else retryCallGrant(request, { android.os.SystemClock.elapsedRealtime() - admissionAt }, onUnreachable,
                        hedgedGrant,
                        hedgedRequest = frozen::nativeCallGrantHedge,
                        onRouteMissing = { target?.let { prewarm.invalidateContext(it) } },
                        request = frozen::nativeCallGrant)
                } else reachHermes(callStartReachMs(callbackAnswer = true), onUnreachable) {
                    frozen.nativeRequest("/api/plugins/beacon/mobile/callbacks/" + incoming.event + "/answer", "POST", checkNotNull(answerBody))
                }
                require(value.string("provider")==voiceSettings.provider&&voiceProviderSupported(voiceSettings.provider)&&
                    value.string("transport")==voiceSettings.provider+"_live_direct") { "Unsupported voice transport" }
                require(value.string("profile") == frozen.auth.profile && value.string("call_id").isNotBlank() && value.string("conversation_id").isNotBlank() &&
                    (target == null || value.string("conversation_id") == target.session)) { "Invalid call authorization" }
                if (expectedCallId != null && value.string("call_id") != expectedCallId) throw CallRejoinRefused()
                return value
            }
            fun fallBackFromRejoin() {
                activeRejoin = null
                grantRequestId = newCallRequestId()
                grantBody = phoneKeyCallBody(voiceSettings.provider, frozen.auth.profile, conversationId, ownerName, grantRequestId, needsToken = needsToken)
                changeState { if (it.active && it.callId.isBlank()) it.copy(clientRequestId = grantRequestId, resumptionHandle = "", transcripts = emptyList(), transcriptStatus = "") else it }
            }
            var rejoinGrant: JSONObject? = null
            if (activeRejoin != null) {
                try {
                    rejoinGrant = fetchGrant(grantBody, activeRejoin?.callId)
                } catch (error: ApiFailure) {
                    if (!rejoinRefusalFallsBack(error.status)) throw error
                    fallBackFromRejoin()
                } catch (_: CallRejoinRefused) {
                    fallBackFromRejoin()
                }
            }
            suspend fun admit(): JSONObject {
                val value = rejoinGrant ?: fetchGrant(grantBody)
                earlyStage(early, "grant_ok", tappedAt, voiceSettings.provider)
                // Hermes answered: rows of earlier starts go with it.
                if (startDiagnostics.takes(frozen.scope)) sendStartDiagnostics(frozen)
                return value
            }
            val admission: Deferred<JSONObject> = if (incoming == null) {
                if (!voiceSettings.usable) {
                    // No phone key: Hermes must mint this call's token before a provider socket can open.
                    val value = admit()
                    grant = value
                    callCredentials = voiceSettings.withGrant(value, ServerClock.nowMillis(frozen.scope.origin))
                    if (!callCredentials.usable) throw CallStartRefused(dev.hermes.android.push.serviceText(app, providerRejectionMessage(voiceSettings.provider, "")))
                    CompletableDeferred(value)
                } else if (rejoinGrant != null) {
                    val value = admit()
                    grant = value
                    CompletableDeferred(value)
                } else {
                // The provider can open while Hermes makes a fresh conversation or admits a prepared one.
                background.async { admit() }.also { pending ->
                    parallel = pending
                    pending.invokeOnCompletion { error ->
                        val value = if (error == null) pending.getCompleted() else return@invokeOnCompletion
                        if (generation != epoch.get()) return@invokeOnCompletion
                        changeState {
                            if (!it.active || it.clientRequestId != grantRequestId || it.callId.isNotBlank()) it
                            else it.copy(callId = value.string("call_id"), conversationScope = frozen.scope.session(value.string("conversation_id"))).advanceStartStage(CALL_STAGE_HERMES)
                        }
                    }
                }
                }
            } else {
                grant = admit()
                callCredentials = voiceSettings.withGrant(grant, ServerClock.nowMillis(frozen.scope.origin))
                if (!callCredentials.usable) {
                    if (!voiceSettings.usable) throw CallStartRefused(dev.hermes.android.push.serviceText(app, providerRejectionMessage(voiceSettings.provider, "")))
                    throw MissingVoiceKeyException()
                }
                app.push.discardInvitation(incoming.source, incoming.event)
                if (generation != epoch.get()) { release(CallSpec(frozen, grant)); return }
                if (!app.push.permitsIncoming(incoming.source)) refuse(CALL_SIGN_IN_TO_ANSWER)
                if (!uiVisible && !dialerVisible) refuse(CALL_OPEN_TO_ANSWER)
                CompletableDeferred(grant)
            }
            // A fold or Home can hide the activity during admission. Wait before asking Android to start recording.
            if (requestId != null) activityVisible.first { it }
            if (held != null) callCredentials = callCredentials.copy(model = held.first, voice = held.second)
            val call = CallSpec(frozen, admission, incoming != null, callCredentials, tappedAt, warm, prefetched, target?.session.orEmpty(), early, phoneOrigin, trust, earlyContext, earlyContextAt, preparedFresh, preparedFresh?.let { client }, admissionAt, refreshGrant, activeRejoin)
            spec = call
            // Ended while it was being set up: nothing starts, and the admission is released once it lands (unless the hangup took it).
            if (generation != epoch.get()) {
                if (spec === call) { spec = null; warm?.close(); background.launch { release(call) } }
                preparedFresh?.let { entry -> background.launch { retireUnstartedPreparedChat(client, entry, read = app.cache::readMany) } }
                return
            }
            changeState { it.copy(voiceProvider = voiceSettings.provider, visionAvailable = voiceSettings.provider == "gemini").let { call -> grant?.let { g -> call.copy(conversationScope = frozen.scope.session(g.getString("conversation_id")), callId = g.getString("call_id")).advanceStartStage(CALL_STAGE_HERMES) } ?: call }.withOverlayPermission(android.provider.Settings.canDrawOverlays(app)) }
            // Android can also answer nothing without an error: then no service comes, and the call would stay on "Connecting" for good.
            checkNotNull(app.startForegroundService(Intent(app, BeaconCallService::class.java).setAction(BeaconCallService.START))) { CALL_ANDROID_REFUSED }
            started = true
        } catch (e: Throwable) {
            if (!started) warm?.close()
            // Hermes refused or never answered the grant: say whose side failed; other failures keep their own reason.
            val reason = when (e) {
                is MissingVoiceKeyException -> callText(app, MISSING_VOICE_KEY_MESSAGE)
                is ApiFailure, is java.io.IOException, is TimeoutCancellationException -> dev.hermes.android.push.serviceText(app, grantFailureText(e))
                is CallStartRefused -> e.message.orEmpty()
                // Called off by whoever asked, not failed: nothing is said.
                is CancellationException -> ""
                else -> callText(app, CALL_START_FAILED)
            }
            if (generation == epoch.get()) { spec = null; changeState { CallState(error = reason, endedAt = System.currentTimeMillis()) } }
            val failed = e !is CancellationException && generation == epoch.get()
            // The service never took this start: its row is kept here (a refusal before the grant leaves none; the stage log is this start's).
            if (!started && this.tappedAt == tappedAt) recordStart(CallSpec(frozen, CompletableDeferred(grant ?: JSONObject()), incoming != null, callCredentials, tappedAt, phoneOrigin = phoneOrigin),
                failed, if (e is ApiFailure || e is java.io.IOException || e is TimeoutCancellationException) grantFailureText(e) else null)
            // A chat prepared for this tap never reached the service: retire it here (the public start repeats this for its earlier refusals).
            if (!started) preparedFresh?.let { entry -> background.launch { retireUnstartedPreparedChat(client, entry, read = app.cache::readMany) } }
            grant?.takeIf { it.string("call_id").isNotBlank() }?.let { release(CallSpec(frozen, it), failed) }
                // A service that never started leaves the parallel admission to release here.
                ?: parallel?.takeIf { !started }?.let { pending -> background.launch { release(CallSpec(frozen, pending), failed) } }
            if (incoming != null && e !is CancellationException) reconcileIncomingFailure(app, frozen, incoming.source, incoming.event, e)
            throw e
        } finally { starting.value = false }
    }
    /** Releases a call Hermes admitted; an admission still running is released once it lands. */
    private suspend fun release(pending: CallSpec, failed: Boolean = false) { withContext(NonCancellable) {
        val grant = withTimeoutOrNull(CALL_GRANT_TOTAL_MS) { runCatching { pending.admission.await() }.getOrNull() } ?: return@withContext
        withTimeoutOrNull(5000) { runCatching { pending.client.nativeRequest("/api/plugins/beacon/mobile/calls/${grant.getString("call_id")}", "DELETE", JSONObject().put("failed", failed)) } }
    } }
    internal fun rejectPendingStart(message: String = callText(app, CALL_STILL_ENDING), failed: Boolean = false) {
        val pending = spec ?: return
        spec = null
        pending.warm?.close()
        changeState { it.copy(active = false, state = "idle", error = message) }
        if (failed) pending.preparedFresh?.let { entry -> background.launch { retireUnstartedPreparedChat(pending.preparedClient ?: pending.client, entry, read = app.cache::readMany) } }
        CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures).launch { release(pending, failed) }
    }
    /** Counts the calls that were ended: a press that sees another number than at its tap was ended itself. */
    internal val ends: Long get() = epoch.get()
    /**
     * Waits for the start of a call that was ended before Hermes answered; it still holds [start], and releases what Hermes admits. False when Hermes stays
     * silent for as long as one answer takes at most: whoever waits then says so, and starts nothing.
     */
    internal suspend fun endedStart(): Boolean = withTimeoutOrNull(OUTGOING_ADMISSION_MS) { combine(starting, _state) { busy, call -> !busy || call.active }.first { it } } == true
    fun hangup() { epoch.incrementAndGet(); service?.hangup() ?: run { val pending = spec; spec = null; pending?.warm?.close(); changeState { it.copy(active = false, state = "idle") }; if (pending != null) CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures).launch { release(pending) } } }
    fun dismissFailure(expectedId: String) {
        changeState { call ->
            if (call.failedCallConversation(expectedId) == null) call
            else call.copy(failureReason = "", error = call.error.removePrefix(call.failureReason).trim())
        }
    }
    /** Mute's place, which says Resume while the talk is held ([muteLabel]). */
    fun mute() { if (_state.value.held) resume() else service?.mute(!_state.value.muted) }
    fun resume() { service?.resume() }
    /** He opened the talk, held or not. */
    fun takeUp() { service?.takeUp() }
    /** Another page has the locked phone's screen, a call that rings say. False while no service has the talk yet. */
    fun stepAside(): Boolean = service?.stepAside() == true
    /** The owner's typed words into the live call [callId]; true only when that call's live session took the turn. */
    fun sendText(callId: String, text: String): Boolean = service?.typedTurn(callId, text) == true
    fun route(id: String) { service?.route(id) }
    internal fun update(change: (CallState) -> CallState) { changeState(change) }
    internal fun updateFrom(owner: BeaconCallService, change: (CallState) -> CallState) {
        update { if (service === owner) change(it) else it }
    }
}

class BeaconCallService : Service() {
    internal fun typedTurn(expectedId:String,text:String):Boolean =
        !closed.get()&&expectedId.isNotBlank()&&spec?.grant?.optString("call_id")==expectedId&&directVoice?.sendText(text)==true
    internal fun clientForHandoff(expectedId:String):BeaconClient {
        check(!closed.get()&&spec?.grant?.optString("call_id")==expectedId) { "The call changed before switching" }
        return checkNotNull(spec).client.detached()
    }
    internal val destroyed = CompletableDeferred<Unit>()
    private val platformDestroyed = CompletableDeferred<Unit>()
    private val app get() = application as BeaconApplication
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + storageFailures)
    private val closed = AtomicBoolean(false)
    private var spec: CallSpec? = null
    /** The current call's network samples; stopped with the call, so no later moment is recorded against it. */
    private var networkSampler: CallNetworkSampler? = null
    private var networkTimelineEnabled: Boolean? = null
    private var directVoice: DirectVoice? = null
    private var pcm: NativePcm? = null
    private var transcriptSync: NativeCallTranscriptSync? = null
    private var visual: NativeVisual? = null
    private var transcriptTurn = 0L
    private var captionGeneration = 0L
    @Volatile private var privateCaptionContext = false
    // Call events reported before Hermes admitted the call; they are uploaded, in order, once it has an id.
    private val pendingEvents = ArrayList<JSONObject>()
    private val transcriptText = mutableMapOf<String,String>()
    private var retainedCameraWarning = false
    // Native camera/projection operations serialize off the UI thread.
    private val mediaThread = HandlerThread("BeaconMedia").apply { start() }
    private val mediaDispatcher = Handler(mediaThread.looper).asCoroutineDispatcher()
    private val mediaLock = Mutex()
    private val microphoneGate = MicrophoneIntentGate()
    private val cameraGate = CameraOperationGate()
    private val screenGate = ScreenConsentGate()
    @Volatile private var screenRequested = false
    @Volatile private var screenCaptureAttempted = false
    @Volatile private var cameraCaptureAttempted = false
    @Volatile private var control: CallControlScope? = null
    private var endpoints = emptyList<CallEndpointCompat>()
    // One call per service: the speaker is asked for once, then the owner and Android decide the route.
    private val startingRoute = StartingRoute()
    @Volatile private var muted = false
    @Volatile private var held = false
    @Volatile private var cameraRequested = false
    private var overlay: CallOverlayWindow? = null
    private var overlayCallId=""
    private var overlayAuthorityJob: Job? = null
    private val overlayAuthority by lazy { OverlayAuthority(app.auth.authorityEpoch, read@ {
        val frozen=spec?.client?.scope ?: return@read null
        val auth=app.auth.read(frozen.origin)
        val now=System.currentTimeMillis()
        // Require the cookie to remain valid throughout this bounded snapshot; parse/decrypt only on IO.
        auth.cachedScopeFor(frozen.origin,false,now+OverlayAuthority.LIFETIME_MS)
            ?.let { OverlayAuthorization(it,android.os.SystemClock.elapsedRealtime()+OverlayAuthority.LIFETIME_MS) }
    }) }
    private var connectionJob: Job? = null
    private var telecomJob: Job? = null
    private val ended = CompletableDeferred<Unit>()
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == START) {
            // Even a cancelled pending start must satisfy Android's foreground-service handshake.
            try {
                if (spec != null && !closed.get()) foreground(cameraCaptureAttempted, screenCaptureAttempted)
                else ServiceCompat.startForeground(this, NOTIFICATION, notification(starting = true), ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL)
            } catch (_: RuntimeException) {
                val message = callText(this, CALL_ANDROID_REFUSED)
                if (spec != null && !closed.get()) failure(message)
                else app.calls.rejectPendingStart(message, failed = true)
                stopSelf();return START_NOT_STICKY
            }
        }
        if (intent?.action in setOf(HANGUP, MUTE, RESUME, STOP_SCREEN, TOOL_ALLOW, TOOL_DENY) && (spec == null || intent?.getStringExtra(EXTRA_CALL_ID) != spec?.grant?.optString("call_id"))) {
            if (spec == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == HANGUP) { hangup(); return START_NOT_STICKY }
        if (intent?.action == STOP_SCREEN) { stopScreen(); return START_NOT_STICKY }
        if (intent?.action == MUTE) { mute(!muted); return START_NOT_STICKY }
        if (intent?.action == RESUME) { resume(); return START_NOT_STICKY }
        if (intent?.action == TOOL_ALLOW || intent?.action == TOOL_DENY) {
            decideTool(intent.getStringExtra("request").orEmpty(),intent.getStringExtra("proposal").orEmpty(),if(intent.action==TOOL_ALLOW) "approve" else "deny",fromNotification=true)
            return START_NOT_STICKY
        }
        if (spec != null || closed.get()) {
            app.calls.rejectPendingStart(failed = true)
            if (closed.get()) stopSelf()
            return START_NOT_STICKY
        }
        val pending = app.calls.spec ?: run { stopSelf(); return START_NOT_STICKY }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED || !app.auth.read(pending.client.auth.origin).authorizesPushSource(pending.client.scope)) {
            app.calls.rejectPendingStart(callText(this, CALL_SIGN_IN_AND_MIC, app.calls.state.value.callerName), failed = true); stopSelf(); return START_NOT_STICKY
        }
        spec = pending; app.calls.spec = null; app.calls.service = this
        networkSampler?.stop()
        networkSampler = callNetworkSource(this)?.let { source ->
            CallNetworkSampler(source, origin = pending.tappedAt.takeIf { it > 0 } ?: -1) { sample -> networkSample(pending, sample) }
        }.also { it?.start() }
        // Hermes' admission may still be running: the call's text sync starts when it lands, and a refusal ends the call with its reason.
        pending.admission.invokeOnCompletion { error ->
            if (error == null) scope.launch(mediaDispatcher) { admitted(pending) }
            // A refused or unreachable grant ends the call at once, whatever the media thread is still doing.
            else if (error !is CancellationException && !closed.get()) scope.launch { failure(grantFailureText(error)) }
        }
        scope.launch {
            var last:Triple<String,Long?,String?>?=null
            while(isActive&&!closed.get()) {
                delay(1000)
                val state=app.calls.state.value
                val key=state.notificationKey()
                if(!closed.get()&&app.calls.service===this@BeaconCallService&&state.active&&key!=last) {
                    refreshNotification()
                    last=key
                }
            }
        }
        try { foreground(camera = false) }
        catch (e: RuntimeException) { failure(CALL_ANDROID_REFUSED); return START_NOT_STICKY }
        // Home may precede service binding; reconcile once foreground admission succeeds.
        if (backgroundNeedsBubble(app.calls.state.value,app.calls.uiVisible||app.calls.dialerVisible)) { refreshOverlay(); minimize(app.calls.state.value.callId) }
        telecomJob = scope.launch {
            try {
                noteHisMute()
                admitCallTransport(mediaLock,closed,{app.calls.service===this@BeaconCallService}) {
                    getSystemService(AudioManager::class.java).mode=AudioManager.MODE_IN_COMMUNICATION
                }
                if(closed.get()) return@launch
                if (ContextCompat.checkSelfPermission(this@BeaconCallService, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                    throw CallStartRefused(callText(this@BeaconCallService, CALL_ALLOW_MIC, app.calls.state.value.callerName))
                val manager = CallsManager(this@BeaconCallService)
                manager.registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE)
                currentCoroutineContext().ensureActive()
                if(closed.get()||app.calls.service!==this@BeaconCallService) return@launch
                val attributes = CallAttributesCompat(displayName = app.calls.state.value.assistant, address = Uri.parse("hermes:beacon"), direction = if (pending.incoming) CallAttributesCompat.DIRECTION_INCOMING else CallAttributesCompat.DIRECTION_OUTGOING, callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL)
                manager.addCall(attributes, onAnswer = { _ -> hold(false) }, onDisconnect = { _ -> hangup() }, onSetActive = { androidHolds(false) }, onSetInactive = { androidHolds(true) }) {
                    control = this
                    watchCalls()
                    // A failed switch leaves the call on the route it has, without a message.
                    fun startRoute(endpoint: CallEndpointCompat?) { if (endpoint != null && !closed.get()) launch { requestEndpointChange(endpoint) } }
                    launch { availableEndpoints.collect { values -> endpoints = values; app.calls.updateFrom(this@BeaconCallService) { it.copy(routes = values.map { e -> AudioRoute(e.identifier.toString(), e.name.toString(), e.type) }) }; startRoute(startingRoute.available(values)) } }
                    launch { currentCallEndpoint.collect { endpoint -> startingRoute.current(endpoint); app.calls.updateFrom(this@BeaconCallService) { it.copy(route = endpoint.identifier.toString()) } } }
                    launch { isMuted.collect { onAndroidMute(it) } }
                    launch {
                        try {
                            if (!closed.get()) {
                                val result = if (pending.incoming) answer(CallAttributesCompat.CALL_TYPE_AUDIO_CALL) else setActive()
                                if (result is CallControlResult.Error) failure("Android couldn't start the call. Try again.")
                                else if (!closed.get() && app.calls.service === this@BeaconCallService) { startRoute(startingRoute.active()); openTransport(pending) }
                            }
                            ended.await()
                        } finally {
                            // Cancelling our service scope must not cancel Android's disconnect request.
                            withContext(NonCancellable) { withTimeoutOrNull(5_000) { runCatching { disconnect(DisconnectCause(DisconnectCause.LOCAL)) } } }
                        }
                    }
                }
            } catch (e: Throwable) {
                // The talk has left Android by now.
                control = null
                if (e !is CancellationException) { failureLine = failureLine ?: e.message.orEmpty(); endCall(callStartFailureLine(e) { dev.hermes.android.push.serviceText(this@BeaconCallService, it) }, failedConnection = true) }
                else hangup()
            }
            finally { control = null }
        }
        return START_NOT_STICKY
    }
    internal fun cameraPreview(callId:String,view:android.view.TextureView,attached:Boolean) {
        scope.launch(mediaDispatcher) {
            val current=app.calls.state.value
            if(!closed.get()&&app.calls.service===this@BeaconCallService&&current.active&&current.callId==callId&&spec?.grant?.optString("call_id")==callId) visual?.preview(view,attached)
        }
    }
    /** One step of the transport before the voice connection, kept with the call's timeline (it names where a stuck start stopped). */
    private fun transportStage(spec: CallSpec, stage: String) {
        val value = JSONObject().put("type", "media_diagnostic").put("stage", stage).put("elapsed_ms", android.os.SystemClock.elapsedRealtime() - spec.tappedAt)
            .put("provider", spec.credentials?.provider.orEmpty().takeIf { it in setOf("gemini", "grok", "openai") } ?: "gemini").put("attempt", 0)
        app.calls.stageLog.add(value)
        if (transcriptSync != null) syncEvent(diagnosticReceipt(value)) else spec.early.add(value)
    }
    /** One network sample, kept for the call's start row and its timeline only on a Hermes that takes it. */
    @Synchronized private fun networkSample(spec: CallSpec, sample: CallNetworkSample) {
        if (closed.get() || this.spec !== spec) return
        val value = networkStage(sample)
        app.calls.stageLog.add(value)
        if (networkTimelineEnabled == true) syncEvent(diagnosticReceipt(value))
        // 220: the networks changed under a live call, so its link is checked now instead of at the next retry's backoff.
        if (sample.changes > 0) directVoice?.networkChanged()
    }
    @Synchronized private fun networkContext(spec: CallSpec, context: JSONObject) {
        if (closed.get() || this.spec !== spec) return
        if (context.optInt("private") != 0 || context.optBoolean("private")) privateCaptionContext = true
        app.calls.startDiagnostics.learned(spec.client.scope, context)
        val enabled = takesNetworkDiagnostics(context)
        if (networkTimelineEnabled == null && enabled) {
            app.calls.stageLog.filter { it.optString("stage") == NETWORK_SAMPLE_STAGE }
                .forEach { syncEvent(diagnosticReceipt(it)) }
        }
        networkTimelineEnabled = enabled
    }
    private fun openTransport(spec: CallSpec) {
        val service = this
        // The voice connection keeps its own 20 s limit once it starts; this one covers the steps before it, so a start that
        // stops there (audio or the media thread held up) ends with a reason instead of "Connecting" for good.
        scope.launch {
            delay(TRANSPORT_START_LIMIT_MS)
            if (directVoice == null && !closed.get() && service.spec === spec) { transportStage(spec, "transport_timeout"); failure(callText(service, CALL_START_FAILED)) }
        }
        connectionJob = scope.launch(mediaDispatcher, start=CoroutineStart.LAZY) {
            transportStage(spec, "transport_started")
            // Read before admission: the admitted block is not a coroutine body.
            val ownerName=try { withContext(Dispatchers.IO) { app.preferences.data.first().let(dev.hermes.android.data.AppPreferences::read).ownerName } }
                catch(error:CancellationException) { throw error } catch(_:Exception) { "" }
            admitCallTransport(mediaLock,closed,{app.calls.service===this@BeaconCallService}) {
            try {
                transportStage(spec, "transport_open")
                if(spec.admission.isCompleted) admitted(spec)
                val voiceSettings=checkNotNull(spec.credentials)
                val audio = NativePcm(scope,{ bytes,_ ->
                    directVoice?.capture(bytes,microphoneGate,closed)
                },{bytes,_ -> directVoice?.played(bytes.size) },::failure,::audioLevel,PcmQueue(),captureRate=if(voiceSettings.provider=="openai")48000 else 16000)
                pcm=audio;audio.start(this@BeaconCallService);audio.mute(muted||held||closed.get())
                transportStage(spec, "audio_ready")
                if(closed.get()) return@admitCallTransport
                visual=NativeVisual(this@BeaconCallService,Handler(mediaThread.looper),{
                    !closed.get()&&!held&&(screenRequested||cameraMayShare(cameraRequested,app.calls.uiVisible,held,closed.get()))
                },{bytes,bitmap,permitted ->
                    if(directVoice?.image(bytes,permitted,onSent={
                        if(!permitted()||closed.get()) bitmap?.recycle()
                        else if(bitmap!=null) { app.calls.cameraTrack(this@BeaconCallService,bitmap);app.calls.updateFrom(this@BeaconCallService) { if(permitted()&&!closed.get()) it.copy(cameraSharing=true,cameraBusy=false) else it } }
                        else if(screenRequested) app.calls.updateFrom(this@BeaconCallService) { it.copy(screenSharing=true,screenBusy=false) }
                    },onDropped={ bitmap?.recycle() })!=true) bitmap?.recycle()
                },{ reason ->
                    val source=if(screenRequested) "screen" else "camera"
                    app.calls.updateFrom(this@BeaconCallService) { it.copy(error=if(source=="screen") "Screen sharing stopped." else "Camera stopped.") };camera(false);stopScreen()
                    directVoice?.setVisualState(source,"failed",reason)
                },{ stopScreen() })
                spec.trust.watch(applicationContext)
                val direct=DirectVoice(spec.client,spec.grant.optString("call_id"),spec.conversation.ifBlank { spec.grant.optString("conversation_id") },scope,{bytes ->
                    if(!held&&!closed.get()) { if(!audio.enqueue(bytes)&&!closed.get()) { audio.interrupt();app.calls.updateFrom(this@BeaconCallService) { it.copy(error="The call audio stalled. Call again.") } } }
                },::directEvent,::failure,voiceSettings,ownerName=ownerName,assistantName=app.calls.state.value.callerName,ownerFence=closed,ownerActive={ !closed.get() },
                    clock=android.os.SystemClock::elapsedRealtime,tappedAt=spec.tappedAt,warm=spec.warm,prefetched=spec.context,earlyContext=spec.earlyContext,earlyContextAt=spec.earlyContextAt,admission=spec.admission,callback=spec.incoming,streamsMicrophone=true,
                    recentSpeech={ app.calls.state.value.transcripts.takeLast(10).joinToString("\n") { "${it.role}: ${it.text}" }.takeLast(6000) },
                    phone=PhoneVoiceBridge(applicationContext,spec.phoneOrigin,trust=spec.trust,locked={ dev.hermes.android.phone.deviceLockedNow(applicationContext) },
                        privateChat={ app.privateChats.isPrivate(spec.client.scope.session(spec.conversation.ifBlank { spec.grant.optString("conversation_id") })) },account=spec.client.scope),trust=spec.trust,
                    microphoneMuted={ microphoneGate.snapshot().muted },held={ microphoneGate.snapshot().held },admissionAt=spec.admissionAt,refreshGrant=spec.refreshGrant,
                    initialResume=spec.rejoin?.resumptionHandle?.takeIf { it.isNotBlank() },greetOnConnect=spec.rejoin==null,translate={ dev.hermes.android.push.serviceText(applicationContext,it) },
                    onRejoinRefused={ scope.launch {
                        val pending=spec?:return@launch
                        app.calls.fallbackFreshRejoin(pending,this@BeaconCallService)
                        endCall(null)
                    } })
                direct.catalogStore = VoiceKeyStore(app)
                direct.onVerifiedContext = { networkContext(spec, it) }
                directVoice=direct;direct.start()
            } catch(e:Exception) { if(!closed.get()) failure("Call audio didn't start. Try again.") }
            }
        }
        connectionJob?.start()
    }
    /** Re-posts the call notification only while the service holds the foreground: Android refuses a call-style one otherwise,
     *  and a refused refresh must never take the app down with the call (seen when Android refused the foreground start). */
    private fun refreshNotification() {
        if (closed.get() || foregroundServiceType == 0) return
        runCatching { getSystemService(NotificationManager::class.java).notify(NOTIFICATION, notification()) }
    }
    /** Hermes admitted the call: its text sync starts, with the stages reported before it had an id. */
    @Synchronized private fun admitted(pending:CallSpec) {
        if(closed.get()||transcriptSync!=null||spec!==pending) return
        val callId=pending.grant.optString("call_id").takeIf { it.isNotBlank() } ?: return
        captionGeneration = app.calls.keptCaptions.capture()
        if (pending.rejoin?.callId == callId) transcriptTurn = nextTranscriptTurn(callId, app.calls.state.value.transcripts, pending.grant.optLong("next_transcript_turn"))
        val sync=NativeCallTranscriptSync(pending.client::nativeRequest,callId,scope) { status -> app.calls.updateFrom(this@BeaconCallService) { it.copy(transcriptStatus=status) } }
        transcriptSync=sync
        val early=synchronized(pending.early) { pending.early.toList() }
        (early.map(::diagnosticReceipt)+pendingEvents).forEach { sync.event(it) }
        pendingEvents.clear()
        refreshNotification()
    }
    /** A diagnostic as the call's timeline stores it: its own id, the connection turn and the call clock. */
    private fun diagnosticReceipt(value:JSONObject)=JSONObject(value.toString()).put("event_id",java.util.UUID.randomUUID().toString())
        .put("turn_id",directDiagnosticTurnId(value)).put("at_ms",pcm?.clock()?:0)
    @Synchronized private fun syncEvent(value:JSONObject) {
        val sync=transcriptSync
        if(sync!=null) sync.event(value) else if(pendingEvents.size<64) pendingEvents+=value
    }
    @Synchronized private fun directEvent(value:JSONObject) {
        if(closed.get()) return
        when(value.string("type")) {
            "interrupted" -> {
                pcm?.interrupt();handleControl(value)
                // The final caption and the chat line keep only what played (device round 4, D2).
                cutCaptions(transcriptText,value)
                finishDirectTurn(interrupted=true)
            }
            "transcript" -> {
                val pendingItem=spec?:return
                providerTranscript(JSONObject(value.toString()).put("turn_id",transcriptTurn.toString()),pendingItem.grant.string("call_id"),pendingItem.grant.string("conversation_id"),pcm?.clock()?:0)?.let { item ->
                    timestampCaption(item);syncEvent(item);handleControl(item);return
                }
                val role=value.string("role");val text=accumulatedCaption(transcriptText[role].orEmpty(),value.string("text"));transcriptText[role]=text
                val pending=spec?:return
                val transcript=timestampCaption(directCaption(value,pending.grant.string("call_id"),pending.grant.string("conversation_id"),transcriptTurn,text))
                syncEvent(JSONObject(transcript.toString()).put("at_ms",pcm?.clock()?:0))
                handleControl(transcript)
            }
            "turn_complete" -> {
                finishDirectTurn();app.calls.updateFrom(this) { call -> call.withCallState(call.admittedState("listening", spec?.admission?.isCompleted == true)).copy(remoteSpeaking=false) }
            }
            "state" -> app.calls.updateFrom(this) { call -> call.withCallState(call.admittedState(value.string("state"), spec?.admission?.isCompleted == true)) }
            "warning" -> handleControl(value)
            "tool_approval" -> {
                val approval=runCatching { CallToolApproval.from(value) }.getOrNull() ?: return
                app.calls.updateFrom(this) { it.copy(toolApprovals=pendingCallToolApprovals(it.toolApprovals,value)) }
                // Approvals: Full access with a plugin that cannot take the choice: the owner's standing yes, given as soon as the card exists.
                if(approvesItself(dev.hermes.android.phone.PhoneAccess.approvalChoice(this),heldBackWhileLocked(dev.hermes.android.phone.deviceLockedNow(this),LockScreenAccess.allowed(this)),approval)) {
                    decideTool(approval.requestId,approval.proposalId,"approve"); return
                }
                refreshNotification()
                updateToolNotification()
            }
            "hermes_link" -> app.calls.updateFrom(this) { it.withHermesLink(value.optBoolean("reachable",true)) }
            "media_diagnostic" -> {
                app.calls.stageLog.add(JSONObject(value.toString()))
                if (value.optString("stage") == "provider_open") app.calls.updateFrom(this) { it.advanceStartStage(CALL_STAGE_VOICE) }
                syncEvent(diagnosticReceipt(value))
            }
            "call_handoff_callback" -> {
                // Hermes' answer names the jobs it subscribed; the badge follows those ids and nothing else (review 2).
                val jobIds=value.optJSONArray("job_ids")?.let { ids -> (0 until ids.length()).mapNotNull { ids.optString(it).takeIf(String::isNotBlank) } }.orEmpty()
                app.calls.updateFrom(this) { call -> call.copy(handoffs = call.handoffs.markCallBack(jobIds)) }
            }
            "call_handoff" -> CallHandoff.from(value)?.let { handoff ->
                app.calls.updateFrom(this) { call -> call.copy(handoffs = mergeCallHandoff(call.handoffs, handoff)) }
            }
            "tool_receipt" -> if (value.optBoolean("log_only")) app.calls.toolEvent(value) else {
                app.calls.toolEvent(value)
                CallToolReceipt.from(value)?.let { receipt -> app.calls.updateFrom(this) { it.withToolReceipt(receipt) } }
                // Hermes may answer an "Allow" only once the tool ran, and the card stays for so long: the next one's wait counts from here too.
                if(app.calls.state.value.toolApprovals.any { it.requestId==value.optString("request_id") }) callCardAnsweredAt=android.os.SystemClock.elapsedRealtime()
                app.calls.updateFrom(this) { it.copy(toolApprovals=pendingCallToolApprovals(it.toolApprovals,value)) }
                refreshNotification()
                updateToolNotification()
                callTimelineReceipt(value,directVoice)?.let { syncEvent(it.put("event_id",java.util.UUID.randomUUID().toString()).put("turn_id","tools").put("at_ms",pcm?.clock()?:0)) }
            }
            "visual_state" -> {
                val receipt=JSONObject().put("type","visual_state").put("event_id",java.util.UUID.randomUUID().toString()).put("turn_id","visual").put("at_ms",pcm?.clock()?:0)
                for(key in listOf("source","state","frames_sent")) if(value.has(key)) receipt.put(key,value.get(key))
                syncEvent(receipt)
            }
        }
    }
    internal fun decideTool(requestId:String,proposalId:String,decision:String,fromNotification:Boolean=false) {
        if (fromNotification && LockLeaveStore.dueNow(this)) { updateToolNotification(); return }
        val pending=spec ?: return
        val state=app.calls.state.value
        fun visibleOrUnlockedNotification()=if(fromNotification) !getSystemService(KeyguardManager::class.java).isDeviceLocked && !LockLeaveStore.dueNow(this) else app.calls.approvalUiVisible(requestId,pending.client.scope)
        // Saying no to a phone request needs no screen: it holds when he leaves right after Deny or Cancel.
        val phoneNo=decision=="deny"&&state.toolApprovals.any { it.requestId==requestId&&it.proposalId==proposalId&&it.phone!=null }
        if(decision !in setOf("approve", "approve_call", "deny")||closed.get()||(!phoneNo&&!visibleOrUnlockedNotification())||app.calls.ownerScope?.let { it.sameAccount(pending.client.scope)&&it.profile==pending.client.scope.profile }!=true) return
        if(!app.auth.read(pending.client.scope.origin).authorizesPushSource(pending.client.scope)) return
        if(state.toolApprovals.none { it.requestId==requestId&&it.proposalId==proposalId&&!it.busy }) return
        app.calls.updateFrom(this) { it.copy(toolApprovals=it.toolApprovals.map { p -> if(p.requestId==requestId) p.copy(busy=true,error="") else p }) }
        updateToolNotification()
        scope.launch {
            try {
                check(!closed.get()&&spec===pending&&app.calls.service===this@BeaconCallService&&(phoneNo||visibleOrUnlockedNotification()))
                check(app.calls.ownerScope?.let { it.sameAccount(pending.client.scope)&&it.profile==pending.client.scope.profile }==true)
                check(app.auth.read(pending.client.scope.origin).authorizesPushSource(pending.client.scope))
                checkNotNull(directVoice).decideTool(requestId,proposalId,decision)
            }
            catch(error:CancellationException) { throw error }
            catch(error:Exception) { app.calls.updateFrom(this@BeaconCallService) { it.copy(toolApprovals=it.toolApprovals.map { p -> if(p.requestId==requestId) p.copy(busy=false,error=callToolApprovalErrorMessage(error.message.orEmpty()).ifBlank { "Couldn't confirm. Tap Retry to check." }) else p }) };updateToolNotification() }
        }
    }
    private fun finishDirectTurn(interrupted:Boolean=false,deliver:(JSONObject)->Unit=::handleControl) {
        val pending=spec?:return
        val turn=transcriptTurn
        val cut=interruptsReply(interrupted,transcriptText)
        transcriptTurn=finishDirectTranscriptTurn(pending.grant.string("call_id"),pending.grant.string("conversation_id"),turn,transcriptText,pcm?.clock()?:0,cut) {
            timestampCaption(it);deliver(it);syncEvent(it)
        }
        if(cut) syncEvent(json("event_id" to "${pending.grant.string("call_id")}:assistant:interrupt:$turn","turn_id" to turn.toString(),"type" to "interrupted","interrupted" to true,"at_ms" to (pcm?.clock()?:0)))
    }
    private fun timestampCaption(value: JSONObject): JSONObject = value.apply {
        val at = recordedMessageTime(opt("created_at")).takeIf { it > 0 } ?: System.currentTimeMillis()
        put("caption_at_ms", at)
    }
    fun camera(value:Boolean) {
        val call=app.calls.state.value
        if(value&&(!call.visionAvailable||!call.canStartSharing)) return
        updateCamera(value,call.cameraRear)
    }
    internal fun previewFailed(expectedCall:String) { if(app.calls.state.value.callId==expectedCall) camera(false) }
    fun flipCamera() { if(app.calls.state.value.cameraSharing) updateCamera(true,!app.calls.state.value.cameraRear) }
    private fun updateCamera(value:Boolean,rear:Boolean) {
        if(closed.get()||app.calls.service!==this@BeaconCallService) return
        if(!value&&cameraStopIsNoop(cameraRequested,cameraCaptureAttempted,app.calls.state.value)) return
        if(value&&(screenRequested||app.calls.state.value.screenStopPending)) return
        cameraRequested=cameraMayShare(value,app.calls.uiVisible,held,closed.get())
        directVoice?.setVisualState("camera",if(cameraRequested) "starting" else "off")
        val operation=cameraGate.request(cameraRequested,rear)
        if(!cameraRequested) app.calls.cameraTrack(this,null)
        app.calls.updateFrom(this) { (if(cameraRequested) it.withoutSharingLine() else it).copy(cameraSharing=false,cameraBusy=true,cameraStopPending=cameraCaptureAttempted&&!cameraRequested) }
        scope.launch(mediaDispatcher) { mediaLock.withLock {
            if(!cameraGate.current(operation)) return@withLock
            try {
                visual?.stop();cameraCaptureAttempted=false
                if(operation.enabled) { val capture=checkNotNull(visual);foreground(true);cameraCaptureAttempted=true;capture.camera(rear) }
                app.calls.updateFrom(this@BeaconCallService) { it.copy(cameraRear=rear,cameraCanFlip=operation.enabled,cameraStopPending=false,cameraBusy=operation.enabled) }
                if(operation.enabled) scope.launch { delay(10000);if(cameraGate.current(operation)&&app.calls.state.value.cameraBusy&&!closed.get()) { app.calls.updateFrom(this@BeaconCallService) { it.copy(error="Camera didn't start.") };camera(false) } }
                if(!operation.enabled) foreground(false)
            } catch(e:Exception) { if(e is CancellationException) throw e;cameraRequested=false;val stopped=runCatching { visual?.stop() }.isSuccess;cameraCaptureAttempted=!stopped;app.calls.updateFrom(this@BeaconCallService) { it.afterCameraFailure(stopped) };directVoice?.setVisualState("camera","failed","Camera capture unavailable");callPlatform { foreground(!stopped) } }
        } }
    }
    internal fun beginScreenConsent(expectedId:String):Long {
        if(!app.calls.state.value.visionAvailable) return 0L
        val call=app.calls.state.value
        if(closed.get()||app.calls.service!==this@BeaconCallService||call.callId!=expectedId||held||!call.canStartSharing||call.screenBusy||call.screenSharing||call.cameraStopPending) return 0
        camera(false);val token=screenGate.request();app.calls.updateFrom(this) { it.withoutSharingLine().copy(screenBusy=true) };return token
    }
    internal fun screenConsent(expectedId:String,token:Long,consent:Intent?,retry:()->Unit) {
        val call=app.calls.state.value
        if(!screenGate.permits(token,expectedId,call,closed.get(),app.calls.service===this@BeaconCallService)) return
        if(consent==null||call.linkPending) {
            screenGate.invalidate();app.calls.updateFrom(this) { it.copy(screenBusy=false) }
            if(call.retrySharing(expectedId,consent!=null)) retry()
            return
        }
        screenRequested=true
        directVoice?.setVisualState("screen","starting")
        scope.launch(mediaDispatcher) { mediaLock.withLock {
            if(!screenGate.permits(token,expectedId,app.calls.state.value,closed.get(),app.calls.service===this@BeaconCallService)||!screenRequested) return@withLock
            try { check(!cameraCaptureAttempted);foreground(false,true);screenCaptureAttempted=true;checkNotNull(visual).screen(consent)
                scope.launch { delay(10000);if(screenGate.current(token)&&screenRequested&&app.calls.state.value.screenBusy&&!closed.get()) { app.calls.updateFrom(this@BeaconCallService) { it.copy(error="Screen sharing didn't start.") };stopScreen() } }
            }
            catch(e:Exception) { if(e is CancellationException) throw e;stopScreen();app.calls.updateFrom(this@BeaconCallService) { it.copy(error="Screen sharing isn't available.") } }
        } }
    }
    internal fun stopScreen() {
        if(screenRequested||screenCaptureAttempted) directVoice?.setVisualState("screen","off")
        screenRequested=false;screenGate.invalidate()
        app.calls.updateFrom(this) { it.copy(screenSharing=false,screenBusy=false,screenStopPending=screenCaptureAttempted) }
        scope.launch(mediaDispatcher) { mediaLock.withLock {
            if(screenRequested) return@withLock
            val stopped=runCatching { if(screenCaptureAttempted) visual?.stop() }.isSuccess
            screenCaptureAttempted=!stopped
            app.calls.updateFrom(this@BeaconCallService) { it.copy(screenStopPending=!stopped) };if(!closed.get()) callPlatform { foreground(cameraCaptureAttempted,!stopped) }
        } }
    }
    internal fun refreshOverlay() {
        overlayAuthority.invalidate()
        scope.launch(Dispatchers.Main.immediate) { callPlatform { overlay?.refresh() } }
    }
    internal fun minimize(expectedId: String) {
        if(closed.get()||app.calls.service!==this@BeaconCallService||app.calls.state.value.callId!=expectedId) return
        camera(false)
        overlayCallId=expectedId
        app.calls.updateFrom(this) { it.copy(minimized=true,overlayPermissionMissing=!android.provider.Settings.canDrawOverlays(this)) }
        scope.launch(Dispatchers.Main.immediate) {
            if(closed.get()||app.calls.state.value.callId!=expectedId||!android.provider.Settings.canDrawOverlays(this@BeaconCallService)) return@launch
            if(overlay==null) overlay=callPlatform { CallOverlayWindow(this@BeaconCallService,{app.calls.state.value},{
                val state=app.calls.state.value
                !closed.get()&&!app.calls.uiVisible&&state.minimized&&overlayAuthority.permits(state,overlayCallId,app.calls.ownerScope,
                    !getSystemService(KeyguardManager::class.java).isDeviceLocked&&getSystemService(android.os.PowerManager::class.java).isInteractive,android.os.SystemClock.elapsedRealtime())
            },{if(app.calls.state.value.callId==expectedId) mute(!muted)},{if(app.calls.state.value.callId==expectedId) hangup()},{
                if(app.calls.state.value.callId==expectedId) callPlatform { startActivity(Intent(this@BeaconCallService,BeaconActivity::class.java).setFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).putExtra(EXTRA_CALL_ID,expectedId)) }
            },{android.provider.Settings.Global.getFloat(contentResolver,android.provider.Settings.Global.ANIMATOR_DURATION_SCALE,1f)==0f}) }
            if (overlay == null) {
                app.calls.updateFrom(this@BeaconCallService) { it.copy(minimized = false) }
                return@launch
            }
            if(overlayAuthorityJob?.isActive!=true) overlayAuthorityJob=scope.launch {
                while(isActive&&!closed.get()) {
                    overlayAuthority.refresh()
                    withContext(Dispatchers.Main.immediate) { callPlatform { overlay?.refresh() } }
                    delay(1_000)
                }
            }
        }
    }
    internal fun restoreWindow() {
        overlayAuthorityJob?.cancel();overlayAuthorityJob=null;overlayAuthority.invalidate()
        app.calls.updateFrom(this) { it.copy(minimized=false).withOverlayPermission(android.provider.Settings.canDrawOverlays(this)) }
        scope.launch(Dispatchers.Main.immediate) { callPlatform { overlay?.close() };overlay=null }
    }

    private inline fun <T> callPlatform(block: () -> T): T? = try {
        block()
    } catch (error: RuntimeException) {
        if (error is CancellationException) throw error
        reportLocalFailure(error, announce = false)
        null
    }

    private fun foreground(camera: Boolean, screen: Boolean = screenRequested) {
        val captureTypes=if(android.os.Build.VERSION.SDK_INT>=30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or (if(camera) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) else 0
        val types = captureTypes or ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL or
            (if (screen) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        ServiceCompat.startForeground(this, NOTIFICATION, notification(), types)
    }
    private val levelCadence = VoiceLevelCadence()
    private fun audioLevel(level: Float, local: Boolean) {
        val normalized = normalizedVoiceLevel(level) ?: return
        val now = android.os.SystemClock.elapsedRealtime()
        if (closed.get() || !levelCadence.accept(local,now)) return
        app.calls.updateFrom(this) { if (closed.get()) it else if (local) it.copy(localAudioLevel=normalized,userSpeaking=normalized>.03f&&!muted&&!held) else it.copy(remoteAudioLevel=normalized,remoteSpeaking=normalized>.01f,state=if(normalized>.01f) "speaking" else if(it.state=="speaking") "listening" else it.state) }
    }
    private fun handleControl(value: JSONObject) {
        if (closed.get()) return
        when (value.string("type", value.string("event"))) {
            "warning" -> {
                val pending = spec ?: return
                if (!app.auth.read(pending.client.scope.origin).authorizesPushSource(pending.client.scope)) return
                val line = value.string("message").let { if (it == CALL_NEEDS_ANSWER) callText(this, it, app.calls.state.value.callerName) else it }
                app.calls.updateFrom(this@BeaconCallService) {
                    if (closed.get()) it else it.withServerWarning(line, value.string("call_id"), pending.grant.string("call_id"))
                }
            }
            "transcript" -> {
                app.calls.updateFrom(this@BeaconCallService) {
                    if (closed.get()) it else it.withTranscript(value, spec?.grant?.string("conversation_id").orEmpty(), spec?.grant?.string("call_id").orEmpty())
                }
            }
            "interrupted" -> {
                app.calls.updateFrom(this@BeaconCallService) { call ->
                    // A barge-in before the grant stays Connecting, and the live origin it lays down is the one the timer keeps.
                    val spoken = call.withCallState(call.admittedState("listening", spec?.admission?.isCompleted == true))
                    if (closed.get()) call else spoken.copy(transcript = "", transcripts = call.transcripts.map { event -> if (!event.final && event.role == "assistant") event.copy(interrupted = true) else event })
                }
            }
        }
    }
    fun mute(value:Boolean) { changeMute(muted=value) }
    /** When this hold began. */
    @Volatile private var heldSince: Long? = null
    private fun hold(value:Boolean) {
        // Held for a call that rings, and he takes it: the same hold, counted since it began.
        if(value==held) return
        if(!value&&besideCalls?.running==true&&getSystemService(AudioManager::class.java).isMicrophoneMute) phoneCallMuted=true
        changeMute(held=value)
        if(value) { pcm?.interrupt();camera(false);stopScreen() }
    }
    private val androidHold=AndroidHold()
    private fun androidHolds(value:Boolean) {
        androidHold.on=value;hold(value)
        // Only from Android 16 on does a new phone call wait for this answer, before Android switches the microphone on for it.
        if(value) if(android.os.Build.VERSION.SDK_INT>=36) muteBack() else phoneCallMuted=false
    }
    /** The phone call he left for the talk was muted, and he touched no Mute since. Android has one for the whole phone: the talk takes it off, and that call gets it back. */
    @Volatile private var phoneCallMuted=false
    /** Before the talk takes the sound over and Android puts his phone call on hold for it: that call's Mute stays on, so the talk begins muted. */
    internal fun noteHisMute() {
        val audio=getSystemService(AudioManager::class.java)
        if(audio.mode==AudioManager.MODE_IN_CALL&&audio.isMicrophoneMute) { phoneCallMuted=true;mute(true) }
    }
    private val androidMute=AndroidMute()
    /** Android's word on the microphone. A Mute he sets during the talk replaces his phone call's; an Unmute, on a headset say, is the talk's own. */
    internal fun onAndroidMute(value:Boolean) {
        if(!value) muteUnproven=false
        if(androidMute.counts(value,held)) { if(value&&!muted) phoneCallMuted=false;mute(value) }
    }
    /** Before the talk leaves Android: with no call left, Android switches the microphone on by itself. */
    private fun muteBack() { if(phoneCallMuted) { phoneCallMuted=false;getSystemService(AudioManager::class.java).isMicrophoneMute=true;muteUnproven=true } }
    /** The Mute is on again, and Android has not named his phone call since. */
    @Volatile private var muteUnproven=false
    /** On hold from the first ring: refused or missed, a call must not leave an open microphone on the locked phone. False when there is no talk left to hold. */
    fun stepAside():Boolean { if(!closed.get()) hold(true);return held }
    @Volatile private var besideCalls:TalkBesideCalls?=null
    /** With MODE_NORMAL for [mode] only another app's call counts: his phone call Android puts on hold for the talk, and names a moment longer. */
    private fun callUp(mode:Int?=null):Boolean {
        val audio=getSystemService(AudioManager::class.java)
        val recorders=audio.activeRecordingConfigurations.map { it.clientAudioSource to it.clientAudioSessionId }
        // Read after them: the talk's own session is known before its recorder starts.
        return callUp(mode?:audio.mode,audio.activePlaybackConfigurations.map { it.audioAttributes.usage to it.audioAttributes.contentType },recorders,pcm?.session)
    }
    private fun lockedOrDark()=dev.hermes.android.phone.deviceLockedNow(this)||!getSystemService(android.os.PowerManager::class.java).isInteractive
    /** Not every app's call reaches Android's own holding, and Android brings no held talk back by itself once the other call is over. */
    private fun watchCalls() {
        scope.launch {
            var talk=callPlatform { TalkBesideCalls(callUp()).also { besideCalls=it } }
            while(!closed.get()) {
                delay(1_000)
                val otherCall = callPlatform {
                    if(muteUnproven) {
                        val audio=getSystemService(AudioManager::class.java)
                        if(!held||audio.mode==AudioManager.MODE_IN_CALL) muteUnproven=false
                        // His phone call was over by then, and an app's call holds the talk: nobody there would hear him.
                        else if(callUp(AudioManager.MODE_NORMAL)) { audio.isMicrophoneMute=false;muteUnproven=false }
                    }
                    callUp()
                } ?: continue
                val watcher=talk ?: TalkBesideCalls(otherCall).also { talk=it;besideCalls=it }
                when(callPlatform { watcher.look(otherCall,heldSince,android.os.SystemClock.elapsedRealtime(),::lockedOrDark) } ?: continue) {
                    TalkBesideCalls.Next.Hold -> callPlatform { stepAside() }
                    TalkBesideCalls.Next.TakeUp -> callPlatform { takeUp { !lockedOrDark() } }
                    TalkBesideCalls.Next.End -> hangup()
                    TalkBesideCalls.Next.Wait -> Unit
                }
            }
        }
    }
    /**
     * He opened the held talk: it goes on, on the locked phone too. While a call may be left it only shows, and Resume takes it up. Before Android 15 the sound mode
     * can go on naming a phone call that is over for as long as a talk is held: there only Resume takes it up.
     */
    fun takeUp() { if(besideCalls?.over==true) resume() }
    /** His own press on Resume: beside a running call too, which Android then puts on hold. */
    fun resume() {
        if(held) scope.launch { if(!takeUp { true }) app.calls.updateFrom(this@BeaconCallService) { if(it.held) it.copy(error=CALL_NOT_RESUMED) else it } }
    }
    /** Whether Android let the talk go on. */
    private suspend fun takeUp(allowed:()->Boolean):Boolean {
        if(!androidHold.lift { control?.setActive() is CallControlResult.Success }) return false
        if(allowed()) hold(false)
        return true
    }
    private fun changeMute(muted:Boolean?=null,held:Boolean?=null) {
        if(closed.get()||app.calls.service!==this@BeaconCallService) return
        var intent=microphoneGate.request(muted,held)
        val audio=getSystemService(AudioManager::class.java)
        // Android keeps the Mute of his phone call on for the talk. Beside another app's call the talk is muted instead: the switch may be that app's Mute.
        if(intent.enabled&&audio.isMicrophoneMute) { if(callUp(AudioManager.MODE_NORMAL)) intent=microphoneGate.request(muted=true) else audio.isMicrophoneMute=false }
        this.muted=intent.muted;this.held=intent.held
        heldSince=if(!intent.held) null else heldSince?:android.os.SystemClock.elapsedRealtime()
        pcm?.mute(!intent.enabled)
        directVoice?.microphoneModeChanged()
        if(!intent.enabled) directVoice?.send(GeminiWire.endAudio())
        app.calls.updateFrom(this) { (if(held==null) it else it.withoutResumeLine()).copy(muted=intent.muted,held=intent.held,userSpeaking=false) }
        refreshNotification()
    }
    fun route(id: String) { val endpoint = endpoints.find { it.identifier.toString() == id } ?: return; startingRoute.chosenByOwner(); scope.launch { val result = control?.requestEndpointChange(endpoint); if (result is CallControlResult.Error) app.calls.updateFrom(this@BeaconCallService) { it.copy(error = dev.hermes.android.push.serviceText(this@BeaconCallService, "Couldn't switch the audio.")) } } }
    // Services have no Compose strings: the reason comes from the same catalog, in the phone's language.
    private fun failure(message: String) { failureLine = failureLine ?: message; endCall(dev.hermes.android.push.serviceText(this, message), failedConnection = true) }
    /** The first failure line of this call before translation: the start diagnostics row names it. */
    @Volatile private var failureLine: String? = null
    fun hangup() { endCall(null) }
    private val mutableClosing = MutableStateFlow(false)
    internal val closing: StateFlow<Boolean> = mutableClosing
    internal fun endForHandoff(): Boolean = endCall(null)
    @Synchronized private fun syncRemainingTranscript() {
        val pending=spec?:return
        if (transcriptText.isNotEmpty()) finishDirectTurn(interrupted=true) { value ->
            // The stop fence owns these final lines after closing; ordinary late events stay blocked.
            app.calls.updateFrom(this) { it.withTranscript(value,pending.grant.string("conversation_id"),pending.grant.string("call_id")) }
        }
    }
    private fun endCall(error:String?,failedConnection:Boolean=false): Boolean {
        val endedSpec = spec
        val signIn = endedSpec?.client?.signInPermit()
        val heldChat = endedSpec?.let { it.client.scope.session(it.grant.string("conversation_id")) }
        val freshChatWentActive = directVoice?.hasConnected == true
        return finishCallOnce(closed,{
            mutableClosing.value = true
            pcm?.mute(true);phoneCallMuted=phoneCallMuted&&muteCanGoBack(control!=null,getSystemService(AudioManager::class.java).mode);muteBack();syncRemainingTranscript()
        }) { fenceFailure ->
        networkSampler?.stop();networkSampler=null
        spec?.let { app.calls.recordStart(it,failedConnection,failureLine) }
        getSystemService(NotificationManager::class.java).cancel(TOOL_NOTIFICATION)
        overlayAuthority.close();overlayAuthorityJob?.cancel();connectionJob?.cancel();cameraRequested=false;screenRequested=false;cameraGate.invalidate();screenGate.invalidate()
        val endingGemini=directVoice
        var endDisposition=endingGemini?.close()?:DirectCallEnd()
        // A live session the call never took closes with it; no call audio is retained.
        spec?.warm?.close()
        spec?.trust?.close(applicationContext)
        scope.launch(Dispatchers.Main.immediate) { overlay?.close();overlay=null }
        CoroutineScope(SupervisorJob()+Dispatchers.IO+storageFailures).launch {
            var captureReleased=false
            var audioReleased=false
            try {
                withContext(mediaDispatcher) { mediaLock.withLock {
                    // An initializer already holding the lock may have assigned transport after the first fence.
                    if(directVoice!==endingGemini) endDisposition=directVoice?.close()?:endDisposition
                    audioReleased=runCatching { pcm?.close() }.isSuccess
                    captureReleased=runCatching { visual?.stop() }.isSuccess
                } }
                ended.complete(Unit)
                val stopped=captureReleased
                app.calls.cameraTrack(this@BeaconCallService,null)
                // tailnet-129: hand-overs that waited for Hermes wait on in the call's chat, saved before the app hears the call ended.
                // One that could not be saved is said as not sent, as before.
                val keptSaved=endDisposition.kept.isEmpty()||runCatching {
                    heldChat!=null&&keepUnsentWork(app.cache,heldChat,endDisposition.kept) { signIn?.invoke {} == true }
                }.getOrDefault(false)
                if(!keptSaved) endDisposition=endDisposition.copy(notSent=endDisposition.notSent+endDisposition.kept.size)
                val say={ line:String -> callText(this@BeaconCallService,line,app.calls.state.value.callerName) }
                app.calls.updateFrom(this@BeaconCallService) { it.copy(active=false,state="ending",endedAt=System.currentTimeMillis(),cameraSharing=false,cameraBusy=false,screenSharing=false,screenBusy=false,cameraStopPending=!stopped,screenStopPending=!stopped,audioStopPending=!audioReleased,minimized=false,error=listOfNotNull((error?:it.withoutResumeLine().error).let(say),if(!audioReleased) say(CALL_MIC_MAY_BE_ON) else null,if(endDisposition.notSent>0) callEndNotSentText(endDisposition.notSent,say) else null,if(endDisposition.submissionUnknown>0) callEndUnknownText(endDisposition.submissionUnknown,say) else null).filter(String::isNotBlank).joinToString(" "),failureReason=if(failedConnection) error.orEmpty() else it.failureReason,resumptionHandle=endingGemini?.resumptionHandle?:it.resumptionHandle,providerSetup=endingGemini?.workingSetup?:it.providerSetup).afterTerminalControls(fenceFailure) }
                val kept = app.calls.keptCaptions
                if (heldChat != null && endedSpec != null && !privateCaptionContext && !endedSpec.grant.optBoolean("private")) {
                    try {
                        dev.hermes.android.recoverStorage {
                            kept.keep(heldChat, endedSpec.grant.string("call_id"), transcriptSync?.unconfirmedCaptions().orEmpty(), captionGeneration) {
                                signIn?.invoke {} == true && app.calls.ownerScope?.sameAccount(heldChat) != false
                            }
                        }
                    } catch (failure: IllegalStateException) {
                        if (!dev.hermes.android.data.draftStoreFull(failure)) throw failure
                        reportLocalFailure(dev.hermes.android.data.PhoneStorageFull())
                    }
                }
                // An admission still running when the call ended is released once it lands; a refused one has nothing to release.
                val admittedId=spec?.let { pending -> withTimeoutOrNull(CALL_GRANT_TOTAL_MS) { runCatching { pending.admission.await() }.getOrNull() }?.optString("call_id") }.orEmpty()
                val transcriptClosed=admittedId.isNotBlank()&&finishTranscriptSyncForCleanup {
                    // Android admission can fail before transport initialization creates the text sync; its early stages still upload.
                    val sync=synchronized(this@BeaconCallService) { transcriptSync?:spec?.let { pending ->
                        NativeCallTranscriptSync(pending.client::nativeRequest,admittedId,scope) { status ->
                            app.calls.updateFrom(this@BeaconCallService) { it.copy(transcriptStatus=status) }
                        }.also { created -> (synchronized(pending.early) { pending.early.toList() }.map(::diagnosticReceipt)+pendingEvents).forEach(created::event);pendingEvents.clear() }
                    } }
                    val closed = sync?.finish(failed=failedConnection)==true
                    if (heldChat != null && sync != null) dev.hermes.android.recoverStorage(announce = false) {
                        kept.confirmed(heldChat, admittedId, sync.confirmedCaptions())
                    }
                    closed
                }
                if(!transcriptClosed) app.calls.updateFrom(this@BeaconCallService) { it.copy(transcriptStatus="partial") }
                // A start that failed before it connected leaves the chat it prepared: retire it once its words (if any) are saved.
                if (failedConnection && !freshChatWentActive) endedSpec?.preparedFresh?.let { prepared ->
                    retireUnstartedPreparedChat(endedSpec.preparedClient ?: endedSpec.client, prepared, read = app.cache::readMany)
                }
                spec?.takeIf { admittedId.isNotBlank() }?.let { pending ->
                    val deleted=confirmHostCallCleanup { method ->
                        pending.client.nativeRequest("/api/plugins/beacon/mobile/calls/$admittedId",method,
                            if(method=="DELETE") JSONObject().put("failed",failedConnection) else null)
                    }
                    if(!transcriptClosed&&!deleted) {
                        val failure=java.io.IOException("Host cleanup receipt unconfirmed")
                        app.calls.updateFrom(this@BeaconCallService) { it.afterOwnedCleanupFailure(failure,app.calls.service===this@BeaconCallService) }
                    }
                    if (heldChat != null && kept.lines.value[heldChat].orEmpty().any { it.unconfirmed })
                        app.calls.replayEndedCaptions(pending.client, heldChat)
                    endingGemini?.settleAcceptedWork()
                    pending.client.closeNative()
                }
            } finally {
                ended.complete(Unit);scope.cancel()
                // The next call is prepared again while its entry is on screen.
                app.calls.prewarm.changed()
                val telecomReleased=withTimeoutOrNull(6_000) { telecomJob?.join();true }==true
                if(!telecomReleased) app.calls.updateFrom(this@BeaconCallService) { it.copy(error="The call may still be open. Stop Beacon in Android before calling again.") }
                if(captureReleased&&audioReleased&&telecomReleased) {
                    // Beacon's own word only: another call's mode stays.
                    runCatching { if(app.calls.service===this@BeaconCallService) getSystemService(AudioManager::class.java).mode=AudioManager.MODE_NORMAL }
                    try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (error: RuntimeException) { reportLocalFailure(error, announce = false) }
                    finally { stopSelf() }
                    platformDestroyed.await();if(app.calls.service===this@BeaconCallService) { app.calls.updateFrom(this@BeaconCallService) { it.copy(state="idle") };app.calls.service=null };mediaThread.quitSafely();destroyed.complete(Unit)
                } else {
                    retainedCameraWarning=true
                    val warning = notification()
                    try {
                        ServiceCompat.startForeground(this@BeaconCallService,NOTIFICATION,warning,
                            (if(android.os.Build.VERSION.SDK_INT>=30&&!captureReleased&&cameraCaptureAttempted) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0) or (if(!captureReleased&&screenCaptureAttempted) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0) or (if(android.os.Build.VERSION.SDK_INT>=30&&!audioReleased) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL))
                    } catch (error: RuntimeException) { reportLocalFailure(error, announce = false) }
                }
            }
        }
    } }
    private fun notification(starting: Boolean = false): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, dev.hermes.android.push.serviceText(this, "Beacon calls"), NotificationManager.IMPORTANCE_LOW))
        val state=app.calls.state.value
        val open = openCallIntent(state.callId)
        fun action(name: String, code: Int): PendingIntent {
            val id = spec?.grant?.optString("call_id").orEmpty()
            val intent = Intent(this, BeaconCallService::class.java).setAction(name).putExtra(EXTRA_CALL_ID, id)
                .setData(Uri.Builder().scheme("beacon-call").authority(packageName).appendPath(id).appendPath(name).build())
            return PendingIntent.getService(this, code, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        val builder = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_beacon_voice).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(callText(this, if (retainedCameraWarning) "The call may still be open" else "{0} call", state.callerName))
            .setContentText(callText(this, callNotificationLine(state, starting, retainedCameraWarning, muted), state.callerName))
            .setContentIntent(open).setOngoing(true).setCategory(if (retainedCameraWarning) NotificationCompat.CATEGORY_ERROR else NotificationCompat.CATEGORY_CALL)
            .setOnlyAlertOnce(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(NotificationCompat.Builder(this,CHANNEL).setSmallIcon(noticeBadgeIcon("call")).setColor(BEACON_NOTICE_GOLD).setContentTitle(callText(this, "{0} call", state.callerName)).setContentText(callText(this, "Tap to return to your call")).build())
        if (!retainedCameraWarning && !starting) {
            builder.setStyle(NotificationCompat.CallStyle.forOngoingCall(callerPerson(this, state.assistant),action(HANGUP,23)))
                // On the locked phone Resume asks for the unlock first. Before Android 12 a button cannot ask for it itself.
                .addAction(NotificationCompat.Action.Builder(0, callText(this, state.muteLabel()), when {
                    !state.held -> action(MUTE, 22)
                    android.os.Build.VERSION.SDK_INT >= 31 -> action(RESUME, 22)
                    else -> PendingIntent.getActivity(this, 25, dev.hermes.android.assist.AssistUnlockActivity.resume(this), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
                }).setAuthenticationRequired(state.held).build())
            if(android.os.Build.VERSION.SDK_INT>=36) {
                builder.setRequestPromotedOngoing(true)
                state.chipText()?.let { builder.setShortCriticalText(callText(this, it)) }
            }
        }
        applyCallNotificationClock(state, { builder.setWhen(it) }, { builder.setUsesChronometer(it) }, { builder.setShowWhen(it) })
        if (!retainedCameraWarning && !starting && (app.calls.state.value.screenSharing || app.calls.state.value.screenStopPending)) builder.addAction(0,callText(this, "Stop sharing screen"),action(STOP_SCREEN,24))
        return builder.build()
    }
    private fun openCallIntent(id:String):PendingIntent = PendingIntent.getActivity(this,21,
        Intent(this,BeaconActivity::class.java).putExtra(EXTRA_CALL_ID,id).setData(Uri.Builder().scheme("beacon-call").authority(packageName).appendPath(id).appendPath("open").build())
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    internal fun refreshToolNotification() = updateToolNotification()

    /** 501: posted until the shade shows it; every look builds it from the call's state of that moment. */
    private fun updateToolNotification() {
        var first = true
        dev.hermes.android.push.untilShown { postToolNotification(first).also { first = false } }
    }

    private fun postToolNotification(first: Boolean): Boolean {
        // A later look of a call that is over must not touch the next call's notice.
        if (app.calls.service.let { it != null && it !== this }) return false
        val state=app.calls.state.value
        val manager=getSystemService(NotificationManager::class.java)
        // The card on screen (the call screen or the assistant overlay) is the approval; a notification beside it would be a second window.
        // An approval with no card on screen, whatever else is in front, gets the notification.
        val request=approvalNeedingNotification(state.toolApprovals,app.calls::approvalCardOnScreen)
        if(closed.get()||!state.active||request==null) { manager.cancel(TOOL_NOTIFICATION);return false }
        dev.hermes.android.push.ensureActivityChannels(manager, this)
        val channel=dev.hermes.android.push.promptNotificationChannel(manager, this)
        // 420: a localized action and its service, with up to three short lines from the card's summary.
        val notice=callApprovalNotice(request) { dev.hermes.android.push.serviceText(this, it) }
        val locked = LockLeaveStore.dueNow(this)
        val covered = locked || dev.hermes.android.push.promptTextAllowed == false
        val shownTitle = if (covered) callText(this, "{0} needs permission", state.callerName) else notice.title
        val shownText = when {
            locked -> callText(this, "Unlock to review the request")
            covered -> dev.hermes.android.push.serviceText(this, "Open Beacon to review this request.")
            else -> notice.lines.joinToString("\n")
        }
        val needsScreen=dev.hermes.android.phone.PhoneTools.launchesApp(request.toolName)
        val open=openCallIntent(state.callId)
        val builder=NotificationCompat.Builder(this,channel).setSmallIcon(noticeBadgeIcon("prompt")).setColor(BEACON_NOTICE_GOLD)
            .setContentTitle(shownTitle).setContentText(shownText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(shownText))
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setCategory(NotificationCompat.CATEGORY_STATUS).setTimeoutAfter(300_000).quietly(false)
            .setPublicVersion(NotificationCompat.Builder(this,channel).setSmallIcon(noticeBadgeIcon("prompt")).setColor(BEACON_NOTICE_GOLD).setContentTitle(callText(this, "{0} needs permission", state.callerName)).setContentText(callText(this, "Unlock to review the request")).build())
        if(android.os.Build.VERSION.SDK_INT>=36) builder.setRequestPromotedOngoing(true).setShortCriticalText(callText(this, "Review"))
        fun answer(approved:Boolean) {
            val action=if(approved) TOOL_ALLOW else TOOL_DENY
            val intent=Intent(this,BeaconCallService::class.java).setAction(action).putExtra(EXTRA_CALL_ID,state.callId)
                .putExtra("request",request.requestId).putExtra("proposal",request.proposalId)
                .setData(Uri.Builder().scheme("beacon-call").authority(packageName).appendPath(state.callId).appendPath(request.requestId).appendPath(request.proposalId).appendPath(action).build())
            builder.addAction(NotificationCompat.Action.Builder(0,callText(this,if(approved) "Allow once" else "Deny"),PendingIntent.getService(this,0,intent,PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)).setAuthenticationRequired(true).build())
        }
        // A request the notice does not show in full is reviewed in the app before it can be allowed, and a tool that opens another app
        // only on the call screen; the notice knows which it is, because three lines of 96 characters can never add up to a count.
        if (covered) builder.addAction(0, callText(this, "Review request"), open)
        else {
            if(mayAllowFromTheShade(notice,needsScreen)) answer(true) else builder.addAction(0,callText(this, "Review request"),open)
            answer(false)
        }
        builder.addExtras(android.os.Bundle().apply { putString("beacon_call_request", "${request.requestId}/${request.proposalId}") })
        val built=builder.build()
        // Already shown as it should be: a later look posts nothing. The first always posts, since a cancel Android has not
        // carried out yet still lists the old notice.
        fun Notification.face() = listOf(extras.getCharSequence(Notification.EXTRA_TITLE)?.toString(), extras.getCharSequence(Notification.EXTRA_TEXT)?.toString(),
            extras.getString("beacon_call_request")) + actions?.map { it.title.toString() }.orEmpty()
        if (!first && manager.activeNotifications.any { it.id == TOOL_NOTIFICATION && it.tag == null && it.notification.face() == built.face() }) return false
        return try { manager.notify(TOOL_NOTIFICATION, built); true } catch (_: SecurityException) { false }
    }
    override fun onDestroy() {
        hangup()
        getSystemService(NotificationManager::class.java).cancel(TOOL_NOTIFICATION)
        super.onDestroy()
        platformDestroyed.complete(Unit)
    }
    companion object {
        const val EXTRA_CALL_ID = "hermes.call.ID"
        const val START = "hermes.call.START"
        const val HANGUP = "hermes.call.HANGUP"
        const val MUTE = "hermes.call.MUTE"
        const val RESUME = "hermes.call.RESUME"
        const val STOP_SCREEN = "hermes.call.STOP_SCREEN"
        const val TOOL_ALLOW = "hermes.call.TOOL_ALLOW"
        const val TOOL_DENY = "hermes.call.TOOL_DENY"
        const val TOOL_NOTIFICATION = 43
        // Keep the installed channel ID so owners retain its sound and importance settings.
        const val CHANNEL = "xara-calls"
        const val NOTIFICATION = 41
    }
}
