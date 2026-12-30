package dev.hermes.android.data

import dev.hermes.android.core.string
import dev.hermes.android.waitStateText
import org.json.JSONObject

/**
 * Hermes' own answer that it does not hold a session: the legacy gateway's 4007 "session not found" (tui_gateway/methods_session.py:815) or the canonical authority's
 * 4001 "not_found" (gateway/session_controls.py:372-374, raised for a missing session by hermes_state_runtime.py:75 and gateway/session_local_recovery.py:300). A REST 404
 * is not this answer. Only for a call about one session: Hermes also says not_found for a missing admission (hermes_state_runtime.py:85), which is not a missing conversation.
 */
internal fun nativeSessionNotFound(error: Throwable): Boolean = error is ApiFailure &&
    (error.status == 4007 && error.detail == "session not found" || error.status == 4001 && error.detail == "not_found")

internal fun missingNativeConversation(error: Throwable): Boolean = error is ApiFailure && error.status == 404 || nativeSessionNotFound(error)

/** Row 467: Hermes' refusal can mean that it has no such profile (its REST 404, its socket's 4064, the plugin's 403). A lost connection or a fault of Hermes says nothing about it. */
internal fun profileMayBeGone(error: Throwable?): Boolean = generateSequence(error) { it.cause }.take(8).any {
    it is ApiFailure && (it.status == 404 || it.status == 4064 || it.plugin && it.status == 403 && it.detail.equals("Profile not authorized", ignoreCase = true))
}

/** A chat's read refused because the chat's saved working folder is gone: Hermes' build_policy refusal (4001 invalid_params, field cwd; gateway/session_policy.py). */
internal fun chatFolderMissing(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
    it is NativeRefusal && it.status == 4001 && it.message == "invalid_params" && it.field == "cwd"
}
internal const val CHAT_FOLDER_MISSING_ERROR = "This chat's folder is missing."

/**
 * Hermes refused the Beacon plugin for this profile (its own config does not list it, `canonical_transport.native_policy`). Nothing was done, so the client turns Beacon on by itself
 * and runs the request once more ([BeaconClient]); this reaches a screen only as a [BeaconOffFailure], when that did not work.
 */
internal fun beaconOffForProfile(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
    it is ApiFailure && it.plugin && it.status == 403 && it.detail.equals("Plugin not authorized", ignoreCase = true)
}

/**
 * Hermes still refuses Beacon for this profile after the phone tried to turn it on. [reason] is why the turn-on failed, or null when the profile itself turned Beacon off on Hermes
 * (`plugins.disabled`, the owner's choice): only the owner's own Turn on changes that. Still the plugin's 403, so every page that keeps a chat and its draft for it does so.
 */
internal class BeaconOffFailure(val reason: Throwable?) : ApiFailure(403, "Plugin not authorized", plugin = true) {
    init { reason?.let(::initCause) }
}

/** The profile turned Beacon off on Hermes: the one case the person is asked, with Turn on. */
internal const val PROFILE_PLUGIN_OFF_ERROR = "Beacon isn't turned on for this profile."
/** The phone could not turn Beacon on for the profile (Hermes busy, slow, unreachable or refusing): Retry runs the turn-on and the refused step again. */
internal const val PROFILE_TURN_ON_FAILED_ERROR = "Couldn't turn on Beacon for this profile."
/** Hermes no longer has the profile (the plugin answers 422): nothing to turn on and nothing to tap. */
internal const val PROFILE_GONE_ERROR = "Hermes no longer has this profile."
/** Every line a refused profile can show; a chat page with one of them stays that chat and keeps its draft. */
internal val BeaconOffLines = setOf(PROFILE_PLUGIN_OFF_ERROR, PROFILE_TURN_ON_FAILED_ERROR, PROFILE_GONE_ERROR)
/**
 * The one line for a request Hermes refused for this profile, told by why turning Beacon on did not work. A 400 is a plugin older than the phone's `auto` turn-on (1.2.0 takes
 * exactly `{profile}`; this app never sends a body the route refuses): the Turn on line, whose button sends no `auto`, works there.
 */
internal fun beaconOffLine(error: Throwable): String {
    val failure = generateSequence(error) { it.cause }.take(8).filterIsInstance<BeaconOffFailure>().firstOrNull()
    val reason = failure?.reason
    return when {
        failure != null && reason == null -> PROFILE_PLUGIN_OFF_ERROR
        reason is ApiFailure && reason.status == 400 -> PROFILE_PLUGIN_OFF_ERROR
        reason is ApiFailure && reason.status == 422 -> PROFILE_GONE_ERROR
        else -> PROFILE_TURN_ON_FAILED_ERROR
    }
}
/** The button beside [line]: Turn on for a profile that turned Beacon off, nothing for a profile Hermes no longer has, else Retry. */
internal fun beaconOffAction(line: String): String = when (line) {
    PROFILE_PLUGIN_OFF_ERROR -> "Turn on"
    PROFILE_GONE_ERROR -> ""
    else -> "Retry"
}
/** The Attach notice on a first chat that has not opened: it names the button the card really shows. */
internal const val OPEN_CHAT_NOTICE_RETRY = "Tap Retry to open the chat. Your draft is kept."
internal const val OPEN_CHAT_NOTICE_TURN_ON = "Tap Turn on to open the chat. Your draft is kept."
/** The connected Hermes refused this file (it has no file.attach for this chat, or refused the file itself); {0} is the file's name. */
internal const val ATTACHMENT_REFUSED_LINE = "This Hermes can't take “{0}”. The message stays on this phone."
/** Hermes refuses a prompt in a chat it can only show because the stored transcript has no writable messenger route. */
internal const val SESSION_READ_ONLY_LINE = "This chat can only be read. Start a new chat."
internal fun sessionReadOnly(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(8).any { it is ApiFailure && it.status == 4001 && it.message == "session_read_only" }
/** The file cannot fit in one frame of the Beacon plugin's relay, which carries a chat with session authority; {0} is the file's name. */
internal const val ATTACHMENT_TOO_LARGE_LINE = "“{0}” is too large to send to this Hermes ({1} MB at most). The message stays on this phone."
/**
 * A message that was not sent because of one of its files, named in [line] ({0}: [file]). Nothing of the message reached Hermes; the draft and
 * its attachments stay, and a queued message waits for the owner instead of being asked again.
 */
/** The same limit at attach time, on a chat with session authority: the file's row already shows its name. */
internal const val ATTACHMENT_TOO_LARGE_ROW = "Too large to send to this Hermes ({0} MB at most)."
/** More pictures than Hermes takes in one message ([PICTURES_PER_MESSAGE]): said as one is picked past them, and at Send for a box that holds more by a share or by joined words. */
internal const val TOO_MANY_PICTURES_LINE = "Only 10 pictures fit in one message."
/** [limitMb]: the largest file this chat's connection sends, in MB ({1} of [ATTACHMENT_TOO_LARGE_LINE]). */
internal class AttachmentRefused(val file: String, val line: String, cause: Throwable? = null, val limitMb: String = "") :
    NativeTurnNotSent(line.replace("{0}", file).replace("{1}", limitMb), cause)
/** The plugin's answer when a file stalled or its previous partial upload could not be resumed. */
internal const val ATTACHMENT_STALLED = "File upload stalled"
/** How many tries in a row may get no further, each in smaller pieces, before a file is not sent (CHAT-121 follow-up 8, row 215). */
internal const val ATTACHMENT_STALL_TRIES = 3
/** Whether [response] is the plugin's own "stalled" answer for a file frame. */
internal fun attachmentStalled(response: JSONObject): Boolean = response.optJSONObject("error")?.let {
    it.optInt("code") == 408 && it.optString("message") == ATTACHMENT_STALLED && it.optJSONObject("data")?.optString("source") == "beacon"
} == true
/** A file that got no further [ATTACHMENT_STALL_TRIES] times in a row: not sent, and a queued message with it waits for the owner instead of being tried again. */
internal class AttachmentStalled(cause: Throwable? = null) : NativeTurnNotSent("Not sent. Your draft is kept.", cause)
/** A picked file over what this chat's connection sends ([limitBytes]); its row says so, with the limit ([ATTACHMENT_TOO_LARGE_ROW]). */
internal class AttachmentTooLarge(val limitBytes: Long) : IllegalArgumentException(ATTACHMENT_TOO_LARGE_ROW)
/** UX-REVIEW2-129 P2-6 (Root msg_4a122c35de3a): the phone itself could not read a picked file (the provider refused, a security failure, the file is gone, no stream). */
internal const val ATTACHMENT_UNREADABLE_LINE = "Can't open this file on this phone."
internal class AttachmentUnreadable(cause: Throwable? = null) : IllegalStateException(ATTACHMENT_UNREADABLE_LINE, cause)
/** The phone's own read of a picked file ([read] holds only the provider call): any failure of it is [AttachmentUnreadable], never Hermes or the connection. */
internal inline fun <T> phoneRead(read: () -> T): T = try { read() } catch (e: Exception) { throw if (e is kotlinx.coroutines.CancellationException) e else AttachmentUnreadable(e) }
/** A picked file's display name and size from its provider ("" and null when it names neither); the provider failing while its cursor is read is the phone's failure too. */
internal fun pickedDetails(query: () -> android.database.Cursor?): Pair<String, Long?> = phoneRead {
    query()?.use { cursor ->
        if (!cursor.moveToFirst()) "" to null else {
            val nameColumn = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
            (if (nameColumn >= 0) cursor.getString(nameColumn).orEmpty() else "") to
                sizeColumn.takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getLong)?.takeIf { it >= 0 }
        }
    }
} ?: ("" to null)
/** The picked file's stream, or [AttachmentUnreadable] when the phone can't open it. */
internal inline fun pickedStream(open: () -> java.io.InputStream?): java.io.InputStream {
    val input = phoneRead(open) ?: throw AttachmentUnreadable()
    return object : java.io.FilterInputStream(input) {
        override fun close() = phoneRead { super.close() }
    }
}
/** A size limit as the lines state it: whole MB, never 0. */
internal fun megabytes(bytes: Long): String = (bytes / 1_000_000).coerceAtLeast(1).toString()

internal const val APP_CONNECTION_ERROR = "Can't reach Hermes. Check your connection, then try again."
/** The plugin itself turned this phone's chat socket away with a 403 ([refusedByHermesItself]): nothing was sent, and no Wi-Fi of his is at fault. */
internal const val APP_REFUSED_ERROR = "Hermes refuses the connection."
internal const val THREAD_UNSUPPORTED_ERROR = "Threads aren't available on this Hermes yet."
/** A reply Hermes lost in a restart (its turn is `unknown`) that Beacon could not close: Hermes refuses the chat's queue and its Delete until it is. */
internal const val LOST_REPLY_ERROR = "Hermes lost this chat's last reply in a restart. Try again in a moment."
/** Hermes refuses Delete (unknown_execution) while a task its restart cut off holds the chat; a lost background task only goes with Hermes' own reset. */
internal const val LOST_TASK_ERROR = "A task cut off by a Hermes restart still holds this chat."
/** Delete withdrew the messages waiting behind a lost reply, then could not finish: they are back in the phone's queue ([DeleteKeptWaiting]). */
internal const val DELETE_KEPT_WAITING_ERROR = "Delete didn't finish. Your waiting message is back in the queue."
/** Hermes refuses a change (unknown_execution) while a reply its restart cut still holds the chat: the chat's Send (or Delete) lets it go. */
internal const val LOST_REPLY_HELD_ERROR = "Hermes restarted during the last reply. Send or delete it first."
/** A thread create the connected Hermes cannot take. Refused before anything is sent, and never reported as an unreachable Hermes. */
internal class NativeThreadUnsupported : java.io.IOException("Native authority cannot create this thread type")
/** No open server request of this id is held on the connection: Hermes ended it (or never sent it here). Still an IOException for every caller that treats it as one. */
internal class NativeRequestEnded : java.io.IOException("Native server request is no longer active")
internal const val APP_OPERATION_ERROR = "Hermes couldn't do that. Try again."
internal const val DELETE_REFUSED_ERROR = "Couldn't delete. Refresh and try again."
internal const val MODEL_REJECTED_ERROR = "The model rejected this request. Pick another model."
// A failed turn's line, by what Hermes says went wrong (error_surface: its code, then its family, agent/error_surface.py). Only what trying again can fix says "Try again".
private const val LIMIT_REACHED_ERROR = "The model's usage limit is reached."
private const val LIMIT_RESETS = "Resets at {0}."
internal const val MODEL_BUSY_ERROR = "The model is busy. Try again in a moment."
internal const val CHAT_TOO_LONG_ERROR = "This chat is too long for the model. Start a new chat."
internal const val MODEL_TIMED_OUT_ERROR = "The model took too long to answer. Try again."
internal const val MODEL_NO_ANSWER_ERROR = "The model couldn't answer this request."
/** 174: Hermes' own model server (the managed local runtime, or a local llama.cpp/LM Studio on this PC) is not running. */
internal const val LOCAL_MODEL_SERVER_DOWN_ERROR = "Your own model server isn't answering. Start it, then try again."
/** 174: the endpoint's certificate is not one the phone can check, so a retry only repeats it. */
internal const val MODEL_CERTIFICATE_ERROR = "The model server's certificate isn't trusted."
internal const val MODEL_SIGN_IN_ERROR = "The model's sign-in or API key was refused. Check it in Hermes."
private const val MODEL_CONNECTION_ERROR = "The connection to the model dropped. Try again."
internal const val HERMES_DISK_FULL_ERROR = "Hermes' disk is full."
internal const val OUT_OF_CREDITS_ERROR = "Out of credits for this model."
private const val LOOPBACK_RESTARTED_ERROR = "Hermes restarted. Paste the link again."
internal const val HERMES_SIGN_IN_FIRST_ERROR = "Turn on Hermes sign-in first. Set dashboard.public_url on this Hermes."
internal const val SIGN_IN_EXPIRED_ERROR = "Sign-in expired. Sign in again."
/** The 401 line: Hermes rejected the token, so the owner signs in again. */
internal const val SIGN_IN_AGAIN_ERROR = "Sign in with Hermes again, then try again."
/** The phone was removed on Hermes: the owner signs in again to re-pair it. */
internal const val DEVICE_REMOVED_ERROR = "This phone was removed on Hermes. Sign in again in Settings › Connection."
/** Every line that only signing in again fixes; the feedback host offers Sign in beside them (row 217). */
internal val SignInLines = setOf(SIGN_IN_EXPIRED_ERROR, SIGN_IN_AGAIN_ERROR, DEVICE_REMOVED_ERROR)
/** Whether [line] asks the owner to sign in again, so the feedback host shows the Sign in action. */
internal fun needsSignIn(line: String): Boolean = line in SignInLines
/** Lines that reading the page again answers; the feedback host offers Refresh beside them (row 217). */
private val RefreshLines = setOf(
    "Hermes is busy. Wait a moment and try again.",
    "This chat changed. Refresh and try again.",
)
internal fun offersRefresh(line: String): Boolean = line in RefreshLines

/**
 * The failure happened while connecting (no network, DNS, refused or timed-out connect), so the message cannot have left the phone.
 * A lost reply or a timeout after the prompt was written stays uncertain. shortcut: a read timeout before the prompt step also stays uncertain, refine only if that shows up.
 */
internal fun requestNeverSent(error: Throwable): Boolean {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    if (chain.any { it.message == NATIVE_OUTCOME_UNKNOWN }) return false
    return chain.any {
        it is java.net.UnknownHostException || it is java.net.ConnectException || it is java.net.NoRouteToHostException ||
            it is java.net.SocketTimeoutException && it.message.orEmpty().contains("connect", ignoreCase = true)
    }
}

private val modelRejectedCodes = setOf("model_not_found", "model_entitlement", "provider_policy_blocked", "format_error")
// Hermes' failure codes (agent/error_classifier.py FailoverReason, agent/turn_failure_copy.py SITE_FAILURE_CODES, agent/error_surface.py free_tier_<kind>).
private val rateLimitCodes = setOf("rate_limit", "upstream_rate_limit", "free_tier_rate_limited")
private val busyCodes = rateLimitCodes + setOf("overloaded", "server_error", "free_tier_at_capacity", "free_tier_outage", "invalid_response", "empty_response")
private val tooLongCodes = setOf("context_overflow", "payload_too_large")
private val timeoutCodes = setOf("timeout")
/** Hermes' chat copy names slash commands, CLI steps, codes and provider dumps; such a line is not for the phone. */
private val notAPhoneLine = Regex("""(?i)(^|[\s(])/[a-z]|`|https?://|provider said|details:|traceback|exception|error code|\bhttp\s*\d{3}\b|\b[45]\d\d\b|\bhermes\s+(?:auth|setup|doctor|fallback|model|portal|login|config)\b|[{}<>\\]|~/|\.log\b|[a-z]_[a-z]""")

/** Hermes' own sentence for the person (error_surface.message): one short line with no commands, codes or provider details. */
private fun hermesOwnLine(value: String?): String? = value?.lineSequence()?.firstOrNull(String::isNotBlank)?.trim()
    ?.takeIf { it.length in 8..160 && !notAPhoneLine.containsMatchIn(it) }

/**
 * A failed turn's line as the chat keeps it (its status and the saved live frame): the phone's own sentence, whether Hermes says trying again can help, when the limit
 * resets (epoch ms, drawn when the line is shown) and Hermes' own sentence for the person. A line with none of that is the phone's sentence alone, as any other status.
 */
internal data class TurnLine(val phone: String, val retry: Boolean = false, val resetsAtMs: Long = 0L, val hermes: String = "") {
    fun encode(): String = if (!retry && resetsAtMs <= 0L && hermes.isBlank()) phone else listOf(phone, if (retry) "1" else "0", resetsAtMs.toString(), hermes).joinToString(SEPARATOR)
    companion object {
        private const val SEPARATOR = "\u001F"
        fun decode(line: String): TurnLine = line.split(SEPARATOR).let { parts ->
            if (parts.size != 4) TurnLine(line) else TurnLine(parts[0], parts[1] == "1", parts[2].toLongOrNull() ?: 0L, parts[3])
        }
    }
}

/**
 * The line for a failed turn, from Hermes' `error_surface` {layer, code, retryable, resets_at, message} (agent/error_surface.py) on its `message.complete`
 * (gateway/session_settlement_recovery.py completion_payload). Never from the frame's `text`: on a turn that failed after words were shown, Hermes keeps those words as the
 * reply (agent/turn_recovery.py _with_delivered_partial) and that path sends no `partial` flag, so the reason and the reply's words stay apart. A used-up limit (with when it
 * resets), a busy model, a chat too long for the model, a timeout, a refused sign-in or key, a dropped connection, Hermes' full disk and no credits each have their own line.
 */
internal fun turnErrorText(event: JSONObject, nowMs: Long = System.currentTimeMillis()): String {
    val surface = event.optJSONObject("error_surface")
    val code = surface?.optString("code").orEmpty().ifBlank { event.string("failure_reason") }
    val layer = surface?.optString("layer").orEmpty()
    val resetsAt = surface?.optDouble("resets_at", 0.0)?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() }?.takeIf { it > nowMs } ?: 0L
    val phone = when {
        code in modelRejectedCodes -> MODEL_REJECTED_ERROR
        code == "usage_window" || code in rateLimitCodes && resetsAt - nowMs >= 120_000 -> LIMIT_REACHED_ERROR
        layer == "billing" -> OUT_OF_CREDITS_ERROR
        code in busyCodes -> MODEL_BUSY_ERROR
        code in tooLongCodes -> CHAT_TOO_LONG_ERROR
        code in timeoutCodes -> MODEL_TIMED_OUT_ERROR
        // 174: a local model server that is down is its own line, not "Hermes couldn't do that"; a bad certificate is its own too.
        code == "local_runtime_unavailable" -> LOCAL_MODEL_SERVER_DOWN_ERROR
        code == "ssl_cert_verification" -> MODEL_CERTIFICATE_ERROR
        code == "provider_reauth_required" -> MODEL_SIGN_IN_ERROR
        layer == "auth" -> MODEL_SIGN_IN_ERROR
        layer == "streaming" || code == "stream_drop" -> MODEL_CONNECTION_ERROR
        layer == "disk" || code == "disk_full" -> HERMES_DISK_FULL_ERROR
        // A failure in Hermes itself (its gateway layer) is not the model's: the generic line, and trying again can help.
        surface != null && layer != "gateway" && surface.has("retryable") && !surface.optBoolean("retryable") -> MODEL_NO_ANSWER_ERROR
        else -> apiFailureText(event.optInt("code", 500), event.string("message", event.string("error")))
    }
    if (surface == null) return phone
    return TurnLine(phone, retry = surface.optBoolean("retryable"), resetsAtMs = resetsAt, hermes = hermesOwnLine(surface.optString("message")).orEmpty()).encode()
}

/** A failure line's own fixed sentence, which a whole-string translation finds (the snackbar, a side question). */
internal fun turnErrorHeadline(line: String): String = TurnLine.decode(line).phone

/** Whether the turn that ended with [line] may be followed at once: Hermes said trying again can help and no reset lies ahead. */
internal fun retryCanHelp(line: String, nowMs: Long = System.currentTimeMillis()): Boolean = TurnLine.decode(line).let { it.retry && it.resetsAtMs <= nowMs }

/** Item 212: the one fix a failed reply offers, chosen by why it failed. */
internal enum class TurnFix(val label: String, val waitingLabel: String = label) {
    TryAgain("Try again"),
    SendAgain("Send again", "Send again once Hermes is back"),
    ChangeModel("Change model"),
    ModelSettings("Providers"),
    NewChat("New chat"),
    SendAt("Send at {0}"),
}

internal enum class FailureGlyph { Power, Connection, Limit, Other }

/** Row 346: the cause picks one glyph; the action label is separate from it. */
internal fun failureGlyph(fix: TurnFix?, surface: JSONObject?, notice: String = ""): FailureGlyph {
    val code = surface?.optString("code").orEmpty()
    val layer = surface?.optString("layer").orEmpty()
    val said = notice.lowercase()
    return when {
        fix == TurnFix.SendAgain || code == "interpreter_shutdown" || "shutting down" in said || "gateway restarting" in said -> FailureGlyph.Power
        layer == "streaming" || code == "stream_drop" ||
            "connection to the model dropped" in said || "can't reach hermes" in said || "check your connection" in said -> FailureGlyph.Connection
        fix == TurnFix.SendAt || code == "usage_window" || code in rateLimitCodes || "usage limit" in said -> FailureGlyph.Limit
        else -> FailureGlyph.Other
    }
}

/** Row 213: the reset time in epoch ms a usage_window failure names while it is still ahead; 0 for any other failure. */
internal fun turnLineResetsAt(surface: JSONObject?, nowMs: Long = System.currentTimeMillis()): Long {
    if (surface == null || surface.optString("code") != "usage_window") return 0L
    val at = surface.optDouble("resets_at", 0.0)
    if (!at.isFinite() || at <= 0.0) return 0L
    return (at * 1000).toLong().takeIf { it > nowMs } ?: 0L
}

/**
 * Item 212 (owner, 14 Dec 2026): the failure line under a reply carries one action, not Hermes' paragraph. A gateway
 * shutdown or restart waits for Hermes; a refused sign-in opens the provider settings; a chat too long for the model
 * starts a new one; a rejected model picks another; anything trying again can fix says so. A used-up limit is 213's
 * "Send at <time>", so it gets no action here.
 */
internal fun turnLineFix(event: JSONObject, notice: String = "", nowMs: Long = System.currentTimeMillis()): TurnFix? {
    val turn = TurnLine.decode(turnErrorText(event, nowMs))
    val said = (turn.phone + " " + turn.hermes + " " + notice).lowercase()
    if ("shutting down" in said || "gateway restarting" in said || "restarted during this reply" in said) return TurnFix.SendAgain
    return when {
        turn.phone == MODEL_SIGN_IN_ERROR -> TurnFix.ModelSettings
        turn.phone == CHAT_TOO_LONG_ERROR -> TurnFix.NewChat
        turn.phone == MODEL_REJECTED_ERROR -> TurnFix.ChangeModel
        turn.phone == LIMIT_REACHED_ERROR -> if (turnLineResetsAt(event.optJSONObject("error_surface"), nowMs) > 0L) TurnFix.SendAt else null
        turn.retry -> TurnFix.TryAgain
        notice.trim().startsWith("This turn did not complete") || notice.trim().startsWith("Your request was not processed") -> TurnFix.TryAgain
        else -> null
    }
}

/**
 * A failure line as the owner reads it now: the phone's sentence in their language (Hermes' own English sentence only in an English UI), then when the limit resets in the
 * translated "Resets at {0}." with the phone's own clock ([clock], its 12/24-hour setting), only while that time is still ahead.
 */
internal fun localizedTurnLine(line: String, translate: (String) -> String, clock: (Long) -> String, english: Boolean, nowMs: Long = System.currentTimeMillis()): String {
    waitStateText(line, translate, nowMs)?.let { return it }
    val turn = TurnLine.decode(line)
    // The line a running tool gives ("Using Terminal") reads in the app's language; the tool keeps its own name.
    val more = if (turn.phone.endsWith(" more")) dev.hermes.android.ui.toolCountAtEnd.find(turn.phone) else null
    val name = more?.let { turn.phone.substring(0, it.range.first) } ?: turn.phone
    val tool = name.removePrefix("Using ").takeIf { it != name && it.isNotBlank() }
    val count = more?.groupValues?.get(1)?.let { " " + translate("and {0} more").replace("{0}", it) }.orEmpty()
    val head = if (english && turn.hermes.isNotBlank()) turn.hermes
        else (tool?.let { translate("Using {0}").replace("{0}", translate(it)) } ?: translate(name)) + count
    val limit = turn.phone == LIMIT_REACHED_ERROR || english && turn.hermes.isNotBlank()
    if (!limit || turn.resetsAtMs <= nowMs || english && turn.hermes.contains("reset", ignoreCase = true)) return head
    return head + " " + translate(LIMIT_RESETS).replace("{0}", clock(turn.resetsAtMs))
}

/** UI presentation only: transport and model-facing tool results retain their original details and types. */
internal fun apiFailureText(status: Int, detail: String): String {
    nativeErrorCodeText(detail)?.let { return it }
    if (detail in publicErrorText) return detail
    return when (status) {
        401 -> SIGN_IN_AGAIN_ERROR
        403 -> if (detail.equals("Owner not authorized", true)) "Finish setup on your Hermes dashboard: open the Beacon tab."
            else if (detail.equals("Plugin not authorized", true)) PROFILE_TURN_ON_FAILED_ERROR else "Hermes didn't allow that."
        404, 4007 -> "This item is no longer available. Refresh and try again."
        409 -> "This item changed. Refresh and try again."
        413 -> "This file is too large. Choose a smaller file."
        400, 422 -> "Hermes couldn't use those details. Check them and try again."
        429 -> "Hermes is busy. Wait a moment and try again."
        502, 503, 504 -> "Hermes is reconnecting. Try again in a moment."
        else -> APP_OPERATION_ERROR
    }
}

/** The local store is full (ProjectionDb refuses with this line): the owner's own words, not "Hermes couldn't do that" (REVIEW-FIXCHAT-121 P3). */
internal const val DRAFT_STORE_FULL_ERROR = "Phone storage for drafts is full. Send or clear a draft."
/** Item 171 (owner, 14 Dec 2026): a full phone is the phone's own line, never a connection or Hermes failure. */
internal const val PHONE_STORAGE_FULL_ERROR = "Phone storage is full"
internal class PhoneStorageFull : java.io.IOException(PHONE_STORAGE_FULL_ERROR)
internal fun phoneStorageFull(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
    // A refusal from Hermes is about its own disk, never this phone's (item 171 review 12).
    if (it is ApiFailure) return@any false
    it is PhoneStorageFull || it.javaClass.simpleName == "SQLiteFullException" ||
        listOf("ENOSPC", "No space left", "not enough space", "database or disk is full").any { word -> it.message.orEmpty().contains(word, ignoreCase = true) }
}
/** A kept pick Hermes refused without a reason the app can map: a level it refuses publishes nothing at all (`session_deferred_pick.py`). */
internal const val NOT_APPLIED = "Not applied."
/**
 * The guarded ask came back after the tap had already answered it: Hermes asked again for the same mutation, so a token was spent without
 * taking the model, and the pick has to be made again (REVIEW-SPEED-CONFIG-S1 M1).
 */
internal const val THAT_MODEL_CHANGED = "That model changed on Hermes. Pick it again."
/** A save failed because the phone's store is full (REVIEW-FIXCHAT-121 R2 #9): its catch says so, since "try again" would fail the same way. */
internal fun draftStoreFull(error: Throwable) = appErrorText(error) == DRAFT_STORE_FULL_ERROR
/** Edit / Try again could not prove where Hermes would end the chat, so nothing was rewound (REVIEW-5LANES-129 finding 6); trying again would decline again. */
internal const val REPLACE_DECLINED_ERROR = "Can't edit this one. Use Branch from here."

/** The plugin refused the words he wrote, or nothing of them was left (only emoji); not another field, a full list or a repeat. */
internal fun wordsRefused(error: Throwable): Boolean = error is ApiFailure && Regex("callback reason|Instruction-like|Request text is required").containsMatchIn(error.detail)
internal const val RULE_WORDS_REFUSED_ERROR = "Hermes can't use these words. Reword the rule."
internal const val RULE_LENGTH_ERROR = "Add a rule of 300 characters or fewer."
internal const val NOT_A_HERMES_ERROR = "This address doesn't look like a Hermes server. Check the address, then Retry."
internal const val SIGN_IN_CHANGED_ERROR = "Sign-in changed while reconnecting. Reconnect to use the current account."
internal const val SETUP_ADDRESS_ERROR = "Paste the link from your Hermes dashboard."
internal const val WEB_ACCESS_ON = "web_access_on"
internal const val WEB_ACCESS_ON_ERROR = "Turn off Web access in Hermes on your computer, then Beacon connects."
private val publicErrorText = setOf(
    SETUP_ADDRESS_ERROR,
    WEB_ACCESS_ON_ERROR,
    PLUGIN_BEHIND_ERROR,
    RULE_WORDS_REFUSED_ERROR,
    RULE_LENGTH_ERROR,
    "Couldn't save the rule. Try again.",
    REPLACE_DECLINED_ERROR,
    // Edit / Try again found a stale target or revision: Hermes' history is untouched (NativeOperations' "/api/session/undo").
    "The chat changed. Try again.",
    ATTACHMENT_TOO_LARGE_ROW,
    DRAFT_STORE_FULL_ERROR,
    "This chat changed. Refresh and try again.",
    "This chat is busy with a reply. Try again when it finishes.",
    "Hermes didn't allow that.",
    "Add a file name.",
    "A file already exists here. Choose another name or open it to edit.",
    DEVICE_REMOVED_ERROR,
    "That chat belongs to another profile.",
    "Hermes is restarting. Try again in a moment.",
    "Open your assistant's chat first.",
    "This command works only on a computer.",
    "This model has no fast mode.",
    "Hermes couldn't do that. Try again.",
    "Reconnect before changing this chat.",
    "This file can't be edited here.",
    "Stop the reply before deleting this chat.",
    DELETE_REFUSED_ERROR,
    LOST_REPLY_ERROR,
    LOST_TASK_ERROR,
    DELETE_KEPT_WAITING_ERROR,
    LOST_REPLY_HELD_ERROR,
    "End the call before changing this chat.",
    THAT_MODEL_CHANGED,
    "Link a computer folder first.",
    "Refresh Projects first.",
    "Couldn't confirm the folder. Try again.",
) + listOf("pin", "unpin", "archive or restore", "rename", "branch", "load or change the model for", "load or change reasoning for", "check or change approvals for", "load the defaults for", "load toolsets for")
    .map { "Couldn't $it this chat. Refresh and try again." }

/** Every fixed sentence this file returns, for the translation test: one answer per HTTP error status covers each branch of [apiFailureText]. */
internal val ErrorStrings: List<String>
    get() = (publicErrorText + NativeAuth.strings + listOf(NOT_A_HERMES_ERROR, SIGN_IN_CHANGED_ERROR, APP_CONNECTION_ERROR, APP_REFUSED_ERROR, THREAD_UNSUPPORTED_ERROR, APP_OPERATION_ERROR, MODEL_REJECTED_ERROR, LIMIT_REACHED_ERROR, LIMIT_RESETS, MODEL_BUSY_ERROR,
        CHAT_TOO_LONG_ERROR, MODEL_TIMED_OUT_ERROR, MODEL_NO_ANSWER_ERROR, LOCAL_MODEL_SERVER_DOWN_ERROR, MODEL_CERTIFICATE_ERROR, MODEL_SIGN_IN_ERROR, MODEL_CONNECTION_ERROR, HERMES_DISK_FULL_ERROR, OUT_OF_CREDITS_ERROR, LOOPBACK_RESTARTED_ERROR, HERMES_SIGN_IN_FIRST_ERROR, SIGN_IN_EXPIRED_ERROR, apiFailureText(403, "Owner not authorized"), PROFILE_PLUGIN_OFF_ERROR, NOT_APPLIED, PROFILE_TURN_ON_FAILED_ERROR,
        PROFILE_GONE_ERROR, dev.hermes.android.ACCESS_DENIED_RETAINED, OPEN_CHAT_NOTICE_RETRY, OPEN_CHAT_NOTICE_TURN_ON, ATTACHMENT_REFUSED_LINE, ATTACHMENT_TOO_LARGE_LINE, TOO_MANY_PICTURES_LINE, PHONE_STORAGE_FULL_ERROR) +
        (400..599).map { apiFailureText(it, "") }).distinct()

/** The wizard's sign-in: its own words (the tab was closed, it timed out, Hermes declined) instead of the connection error every IOException reads as. */
internal fun signInErrorText(error: Throwable): String = (error as? NativeAuthException)?.message?.takeIf(String::isNotBlank) ?: appErrorText(error)
/**
 * Hermes is up and only busy (REVIEW-121B FU-P3-2): a 1.2.1 plugin refused the canonical socket with 429 after waiting for a worker, or its
 * gateway ticket answered "Canonical gateway busy". Not "Can't reach Hermes" or "Hermes is reconnecting".
 */
internal fun nativeGatewayBusy(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
    it is NativeAdmissionRefused && it.status == 429 || it is ApiFailure && it.plugin && it.status == 503 && it.detail == "Canonical gateway busy"
}
/** The status of the plugin's own refusal of this scope's socket, or null when this failure is no such refusal. */
internal fun admissionRefusedStatus(error: Throwable): Int? =
    generateSequence(error) { it.cause }.take(8).filterIsInstance<NativeAdmissionRefused>().firstOrNull()?.status
/**
 * J7 (25 Dec): something answered the chat's socket upgrade and refused it before it opened, so no frame of the request was sent: the plugin's own 403,
 * or a 5xx from what stands in front of a Hermes that is not running. The sign decides, never a list of statuses. A 429 is Hermes up and busy
 * and a 401 the sign-in's own answer: both say so themselves.
 */
internal fun socketRefusedAtTheDoorStatus(error: Throwable): Int? = admissionRefusedStatus(error)?.takeIf { it != 429 && it != 401 }
internal fun socketRefusedAtTheDoor(error: Throwable): Boolean = socketRefusedAtTheDoorStatus(error) != null
/** J7's words: only the plugin's own 403, refusing this profile, says Hermes refuses the connection. A 500, 502, 503 or 504 at the upgrade is Hermes not
 *  running, so it says that status's own line ([apiFailureText]) instead. */
internal fun refusedByHermesItself(status: Int): Boolean = status == 403
/** What a socket the door turned away says: its own status's line, as a ticket answered that status says it. Only a 403 keeps the door's words. */
private fun refusedAtTheDoorText(status: Int): String = if (refusedByHermesItself(status)) APP_REFUSED_ERROR else apiFailureText(status, "")
/**
 * J7: the admission got no answer at all - the ticket cut or timed out, the upgrade cut, fifteen seconds of silence - so nothing of the request reached
 * Hermes either, though it carries no answer to read. The sign is a marker on the failure itself ([markGotNoAnswer]), so only the first chat's page reads
 * it, where asking again by itself is what keeps his words.
 */
internal fun admissionGotNoAnswer(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(8).any { e -> e.suppressed.any { it is NativeAdmissionUnanswered } }
/** J7: sign [error] as an admission that got no answer, once - one that already carries the sign keeps the one it has. */
internal fun markGotNoAnswer(error: Throwable) {
    if (!admissionGotNoAnswer(error)) error.addSuppressed(NativeAdmissionUnanswered())
}
/**
 * J5a, J6a (25 Dec): a create whose gateway ticket was never given reached nothing, so it made no chat and its page may ask again by itself. The sign is the ticket's own -
 * [ApiFailure.noTicket] on an answer, [CanonicalTicketNotJson] on a page - made where the ticket is asked, never a status read from here: a 502 an RPC answered after the
 * create went is not the door (N3), and no list of statuses decides it (M1). A page, a 500 or a 504, and 503 busy or down, are all the door's.
 */
internal fun answeredBeforeHermes(error: Throwable): Boolean {
    val chain = generateSequence(error) { it.cause }.take(8).toList()
    // Once the request went, a lost answer may have made the chat whatever a proxy said later.
    if (chain.any { it.message == NATIVE_OUTCOME_UNKNOWN }) return false
    return chain.any { it is CanonicalTicketNotJson || it is ApiFailure && it.noTicket }
}
/** 225: one of Beacon's plugin routes is missing from the installed plugin. The error bar offers the update page with it. */
internal const val PLUGIN_BEHIND_ERROR = "Update the Beacon plugin for this."

internal fun appErrorText(error: Throwable): String = if (phoneStorageFull(error)) PHONE_STORAGE_FULL_ERROR else if (nativeGatewayBusy(error)) apiFailureText(429, "")
    else admissionRefusedStatus(error)?.takeIf { it != 429 }?.let(::refusedAtTheDoorText) ?: when (error) {
    is BeaconOffFailure -> beaconOffLine(error)
    is ApiFailure -> if (error.pluginBehind) PLUGIN_BEHIND_ERROR else apiFailureText(error.status, error.detail)
    is LoopbackSessionRefreshFailed -> LOOPBACK_RESTARTED_ERROR
    is NativeAuthExpiredException -> SIGN_IN_EXPIRED_ERROR
    is DeviceRemovedFailure -> DEVICE_REMOVED_ERROR
    is PairingFailure -> safeLocalErrorText(error.message.orEmpty())
    is NativeThreadUnsupported -> THREAD_UNSUPPORTED_ERROR
    is AttachmentUnreadable -> ATTACHMENT_UNREADABLE_LINE
    is java.io.IOException -> APP_CONNECTION_ERROR
    // The call service already wrote this line for the owner, in their language.
    is dev.hermes.android.voice.CallStartRefused -> error.message.orEmpty()
    else -> safeLocalErrorText(error.message.orEmpty())
}

/**
 * A form's save whose answer was lost may have been made: he is sent to look, never told to try again. One that never left the
 * phone was not. A branch is read back after it is made, so there a failed connect says nothing about the save.
 */
internal fun formErrorText(error: Throwable, path: String): String = appErrorText(error).let {
    if (it == APP_CONNECTION_ERROR && (path == "/api/session/branch" || !requestNeverSent(error))) "Hermes didn't confirm. Refresh to check." else it
}

private fun safeLocalErrorText(message: String): String {
    if (message.length > 240 || Regex("(?i)([a-z]:[\\\\/]|https?://|[/\\\\]|[\\r\\n]|\\[errno|exception|expecting value|json|native|traceback)").containsMatchIn(message)) return APP_OPERATION_ERROR
    return if (message in publicErrorText || listOf("Enter ", "Choose ", "Use ", "Add ", "Keep ", "Finish ", "Sign in ", "Reconnect ", "Refresh ", "This file changed", "The phone editor supports", "File preview is", "Saved file preview is", "Attachment exceeds", "Download exceeds", "Attachments are too large", "This file is too large", "This file can't be edited", "Only part of this file", "Reopen or download", "The time zone changed", "That code ", "Too many attempts.").any(message::startsWith)) message else APP_OPERATION_ERROR
}

/**
 * 372: Hermes' own reason for refusing a change, as one short line: its whole first sentences up to 120 characters. A code, a path,
 * an address or an exception's text is not shown; the usual plain line stands in.
 */
internal fun refusalReason(error: Throwable): String {
    val said = when {
        error is ApiFailure && error.status in setOf(400, 409, 413, 422) || error is ApiFailure && error.status == 404 && error.detail != "Not Found" -> error.detail
        error is IllegalStateException -> error.message.orEmpty()
        else -> ""
    }.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().replaceFirst(revokedSkillHeading, "")
    if (said.isBlank() || nativeErrorCodeText(said) != null || technicalReason.containsMatchIn(said)) return appErrorText(error)
    if (said.length <= 120) return said
    val stop = said.take(120).lastIndexOf(". ")
    return if (stop > 20) said.take(stop + 1) else said.take(117).substringBeforeLast(' ') + "…"
}
private val revokedSkillHeading = Regex("""^(?:'[^']+' is on the revoked skills list: |Revoked skill '[^']+' will not load: )""")
private val technicalReason = Regex("""(?i)([a-z]:[\\/]|https?://|~/|(^|\s)/[\w.-]+/|\\|\[errno|traceback|exception|expecting value)""")

/** Hermes answers some refusals with a bare machine code; the owner sees plain words instead. Unknown codes stay generic. */
internal fun nativeErrorCodeText(detail: String): String? = when (detail) {
    "provider_reauth_required" -> MODEL_SIGN_IN_ERROR
    "mutation_identity_required", "revision_conflict", "stale_generation", "retained_receipts" -> "This chat changed. Refresh and try again."
    // Hermes' learning page: the note changed under it (agent/learning_mutations.py:70).
    "memory node id is stale — refresh the graph" -> "This item changed. Refresh and try again."
    "session_busy", "admission_conflict", "runtime_coordination_required", "queue_full" -> "This chat is busy with a reply. Try again when it finishes."
    "permission_denied", "session_read_only" -> "Hermes didn't allow that."
    "device_removed" -> DEVICE_REMOVED_ERROR
    "profile_mismatch" -> "That chat belongs to another profile."
    WEB_ACCESS_ON -> WEB_ACCESS_ON_ERROR
    "runtime_draining" -> "Hermes is restarting. Try again in a moment."
    // A turn Hermes lost across its restart holds the chat (hermes_state_runtime.claim_session_input, the delete guard).
    "unknown_execution" -> LOST_REPLY_HELD_ERROR
    "Choose an owned assistant conversation before enabling Proactive" -> "Open your assistant's chat first."
    // A shared gateway's refusal of a command it does not run for this chat (gateway/session_commands.py:456-458).
    "unsupported_command" -> "This command works only on a computer."
    "fast_unavailable", "fast mode is not available for this model", "ultrafast mode is not available for this model" -> "This model has no fast mode."
    else -> if (Regex("[a-z]+(?:_[a-z]+)+").matches(detail)) "Hermes couldn't do that. Try again." else null
}

/**
 * A pin/unpin refusal. Hermes' canonical not_found is its refusal to adopt a keyed legacy row as
 * writable; the same code also means the row is gone. NativeOperations falls back to Hermes' store
 * flag on that code, so this line is reached only when the fallback also fails.
 */
internal fun pinFailureText(error: ApiFailure): String {
    if (error.detail == "not_found" || error.detail == "session not found") return apiFailureText(404, "")
    nativeErrorCodeText(error.detail)?.let { return it }
    if (error.status == 401) return "Reconnect before changing this chat."
    return apiFailureText(error.status, error.detail)
}

internal fun nativeErrorMessage(result: JSONObject, status: Int): String {
    if (status in setOf(502, 504) || status == 503 && !result.has("detail") && !result.has("error")) return "Hermes is busy. Try again in a moment; your draft is kept."
    val detail = result.opt("detail")
    return when (detail) {
        is String -> nativeErrorCodeText(detail) ?: detail
        is org.json.JSONArray -> (0 until detail.length()).mapNotNull { detail.optJSONObject(it)?.optString("msg")?.takeIf(String::isNotBlank) }.joinToString("; ")
        else -> result.optString("error").ifBlank { result.optString("message") }
    }
}
